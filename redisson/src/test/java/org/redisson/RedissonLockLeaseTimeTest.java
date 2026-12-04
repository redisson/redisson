package org.redisson;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.redisson.api.RFencedLock;
import org.redisson.api.RLock;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A lock taken without a lease belongs to the watchdog: it is taken for the watchdog timeout,
 * whatever lease the same lock object was given before. The lock object records a lease until an
 * unlock releases the lock, so a lease that ran out is still recorded when the lock is taken again.
 */
public class RedissonLockLeaseTimeTest extends RedisDockerTest {

    private static final long LEASE = 300;

    static Stream<Arguments> reentrantLocks() {
        return Stream.of(
                kind("getLock", name -> redisson.getLock(name)),
                kind("getFairLock", name -> redisson.getFairLock(name)),
                kind("getSpinLock", name -> redisson.getSpinLock(name)),
                kind("getFencedLock", name -> redisson.getFencedLock(name)),
                kind("writeLock", name -> redisson.getReadWriteLock(name).writeLock()),
                kind("readLock", name -> redisson.getReadWriteLock(name).readLock()),
                kind("getMultiLock", name -> redisson.getMultiLock(name, Arrays.asList("value1", "value2"))));
    }

    static Stream<Arguments> locks() {
        return Stream.concat(reentrantLocks(), Stream.of(
                kind("getNonReentrantLock", name -> redisson.getNonReentrantLock(name)),
                kind("getNonReentrantFairLock", name -> redisson.getNonReentrantFairLock(name))));
    }

    private static Arguments kind(String name, Function<String, RLock> lock) {
        return Arguments.of(name, lock);
    }

    private static void takeWithLeaseThatRunsOut(RLock lock) throws InterruptedException {
        lock.lock(LEASE, TimeUnit.MILLISECONDS);
        Thread.sleep(LEASE * 2);
        assertThat(lock.isLocked()).isFalse();
    }

    // The time the lock has left, read from its key: every kind keeps the lock under its name,
    // and the multilock has no remainTimeToLive().
    private static long remainTime(String name) {
        return redisson.getKeys().remainTimeToLive(name);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("locks")
    public void testLockAfterLeaseRanOut(String kind, Function<String, RLock> locks) throws InterruptedException {
        String name = "testLockAfterLeaseRanOut:" + kind;
        RLock lock = locks.apply(name);
        takeWithLeaseThatRunsOut(lock);

        lock.lock();
        assertThat(remainTime(name)).isGreaterThan(LEASE);

        lock.unlock();
        assertThat(lock.isLocked()).isFalse();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("locks")
    public void testTryLockAfterLeaseRanOut(String kind, Function<String, RLock> locks) throws InterruptedException {
        String name = "testTryLockAfterLeaseRanOut:" + kind;
        RLock lock = locks.apply(name);
        takeWithLeaseThatRunsOut(lock);

        assertThat(lock.tryLock()).isTrue();
        assertThat(remainTime(name)).isGreaterThan(LEASE);

        lock.unlock();
        assertThat(lock.isLocked()).isFalse();
    }

    @Test
    public void testLockAndGetTokenAfterLeaseRanOut() throws InterruptedException {
        String name = "testLockAndGetTokenAfterLeaseRanOut";
        RFencedLock lock = redisson.getFencedLock(name);
        takeWithLeaseThatRunsOut(lock);

        assertThat(lock.lockAndGetToken()).isNotNull();
        assertThat(remainTime(name)).isGreaterThan(LEASE);

        lock.unlock();
        assertThat(lock.isLocked()).isFalse();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("reentrantLocks")
    public void testReentrantUnlockAfterLeaseRanOut(String kind, Function<String, RLock> locks) throws InterruptedException {
        String name = "testReentrantUnlockAfterLeaseRanOut:" + kind;
        RLock lock = locks.apply(name);
        takeWithLeaseThatRunsOut(lock);

        lock.lock();
        lock.lock();
        // The thread still holds the lock, and the watchdog still renews it. This unlock sets the
        // time the lock has until the next renewal, and must not set it to the lease.
        lock.unlock();
        assertThat(remainTime(name)).isGreaterThan(LEASE);

        lock.unlock();
        assertThat(lock.isLocked()).isFalse();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("reentrantLocks")
    public void testReentrantUnlockKeepsLease(String kind, Function<String, RLock> locks) {
        long watchdogTimeout = redisson.getConfig().getLockWatchdogTimeout();
        String name = "testReentrantUnlockKeepsLease:" + kind;
        RLock lock = locks.apply(name);
        lock.lock(watchdogTimeout * 2, TimeUnit.MILLISECONDS);
        lock.lock();
        // The hold that is left was taken with the lease and nothing renews it: it gets the lease,
        // not the watchdog timeout of the hold that is released here.
        lock.unlock();
        assertThat(remainTime(name)).isBetween(watchdogTimeout + 1, watchdogTimeout * 2);

        lock.unlock();
        assertThat(lock.isLocked()).isFalse();
    }

    @Test
    public void testSpinLockLeaseOfFailedTryLockIsNotRecorded() throws Exception {
        long watchdogTimeout = redisson.getConfig().getLockWatchdogTimeout();
        String name = "testSpinLockLeaseOfFailedTryLockIsNotRecorded";
        RLock lock = redisson.getSpinLock(name);
        lock.lock(watchdogTimeout * 2, TimeUnit.MILLISECONDS);
        lock.lock(watchdogTimeout * 2, TimeUnit.MILLISECONDS);

        // the same lock object in another thread, which does not get the lock
        CompletableFuture<Boolean> attempt = CompletableFuture.supplyAsync(() -> {
            try {
                return lock.tryLock(100, LEASE, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        assertThat(attempt.get(5, TimeUnit.SECONDS)).isFalse();

        // the hold that is left gets the lease it was taken with, not the lease of that attempt
        lock.unlock();
        assertThat(remainTime(name)).isBetween(watchdogTimeout + 1, watchdogTimeout * 2);

        lock.unlock();
        assertThat(lock.isLocked()).isFalse();
    }

    @Test
    public void testMultiLockLeaseIsNotGivenToHoldsTakenLater() {
        long watchdogTimeout = redisson.getConfig().getLockWatchdogTimeout();
        String name = "testMultiLockLeaseIsNotGivenToHoldsTakenLater";
        RLock lock = redisson.getMultiLock(name, Arrays.asList("value1", "value2"));
        lock.lock(watchdogTimeout * 2, TimeUnit.MILLISECONDS);
        lock.unlock();

        lock.lock();
        lock.lock();
        // the hold that is left is the watchdog's: the lease the lock had before is not its time
        lock.unlock();
        assertThat(remainTime(name)).isBetween(1L, watchdogTimeout);

        lock.unlock();
        assertThat(lock.isLocked()).isFalse();
    }
}
