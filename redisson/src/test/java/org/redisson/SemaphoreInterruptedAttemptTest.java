package org.redisson;

import io.netty.buffer.ByteBuf;
import io.netty.util.Timeout;
import io.netty.util.TimerTask;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.redisson.api.RFuture;
import org.redisson.client.RedisException;
import org.redisson.client.codec.Codec;
import org.redisson.client.codec.StringCodec;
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

import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A thread that is interrupted while a blocking call waits for the reply of its acquisition script is told that
 * the call failed. The script runs all the same: the permits it takes are given back. Needs no Redis.
 */
public class SemaphoreInterruptedAttemptTest {

    // the blocking calls: the ones that wait for the permits, and the ones that only try
    enum Call {
        SEMAPHORE_ACQUIRE, SEMAPHORE_TRY_ACQUIRE_WITH_WAIT_TIME, SEMAPHORE_TRY_ACQUIRE,
        PERMIT_SEMAPHORE_ACQUIRE, PERMIT_SEMAPHORE_TRY_ACQUIRE_WITH_WAIT_TIME, PERMIT_SEMAPHORE_TRY_ACQUIRE
    }

    // the number of permits every call of these tests asks for
    private static final int PERMITS = 2;

    // the replies of the acquisition scripts that were sent and are not answered yet
    private List<CompletableFuture<Object>> heldReplies;
    // true: the reply of an acquisition script doesn't come at once, it comes when the test answers
    private volatile boolean holdReplies;
    // run by get() between the interrupt it sees and its answer to it
    private volatile Runnable afterInterrupt;
    // true: get() is called from a thread that must not wait, and says so
    private volatile boolean callerMustNotWait;
    // the permits that release scripts gave back, and the number of these scripts
    private AtomicInteger released;
    private AtomicInteger releaseScripts;
    private RedissonSemaphoreEntry entry;
    private CommandAsyncExecutor executor;

    @BeforeEach
    public void setUp() {
        heldReplies = new CopyOnWriteArrayList<>();
        holdReplies = false;
        afterInterrupt = () -> { };
        callerMustNotWait = false;
        released = new AtomicInteger();
        releaseScripts = new AtomicInteger();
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

            // The acquisition script of both semaphores, which finds no permit free unless the test answers,
            // and the release script of RSemaphore: its first parameter is the number of permits
            @Mock
            @SuppressWarnings("unchecked")
            public <T> RFuture<T> syncedEvalNoRetry(String key, Codec codec, RedisCommand<T> returnType,
                                                    String script, List<Object> keys, Object... params) {
                if (returnType == RedisCommands.EVAL_VOID) {
                    releaseScripts.incrementAndGet();
                    released.addAndGet(((Number) params[0]).intValue());
                    return (RFuture<T>) new CompletableFutureWrapper<>((Object) null);
                }

                CompletableFuture<Object> reply = new CompletableFuture<>();
                if (holdReplies) {
                    heldReplies.add(reply);
                } else if (returnType == RedisCommands.EVAL_BOOLEAN) {
                    reply.complete(false);
                } else {
                    reply.complete(null);
                }
                return (RFuture<T>) new CompletableFutureWrapper<>(reply);
            }

            // the acquisition script of the queue semaphore
            @Mock
            @SuppressWarnings("unchecked")
            public <T, R> RFuture<R> evalWriteNoRetryAsync(String key, Codec codec, RedisCommand<T> returnType,
                                                           String script, List<Object> keys, Object... params) {
                CompletableFuture<Object> reply = new CompletableFuture<>();
                heldReplies.add(reply);
                return (RFuture<R>) new CompletableFutureWrapper<>(reply);
            }

            // the release script of RPermitExpirableSemaphore for a list of ids: its first parameter is their number
            @Mock
            @SuppressWarnings("unchecked")
            public <T> RFuture<T> syncedEvalWithRetry(String key, Codec codec, RedisCommand<T> returnType,
                                                      String script, List<Object> keys, Object... params) {
                int permits = ((Number) params[0]).intValue();
                releaseScripts.incrementAndGet();
                released.addAndGet(permits);
                return (RFuture<T>) new CompletableFutureWrapper<>((Object) permits);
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

            // the body of CommandAsyncService.getInterrupted, which acquire() waits for its subscription with
            @Mock
            public <V> V getInterrupted(CompletableFuture<V> future) throws InterruptedException {
                try {
                    return future.get();
                } catch (InterruptedException e) {
                    future.completeExceptionally(e);
                    throw e;
                } catch (ExecutionException e) {
                    throw new RedisException(e.getCause());
                }
            }

            // The body of CommandAsyncService.get: it refuses to wait in a thread of the client,
            // and an interrupted wait cancels the future it waits for
            @Mock
            public <V> V get(RFuture<V> future) {
                if (callerMustNotWait) {
                    throw new IllegalStateException("Sync methods can't be invoked from async/rx/reactive listeners");
                }

                try {
                    return future.toCompletableFuture().get();
                } catch (InterruptedException e) {
                    afterInterrupt.run();
                    future.cancel(true);
                    Thread.currentThread().interrupt();
                    throw new RedisException(e);
                } catch (ExecutionException e) {
                    throw new RedisException(e.getCause());
                }
            }
        }.getMockInstance();
    }

