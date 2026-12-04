package org.redisson;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.redisson.api.RFencedLock;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;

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

    // The fast multilock is not in the tests of holds with and without a lease in one thread:
    // its renewal is registered for a group and not for the members a lock object has.
    static Stream<Arguments> reentrantLocksOfOneKey() {
        return reentrantLocks().filter(kind -> !kind.get()[0].equals("getMultiLock"));
    }

    private static Arguments kind(String name, Function<String, RLock> lock) {
        return Arguments.of(name, lock);
    }

    private static void takeWithLeaseThatRunsOut(RLock lock) throws InterruptedException {
        lock.lock(LEASE, TimeUnit.MILLISECONDS);
        Thread.sleep(LEASE * 2);
        assertThat(lock.isLocked()).isFalse();
    }

    // Short enough for a test to wait for renewals: the watchdog renews every third of it.
    private static final long SHORT_WATCHDOG_TIMEOUT = 2000;

    private static RedissonClient createInstanceWithShortWatchdog() {
        Config config = createConfig();
        config.setLockWatchdogTimeout(SHORT_WATCHDOG_TIMEOUT);
        return Redisson.create(config);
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

    @ParameterizedTest(name = "{0}")
    @MethodSource("reentrantLocksOfOneKey")
    public void testLeaseInsideHoldWithoutLease(String kind, Function<String, RLock> locks) {
        String name = "testLeaseInsideHoldWithoutLease:" + kind;
        RLock lock = locks.apply(name);
        lock.lock();
        // The watchdog keeps the lock for the hold above. A lock has one time for all holds of a
        // thread, and the lease of a hold inside must not become that time.
        lock.lock(LEASE, TimeUnit.MILLISECONDS);
        assertThat(remainTime(name)).isGreaterThan(LEASE);

        // the hold that is left is still the watchdog's
        lock.unlock();
        assertThat(remainTime(name)).isGreaterThan(LEASE);

        lock.unlock();
        assertThat(lock.isLocked()).isFalse();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("reentrantLocksOfOneKey")
    public void testLeaseInsideHoldWithoutLeaseAsync(String kind, Function<String, RLock> locks) throws Exception {
        String name = "testLeaseInsideHoldWithoutLeaseAsync:" + kind;
        long threadId = Thread.currentThread().getId();
        RLock lock = locks.apply(name);
        lock.lock();
        lock.lockAsync(LEASE, TimeUnit.MILLISECONDS, threadId).get(5, TimeUnit.SECONDS);
        assertThat(remainTime(name)).isGreaterThan(LEASE);

        lock.unlock();
        assertThat(remainTime(name)).isGreaterThan(LEASE);

        lock.unlock();
        assertThat(lock.isLocked()).isFalse();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("reentrantLocksOfOneKey")
    public void testLongLeaseInsideHoldWithoutLease(String kind, Function<String, RLock> locks) {
        long watchdogTimeout = redisson.getConfig().getLockWatchdogTimeout();
        String name = "testLongLeaseInsideHoldWithoutLease:" + kind;
        RLock lock = locks.apply(name);
        lock.lock();
        lock.lock(watchdogTimeout * 2, TimeUnit.MILLISECONDS);
        // The hold that is left was taken without a lease. The key has the watchdog timeout, and
        // not a lease that nothing renews.
        lock.unlock();
        assertThat(remainTime(name)).isBetween(1L, watchdogTimeout);

        lock.unlock();
        assertThat(lock.isLocked()).isFalse();
    }

    @Test
    public void testTokenWithLeaseInsideHoldWithoutLease() {
        String name = "testTokenWithLeaseInsideHoldWithoutLease";
        RFencedLock lock = redisson.getFencedLock(name);
        lock.lock();
        assertThat(lock.tryLockAndGetToken(1000, LEASE, TimeUnit.MILLISECONDS)).isNotNull();
        assertThat(remainTime(name)).isGreaterThan(LEASE);

        lock.unlock();
        lock.unlock();
        assertThat(lock.isLocked()).isFalse();
    }

    @Test
    public void testMultiLockWithLeaseAroundLockHeldWithoutLease() throws Exception {
        RLock held = redisson.getLock("testMultiLockWithLeaseAroundLockHeldWithoutLease:held");
        RLock free = redisson.getLock("testMultiLockWithLeaseAroundLockHeldWithoutLease:free");
        held.lock();
        // shorter than the watchdog timeout, and long enough to be read back on a slow machine
        long lease = 5000;

        // the lease is for the lock that is taken here, not for the one the watchdog already keeps
        RLock multiLock = redisson.getMultiLock(held, free);
        assertThat(multiLock.tryLock(1000, lease, TimeUnit.MILLISECONDS)).isTrue();
        assertThat(held.remainTimeToLive()).isGreaterThan(lease);
        assertThat(free.remainTimeToLive()).isBetween(1L, lease);
        multiLock.unlock();

        long threadId = Thread.currentThread().getId();
        assertThat(multiLock.tryLockAsync(1000, lease, TimeUnit.MILLISECONDS, threadId).get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(held.remainTimeToLive()).isGreaterThan(lease);
        assertThat(free.remainTimeToLive()).isBetween(1L, lease);
        multiLock.unlock();

        assertThat(held.isHeldByCurrentThread()).isTrue();
        assertThat(held.remainTimeToLive()).isGreaterThan(lease);
        held.unlock();
        assertThat(held.isLocked()).isFalse();
    }

    @Test
    public void testReadLockWithLeaseInsideHoldWithoutLeaseIsRenewed() throws InterruptedException {
        RedissonClient r = createInstanceWithShortWatchdog();
        try {
            RLock lock = r.getReadWriteLock("testReadLockWithLeaseInsideHoldWithoutLeaseIsRenewed").readLock();
            lock.lock();
            lock.lock(LEASE, TimeUnit.MILLISECONDS);
            // Every hold of a read lock has a time of its own, so the unlock leaves the right
            // time. It must leave the hold without a lease in the renewal as well.
            lock.unlock();
            Thread.sleep(SHORT_WATCHDOG_TIMEOUT * 2);
            assertThat(lock.isHeldByCurrentThread()).isTrue();

            lock.unlock();
            assertThat(lock.isLocked()).isFalse();
        } finally {
            r.shutdown();
        }
    }

    @Test
    public void testReadLockRenewalKeepsLeaseOfOuterHold() throws InterruptedException {
        RedissonClient r = createInstanceWithShortWatchdog();
        try {
            String name = "testReadLockRenewalKeepsLeaseOfOuterHold";
            RLock lock = r.getReadWriteLock(name).readLock();
            lock.lock(SHORT_WATCHDOG_TIMEOUT * 10, TimeUnit.MILLISECONDS);
            lock.lock();
            // long enough for the renewal of the hold without a lease to run
            Thread.sleep(SHORT_WATCHDOG_TIMEOUT);

            // the hold that is left still has its lease: the renewal did not give it the watchdog timeout
            lock.unlock();
            assertThat(r.getKeys().remainTimeToLive(name)).isGreaterThan(SHORT_WATCHDOG_TIMEOUT);

            lock.unlock();
            assertThat(lock.isLocked()).isFalse();
        } finally {
            r.shutdown();
        }
    }

    @Test
    public void testReadLockRenewalKeepsLeaseOfOtherReader() throws Exception {
        RedissonClient r = createInstanceWithShortWatchdog();
        try {
            String name = "testReadLockRenewalKeepsLeaseOfOtherReader";
            RLock other = r.getReadWriteLock(name).readLock();
            CompletableFuture.runAsync(() -> other.lock(SHORT_WATCHDOG_TIMEOUT * 10, TimeUnit.MILLISECONDS))
                    .get(5, TimeUnit.SECONDS);
            RLock lock = r.getReadWriteLock(name).readLock();
            lock.lock();
            // long enough for the renewal of this reader to run
            Thread.sleep(SHORT_WATCHDOG_TIMEOUT);

            // the key keeps the time of the reader with the lease
            assertThat(r.getKeys().remainTimeToLive(name)).isGreaterThan(SHORT_WATCHDOG_TIMEOUT);

            lock.unlock();
            assertThat(r.getKeys().remainTimeToLive(name)).isGreaterThan(SHORT_WATCHDOG_TIMEOUT);
        } finally {
            r.shutdown();
        }
    }
}
