package org.redisson;

import io.netty.buffer.ByteBuf;
import io.netty.util.Timeout;
import io.netty.util.TimerTask;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.redisson.api.RFuture;
import org.redisson.client.codec.Codec;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.protocol.RedisCommand;
import org.redisson.command.CommandAsyncExecutor;
import org.redisson.command.NoSyncedSlavesException;
import org.redisson.config.Config;
import org.redisson.config.MasterSlaveServersConfig;
import org.redisson.config.NameMapper;
import org.redisson.connection.ConnectionManager;
import org.redisson.connection.ServiceManager;
import org.redisson.misc.CompletableFutureWrapper;
import org.redisson.pubsub.PublishSubscribeService;
import org.redisson.renewal.LockRenewalScheduler;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An unlock takes its hold out of the renewal when it is called, and its reply changes nothing
 * there. A reply that is late or repeated by a retry, or a second unlock in flight, therefore
 * cannot stop the renewal of another hold of the thread.
 */
public class UnlockAsyncRegistrationTest {

    // Decoded replies, held back in the order the unlock scripts were sent.
    private List<CompletableFuture<Boolean>> replies;
    private List<TimerTask> scheduledTasks;
    private CommandAsyncExecutor executor;
    // One scheduler for every lock of a test, as in a client: a read and a write lock share it.
    private LockRenewalScheduler renewalScheduler;

    @BeforeEach
    public void setUp() throws ReflectiveOperationException {
        replies = new ArrayList<>();
        scheduledTasks = new ArrayList<>();
        renewalScheduler = null;
        MasterSlaveServersConfig config = new MasterSlaveServersConfig();

        PublishSubscribeService publishSubscribeService = new MockUp<PublishSubscribeService>() {
        }.getMockInstance();
        ConnectionManager connectionManager = new MockUp<ConnectionManager>() {
            @Mock
            public PublishSubscribeService getSubscribeService() {
                return publishSubscribeService;
            }
        }.getMockInstance();

        ServiceManager serviceManager = new MockUp<ServiceManager>() {
            @Mock
            public boolean isClusterSetup() {
                return false;
            }

            @Mock
            public Config getCfg() {
                return new Config();
            }

            @Mock
            public MasterSlaveServersConfig getConfig() {
                return config;
            }

            @Mock
            public Codec getCodec(Codec codec) {
                if (codec == null) {
                    return StringCodec.INSTANCE;
                }
                return codec;
            }

            @Mock
            public String getId() {
                return "nodeId";
            }

            @Mock
            public String generateId() {
                return "requestId";
            }

            @Mock
            public NameMapper getNameMapper() {
                return NameMapper.direct();
            }

            @Mock
            public LockRenewalScheduler getRenewalScheduler() {
                if (renewalScheduler == null) {
                    renewalScheduler = new LockRenewalScheduler(executor);
                }
                return renewalScheduler;
            }

            @Mock
            public Timeout newTimeout(TimerTask task, long delay, TimeUnit unit) {
                scheduledTasks.add(task);
                return null;
            }
        }.getMockInstance();
        // execute() reads the config field directly when it schedules a retry.
        Field configField = ServiceManager.class.getDeclaredField("config");
        configField.setAccessible(true);
        configField.set(serviceManager, config);
        Field logField = ServiceManager.class.getDeclaredField("log");
        logField.setAccessible(true);
        logField.set(serviceManager, LoggerFactory.getLogger(ServiceManager.class));

        executor = new MockUp<CommandAsyncExecutor>() {
            @Mock
            public ServiceManager getServiceManager() {
                return serviceManager;
            }

            @Mock
            public ConnectionManager getConnectionManager() {
                return connectionManager;
            }

            @Mock
            public ByteBuf encode(Codec codec, Object value) throws IOException {
                return codec.getValueEncoder().encode(value);
            }

            @Mock
            @SuppressWarnings("unchecked")
            public <T> RFuture<T> syncedEvalNoRetry(String key, Codec codec, RedisCommand<T> returnType,
                                                    String script, List<Object> keys, Object... params) {
                CompletableFuture<Boolean> reply = new CompletableFuture<>();
                replies.add(reply);
                return (RFuture<T>) new CompletableFutureWrapper<>(reply);
            }

            @Mock
            @SuppressWarnings("unchecked")
            public <T> RFuture<T> syncedEval(String key, Codec codec, RedisCommand<T> returnType,
                                             String script, List<Object> keys, Object... params) {
                CompletableFuture<Boolean> reply = new CompletableFuture<>();
                replies.add(reply);
                return (RFuture<T>) new CompletableFutureWrapper<>(reply);
            }

            // forceUnlock: its reply is not needed, the test looks at the renewal only
            @Mock
            public <T> RFuture<T> syncedEvalWithRetry(String key, Codec codec, RedisCommand<T> evalCommandType,
                                                      String script, List<Object> keys, Object... params) {
                return new CompletableFutureWrapper<>(new CompletableFuture<>());
            }

            @Mock
            @SuppressWarnings("unchecked")
            public <T, R> RFuture<R> writeAsync(String key, Codec codec, RedisCommand<T> command, Object... params) {
                return (RFuture<R>) new CompletableFutureWrapper<>(new CompletableFuture<>());
            }

            @Mock
            public <T> CompletionStage<T> handleNoSync(CompletionStage<T> stage,
                                                       Function<Throwable, CompletionStage<?>> supplier) {
                return stage;
            }
        }.getMockInstance();
    }

