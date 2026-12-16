package org.redisson;

import io.netty.util.Timeout;
import io.netty.util.Timer;
import io.netty.util.TimerTask;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The async wait of RSemaphore and RPermitExpirableSemaphore is continued by the one that takes the listener
 * out of the entry: the pub/sub message that polls it, or the timeout that removes it. The result future
 * completes also when both come at the same time. One timeout is armed, for the nearest permit expiration
 * or the end of the wait time, whichever is first. Needs no Redis.
 */
public class SemaphoreAsyncWaitTest {

    // Like the timeout of netty: cancel() succeeds only before the timeout expired. expire() marks it expired
    // without running the task yet, run() runs the task.
    private static class FakeTimeout implements Timeout {

        private final TimerTask task;
        // the delay it was armed with, in milliseconds
        private final long delay;
        private boolean expired;
        private boolean cancelled;

        FakeTimeout(TimerTask task, long delay) {
            this.task = task;
            this.delay = delay;
        }

        @Override
        public Timer timer() {
            return null;
        }

        @Override
        public TimerTask task() {
            return task;
        }

        @Override
        public boolean isExpired() {
            return expired;
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public boolean cancel() {
            if (expired || cancelled) {
                return false;
            }
            cancelled = true;
            return true;
        }

        void expire() {
            if (!cancelled) {
                expired = true;
            }
        }

        void run() throws Exception {
            task.run(this);
        }
    }

    // The decoded reply of the acquisition script: false for RSemaphore, null for RPermitExpirableSemaphore
    // (no permit), or ":" and the epoch millis of the nearest permit expiration.
    private Object reply;
    private int scriptsSent;
    private List<FakeTimeout> timeouts;
    private RedissonSemaphoreEntry entry;
    private CommandAsyncExecutor executor;

    @BeforeEach
    public void setUp() {
        scriptsSent = 0;
        timeouts = new ArrayList<>();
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
                FakeTimeout timeout = new FakeTimeout(task, unit.toMillis(delay));
                timeouts.add(timeout);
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

            @Mock
            @SuppressWarnings("unchecked")
            public <T> RFuture<T> syncedEvalNoRetry(String key, Codec codec, RedisCommand<T> returnType,
                                                    String script, List<Object> keys, Object... params) {
                scriptsSent++;
                return (RFuture<T>) new CompletableFutureWrapper<>(CompletableFuture.completedFuture(reply));
            }

            @Mock
            public <T> CompletionStage<T> handleNoSync(CompletionStage<T> stage,
                                                       Function<Throwable, CompletionStage<?>> supplier) {
                return stage;
            }
        }.getMockInstance();
    }

    private CompletableFuture<?> tryAcquireAsync(boolean permitExpirable, long waitTime) {
        if (permitExpirable) {
            return new RedissonPermitExpirableSemaphore(executor, "permits")
                    .tryAcquireAsync(1, waitTime, 60_000, TimeUnit.MILLISECONDS).toCompletableFuture();
        }
        reply = false;
        return new RedissonSemaphore(executor, "semaphore")
                .tryAcquireAsync(1, waitTime, TimeUnit.MILLISECONDS).toCompletableFuture();
    }

    private Object noPermit(boolean permitExpirable) {
        return permitExpirable ? Collections.emptyList() : false;
    }

