package org.redisson;

import io.netty.buffer.ByteBuf;
import io.netty.util.Timeout;
import io.netty.util.TimerTask;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RFuture;
import org.redisson.api.LockOptions;
import org.redisson.client.RedisException;
import org.redisson.client.codec.Codec;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.protocol.RedisCommand;
import org.redisson.command.CommandAsyncExecutor;
import org.redisson.config.Config;
import org.redisson.config.NameMapper;
import org.redisson.connection.ConnectionManager;
import org.redisson.connection.ServiceManager;
import org.redisson.misc.CompletableFutureWrapper;
import org.redisson.pubsub.PublishSubscribeService;
import org.redisson.renewal.LockRenewalScheduler;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A thread that is interrupted while it waits for the reply of the acquisition script does not get the lock.
 * The watchdog must not renew the lock for it then, also when Redis has acquired the lock.
 */
public class InterruptedAcquireTest {

    // The reply of the acquisition script, decoded. A script that acquired the lock replies with null.
    private CompletableFuture<Boolean> reply;
    private CountDownLatch scriptSent;
    private CommandAsyncExecutor executor;

    @BeforeEach
    public void setUp() {
        reply = new CompletableFuture<>();
        scriptSent = new CountDownLatch(1);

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

            // the fast multilock encodes its members with the codec of the lock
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
            public NameMapper getNameMapper() {
                return NameMapper.direct();
            }

            @Mock
            public LockRenewalScheduler getRenewalScheduler() {
                return new LockRenewalScheduler(executor);
            }

            @Mock
            public Timeout newTimeout(TimerTask task, long delay, TimeUnit unit) {
                return null;
            }
        }.getMockInstance();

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
            @SuppressWarnings("unchecked")
            public <T> RFuture<T> syncedEvalNoRetry(String key, Codec codec, RedisCommand<T> returnType,
                                                    String script, List<Object> keys, Object... params) {
                scriptSent.countDown();
                return (RFuture<T>) new CompletableFutureWrapper<>(reply);
            }

            // the fast multilock sends its acquisition scripts with this method
            @Mock
            @SuppressWarnings("unchecked")
            public <T> RFuture<T> syncedEval(String key, Codec codec, RedisCommand<T> returnType,
                                             String script, List<Object> keys, Object... params) {
                scriptSent.countDown();
                return (RFuture<T>) new CompletableFutureWrapper<>(reply);
            }

            @Mock
            public ByteBuf encode(Codec codec, Object value) throws IOException {
                return codec.getValueEncoder().encode(value);
            }

            @Mock
            public <T> CompletionStage<T> handleNoSync(CompletionStage<T> stage,
                                                       Function<Throwable, CompletionStage<?>> supplier) {
                return stage;
            }