    private RedissonLock lock() {
        return new RedissonLock(executor, "lock");
    }

    private Long getRegistrationId(RedissonBaseLock lock, long threadId) {
        if (lock instanceof RedissonReadLock) {
            return lock.renewalScheduler.getReadLockRegistrationId(lock.getRawName(), threadId);
        }
        if (lock instanceof RedissonFasterMultiLock) {
            return lock.renewalScheduler.getFastMultilockRegistrationId(lock.getRawName(), threadId);
        }
        return lock.renewalScheduler.getLockRegistrationId(lock.getRawName(), threadId);
    }

    @Test
    public void testUnlockReplyKeepsTheHoldTakenMeanwhile() throws Exception {
        RedissonLock lock = lock();
        long threadId = Thread.currentThread().getId();

        // the thread holds the lock
        lock.scheduleExpirationRenewal(threadId);

        // the unlock takes that hold out of the renewal before it sends the script
        RFuture<Void> unlock = lock.unlockAsync(threadId);
        assertThat(lock.isExpirationRenewalScheduled(threadId)).isFalse();

        // the script reply is still pending: the thread takes the lock again
        lock.scheduleExpirationRenewal(threadId);
        Long retakenHold = getRegistrationId(lock, threadId);

        // the reply arrives and finds nothing to cancel, the new hold keeps the renewal
        replies.get(0).complete(true);
        unlock.toCompletableFuture().get(5, TimeUnit.SECONDS);

        assertThat(lock.isExpirationRenewalScheduled(threadId)).isTrue();
        // the hold that survives is the one taken while the reply was pending
        assertThat(getRegistrationId(lock, threadId)).isEqualTo(retakenHold);
    }

    @ParameterizedTest
    @CsvSource({"lock,false", "lock,true", "read,false", "read,true", "multilock,false", "multilock,true"})
    public void testOverlappingUnlocksCancelDifferentHolds(String kind, boolean reverseReplies) throws Exception {
        RedissonBaseLock lock;
        if ("read".equals(kind)) {
            lock = new RedissonReadLock(executor, "lock");
        } else if ("multilock".equals(kind)) {
            lock = new RedissonFasterMultiLock(executor, "lock", Collections.singletonList("member"));
        } else {
            lock = lock();
        }
        long threadId = Thread.currentThread().getId();
        lock.scheduleExpirationRenewal(threadId);
        Long outerHold = getRegistrationId(lock, threadId);
        lock.scheduleExpirationRenewal(threadId);

        // Each unlock takes a hold of its own when it is called.
        RFuture<Void> first = lock.unlockAsync(threadId);
        assertThat(getRegistrationId(lock, threadId)).isEqualTo(outerHold);
        RFuture<Void> second = lock.unlockAsync(threadId);
        assertThat(getRegistrationId(lock, threadId)).isNull();

        // A hold taken while both replies are pending must survive them in either order.
        lock.scheduleExpirationRenewal(threadId);
        Long newHold = getRegistrationId(lock, threadId);
        if (reverseReplies) {
            replies.get(1).complete(true);
            replies.get(0).complete(false);
        } else {
            replies.get(0).complete(false);
            replies.get(1).complete(true);
        }
        first.toCompletableFuture().get(5, TimeUnit.SECONDS);
        second.toCompletableFuture().get(5, TimeUnit.SECONDS);

        assertThat(getRegistrationId(lock, threadId)).isNotNull().isEqualTo(newHold);
        // And it is the only one left: a leftover registration would go on to renew a later
        // acquire that has a lease.
        lock.cancelExpirationRenewal(threadId);
        assertThat(getRegistrationId(lock, threadId)).isNull();
    }

