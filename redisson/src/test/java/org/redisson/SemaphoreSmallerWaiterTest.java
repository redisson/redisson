package org.redisson;

import io.netty.util.Timeout;
import io.netty.util.TimerTask;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.redisson.api.RFuture;
import org.redisson.client.codec.Codec;
import org.redisson.client.protocol.RedisCommand;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.command.CommandAsyncExecutor;
import org.redisson.config.Config;
import org.redisson.config.NameMapper;
import org.redisson.connection.ConnectionManager;
import org.redisson.connection.ServiceManager;
import org.redisson.misc.CompletableFutureWrapper;
import org.redisson.pubsub.PublishSubscribeService;
import org.redisson.pubsub.SemaphorePubSub;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A release message wakes the waiters of a semaphore in the order they started to wait. A woken waiter
 * that wants more permits than are free hands its wake-up to a waiter that wants fewer, so the free
 * permits don't stay unused while a waiter that could take them sleeps. For RSemaphore and
 * RPermitExpirableSemaphore, async and blocking, with and without a wait time. Needs no Redis.
 */
public class SemaphoreSmallerWaiterTest {

    // The ways to wait: each has an async and a blocking method. With a lease on the permits that are held
    // RPermitExpirableSemaphore waits no longer than until the nearest one expires, in a branch of its own
    enum Wait {
        SEMAPHORE, SEMAPHORE_WITH_WAIT_TIME, PERMIT_SEMAPHORE, PERMIT_SEMAPHORE_WITH_WAIT_TIME,
        PERMIT_SEMAPHORE_WITH_LEASE, PERMIT_SEMAPHORE_WITH_LEASE_AND_WAIT_TIME
    }

    // the free permits of the semaphore, as the acquisition script sees them
    private AtomicInteger free;
    private AtomicInteger scriptsSent;
    // true: the permits that are held have a lease, the script tells when the nearest one expires
    private volatile boolean lease;
    // true: the reply of the next acquisition script doesn't come at once, it comes when the test runs heldReply
    private boolean holdNextReply;
    private Runnable heldReply;
    private RedissonSemaphoreEntry entry;
    private CommandAsyncExecutor executor;