            // the body of CommandAsyncService.get: an interrupted wait cancels the future it waits for
            @Mock
            public <V> V get(RFuture<V> future) {
                try {
                    return future.toCompletableFuture().get();
                } catch (InterruptedException e) {
                    future.cancel(true);
                    Thread.currentThread().interrupt();
                    throw new RedisException(e);
                } catch (ExecutionException e) {
                    throw new RedisException(e.getCause());
                }
            }
        }.getMockInstance();
    }

    private RedissonLock lock() {
        return new RedissonLock(executor, "lock");
    }

    private RedissonSpinLock spinLock() {
        return new RedissonSpinLock(executor, "lock", LockOptions.defaults());
    }

    private RedissonFasterMultiLock multiLock() {
        return new RedissonFasterMultiLock(executor, "lock", Collections.singletonList("member"));
    }

    // the fast multilock is renewed by a task of its own
    private boolean isRenewed(RedissonFasterMultiLock lock, long threadId) {
        return lock.renewalScheduler.getFastMultilockRegistrationId(lock.getRawName(), threadId) != null;
    }

    @Test
    public void testInterruptedTryLockDoesNotRenewTheLock() throws Exception {
        RedissonLock lock = lock();

        Thread thread = interruptedWhileWaitingForReply(lock::tryLock);

        // Redis has acquired the lock for that thread. The decoder of EVAL_NULL_BOOLEAN reports a null reply as true.
        reply.complete(true);

        assertThat(lock.isExpirationRenewalScheduled(thread.getId())).isFalse();
    }

    @Test
    public void testInterruptedSpinLockTryLockDoesNotRenewTheLock() throws Exception {
        RedissonSpinLock lock = spinLock();

        Thread thread = interruptedWhileWaitingForReply(lock::tryLock);

        // Redis has acquired the lock for that thread. The decoder of EVAL_LONG leaves a null reply as it is.
        reply.complete(null);

        assertThat(lock.isExpirationRenewalScheduled(thread.getId())).isFalse();
    }

    @Test
    public void testInterruptedLockDoesNotRenewTheLock() throws Exception {
        RedissonLock lock = lock();

        Thread thread = interruptedWhileWaitingForReply(lock::lock);

        // Redis has acquired the lock for that thread. The decoder of EVAL_LONG leaves a null reply as it is.
        reply.complete(null);

        assertThat(lock.isExpirationRenewalScheduled(thread.getId())).isFalse();
    }

    @Test
    public void testTryLockRenewsTheLock() {
        RedissonLock lock = lock();
        reply.complete(true);

        assertThat(lock.tryLock()).isTrue();
        assertThat(lock.isExpirationRenewalScheduled(Thread.currentThread().getId())).isTrue();
    }

    @Test
    public void testTryLockDoesNotRenewALockItDidNotGet() {
        RedissonLock lock = lock();
        reply.complete(false);

        assertThat(lock.tryLock()).isFalse();
        assertThat(lock.isExpirationRenewalScheduled(Thread.currentThread().getId())).isFalse();
    }

    @Test
    public void testLockRenewsTheLock() {
        RedissonLock lock = lock();
        reply.complete(null);

        lock.lock();
        assertThat(lock.isExpirationRenewalScheduled(Thread.currentThread().getId())).isTrue();
    }

    @Test
    public void testLockWithLeaseTimeIsNotRenewed() {
        RedissonLock lock = lock();
        reply.complete(null);

        lock.lock(10, TimeUnit.SECONDS);
        assertThat(lock.isExpirationRenewalScheduled(Thread.currentThread().getId())).isFalse();
    }

    @Test
    public void testAsyncTryLockRenewsTheLock() {
        RedissonLock lock = lock();
        reply.complete(true);

        assertThat(lock.tryLockAsync().toCompletableFuture().join()).isTrue();
        assertThat(lock.isExpirationRenewalScheduled(Thread.currentThread().getId())).isTrue();
    }

    @Test
    public void testSpinLockTryLockRenewsTheLock() {
        RedissonSpinLock lock = spinLock();
        reply.complete(null);

        assertThat(lock.tryLock()).isTrue();
        assertThat(lock.isExpirationRenewalScheduled(Thread.currentThread().getId())).isTrue();
    }

    @Test
    public void testSpinLockAsyncTryLockRenewsTheLock() {
        RedissonSpinLock lock = spinLock();
        reply.complete(null);

        assertThat(lock.tryLockAsync().toCompletableFuture().join()).isTrue();
        assertThat(lock.isExpirationRenewalScheduled(Thread.currentThread().getId())).isTrue();
    }

    @Test
    public void testInterruptedMultiLockTryLockDoesNotRenewTheLock() throws Exception {
        RedissonFasterMultiLock lock = multiLock();

        Thread thread = interruptedWhileWaitingForReply(lock::tryLock);

        // Redis has acquired the lock for that thread.
        reply.complete(true);

        assertThat(isRenewed(lock, thread.getId())).isFalse();
    }

    @Test
    public void testInterruptedMultiLockLockDoesNotRenewTheLock() throws Exception {
        RedissonFasterMultiLock lock = multiLock();

        Thread thread = interruptedWhileWaitingForReply(lock::lock);

        // Redis has acquired the lock for that thread. The decoder of EVAL_LONG leaves a null reply as it is.
        reply.complete(null);

        assertThat(isRenewed(lock, thread.getId())).isFalse();
    }

    @Test
    public void testMultiLockTryLockRenewsTheLock() {
        RedissonFasterMultiLock lock = multiLock();
        reply.complete(true);

        assertThat(lock.tryLock()).isTrue();
        assertThat(isRenewed(lock, Thread.currentThread().getId())).isTrue();
    }

    @Test
    public void testMultiLockTryLockDoesNotRenewALockItDidNotGet() {
        RedissonFasterMultiLock lock = multiLock();
        reply.complete(false);

        assertThat(lock.tryLock()).isFalse();
        assertThat(isRenewed(lock, Thread.currentThread().getId())).isFalse();
    }

    @Test
    public void testMultiLockLockRenewsTheLock() {
        RedissonFasterMultiLock lock = multiLock();
        reply.complete(null);

        lock.lock();
        assertThat(isRenewed(lock, Thread.currentThread().getId())).isTrue();
    }

    @Test
    public void testMultiLockLockWithLeaseTimeIsNotRenewed() {
        RedissonFasterMultiLock lock = multiLock();
        reply.complete(null);

        lock.lock(10, TimeUnit.SECONDS);
        assertThat(isRenewed(lock, Thread.currentThread().getId())).isFalse();
    }

    @Test
    public void testMultiLockAsyncTryLockRenewsTheLock() {
        RedissonFasterMultiLock lock = multiLock();
        reply.complete(true);

        assertThat(lock.tryLockAsync().toCompletableFuture().join()).isTrue();
        assertThat(isRenewed(lock, Thread.currentThread().getId())).isTrue();
    }

    @Test
    public void testMultiLockAsyncTryLockOfThreadIdRenewsTheLock() {
        RedissonFasterMultiLock lock = multiLock();
        reply.complete(true);

        assertThat(lock.tryLockAsync(99).toCompletableFuture().join()).isTrue();
        assertThat(isRenewed(lock, 99)).isTrue();
    }

    @Test
    public void testMultiLockAsyncLockRenewsTheLock() {
        RedissonFasterMultiLock lock = multiLock();
        reply.complete(null);

        lock.lockAsync().toCompletableFuture().join();
        assertThat(isRenewed(lock, Thread.currentThread().getId())).isTrue();
    }

    // Runs the acquisition on a thread and interrupts it after the script was sent and before its reply arrived.
    // Returns the thread, which has ended with a RedisException caused by the interruption.
    private Thread interruptedWhileWaitingForReply(Runnable acquisition) throws InterruptedException {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                acquisition.run();
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        thread.start();

        assertThat(scriptSent.await(5, TimeUnit.SECONDS)).isTrue();
        thread.interrupt();
        thread.join(5000);

        assertThat(thread.isAlive()).isFalse();
        assertThat(failure.get()).isInstanceOf(RedisException.class)
                .hasCauseInstanceOf(InterruptedException.class);
        return thread;
    }
}
