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
 * The unlock cancels the registration it read before it sent the script, not the one the thread
 * holds when the reply arrives. A thread that takes the lock again while the reply is pending
 * keeps the renewal of the new hold.
 */
public class UnlockAsyncRegistrationTest {

    // Decoded replies, held back in the order the unlock scripts were sent.
    private List<CompletableFuture<Boolean>> replies;
    private List<TimerTask> scheduledTasks;
    private CommandAsyncExecutor executor;

    @BeforeEach
    public void setUp() throws ReflectiveOperationException {
        replies = new ArrayList<>();
        scheduledTasks = new ArrayList<>();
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
                return new LockRenewalScheduler(executor);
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
    public void testUnlockCancelsTheHoldItReadBeforeTheScript() throws Exception {
        RedissonLock lock = lock();
        long threadId = Thread.currentThread().getId();

        // the thread holds the lock
        lock.scheduleExpirationRenewal(threadId);

        // the unlock reads the id of that hold before it sends the script, the reply is pending
        RFuture<Void> unlock = lock.unlockAsync(threadId);

        // the script reply is still pending: the thread takes the lock again
        lock.scheduleExpirationRenewal(threadId);
        Long retakenHold = lock.renewalScheduler.getLockRegistrationId("lock", threadId);

        // the reply arrives: the unlock cancels the hold it read before the script,
        // the hold taken while the reply was pending keeps the renewal
        replies.get(0).complete(true);
        unlock.toCompletableFuture().get(5, TimeUnit.SECONDS);

        assertThat(lock.isExpirationRenewalScheduled(threadId)).isTrue();
        // the hold that survives is the one taken while the reply was pending
        assertThat(lock.renewalScheduler.getLockRegistrationId("lock", threadId)).isEqualTo(retakenHold);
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
        Long innerHold = getRegistrationId(lock, threadId);

        RFuture<Void> first = lock.unlockAsync(threadId);
        RFuture<Void> second = lock.unlockAsync(threadId);

        // Both holds must remain registered until their replies arrive.
        assertThat(getRegistrationId(lock, threadId)).isEqualTo(innerHold);
        if (reverseReplies) {
            replies.get(1).complete(true);
            second.toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(getRegistrationId(lock, threadId)).isEqualTo(innerHold);
            replies.get(0).complete(false);
        } else {
            replies.get(0).complete(false);
            first.toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(getRegistrationId(lock, threadId)).isEqualTo(outerHold);
            replies.get(1).complete(true);
        }
        first.toCompletableFuture().get(5, TimeUnit.SECONDS);
        second.toCompletableFuture().get(5, TimeUnit.SECONDS);

        // A leftover registration would renew a later acquire with an explicit lease.
        assertThat(getRegistrationId(lock, threadId)).isNull();
    }

    @Test
    public void testRetriedUnlockDoesNotClaimAnotherHold() throws Exception {
        RedissonLock lock = lock();
        long threadId = Thread.currentThread().getId();
        lock.scheduleExpirationRenewal(threadId);
        Long outerHold = getRegistrationId(lock, threadId);
        lock.scheduleExpirationRenewal(threadId);

        RFuture<Void> unlock = lock.unlockAsync(threadId);
        replies.get(0).completeExceptionally(new NoSyncedSlavesException("retry unlock"));
        assertThat(scheduledTasks).hasSize(2);
        TimerTask retry = scheduledTasks.get(scheduledTasks.size() - 1);
        assertThat(getRegistrationId(lock, threadId)).isEqualTo(outerHold);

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
    public void testSettingLeaseDoesNotCancelPendingUnlockRegistration() throws Exception {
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

        // The remaining hold has an explicit lease, so neither registration may keep renewing it.
        assertThat(lock.isExpirationRenewalScheduled(threadId)).isFalse();
    }
}
