package org.redisson;

import io.netty.util.Timeout;
import io.netty.util.TimerTask;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.redisson.api.RFuture;
import org.redisson.client.RedisException;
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

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

public class SemaphoreAbandonedSubscriptionTest {

    // the blocking calls that wait for a permit
    enum Call {
        SEMAPHORE_ACQUIRE, SEMAPHORE_TRY_ACQUIRE_WITH_WAIT_TIME,
        PERMIT_SEMAPHORE_ACQUIRE, PERMIT_SEMAPHORE_TRY_ACQUIRE_WITH_WAIT_TIME
    }

    // the subscriptions that were asked for and are not granted yet
    private List<CompletableFuture<RedissonSemaphoreEntry>> heldSubscriptions;
    // true: a subscription doesn't come at once, it comes when the test grants it
    private volatile boolean holdSubscriptions;
    // run by getInterrupted() between the interrupt it sees and its answer to it
    private volatile Runnable afterInterrupt;
    private RedissonSemaphoreEntry entry;
    private CommandAsyncExecutor executor;

    @BeforeEach
    public void setUp() {
        heldSubscriptions = new CopyOnWriteArrayList<>();
        holdSubscriptions = false;
        afterInterrupt = () -> { };
        entry = new RedissonSemaphoreEntry(new CompletableFuture<>());

        SemaphorePubSub semaphorePubSub = new MockUp<SemaphorePubSub>() {
            @Mock
            public CompletableFuture<RedissonSemaphoreEntry> subscribe(String entryName, String channelName) {
                CompletableFuture<RedissonSemaphoreEntry> subscription = new CompletableFuture<>();
                if (holdSubscriptions) {
                    heldSubscriptions.add(subscription);
                } else {
                    grant(subscription);
                }
                return subscription;
            }

            @Mock
            public void unsubscribe(RedissonSemaphoreEntry subscribed, String entryName, String channelName) {
                synchronized (entry) {
                    entry.release();
                }
            }

            // the timeout of the configuration, far away: acquire() and acquireAsync() ask for it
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

            // the acquisition script: no permit is free
            @Mock
            @SuppressWarnings("unchecked")
            public <T> RFuture<T> syncedEvalNoRetry(String key, Codec codec, RedisCommand<T> returnType,
                                                    String script, List<Object> keys, Object... params) {
                Object decoded = null;
                if (returnType == RedisCommands.EVAL_BOOLEAN) {
                    decoded = false;
                }
                return (RFuture<T>) new CompletableFutureWrapper<>(decoded);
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

            // the body of CommandAsyncService.getInterrupted: an interrupted wait fails the future it waits for
            @Mock
            public <V> V getInterrupted(CompletableFuture<V> future) throws InterruptedException {
                try {
                    return future.get();
                } catch (InterruptedException e) {
                    afterInterrupt.run();
                    future.completeExceptionally(e);
                    throw e;
                } catch (ExecutionException e) {
                    throw new RedisException(e.getCause());
                }
            }
        }.getMockInstance();
    }

    // The subscription comes, as PublishSubscribe.subscribe() grants it: the waiter is counted in the entry,
    // and is not left counted if its future is over by then
    private void grant(CompletableFuture<RedissonSemaphoreEntry> subscription) {
        synchronized (entry) {
            entry.acquire();
            if (!subscription.complete(entry)) {
                entry.release();
            }
        }
    }

    // What the call came to: the Throwable it threw, or TRUE or FALSE for a call that got the permit or didn't
    private Object call(Call call, long waitMillis) {
        try {
            switch (call) {
                case SEMAPHORE_ACQUIRE:
                    new RedissonSemaphore(executor, "semaphore").acquire(1);
                    return true;
                case SEMAPHORE_TRY_ACQUIRE_WITH_WAIT_TIME:
                    return new RedissonSemaphore(executor, "semaphore").tryAcquire(1, Duration.ofMillis(waitMillis));
                case PERMIT_SEMAPHORE_ACQUIRE:
                    return !new RedissonPermitExpirableSemaphore(executor, "permits").acquire(1).isEmpty();
                default:
                    return !new RedissonPermitExpirableSemaphore(executor, "permits")
                            .tryAcquire(1, waitMillis, 60_000, TimeUnit.MILLISECONDS).isEmpty();
            }
        } catch (InterruptedException | RuntimeException e) {
            return e;
        }
    }

    // a thread in the call, which waits for its subscription when this returns
    private Thread callAndWaitForSubscription(Call call, AtomicReference<Object> outcome) {
        holdSubscriptions = true;
        Thread thread = new Thread(() -> outcome.set(call(call, 30_000)));
        thread.setDaemon(true);
        thread.start();

        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        boolean waiting = false;
        while (!waiting) {
            assertThat(System.nanoTime()).isLessThan(end);
            Thread.yield();
            Thread.State state = thread.getState();
            waiting = heldSubscriptions.size() == 1
                    && (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING);
        }
        return thread;
    }

    @ParameterizedTest
    @EnumSource(value = Call.class, names = {"SEMAPHORE_TRY_ACQUIRE_WITH_WAIT_TIME",
            "PERMIT_SEMAPHORE_TRY_ACQUIRE_WITH_WAIT_TIME"})
    public void testSubscriptionThatComesAfterTheWaitTimeIsGivenUp(Call call) {
        holdSubscriptions = true;

        // The wait time ends while the call waits for its subscription. It is long enough for the call to
        // ask for the subscription before it ends, on a busy machine too
        assertThat(call(call, 200)).isEqualTo(false);
        assertThat(heldSubscriptions).hasSize(1);
        assertThat(heldSubscriptions.get(0)).isNotDone();

        grant(heldSubscriptions.get(0));

        assertThat(entry.acquired()).isZero();
    }

    @ParameterizedTest
    @EnumSource(Call.class)
    public void testSubscriptionThatComesAfterAnInterruptIsGivenUp(Call call) throws InterruptedException {
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread thread = callAndWaitForSubscription(call, outcome);

        thread.interrupt();
        thread.join(5_000);
        assertThat(outcome.get()).isInstanceOf(InterruptedException.class);

        // the call has left, and the subscription comes
        grant(heldSubscriptions.get(0));

        assertThat(entry.acquired()).isZero();
    }

    // acquire() fails the future of its subscription when it is interrupted, which gives back what the future
    // holds when the subscription comes. A subscription that comes just before that is not failed any more
    @ParameterizedTest
    @EnumSource(value = Call.class, names = {"SEMAPHORE_ACQUIRE", "PERMIT_SEMAPHORE_ACQUIRE"})
    public void testSubscriptionThatComesAsAcquireIsInterruptedIsGivenUp(Call call) throws InterruptedException {
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread thread = callAndWaitForSubscription(call, outcome);
        afterInterrupt = () -> grant(heldSubscriptions.get(0));

        thread.interrupt();
        thread.join(5_000);

        assertThat(outcome.get()).isInstanceOf(InterruptedException.class);
        assertThat(heldSubscriptions.get(0)).isCompletedWithValue(entry);
        assertThat(entry.acquired()).isZero();
    }

    @ParameterizedTest
    @EnumSource(Call.class)
    public void testCallThatGetsItsSubscriptionStaysSubscribedWhileItWaits(Call call) throws InterruptedException {
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread thread = callAndWaitForSubscription(call, outcome);

        grant(heldSubscriptions.get(0));
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        boolean parked = false;
        while (!parked) {
            assertThat(System.nanoTime()).isLessThan(end);
            Thread.yield();
            parked = Arrays.stream(thread.getStackTrace())
                    .anyMatch(frame -> frame.getMethodName().equals("awaitWakeUp"));
        }
        assertThat(entry.acquired()).isEqualTo(1);

        // the call leaves: it gives its subscription up once
        thread.interrupt();
        thread.join(5_000);
        assertThat(outcome.get()).isInstanceOf(InterruptedException.class);
        assertThat(entry.acquired()).isZero();
    }
}