    // the decoded reply of an acquisition script: true or false for RSemaphore, "OK" or null for the permit semaphore
    private static Object acquired(Call call) {
        if (call.name().startsWith("PERMIT")) {
            return "OK";
        }
        return true;
    }

    private static Object notAcquired(Call call) {
        if (call.name().startsWith("PERMIT")) {
            return null;
        }
        return false;
    }

    // What the call came to: the Throwable it threw, or TRUE or FALSE for a call that got the permits or didn't
    private Object call(Call call) {
        try {
            switch (call) {
                case SEMAPHORE_ACQUIRE:
                    new RedissonSemaphore(executor, "semaphore").acquire(PERMITS);
                    return true;
                case SEMAPHORE_TRY_ACQUIRE_WITH_WAIT_TIME:
                    return new RedissonSemaphore(executor, "semaphore").tryAcquire(PERMITS, Duration.ofSeconds(30));
                case SEMAPHORE_TRY_ACQUIRE:
                    return new RedissonSemaphore(executor, "semaphore").tryAcquire(PERMITS);
                case PERMIT_SEMAPHORE_ACQUIRE:
                    return !new RedissonPermitExpirableSemaphore(executor, "permits").acquire(PERMITS).isEmpty();
                case PERMIT_SEMAPHORE_TRY_ACQUIRE_WITH_WAIT_TIME:
                    return !new RedissonPermitExpirableSemaphore(executor, "permits")
                            .tryAcquire(PERMITS, 30, 60, TimeUnit.SECONDS).isEmpty();
                default:
                    return !new RedissonPermitExpirableSemaphore(executor, "permits").tryAcquire(PERMITS).isEmpty();
            }
        } catch (InterruptedException | RuntimeException e) {
            return e;
        }
    }

    // a thread in the given call, which waits for the reply of a script when this returns
    private Thread callAndWaitForReply(Runnable call) {
        Thread thread = new Thread(call);
        thread.setDaemon(true);
        thread.start();
        awaitRepliesHeld(thread, 1);
        return thread;
    }