    private void assertCompletedWithNoPermit(CompletableFuture<?> future, boolean permitExpirable) {
        assertThat(future).isDone();
        assertThat(future.join()).isEqualTo(noPermit(permitExpirable));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void testPolledListenerCompletesTheFutureWhenTheTimeoutExpiredFirst(boolean permitExpirable)
            throws Exception {
        CompletableFuture<?> future = tryAcquireAsync(permitExpirable, 200);
        assertThat(timeouts).hasSize(1);
        assertThat(future).isNotDone();
        int sent = scriptsSent;
        Thread.sleep(300);

        // netty has marked the timeout expired, and before its task runs a message polls the listener
        timeouts.get(0).expire();
        entry.wakeWaiters(1);
        timeouts.get(0).run();

        assertCompletedWithNoPermit(future, permitExpirable);
        assertThat(scriptsSent).isEqualTo(sent);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void testPolledListenerRetriesOnceWhenTheTimeoutExpiredFirstAndTheWaitIsNotOver(
            boolean permitExpirable) throws Exception {
        CompletableFuture<?> future = tryAcquireAsync(permitExpirable, 10_000);
        assertThat(timeouts).hasSize(1);
        int sent = scriptsSent;

        timeouts.get(0).expire();
        entry.wakeWaiters(1);
        timeouts.get(0).run();

        assertThat(scriptsSent).isEqualTo(sent + 1);
        assertThat(future).isNotDone();
    }

    @Test
    public void testPolledListenerRetriesOnceWhenTheNearestExpirationTimeoutExpiredFirst() throws Exception {
        // no permit, the nearest permit expires in 5 seconds, the wait time is 10 seconds
        reply = ":" + (System.currentTimeMillis() + 5_000);
        CompletableFuture<?> future = tryAcquireAsync(true, 10_000);
        int sent = scriptsSent;
        FakeTimeout due = timeouts.stream()
                .filter(timeout -> !timeout.isCancelled())
                .min(Comparator.comparingLong(timeout -> timeout.delay))
                .orElseThrow();

        // the timeout that is due first has expired, and before its task runs a message polls the listener
        due.expire();
        entry.wakeWaiters(1);
        due.run();

        assertThat(scriptsSent).isEqualTo(sent + 1);
        assertThat(future).isNotDone();
    }

    @ParameterizedTest
    @CsvSource({"5000, 4000, 5000", "20000, 9000, 10000"})
    public void testOneTimeoutIsArmedForTheNearestExpirationOrTheEndOfTheWait(long expiresIn, long moreThan,
                                                                              long atMost) {
        // the wait time is 10 seconds
        reply = ":" + (System.currentTimeMillis() + expiresIn);
        tryAcquireAsync(true, 10_000);

        assertThat(timeouts).hasSize(1);
        assertThat(timeouts.get(0).delay).isGreaterThan(moreThan).isLessThanOrEqualTo(atMost);
    }

    @Test
    public void testExpirationTimeoutTakesItsListenerOut() throws Exception {
        // no permit, the nearest permit expires in 5 seconds, the wait time is 10 seconds
        reply = ":" + (System.currentTimeMillis() + 5_000);
        CompletableFuture<?> future = tryAcquireAsync(true, 10_000);
        FakeTimeout due = timeouts.stream()
                .filter(timeout -> !timeout.isCancelled())
                .min(Comparator.comparingLong(timeout -> timeout.delay))
                .orElseThrow();

        // that permit has expired and another waiter got it: the timeout retries, no other permit expires
        reply = null;
        due.expire();
        due.run();
        int sent = scriptsSent;

        // a permit is released: the message polls one listener, and it is the one of the waiting attempt
        entry.wakeWaiters(1);

        assertThat(scriptsSent).isEqualTo(sent + 1);
        assertThat(future).isNotDone();
    }

    @Test
    public void testAcquireAsyncExpirationTimeoutTakesItsListenerOut() throws Exception {
        // no permit, the nearest permit expires in 5 seconds
        reply = ":" + (System.currentTimeMillis() + 5_000);
        CompletableFuture<?> future = new RedissonPermitExpirableSemaphore(executor, "permits")
                .acquireAsync().toCompletableFuture();
        assertThat(timeouts).hasSize(1);

        // that permit has expired and another waiter got it: the timeout retries, no other permit expires
        reply = null;
        timeouts.get(0).expire();
        timeouts.get(0).run();
        assertThat(timeouts).hasSize(1);
        int sent = scriptsSent;

        // a permit is released: the message polls one listener, and it is the one of the waiting attempt
        entry.wakeWaiters(1);

        assertThat(scriptsSent).isEqualTo(sent + 1);
        assertThat(future).isNotDone();
    }

    @Test
    public void testAcquireAsyncPolledListenerRetriesOnceWhenTheExpirationTimeoutExpiredFirst() throws Exception {
        reply = ":" + (System.currentTimeMillis() + 5_000);
        CompletableFuture<?> future = new RedissonPermitExpirableSemaphore(executor, "permits")
                .acquireAsync().toCompletableFuture();
        assertThat(timeouts).hasSize(1);
        int sent = scriptsSent;

        // netty has marked the timeout expired, and before its task runs a message polls the listener
        timeouts.get(0).expire();
        entry.wakeWaiters(1);
        timeouts.get(0).run();

        assertThat(scriptsSent).isEqualTo(sent + 1);
        assertThat(future).isNotDone();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void testMessageBeforeTheTimeoutCancelsItAndRetriesOnce(boolean permitExpirable) {
        CompletableFuture<?> future = tryAcquireAsync(permitExpirable, 10_000);
        assertThat(timeouts).hasSize(1);
        int sent = scriptsSent;

        entry.wakeWaiters(1);

        assertThat(scriptsSent).isEqualTo(sent + 1);
        assertThat(timeouts.get(0).isCancelled()).isTrue();
        assertThat(future).isNotDone();
        assertThat(timeouts).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void testTimeoutAloneCompletesTheFutureWithoutRetry(boolean permitExpirable) throws Exception {
        CompletableFuture<?> future = tryAcquireAsync(permitExpirable, 200);
        assertThat(timeouts).hasSize(1);
        int sent = scriptsSent;
        Thread.sleep(300);

        timeouts.get(0).expire();
        timeouts.get(0).run();

        assertCompletedWithNoPermit(future, permitExpirable);
        assertThat(scriptsSent).isEqualTo(sent);
    }
}
