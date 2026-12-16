package org.redisson;

import io.netty.util.Timeout;
import io.netty.util.TimerTask;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RFuture;
import org.redisson.client.codec.Codec;
import org.redisson.client.protocol.RedisCommand;
import org.redisson.command.CommandAsyncExecutor;
import org.redisson.config.Config;
import org.redisson.config.NameMapper;
import org.redisson.connection.ConnectionManager;
import org.redisson.connection.ServiceManager;
import org.redisson.misc.CompletableFutureWrapper;
import org.redisson.pubsub.PublishSubscribeService;
import org.redisson.pubsub.SemaphorePubSub;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A release message wakes one waiter of a RSemaphore for each permit it carries. A waiter whose wait is
 * over passes its wake-up on to the next waiter. Needs no Redis.
 */
public class SemaphoreWakeUpTest {

    private int scriptsSent;
    // null: the script replies false at once; otherwise the script returns this future
    private CompletableFuture<Boolean> pendingReply;
    private RedissonSemaphoreEntry entry;
    private CommandAsyncExecutor executor;

    @BeforeEach
    public void setUp() {
        scriptsSent = 0;
        pendingReply = null;
        entry = new RedissonSemaphoreEntry(new CompletableFuture<>());

        SemaphorePubSub semaphorePubSub = new MockUp<SemaphorePubSub>() {
            @Mock
            public CompletableFuture<RedissonSemaphoreEntry> subscribe(String entryName, String channelName) {
                return CompletableFuture.completedFuture(entry);
            }

            @Mock
            public void unsubscribe(RedissonSemaphoreEntry subscribed, String entryName, String channelName) {
            }

            @Mock
            public void timeout(CompletableFuture<?> promise) {
            }

            @Mock
            public void timeout(CompletableFuture<?> promise, long timeout) {
            }
        }.getMockInstance();
        PublishSubscribeService publishSubscribeService = new MockUp<PublishSubscribeService>() {
            @Mock
            public SemaphorePubSub getSemaphorePubSub() {
                return semaphorePubSub;
            }
        }.getMockInstance();
        ConnectionManager connectionManager = new MockUp<ConnectionManager>() {
            @Mock
            public PublishSubscribeService getSubscribeService() {
                return publishSubscribeService;
            }
        }.getMockInstance();

        // a timeout that is never fired
        Timeout timeout = new MockUp<Timeout>() {
            @Mock
            public boolean cancel() {
                return true;
            }
        }.getMockInstance();
        ServiceManager serviceManager = new MockUp<ServiceManager>() {
            @Mock
            public Config getCfg() {
                return new Config();
            }

            @Mock
            public Codec getCodec(Codec codec) {
                return codec;
            }

            @Mock
            public NameMapper getNameMapper() {
                return NameMapper.direct();
            }

            @Mock
            public String generateId() {
                return "0a0b";
            }

            @Mock
            public Timeout newTimeout(TimerTask task, long delay, TimeUnit unit) {
                return timeout;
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

            // the reply of the acquisition script is false (no permit), at once or when the test completes it
            @Mock
            @SuppressWarnings("unchecked")
            public <T> RFuture<T> syncedEvalNoRetry(String key, Codec codec, RedisCommand<T> returnType,
                                                    String script, List<Object> keys, Object... params) {
                scriptsSent++;
                CompletableFuture<Boolean> reply = pendingReply;
                if (reply == null) {
                    reply = CompletableFuture.completedFuture(false);
                }
                return (RFuture<T>) new CompletableFutureWrapper<>(reply);
            }

            @Mock
            public <T> CompletionStage<T> handleNoSync(CompletionStage<T> stage,
                                                       Function<Throwable, CompletionStage<?>> supplier) {
                return stage;
            }
        }.getMockInstance();
    }

    @Test
    public void testCancelledWaiterPassesTheMessageOn() {
        RedissonSemaphore semaphore = new RedissonSemaphore(executor, "semaphore");
        RFuture<Boolean> waiter1 = semaphore.tryAcquireAsync(1, 10, TimeUnit.SECONDS);
        RFuture<Boolean> waiter2 = semaphore.tryAcquireAsync(1, 10, TimeUnit.SECONDS);
        int sent = scriptsSent;

        waiter1.cancel(false);
        entry.wakeWaiters(1);

        // waiter 2 tried again
        assertThat(scriptsSent).isEqualTo(sent + 1);
        assertThat(waiter2.toCompletableFuture()).isNotDone();
    }

    @Test
    public void testWaiterWokenAfterItsWaitTimePassesTheMessageOn() throws InterruptedException {
        RedissonSemaphore semaphore = new RedissonSemaphore(executor, "semaphore");
        RFuture<Boolean> waiter1 = semaphore.tryAcquireAsync(1, 200, TimeUnit.MILLISECONDS);
        // waiter 1 is parked: its wait time was not over when it started to wait
        assertThat(waiter1.toCompletableFuture()).isNotDone();
        RFuture<Boolean> waiter2 = semaphore.tryAcquireAsync(1, 10, TimeUnit.SECONDS);
        int sent = scriptsSent;
        Thread.sleep(300);

        entry.wakeWaiters(1);

        assertThat(waiter1.toCompletableFuture()).isCompletedWithValue(false);
        // waiter 2 tried again
        assertThat(scriptsSent).isEqualTo(sent + 1);
        assertThat(waiter2.toCompletableFuture()).isNotDone();
    }

    @Test
    public void testWaiterThatTriesAgainKeepsTheMessage() {
        RedissonSemaphore semaphore = new RedissonSemaphore(executor, "semaphore");
        RFuture<Boolean> waiter1 = semaphore.tryAcquireAsync(1, 10, TimeUnit.SECONDS);
        RFuture<Boolean> waiter2 = semaphore.tryAcquireAsync(1, 10, TimeUnit.SECONDS);
        int sent = scriptsSent;

        entry.wakeWaiters(1);

        // waiter 1 tried again, waiter 2 still waits
        assertThat(scriptsSent).isEqualTo(sent + 1);
        assertThat(waiter1.toCompletableFuture()).isNotDone();
        assertThat(waiter2.toCompletableFuture()).isNotDone();
    }

    @Test
    public void testWaiterCancelledDuringItsAttemptLeavesTheLatchAlone() {
        RedissonSemaphore semaphore = new RedissonSemaphore(executor, "semaphore");
        RFuture<Boolean> waiter = semaphore.tryAcquireAsync(1, 10, TimeUnit.SECONDS);

        // a message: the waiter tries again, its script is in flight
        pendingReply = new CompletableFuture<>();
        entry.wakeWaiters(1);
        // the wake-up of another release is kept in the latch
        entry.getLatch().release();
        // the waiter is cancelled, then the reply comes: no permit
        waiter.cancel(false);
        pendingReply.complete(false);

        assertThat(entry.getLatch().availablePermits()).isEqualTo(1);
    }

    @Test
    public void testAcquireAsyncWaiterCancelledDuringItsAttemptLeavesTheLatchAlone() {
        RedissonSemaphore semaphore = new RedissonSemaphore(executor, "semaphore");
        RFuture<Void> waiter = semaphore.acquireAsync(1);

        // a message: the waiter tries again, its script is in flight
        pendingReply = new CompletableFuture<>();
        entry.wakeWaiters(1);
        // the wake-up of another release is kept in the latch
        entry.getLatch().release();
        // the waiter is cancelled, then the reply comes: no permit
        waiter.cancel(false);
        pendingReply.complete(false);

        assertThat(entry.getLatch().availablePermits()).isEqualTo(1);
    }
}
