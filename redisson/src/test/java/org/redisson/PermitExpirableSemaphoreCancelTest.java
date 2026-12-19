package org.redisson;

import io.netty.util.Timeout;
import io.netty.util.TimerTask;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A cancelled async call of RPermitExpirableSemaphore ends its wait, passes a release message on to the
 * next waiter and keeps no permit, whichever of the async methods was called. Needs no Redis.
 */
public class PermitExpirableSemaphoreCancelTest {

    // The decoded reply of the acquisition script: "OK", null for no permit, or ":" and the epoch millis
    // of the nearest permit expiration
    private Object reply;
    // not null: the acquisition script doesn't reply at once, it returns this future
    private CompletableFuture<Object> pendingReply;
    private int scriptsSent;
    private int permitsReleased;
    private RedissonSemaphoreEntry entry;
    private RedissonPermitExpirableSemaphore semaphore;

    @BeforeEach
    public void setUp() {
        reply = null;
        pendingReply = null;
        scriptsSent = 0;
        permitsReleased = 0;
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

        CommandAsyncExecutor executor = new MockUp<CommandAsyncExecutor>() {
            @Mock
            public ServiceManager getServiceManager() {
                return serviceManager;
            }

            @Mock
            public ConnectionManager getConnectionManager() {
                return connectionManager;
            }

            // the acquisition script
            @Mock
            @SuppressWarnings("unchecked")
            public <T> RFuture<T> syncedEvalNoRetry(String key, Codec codec, RedisCommand<T> returnType,
                                                    String script, List<Object> keys, Object... params) {
                scriptsSent++;
                CompletableFuture<Object> future = pendingReply;
                if (future == null) {
                    future = CompletableFuture.completedFuture(reply);
                }
                return (RFuture<T>) new CompletableFutureWrapper<>(future);
            }

            // the release script: its first parameter is the number of permits, and it answers with it
            @Mock
            @SuppressWarnings("unchecked")
            public <T> RFuture<T> syncedEvalWithRetry(String key, Codec codec, RedisCommand<T> returnType,
                                                      String script, List<Object> keys, Object... params) {
                permitsReleased += (Integer) params[0];
                return (RFuture<T>) new CompletableFutureWrapper<>(CompletableFuture.completedFuture(params[0]));
            }

            @Mock
            public <T> CompletionStage<T> handleNoSync(CompletionStage<T> stage,
                                                       Function<Throwable, CompletionStage<?>> supplier) {
                return stage;
            }
        }.getMockInstance();

        semaphore = new RedissonPermitExpirableSemaphore(executor, "permits");
    }