    @Test
    public void testRetriedUnlockKeepsTheOtherHolds() throws Exception {
        RedissonLock lock = lock();
        long threadId = Thread.currentThread().getId();
        lock.scheduleExpirationRenewal(threadId);
        Long outerHold = getRegistrationId(lock, threadId);
        lock.scheduleExpirationRenewal(threadId);

        // the inner hold leaves the renewal with the call; the failed attempt removes nothing more
        RFuture<Void> unlock = lock.unlockAsync(threadId);
        replies.get(0).completeExceptionally(new NoSyncedSlavesException("retry unlock"));
        assertThat(scheduledTasks).hasSize(2);
        TimerTask retry = scheduledTasks.get(scheduledTasks.size() - 1);
        assertThat(getRegistrationId(lock, threadId)).isEqualTo(outerHold);

        // neither does the retry, with a hold taken before it
        lock.scheduleExpirationRenewal(threadId);
        Long newHold = getRegistrationId(lock, threadId);
        retry.run(null);
        assertThat(replies).hasSize(2);
        replies.get(1).complete(false);
        unlock.toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertThat(getRegistrationId(lock, threadId)).isEqualTo(newHold);

        RFuture<Void> releaseNewHold = lock.unlockAsync(threadId);
        replies.get(2).complete(false);
        releaseNewHold.toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertThat(getRegistrationId(lock, threadId)).isEqualTo(outerHold);
    }

    @Test
    public void testSettingLeaseWithUnlockInFlightLeavesNoRenewal() throws Exception {
        RedissonLock lock = lock();
        long threadId = Thread.currentThread().getId();
        lock.scheduleExpirationRenewal(threadId);
        lock.scheduleExpirationRenewal(threadId);

        RFuture<Void> unlock = lock.unlockAsync(threadId);
        RFuture<Boolean> lease = lock.setLeaseTimeIfNotSetAsync(Duration.ofSeconds(2));
        replies.get(1).complete(true);
        assertThat(lease.toCompletableFuture().get(5, TimeUnit.SECONDS)).isTrue();
        replies.get(0).complete(false);
        unlock.toCompletableFuture().get(5, TimeUnit.SECONDS);

        // The remaining hold has an explicit lease, so no registration may keep renewing it.
        assertThat(lock.isExpirationRenewalScheduled(threadId)).isFalse();
    }

    @Test
    public void testUnlockResetsTheLeaseTimeOnlyWhenTheLockIsReleased() throws Exception {
        RedissonLock lock = lock();
        long threadId = Thread.currentThread().getId();
        long watchdogTimeout = new Config().getLockWatchdogTimeout();
        // what an acquire with a lease leaves behind
        lock.internalLockLeaseTime = 5000;

        // the thread still holds the lock after this unlock, so its lease stays
        RFuture<Void> inner = lock.unlockAsync(threadId);
        replies.get(0).complete(false);
        inner.toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertThat(lock.internalLockLeaseTime).isEqualTo(5000);

        RFuture<Void> outer = lock.unlockAsync(threadId);
        replies.get(1).complete(true);
        outer.toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertThat(lock.internalLockLeaseTime).isEqualTo(watchdogTimeout);
    }

    @Test
    public void testForceUnlockEndsTheRenewalAndResetsTheLeaseTime() {
        RedissonLock lock = lock();
        long threadId = Thread.currentThread().getId();
        long watchdogTimeout = new Config().getLockWatchdogTimeout();
        lock.scheduleExpirationRenewal(threadId);
        lock.scheduleExpirationRenewal(threadId);
        lock.internalLockLeaseTime = 5000;

        // it has no reply to wait for: every hold under the name leaves the renewal, and the
        // lease time is reset, with the call
        lock.forceUnlockAsync();

        assertThat(lock.isExpirationRenewalScheduled(threadId)).isFalse();
        assertThat(lock.internalLockLeaseTime).isEqualTo(watchdogTimeout);
    }

    @ParameterizedTest
    @CsvSource({"true", "false"})
    public void testReadUnlockKeepsTheWriteLockRenewed(boolean readLockRenewed) throws Exception {
        RedissonWriteLock writeLock = new RedissonWriteLock(executor, "lock");
        RedissonReadLock readLock = new RedissonReadLock(executor, "lock");
        long threadId = Thread.currentThread().getId();
        writeLock.scheduleExpirationRenewal(threadId);
        if (readLockRenewed) {
            readLock.scheduleExpirationRenewal(threadId);
        }
        // otherwise the read lock was taken with a lease and has no registration to cancel

        RFuture<Void> unlock = readLock.unlockAsync(threadId);
        replies.get(0).complete(false);
        unlock.toCompletableFuture().get(5, TimeUnit.SECONDS);

        assertThat(getRegistrationId(readLock, threadId)).isNull();
        assertThat(writeLock.isExpirationRenewalScheduled(threadId)).isTrue();
    }

    @Test
    public void testReadForceUnlockKeepsTheWriteLockRenewed() {
        RedissonWriteLock writeLock = new RedissonWriteLock(executor, "lock");
        RedissonReadLock readLock = new RedissonReadLock(executor, "lock");
        long threadId = Thread.currentThread().getId();
        writeLock.scheduleExpirationRenewal(threadId);
        readLock.scheduleExpirationRenewal(threadId);

        // forceUnlock of the read lock leaves a write-locked key alone, and its renewal too
        readLock.forceUnlockAsync();

        assertThat(getRegistrationId(readLock, threadId)).isNull();
        assertThat(writeLock.isExpirationRenewalScheduled(threadId)).isTrue();
    }
}