    // returns when the thread waits for the reply of the script that was sent as the given one of the held ones
    private void awaitRepliesHeld(Thread thread, int replies) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (heldReplies.size() < replies || thread.getState() != Thread.State.WAITING) {
            assertThat(System.nanoTime()).isLessThan(end);
            Thread.yield();
        }
    }

    // A thread in the given call, one that waits for the permits. When this returns, the call has found no permit,
    // has subscribed, has found no permit again and is parked
    private Thread callAndWaitUntilParked(Runnable call) {
        Thread thread = new Thread(call);
        thread.setDaemon(true);
        thread.start();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        boolean parked = false;
        while (!parked) {
            assertThat(System.nanoTime()).isLessThan(end);
            Thread.yield();
            parked = Arrays.stream(thread.getStackTrace())
                    .anyMatch(frame -> frame.getMethodName().equals("awaitWakeUp"));
        }
        return thread;
    }

    private static void assertInterruptedInACommand(Object outcome) {
        assertThat(outcome).isInstanceOf(RedisException.class);
        assertThat(((RedisException) outcome).getCause()).isInstanceOf(InterruptedException.class);
    }

    @ParameterizedTest
    @EnumSource(Call.class)
    public void testPermitsOfAnInterruptedAttemptAreGivenBack(Call call) throws InterruptedException {
        holdReplies = true;
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread thread = callAndWaitForReply(() -> outcome.set(call(call)));

        thread.interrupt();
        thread.join(5_000);
        assertInterruptedInACommand(outcome.get());
        assertThat(releaseScripts).hasValue(0);

        // the script ran all the same, and took the permits
        heldReplies.get(0).complete(acquired(call));

        assertThat(released).hasValue(PERMITS);
        assertThat(releaseScripts).hasValue(1);
    }

    @ParameterizedTest
    @EnumSource(Call.class)
    public void testInterruptedAttemptThatGetsNoPermitsGivesNoneBack(Call call) throws InterruptedException {
        holdReplies = true;
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread thread = callAndWaitForReply(() -> outcome.set(call(call)));

        thread.interrupt();
        thread.join(5_000);
        assertInterruptedInACommand(outcome.get());

        heldReplies.get(0).complete(notAcquired(call));

        assertThat(releaseScripts).hasValue(0);
    }

    // get() cancels the future it waits for when the thread is interrupted. A reply that comes between
    // the interrupt and that moment is too late for the caller as well
    @ParameterizedTest
    @EnumSource(Call.class)
    public void testPermitsOfAnAttemptAnsweredAsItIsInterruptedAreGivenBack(Call call) throws InterruptedException {
        holdReplies = true;
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread thread = callAndWaitForReply(() -> outcome.set(call(call)));
        afterInterrupt = () -> heldReplies.get(0).complete(acquired(call));

        thread.interrupt();
        thread.join(5_000);

        assertInterruptedInACommand(outcome.get());
        assertThat(released).hasValue(PERMITS);
        assertThat(releaseScripts).hasValue(1);
    }

    @ParameterizedTest
    @EnumSource(value = Call.class, names = {"SEMAPHORE_TRY_ACQUIRE", "PERMIT_SEMAPHORE_TRY_ACQUIRE"},
            mode = EnumSource.Mode.EXCLUDE)
    public void testPermitsOfAnInterruptedAttemptOfAWaitingCallAreGivenBack(Call call) throws InterruptedException {
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread thread = callAndWaitUntilParked(() -> outcome.set(call(call)));

        // a message wakes it, and it is interrupted while the reply of its next script is on its way
        holdReplies = true;
        entry.wakeWaiters(1);
        awaitRepliesHeld(thread, 1);
        thread.interrupt();
        thread.join(5_000);
        assertInterruptedInACommand(outcome.get());

        heldReplies.get(0).complete(acquired(call));

        assertThat(released).hasValue(PERMITS);
        // it has left its subscription as well
        assertThat(entry.acquired()).isZero();
    }

    // The script of such an attempt can find fewer permits free than the waiter wants and take nothing.
    // Nobody else is told then that permits are free: the wake-up goes to the next waiter
    @ParameterizedTest
    @EnumSource(value = Call.class, names = {"SEMAPHORE_TRY_ACQUIRE", "PERMIT_SEMAPHORE_TRY_ACQUIRE"},
            mode = EnumSource.Mode.EXCLUDE)
    public void testWakeUpOfAnInterruptedAttemptOfAWaitingCallIsPassedOn(Call call) throws InterruptedException {
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread thread = callAndWaitUntilParked(() -> outcome.set(call(call)));

        holdReplies = true;
        entry.wakeWaiters(1);
        awaitRepliesHeld(thread, 1);
        thread.interrupt();
        thread.join(5_000);
        assertInterruptedInACommand(outcome.get());

        // nobody else is parked: the wake-up waits in the latch for the next waiter
        assertThat(entry.getLatch().availablePermits()).isEqualTo(1);
        assertThat(entry.acquired()).isZero();
    }

    // an attempt that no wake-up has started has none to pass on
    @ParameterizedTest
    @EnumSource(value = Call.class, names = {"SEMAPHORE_TRY_ACQUIRE", "PERMIT_SEMAPHORE_TRY_ACQUIRE"},
            mode = EnumSource.Mode.EXCLUDE)
    public void testInterruptedAttemptOfAWaitingCallThatWasNotWokenPassesNoWakeUpOn(Call call)
            throws InterruptedException {
        holdReplies = true;
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread thread = callAndWaitForReply(() -> outcome.set(call(call)));

        // the attempt before the subscription finds no permit; the call is interrupted in the one after it
        heldReplies.get(0).complete(notAcquired(call));
        awaitRepliesHeld(thread, 2);
        thread.interrupt();
        thread.join(5_000);
        assertInterruptedInACommand(outcome.get());

        assertThat(entry.getLatch().availablePermits()).isZero();
        assertThat(entry.acquired()).isZero();
    }

    // A failed script says that the server or the connection is in trouble, which an interrupt doesn't say.
    // The next waiter is not woken for it: its attempt would fail the same way
    @ParameterizedTest
    @EnumSource(value = Call.class, names = {"SEMAPHORE_TRY_ACQUIRE", "PERMIT_SEMAPHORE_TRY_ACQUIRE"},
            mode = EnumSource.Mode.EXCLUDE)
    public void testWakeUpOfAFailedAttemptOfAWaitingCallIsNotPassedOn(Call call) throws InterruptedException {
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread thread = callAndWaitUntilParked(() -> outcome.set(call(call)));

        holdReplies = true;
        entry.wakeWaiters(1);
        awaitRepliesHeld(thread, 1);
        heldReplies.get(0).completeExceptionally(new RedisException("ERR the script failed"));
        thread.join(5_000);

        assertThat(outcome.get()).isInstanceOf(RedisException.class);
        assertThat(entry.getLatch().availablePermits()).isZero();
        assertThat(entry.acquired()).isZero();
    }

    // a call from a listener is refused when its script has been sent already
    @ParameterizedTest
    @EnumSource(Call.class)
    public void testPermitsOfAnAttemptWhoseCallerMustNotWaitAreGivenBack(Call call) {
        holdReplies = true;
        callerMustNotWait = true;

        assertThat(call(call)).isInstanceOf(IllegalStateException.class);
        assertThat(heldReplies).hasSize(1);

        heldReplies.get(0).complete(acquired(call));

        assertThat(released).hasValue(PERMITS);
        assertThat(releaseScripts).hasValue(1);
    }

    // the call waits on a stage of its own: a script that fails still fails the call with its own exception
    @ParameterizedTest
    @EnumSource(Call.class)
    public void testFailedAttemptFailsTheCallWithItsException(Call call) throws InterruptedException {
        holdReplies = true;
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread thread = callAndWaitForReply(() -> outcome.set(call(call)));
        RedisException failure = new RedisException("ERR the script failed");

        heldReplies.get(0).completeExceptionally(failure);
        thread.join(5_000);

        assertThat(outcome.get()).isInstanceOf(RedisException.class);
        assertThat(((RedisException) outcome.get()).getCause()).isSameAs(failure);
        assertThat(releaseScripts).hasValue(0);
    }

    @ParameterizedTest
    @EnumSource(Call.class)
    public void testCallThatIsNotInterruptedKeepsItsPermits(Call call) throws InterruptedException {
        holdReplies = true;
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread thread = callAndWaitForReply(() -> outcome.set(call(call)));

        heldReplies.get(0).complete(acquired(call));
        thread.join(5_000);

        assertThat(outcome.get()).isEqualTo(true);
        assertThat(releaseScripts).hasValue(0);
    }

    // The script of the queue semaphore puts the element into the queue with the permit it takes:
    // the permit is not given back, the element is in the queue
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void testInterruptedAttemptOfTheQueueSemaphoreGivesNoPermitBack(boolean waiting)
            throws InterruptedException {
        RedissonQueueSemaphore semaphore =
                new RedissonQueueSemaphore(executor, "queue-semaphore", StringCodec.INSTANCE);
        semaphore.setQueueName("queue");
        semaphore.setValue("element");
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread thread = callAndWaitForReply(() -> {
            try {
                if (waiting) {
                    semaphore.acquire();
                    outcome.set(true);
                } else {
                    outcome.set(semaphore.tryAcquire());
                }
            } catch (InterruptedException | RuntimeException e) {
                outcome.set(e);
            }
        });

        thread.interrupt();
        thread.join(5_000);
        assertInterruptedInACommand(outcome.get());

        heldReplies.get(0).complete(true);

        assertThat(releaseScripts).hasValue(0);
    }
}