    // every async method that waits for a permit
    private RFuture<?> waitAsync(String method) {
        switch (method) {
            case "acquireAsync()":
                return semaphore.acquireAsync();
            case "acquireAsync(permits)":
                return semaphore.acquireAsync(1);
            case "acquireAsync(leaseTime)":
                return semaphore.acquireAsync(60, TimeUnit.SECONDS);
            case "acquireAsync(permits, leaseTime)":
                return semaphore.acquireAsync(1, 60, TimeUnit.SECONDS);
            case "tryAcquireAsync(waitTime)":
                return semaphore.tryAcquireAsync(10, TimeUnit.SECONDS);
            case "tryAcquireAsync(waitTime, leaseTime)":
                return semaphore.tryAcquireAsync(10, 60, TimeUnit.SECONDS);
            case "tryAcquireAsync(permits, waitTime, leaseTime)":
                return semaphore.tryAcquireAsync(1, 10, 60, TimeUnit.SECONDS);
            default:
                throw new IllegalArgumentException(method);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"acquireAsync()", "acquireAsync(permits)", "acquireAsync(leaseTime)",
            "acquireAsync(permits, leaseTime)", "tryAcquireAsync(waitTime)", "tryAcquireAsync(waitTime, leaseTime)",
            "tryAcquireAsync(permits, waitTime, leaseTime)"})
    public void testCancelledWaiterLeavesThePermitToTheNextOne(String method) {
        RFuture<?> waiter1 = waitAsync(method);
        RFuture<List<String>> waiter2 = semaphore.tryAcquireAsync(1, 10, 60, TimeUnit.SECONDS);
        assertThat(waiter1.toCompletableFuture()).isNotDone();
        assertThat(waiter2.toCompletableFuture()).isNotDone();
        int sent = scriptsSent;

        waiter1.cancel(false);
        // a permit is released: the message polls the listener of waiter 1
        reply = "OK";
        entry.wakeWaiters(1);

        // waiter 1 sent no script, waiter 2 sent one and has the permit
        assertThat(scriptsSent).isEqualTo(sent + 1);
        assertThat(waiter2.toCompletableFuture()).isCompletedWithValueMatching(ids -> ids.size() == 1);
        assertThat(permitsReleased).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"acquireAsync()", "acquireAsync(permits)", "acquireAsync(leaseTime)",
            "acquireAsync(permits, leaseTime)", "tryAcquireAsync(waitTime)", "tryAcquireAsync(waitTime, leaseTime)",
            "tryAcquireAsync(permits, waitTime, leaseTime)"})
    public void testWaiterCancelledDuringItsAttemptGivesThePermitBack(String method) {
        RFuture<?> waiter = waitAsync(method);
        assertThat(waiter.toCompletableFuture()).isNotDone();

        // a message: the waiter tries again, its script is on its way
        pendingReply = new CompletableFuture<>();
        entry.wakeWaiters(1);
        // the waiter is cancelled, then the reply comes: the permit is its own
        waiter.cancel(false);
        pendingReply.complete("OK");

        assertThat(permitsReleased).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"acquireAsync()", "acquireAsync(permits)", "acquireAsync(leaseTime)",
            "acquireAsync(permits, leaseTime)", "tryAcquireAsync(waitTime)", "tryAcquireAsync(waitTime, leaseTime)",
            "tryAcquireAsync(permits, waitTime, leaseTime)"})
    public void testWaiterCancelledDuringItsFirstAttemptGivesThePermitBack(String method) {
        // the script of the attempt before the waiter subscribes is on its way
        pendingReply = new CompletableFuture<>();
        RFuture<?> waiter = waitAsync(method);

        waiter.cancel(false);
        pendingReply.complete("OK");

        assertThat(permitsReleased).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"acquireAsync()", "acquireAsync(permits)", "acquireAsync(leaseTime)",
            "acquireAsync(permits, leaseTime)", "tryAcquireAsync(waitTime)", "tryAcquireAsync(waitTime, leaseTime)",
            "tryAcquireAsync(permits, waitTime, leaseTime)"})
    public void testWaiterCancelledDuringAnAttemptWithoutPermitTakesNoWakeUp(String method) {
        RFuture<?> waiter = waitAsync(method);
        assertThat(waiter.toCompletableFuture()).isNotDone();

        // a message: the waiter tries again, its script is on its way
        pendingReply = new CompletableFuture<>();
        entry.wakeWaiters(1);
        int sent = scriptsSent;
        // another message leaves a wake-up in the latch, for a waiter that is not parked
        entry.getLatch().release();
        // the waiter is cancelled, then the reply comes: no permit
        waiter.cancel(false);
        pendingReply.complete(null);

        // the wake-up is left for a waiter that goes on, and no further script is sent
        assertThat(entry.getLatch().availablePermits()).isEqualTo(1);
        assertThat(scriptsSent).isEqualTo(sent);
        assertThat(permitsReleased).isZero();
    }

    // The reply with the permit and the cancel come from two threads at about the same time, a little apart
    // in each round. The caller has the permit, or it was cancelled and the permit is given back
    @Test
    public void testPermitThatArrivesAsTheWaiterIsCancelledIsNotLost() throws InterruptedException {
        AtomicReference<RFuture<String>> toCancel = new AtomicReference<>();
        AtomicInteger roundsCancelled = new AtomicInteger();
        AtomicBoolean stop = new AtomicBoolean();
        Thread canceller = new Thread(() -> {
            int round = 0;
            while (!stop.get()) {
                RFuture<String> waiter = toCancel.getAndSet(null);
                if (waiter != null) {
                    for (int i = 0; i < round % 64; i++) {
                        Thread.onSpinWait();
                    }
                    waiter.cancel(false);
                    round = roundsCancelled.incrementAndGet();
                }
            }
        });
        canceller.setDaemon(true);
        canceller.start();

        try {
            for (int round = 0; round < 5_000; round++) {
                permitsReleased = 0;
                // the script of the first attempt is on its way
                pendingReply = new CompletableFuture<>();
                RFuture<String> waiter = semaphore.acquireAsync();

                toCancel.set(waiter);
                pendingReply.complete("OK");
                while (roundsCancelled.get() <= round) {
                    Thread.onSpinWait();
                }

                if (waiter.isCancelled()) {
                    assertThat(permitsReleased).isEqualTo(1);
                } else {
                    assertThat(waiter.toCompletableFuture()).isCompletedWithValue("0a0b");
                    assertThat(permitsReleased).isZero();
                }
            }
        } finally {
            stop.set(true);
            canceller.join(5_000);
        }
    }

    @Test
    public void testAttemptWithoutWaitTimeCancelledOnItsWayGivesThePermitBack() {
        pendingReply = new CompletableFuture<>();
        RFuture<List<String>> attempt = semaphore.tryAcquireAsync(1);

        attempt.cancel(false);
        pendingReply.complete("OK");

        assertThat(permitsReleased).isEqualTo(1);
    }

    @Test
    public void testSinglePermitAttemptWithoutWaitTimeCancelledOnItsWayGivesThePermitBack() {
        pendingReply = new CompletableFuture<>();
        RFuture<String> attempt = semaphore.tryAcquireAsync();

        attempt.cancel(false);
        pendingReply.complete("OK");

        assertThat(permitsReleased).isEqualTo(1);
    }

    @Test
    public void testAttemptWithoutWaitTimeFindsNoPermitWhileOneIsLeased() {
        // no permit is free, the nearest one expires in 5 seconds
        reply = ":" + (System.currentTimeMillis() + 5_000);

        assertThat(semaphore.tryAcquireAsync(1).toCompletableFuture()).isCompletedWithValueMatching(List::isEmpty);
        assertThat(semaphore.tryAcquireAsync().toCompletableFuture()).isCompletedWithValue(null);
    }
}