    @BeforeEach
    public void setUp() {
        free = new AtomicInteger();
        scriptsSent = new AtomicInteger();
        lease = false;
        holdNextReply = false;
        heldReply = null;
        entry = new RedissonSemaphoreEntry(new CompletableFuture<>());

        // subscribe() and unsubscribe() count the waiters of the entry, as the real ones do
        SemaphorePubSub semaphorePubSub = new MockUp<SemaphorePubSub>() {
            @Mock
            public CompletableFuture<RedissonSemaphoreEntry> subscribe(String entryName, String channelName) {
                synchronized (entry) {
                    entry.acquire();
                }
                return CompletableFuture.completedFuture(entry);
            }

            @Mock
            public void unsubscribe(RedissonSemaphoreEntry subscribed, String entryName, String channelName) {
                synchronized (entry) {
                    entry.release();
                }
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

            // The acquisition script. Its first parameter is the number of permits, and it takes them if that
            // many are free. The reply is the decoded one: true or false for RSemaphore; "OK", null or ":" and
            // the epoch millis of the nearest permit expiration for RPermitExpirableSemaphore
            @Mock
            @SuppressWarnings("unchecked")
            public <T> RFuture<T> syncedEvalNoRetry(String key, Codec codec, RedisCommand<T> returnType,
                                                    String script, List<Object> keys, Object... params) {
                scriptsSent.incrementAndGet();
                int permits = ((Number) params[0]).intValue();
                boolean acquired = false;
                int value = free.get();
                while (value >= permits && !acquired) {
                    acquired = free.compareAndSet(value, value - permits);
                    value = free.get();
                }

                Object decoded;
                if (returnType == RedisCommands.EVAL_BOOLEAN) {
                    decoded = acquired;
                } else if (acquired) {
                    decoded = "OK";
                } else if (lease) {
                    decoded = ":" + (System.currentTimeMillis() + 60_000);
                } else {
                    decoded = null;
                }

                // the script has run: only its reply can be late
                CompletableFuture<Object> reply = new CompletableFuture<>();
                if (holdNextReply) {
                    holdNextReply = false;
                    heldReply = () -> reply.complete(decoded);
                } else {
                    reply.complete(decoded);
                }
                return (RFuture<T>) new CompletableFutureWrapper<>(reply);
            }

            @Mock
            public <T> CompletionStage<T> handleNoSync(CompletionStage<T> stage,
                                                       Function<Throwable, CompletionStage<?>> supplier) {
                return stage;
            }

            @Mock
            public <V> V get(RFuture<V> future) {
                return future.toCompletableFuture().join();
            }

            @Mock
            public <V> V getInterrupted(CompletableFuture<V> future) {
                return future.join();
            }
        }.getMockInstance();
    }

    // a release message that carries the given number of permits, handled by the code of the pub/sub
    private void message(long permits) {
        new SemaphorePubSub(null) {
            void handle() {
                onMessage(entry, permits);
            }
        }.handle();
    }

    private RFuture<?> waitAsync(Wait wait, int permits) {
        lease = wait == Wait.PERMIT_SEMAPHORE_WITH_LEASE || wait == Wait.PERMIT_SEMAPHORE_WITH_LEASE_AND_WAIT_TIME;
        switch (wait) {
            case SEMAPHORE:
                return new RedissonSemaphore(executor, "semaphore").acquireAsync(permits);
            case SEMAPHORE_WITH_WAIT_TIME:
                return new RedissonSemaphore(executor, "semaphore").tryAcquireAsync(permits, 30, TimeUnit.SECONDS);
            case PERMIT_SEMAPHORE:
            case PERMIT_SEMAPHORE_WITH_LEASE:
                return new RedissonPermitExpirableSemaphore(executor, "permits").acquireAsync(permits);
            default:
                return new RedissonPermitExpirableSemaphore(executor, "permits")
                        .tryAcquireAsync(permits, 30, 60, TimeUnit.SECONDS);
        }
    }

    // A thread that waits for the permits in a blocking call. It is parked in the entry when this returns,
    // or its call is over. acquired is set when the call comes back with the permits. The wait time is for
    // the calls that take one
    private Thread waitBlocked(Wait wait, int permits, long waitMillis, AtomicBoolean acquired) {
        lease = wait == Wait.PERMIT_SEMAPHORE_WITH_LEASE || wait == Wait.PERMIT_SEMAPHORE_WITH_LEASE_AND_WAIT_TIME;
        Thread thread = new Thread(() -> {
            try {
                switch (wait) {
                    case SEMAPHORE:
                        new RedissonSemaphore(executor, "semaphore").acquire(permits);
                        acquired.set(true);
                        break;
                    case SEMAPHORE_WITH_WAIT_TIME:
                        acquired.set(new RedissonSemaphore(executor, "semaphore")
                                .tryAcquire(permits, waitMillis, TimeUnit.MILLISECONDS));
                        break;
                    case PERMIT_SEMAPHORE:
                    case PERMIT_SEMAPHORE_WITH_LEASE:
                        acquired.set(!new RedissonPermitExpirableSemaphore(executor, "permits")
                                .acquire(permits).isEmpty());
                        break;
                    default:
                        acquired.set(!new RedissonPermitExpirableSemaphore(executor, "permits")
                                .tryAcquire(permits, waitMillis, 60_000, TimeUnit.MILLISECONDS).isEmpty());
                }
            } catch (InterruptedException e) {
                // the test ends the wait
            }
        });
        thread.setDaemon(true);
        thread.start();

        // a thread whose wait time is over before it was seen parked has left: nothing to wait for
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        boolean parked = false;
        while (!parked && thread.isAlive()) {
            assertThat(System.nanoTime()).isLessThan(end);
            Thread.yield();
            Thread.State state = thread.getState();
            parked = (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING)
                    && Arrays.stream(thread.getStackTrace())
                            .anyMatch(frame -> frame.getMethodName().equals("awaitWakeUp"));
        }
        return thread;
    }

    @ParameterizedTest
    @EnumSource(Wait.class)
    public void testAsyncWaiterBehindOneThatWantsMoreGetsThePermit(Wait wait) {
        RFuture<?> waiter1 = waitAsync(wait, 3);
        RFuture<?> waiter2 = waitAsync(wait, 1);
        assertThat(waiter1.toCompletableFuture()).isNotDone();
        assertThat(waiter2.toCompletableFuture()).isNotDone();

        // one permit is released: the message wakes waiter 1, which wants three
        free.set(1);
        message(1);

        assertThat(waiter2.toCompletableFuture()).isCompleted();
        assertThat(waiter1.toCompletableFuture()).isNotDone();
        assertThat(free).hasValue(0);
    }

    @ParameterizedTest
    @EnumSource(Wait.class)
    public void testAsyncWaiterCancelledDuringItsAttemptHandsTheWakeUpOver(Wait wait) {
        RFuture<?> waiter1 = waitAsync(wait, 3);
        RFuture<?> waiter2 = waitAsync(wait, 1);

        // one permit is released: the message wakes waiter 1, the reply of its script is on its way
        free.set(1);
        holdNextReply = true;
        message(1);
        assertThat(heldReply).isNotNull();
        // waiter 1 is cancelled, then the reply comes: not enough permits for it
        waiter1.cancel(false);
        heldReply.run();

        assertThat(waiter2.toCompletableFuture()).isCompleted();
        assertThat(free).hasValue(0);
    }

    // An async waiter that has subscribed, the reply of the attempt it made then is on its way.
    // Returns that reply: the script ran before any permit was released
    private Runnable lateReply(Wait wait, int permits, RFuture<?>[] waiter) {
        holdNextReply = true;
        waiter[0] = waitAsync(wait, permits);
        // the reply of the attempt before it subscribed
        holdNextReply = true;
        heldReply.run();
        return heldReply;
    }

    @ParameterizedTest
    @EnumSource(Wait.class)
    public void testWaiterWokenByAKeptWakeUpHandsItOver(Wait wait) {
        RFuture<?>[] waiter1 = new RFuture<?>[1];
        RFuture<?>[] waiter2 = new RFuture<?>[1];
        Runnable reply1 = lateReply(wait, 3, waiter1);
        Runnable reply2 = lateReply(wait, 1, waiter2);

        // one permit is released: the message finds nobody parked, its wake-up is kept in the latch
        free.set(1);
        message(1);
        assertThat(entry.getLatch().availablePermits()).isEqualTo(1);
        // waiter 1 gets its reply first, takes the kept wake-up and tries again. Waiter 2 parks
        holdNextReply = true;
        reply1.run();
        Runnable retryReply1 = heldReply;
        reply2.run();
        assertThat(waiter2[0].toCompletableFuture()).isNotDone();
        // the reply of the new attempt of waiter 1: one permit is not enough for it
        retryReply1.run();

        assertThat(waiter2[0].toCompletableFuture()).isCompleted();
        assertThat(waiter1[0].toCompletableFuture()).isNotDone();
        assertThat(free).hasValue(0);
    }

    @ParameterizedTest
    @EnumSource(Wait.class)
    public void testWaiterThatStartsToWaitWakesNobody(Wait wait) {
        RFuture<?> waiter2 = waitAsync(wait, 1);
        int sent = scriptsSent.get();

        // no wake-up started its attempts: there is nothing to hand over
        RFuture<?> waiter1 = waitAsync(wait, 3);

        // waiter 1 tried before it subscribed and after it, waiter 2 was not woken to try again
        assertThat(scriptsSent).hasValue(sent + 2);
        assertThat(waiter1.toCompletableFuture()).isNotDone();
        assertThat(waiter2.toCompletableFuture()).isNotDone();
    }

    @ParameterizedTest
    @EnumSource(Wait.class)
    public void testBlockedWaiterBehindOneThatWantsMoreGetsThePermit(Wait wait) throws InterruptedException {
        AtomicBoolean acquired1 = new AtomicBoolean();
        AtomicBoolean acquired2 = new AtomicBoolean();
        Thread waiter1 = waitBlocked(wait, 3, 30_000, acquired1);
        Thread waiter2 = waitBlocked(wait, 1, 30_000, acquired2);

        try {
            // one permit is released: the message wakes waiter 1, which wants three
            free.set(1);
            message(1);

            waiter2.join(5_000);
            assertThat(acquired2).isTrue();
            assertThat(acquired1).isFalse();
            assertThat(free).hasValue(0);
        } finally {
            // the threads leave before the fakes of this test are gone
            waiter1.interrupt();
            waiter2.interrupt();
            waiter1.join(5_000);
            waiter2.join(5_000);
        }
    }

    @ParameterizedTest
    @EnumSource(Wait.class)
    public void testBlockedWaiterThatStartsToWaitWakesNobody(Wait wait) throws InterruptedException {
        AtomicBoolean acquired = new AtomicBoolean();
        Thread waiter2 = waitBlocked(wait, 1, 30_000, acquired);
        int sent = scriptsSent.get();

        // no wake-up started its attempts: there is nothing to hand over
        Thread waiter1 = waitBlocked(wait, 3, 30_000, acquired);

        try {
            // waiter 1 tried before it subscribed and after it, waiter 2 was not woken to try again
            waiter2.join(200);
            assertThat(scriptsSent).hasValue(sent + 2);
            assertThat(acquired).isFalse();
        } finally {
            // the threads leave before the fakes of this test are gone
            waiter1.interrupt();
            waiter2.interrupt();
            waiter1.join(5_000);
            waiter2.join(5_000);
        }
    }

    // The permit is released about when the wait time of the first blocked waiter ends, a little earlier or
    // later in each round. Whatever comes first, one of the two waiters gets the permit
    @ParameterizedTest
    @EnumSource(value = Wait.class, names = {"SEMAPHORE_WITH_WAIT_TIME", "PERMIT_SEMAPHORE_WITH_WAIT_TIME",
            "PERMIT_SEMAPHORE_WITH_LEASE_AND_WAIT_TIME"})
    public void testWakeUpOfABlockedWaiterWhoseWaitTimeEndsGoesToTheNextOne(Wait wait) throws InterruptedException {
        for (int round = 0; round < 60; round++) {
            free.set(0);
            AtomicBoolean acquired1 = new AtomicBoolean();
            AtomicBoolean acquired2 = new AtomicBoolean();
            long start = System.nanoTime();
            Thread waiter1 = waitBlocked(wait, 1, 20, acquired1);
            Thread waiter2 = waitBlocked(wait, 1, 30_000, acquired2);

            try {
                // 18 to 22 ms after waiter 1 started
                long release = start + TimeUnit.MILLISECONDS.toNanos(18) + round % 40 * 100_000L;
                while (System.nanoTime() < release) {
                    Thread.onSpinWait();
                }
                free.set(1);
                message(1);

                waiter1.join(5_000);
                if (!acquired1.get()) {
                    waiter2.join(5_000);
                    assertThat(acquired2).isTrue();
                }
                assertThat(free).hasValue(0);
            } finally {
                // the threads leave before the fakes of this test are gone
                waiter1.interrupt();
                waiter2.interrupt();
                waiter1.join(5_000);
                waiter2.join(5_000);
            }
        }
    }
}
