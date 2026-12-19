package org.redisson;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.redisson.api.RFuture;
import org.redisson.api.RLock;
import org.redisson.misc.CompletableFutureWrapper;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class RedissonMultiLockCancelTest {

    private static final long THREAD_ID = 1;

    // A lock whose acquire calls the test answers. It counts the grants and the unlocks, so held() is what the
    // multi lock still holds of it.
    private static final class StubLock {

        // the replies to the acquire calls, in call order
        private final List<CompletableFuture<Boolean>> replies = new CopyOnWriteArrayList<>();
        private final AtomicInteger unlocks = new AtomicInteger();
        // when set, the acquire calls throw it before they return a future
        private volatile RuntimeException acquireFailure;
        private final RLock lock = (RLock) Proxy.newProxyInstance(RLock.class.getClassLoader(),
                new Class<?>[] {RLock.class}, (proxy, method, args) -> {
                    if ("tryLockAsync".equals(method.getName())) {
                        if (acquireFailure != null) {
                            throw acquireFailure;
                        }
                        CompletableFuture<Boolean> reply = new CompletableFuture<>();
                        replies.add(reply);
                        return new CompletableFutureWrapper<>(reply);
                    }
                    if ("unlockAsync".equals(method.getName())) {
                        unlocks.incrementAndGet();
                        return new CompletableFutureWrapper<>((Void) null);
                    }
                    throw new UnsupportedOperationException(method.getName());
                });

        void reply(int call, boolean granted) {
            replies.get(call).complete(granted);
        }

        long held() {
            long granted = replies.stream().filter(reply -> Boolean.TRUE.equals(reply.getNow(null))).count();
            return granted - unlocks.get();
        }
    }

    // the three async ways in: no wait, a wait, and the lock() loop of attempts
    private static RFuture<?> acquireAsync(RLock lock, String method) {
        if ("tryLock".equals(method)) {
            return lock.tryLockAsync(THREAD_ID);
        }
        if ("tryLockWithWait".equals(method)) {
            return lock.tryLockAsync(10, -1, TimeUnit.SECONDS, THREAD_ID);
        }
        return lock.lockAsync(THREAD_ID);
    }

    @ParameterizedTest
    @ValueSource(strings = {"tryLock", "tryLockWithWait", "lock"})
    public void testLockGrantedAfterCancelIsGivenBack(String method) {
        StubLock a = new StubLock();
        StubLock b = new StubLock();
        RFuture<?> future = acquireAsync(new RedissonMultiLock(a.lock, b.lock), method);

        assertThat(future.cancel(false)).isTrue();
        a.reply(0, true);

        assertThat(a.held()).isZero();
        assertThat(b.replies).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"tryLock", "tryLockWithWait", "lock"})
    public void testCancelWhileNextLockIsPendingGivesBackAllTaken(String method) {
        StubLock a = new StubLock();
        StubLock b = new StubLock();
        StubLock c = new StubLock();
        RFuture<?> future = acquireAsync(new RedissonMultiLock(a.lock, b.lock, c.lock), method);
        a.reply(0, true);

        assertThat(future.cancel(false)).isTrue();
        b.reply(0, true);

        assertThat(a.held()).isZero();
        assertThat(b.held()).isZero();
        assertThat(c.replies).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"tryLock", "tryLockWithWait", "lock"})
    public void testCancelWhileNextLockIsPendingAndRefusedStartsNoNewRound(String method) {
        StubLock a = new StubLock();
        StubLock b = new StubLock();
        RFuture<?> future = acquireAsync(new RedissonMultiLock(a.lock, b.lock), method);
        a.reply(0, true);

        assertThat(future.cancel(false)).isTrue();
        b.reply(0, false);

        assertThat(a.held()).isZero();
        // with a wait, a refusal starts a new round from the first lock, but not for a caller that gave up
        assertThat(a.replies).hasSize(1);
        assertThat(b.replies).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"tryLock", "tryLockWithWait", "lock"})
    public void testRedLockGivesBackLocksWhenQuorumIsReachedAfterCancel(String method) {
        StubLock a = new StubLock();
        StubLock b = new StubLock();
        StubLock c = new StubLock();
        RFuture<?> future = acquireAsync(new RedissonRedLock(a.lock, b.lock, c.lock), method);
        a.reply(0, true);
        b.reply(0, true);

        assertThat(future.cancel(false)).isTrue();
        // two of three is a quorum: this refusal ends the attempt as acquired, after its last check
        c.reply(0, false);

        assertThat(a.held()).isZero();
        assertThat(b.held()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"tryLock", "tryLockWithWait", "lock"})
    public void testLocksStayWithCallerThatDidntGiveUp(String method) {
        StubLock a = new StubLock();
        StubLock b = new StubLock();
        RFuture<?> future = acquireAsync(new RedissonMultiLock(a.lock, b.lock), method);
        a.reply(0, true);
        b.reply(0, true);

        assertThat(future.toCompletableFuture()).isCompleted();
        if (!"lock".equals(method)) {
            assertThat(future.toCompletableFuture().join()).isEqualTo(true);
        }
        // the cancel comes too late, and changes nothing
        assertThat(future.cancel(false)).isFalse();
        assertThat(a.held()).isEqualTo(1);
        assertThat(b.held()).isEqualTo(1);
    }

    @Test
    public void testTimeoutOfCallersFutureCountsAsGivingUp() {
        StubLock a = new StubLock();
        StubLock b = new StubLock();
        StubLock c = new StubLock();
        RFuture<Boolean> future = new RedissonMultiLock(a.lock, b.lock, c.lock).tryLockAsync(THREAD_ID);
        a.reply(0, true);

        // what CompletableFuture.orTimeout does to the caller's future
        assertThat(future.toCompletableFuture().completeExceptionally(new TimeoutException())).isTrue();
        b.reply(0, true);

        assertThat(a.held()).isZero();
        assertThat(b.held()).isZero();
        assertThat(c.replies).isEmpty();
    }

    @Test
    public void testLockAsyncStartsNoNewAttemptAfterCancel() {
        StubLock a = new StubLock();
        AtomicInteger attempts = new AtomicInteger();
        // A new attempt for a caller that gave up would end at once, before any acquire call, and start the next
        // one, until the stack overflows inside a callback that swallows the error. Only a count shows that.
        RedissonMultiLock multiLock = new RedissonMultiLock(a.lock) {
            @Override
            protected void tryLockAsyncCycle(long threadId, long leaseTime, TimeUnit unit, long waitTime,
                                             CompletableFuture<Void> result) {
                attempts.incrementAndGet();
                super.tryLockAsyncCycle(threadId, leaseTime, unit, waitTime, result);
            }
        };
        RFuture<Void> future = multiLock.lockAsync(THREAD_ID);

        assertThat(future.cancel(false)).isTrue();
        a.reply(0, false);

        assertThat(attempts).hasValue(1);
        assertThat(a.replies).hasSize(1);
    }

    @Test
    public void testLockAsyncStartsNewAttemptAfterFailedOne() throws InterruptedException {
        StubLock a = new StubLock();
        // one lock: each attempt waits for at most 1.5 s
        RFuture<Void> future = new RedissonMultiLock(a.lock).lockAsync(THREAD_ID);

        // a refusal after the attempt's wait ran out ends that attempt
        Thread.sleep(1600);
        a.reply(0, false);
        assertThat(future.isDone()).isFalse();
        assertThat(a.replies).hasSize(2);

        a.reply(1, true);
        assertThat(future.toCompletableFuture()).isCompleted();
        assertThat(a.held()).isEqualTo(1);
    }

    @Test
    public void testLockAsyncPassesOnErrorOfNewAttempt() throws InterruptedException {
        StubLock a = new StubLock();
        RFuture<Void> future = new RedissonMultiLock(a.lock).lockAsync(THREAD_ID);
        IllegalStateException failure = new IllegalStateException("acquire failed");
        a.acquireFailure = failure;

        // a refusal after the attempt's wait ran out ends that attempt, and the next one's acquire call throws
        Thread.sleep(1600);
        a.reply(0, false);

        assertThat(future.toCompletableFuture()).isCompletedExceptionally();
        assertThatThrownBy(() -> future.toCompletableFuture().join()).hasCause(failure);
    }

}
