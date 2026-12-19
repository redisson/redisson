package org.redisson;

import io.netty.buffer.ByteBuf;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.redisson.api.RFuture;
import org.redisson.api.RLock;
import org.redisson.api.RMap;
import org.redisson.api.RedissonClient;
import org.redisson.client.*;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.config.Config;
import org.redisson.misc.Hash;
import org.redisson.pubsub.LockPubSub;
import org.testcontainers.containers.GenericContainer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;


public class RedissonFasterMultiLockTest extends BaseConcurrentTest {

    @Test
    public void testSimpleLock() {
        String group = "class:1000";
        String field1 = "student:001";
        String field2 = "student:002";
        long threadId = Thread.currentThread().getId();
        RMap<String, String> mapCache = redisson.getMap(group, StringCodec.INSTANCE);
        mapCache.delete();
        RLock lock = redisson.getMultiLock(group, Arrays.asList(field1, field2));
        lock.lock(30, TimeUnit.SECONDS);
        RedissonObject redissonObject = (RedissonObject) (lock);
        assertThat(mapCache.get(hashValue(redissonObject, field1))).isNotBlank();
        assertThat("1".equals(mapCache.get(hashValue(redissonObject, field1) + ":" + ((RedissonBaseLock) (lock)).getLockName(threadId) + ":lock_count"))).isTrue();
        lock.unlock();
        assertThat(mapCache.isExists()).isFalse();

    }
    @Test
    public void testReentrantLock(){
        String group = "class:1000";
        String field1 = "student:001";
        String field2 = "student:002";
        long threadId = Thread.currentThread().getId();
        RMap<String, String> mapCache = redisson.getMap(group, StringCodec.INSTANCE);
        mapCache.delete();

        RLock lock1 = redisson.getMultiLock(group, Arrays.asList(field1, field2));
        RLock lock2 = redisson.getMultiLock(group, Arrays.asList(field1, field2));
        lock1.lock(30, TimeUnit.SECONDS);
        lock2.lock(30, TimeUnit.SECONDS);
        RedissonObject redissonObject1 = (RedissonObject) (lock1);
        assertThat(mapCache.get(hashValue(redissonObject1, field1))).isNotBlank();
        assertThat("2".equals(mapCache.get(hashValue(redissonObject1, field1) + ":" + ((RedissonBaseLock) (lock1)).getLockName(threadId) + ":lock_count"))).isTrue();
        assertThat(mapCache.get(hashValue(redissonObject1, field2))).isNotBlank();
        assertThat("2".equals(mapCache.get(hashValue(redissonObject1, field2) + ":" + ((RedissonBaseLock) (lock1)).getLockName(threadId) + ":lock_count"))).isTrue();
        lock1.unlock();
        assertThat(mapCache.get(hashValue(redissonObject1, field1))).isNotBlank();
        assertThat("1".equals(mapCache.get(hashValue(redissonObject1, field1) + ":" + ((RedissonBaseLock) (lock1)).getLockName(threadId) + ":lock_count"))).isTrue();
        assertThat(mapCache.get(hashValue(redissonObject1, field2))).isNotBlank();
        assertThat("1".equals(mapCache.get(hashValue(redissonObject1, field2) + ":" + ((RedissonBaseLock) (lock1)).getLockName(threadId) + ":lock_count"))).isTrue();
        lock1.unlock();
        assertThat(mapCache.isExists()).isFalse();
    }

    private String hashValue(RedissonObject redissonObject,Object key) {
        ByteBuf objectState = redissonObject.encode(key);
        try {
            return Hash.hash128toBase64(objectState);
        } finally {
            objectState.release();
        }
    }
    @Test
    public void testForceUnLock(){
        String group = "class:1000";
        String field1 = "student:001";
        String field2 = "student:002";
        RMap<String, String> mapCache = redisson.getMap(group, StringCodec.INSTANCE);
        mapCache.delete();
        RLock lock = redisson.getMultiLock(group, Arrays.asList(field1, field2));
        lock.lock(30, TimeUnit.SECONDS);
        lock.forceUnlock();
        assertThat(mapCache.isExists()).isFalse();
    }
    @Test
    public void testForceUnlockResult() throws Exception {
        ExecutorService holder = Executors.newSingleThreadExecutor();
        try {
            RLock lock = redisson.getMultiLock("class:1000", Arrays.asList("student:001", "student:002"));
            // nobody holds it, and the group does not exist
            assertThat(lock.forceUnlock()).isFalse();

            holder.submit(() -> lock.lock()).get(5, TimeUnit.SECONDS);
            assertThat(lock.forceUnlock()).isTrue();
            assertThat(lock.isLocked()).isFalse();
            assertThat(redisson.getKeys().countExists("class:1000")).isZero();

            // one of the two members is held, in a group that holds another lock
            RLock one = redisson.getMultiLock("class:1000", Arrays.asList("student:002"));
            RLock other = redisson.getMultiLock("class:1000", Arrays.asList("student:003"));
            holder.submit(() -> {
                one.lock();
                other.lock();
            }).get(5, TimeUnit.SECONDS);
            assertThat(lock.forceUnlock()).isTrue();
            assertThat(one.isLocked()).isFalse();
            assertThat(other.isLocked()).isTrue();
            // nobody holds its members now, in a group that exists
            assertThat(lock.forceUnlock()).isFalse();
            assertThat(other.isLocked()).isTrue();

            // a lock whose lease ran out is not locked
            one.lock(200, TimeUnit.MILLISECONDS);
            Thread.sleep(400);
            assertThat(one.forceUnlock()).isFalse();

            assertThat(other.forceUnlock()).isTrue();
        } finally {
            holder.shutdownNow();
        }
    }

    @Test
    public void testRenewExpiration() throws InterruptedException {
        String group = "class:1000";
        String field1 = "student:001";
        String field2 = "student:002";
        RMap<String, String> mapCache = redisson.getMap(group, StringCodec.INSTANCE);
        mapCache.delete();

        RLock lock = redisson.getMultiLock(group, Arrays.asList(field1, field2));
        String lockName = ((RedissonFasterMultiLock) lock).getLockName(Thread.currentThread().getId());
        lock.lock();
        RedissonObject redissonObject = (RedissonObject) (lock);
        long fieldExpireTime1 = Long.parseLong(mapCache.get(hashValue(redissonObject, field1) + ":" + lockName + ":expire_time"));
        long fieldExpireTime2 = Long.parseLong(mapCache.get(hashValue(redissonObject, field2) + ":" + lockName + ":expire_time"));
        Thread.sleep(Duration.ofSeconds(17));
        long fieldExpireTime11 = Long.parseLong(mapCache.get(hashValue(redissonObject, field1) + ":" + lockName + ":expire_time"));
        long fieldExpireTime22 = Long.parseLong(mapCache.get(hashValue(redissonObject, field2) + ":" + lockName + ":expire_time"));

        assertThat(fieldExpireTime11 > fieldExpireTime1).isTrue();
        assertThat(fieldExpireTime22 > fieldExpireTime2).isTrue();

        lock.unlock();
    }

    @Test
    public void testTryLock() throws ExecutionException, InterruptedException {
        String group = "class:1000";
        String field1 = "student:001";
        String field2 = "student:002";
        RMap<String, String> mapCache = redisson.getMap(group, StringCodec.INSTANCE);
        mapCache.delete();
        RLock lock = redisson.getMultiLock(group, Arrays.asList(field1, field2));
        boolean result = lock.tryLock();
        assertThat(result).isTrue();
        result  = lock.tryLockAsync(999).get();
        assertThat(result).isFalse();
        lock.unlock();
    }


    @Test
    public void testTryLockWait() throws InterruptedException, ExecutionException {
        String group = "class:1000";
        String field1 = "student:001";
        String field2 = "student:002";
        RMap<String, String> mapCache = redisson.getMap(group, StringCodec.INSTANCE);
        mapCache.delete();
        RLock lock1 = redisson.getMultiLock(group, Arrays.asList(field1, field2));
        lock1.lock(2, TimeUnit.SECONDS);
        long startTime = System.currentTimeMillis();
        RLock lock2 = redisson.getMultiLock(group, Arrays.asList(field1, field2));
        boolean result = lock2.tryLockAsync(3, 5, TimeUnit.SECONDS, 999).get();
        long endTime = System.currentTimeMillis();
        assertThat(result).isTrue();
        assertThat((endTime - startTime) > 2 * 1000).isTrue();
        lock2.unlockAsync(999).get();
    }

    // Short enough to run out inside a test: a lock taken without a lease is still held a few
    // timeouts later only if the watchdog renews it.
    private static final long SHORT_WATCHDOG_TIMEOUT = 2000;

    private RedissonClient createInstanceWithShortWatchdog() {
        Config config = createConfig();
        config.setLockWatchdogTimeout(SHORT_WATCHDOG_TIMEOUT);
        return Redisson.create(config);
    }

    @Test
    public void testLockAsyncWithoutLease() throws Exception {
        RedissonClient r = createInstanceWithShortWatchdog();
        try {
            RLock lock = r.getMultiLock("class:1000", Arrays.asList("student:001", "student:002"));
            lock.lockAsync(999).get(5, TimeUnit.SECONDS);

            Thread.sleep(SHORT_WATCHDOG_TIMEOUT * 2);
            assertThat(lock.isHeldByThread(999)).isTrue();

            lock.unlockAsync(999).get(5, TimeUnit.SECONDS);
            assertThat(lock.isLocked()).isFalse();
        } finally {
            r.shutdown();
        }
    }

    @Test
    public void testLockAsyncWithoutLeaseWaits() throws Exception {
        RedissonClient r = createInstanceWithShortWatchdog();
        try {
            RLock lock = r.getMultiLock("class:1000", Arrays.asList("student:001", "student:002"));
            assertThat(lock.tryLockAsync(1).get(5, TimeUnit.SECONDS)).isTrue();

            RFuture<Void> waiting = lock.lockAsync(999);
            Thread.sleep(500);
            assertThat(waiting.isDone()).isFalse();
            lock.unlockAsync(1).get(5, TimeUnit.SECONDS);
            waiting.get(5, TimeUnit.SECONDS);

            Thread.sleep(SHORT_WATCHDOG_TIMEOUT * 2);
            assertThat(lock.isHeldByThread(999)).isTrue();

            lock.unlockAsync(999).get(5, TimeUnit.SECONDS);
            assertThat(lock.isLocked()).isFalse();
        } finally {
            r.shutdown();
        }
    }

    @Test
    public void testTryLockAsyncWithoutLeaseWaits() throws Exception {
        RedissonClient r = createInstanceWithShortWatchdog();
        try {
            RLock lock = r.getMultiLock("class:1000", Arrays.asList("student:001", "student:002"));
            assertThat(lock.tryLockAsync(1).get(5, TimeUnit.SECONDS)).isTrue();

            // -1 is the lease time tryLockAsync(waitTime, unit) passes
            RFuture<Boolean> waiting = lock.tryLockAsync(5, -1, TimeUnit.SECONDS, 999);
            Thread.sleep(500);
            assertThat(waiting.isDone()).isFalse();
            lock.unlockAsync(1).get(5, TimeUnit.SECONDS);
            assertThat(waiting.get(5, TimeUnit.SECONDS)).isTrue();

            // the caller was told it has the lock: it has it now, and the watchdog keeps it
            assertThat(lock.isHeldByThread(999)).isTrue();
            assertThat(lock.tryLockAsync(1).get(5, TimeUnit.SECONDS)).isFalse();
            Thread.sleep(SHORT_WATCHDOG_TIMEOUT * 2);
            assertThat(lock.isHeldByThread(999)).isTrue();

            lock.unlockAsync(999).get(5, TimeUnit.SECONDS);
            assertThat(lock.isLocked()).isFalse();
        } finally {
            r.shutdown();
        }
    }

    @Test
    public void testLockWithoutLeaseAfterLockWithLease() throws InterruptedException {
        RLock lock = redisson.getMultiLock("class:1000", Arrays.asList("student:001", "student:002"));
        lock.lock(1, TimeUnit.SECONDS);
        lock.unlock();

        // The same instance again, now for the watchdog to keep. The lease of the acquire before
        // must not come back as the time this one lasts: it is shorter than the wait for the
        // first renewal, so the lock would be free in between.
        lock.lock();
        Thread.sleep(1500);
        assertThat(lock.isHeldByCurrentThread()).isTrue();

        lock.unlock();
        assertThat(lock.isLocked()).isFalse();
    }

    @Test
    public void testLeaseIsKeptAfterReentrantUnlock() throws InterruptedException {
        RLock lock = redisson.getMultiLock("class:1000", Arrays.asList("student:001", "student:002"));
        lock.lock(1, TimeUnit.SECONDS);
        lock.lock(1, TimeUnit.SECONDS);
        lock.lock(1, TimeUnit.SECONDS);
        lock.unlock();
        // The thread still holds the lock, with its lease. An unlock that leaves the lock held
        // gives it the lease again, counted from now, and must not give it the watchdog timeout.
        lock.unlock();

        Thread.sleep(2000);
        assertThat(lock.isLocked()).isFalse();
    }

    @Test
    public void testLeaseIsKeptAfterReentrantUnlockAsync() throws Exception {
        RLock lock = redisson.getMultiLock("class:1000", Arrays.asList("student:001", "student:002"));
        lock.lockAsync(1, TimeUnit.SECONDS, 999).get(5, TimeUnit.SECONDS);
        lock.lockAsync(1, TimeUnit.SECONDS, 999).get(5, TimeUnit.SECONDS);
        // An async acquire records its lease as well, so this unlock gives the hold that is left
        // that lease and not the watchdog timeout.
        lock.unlockAsync(999).get(5, TimeUnit.SECONDS);

        Thread.sleep(2000);
        assertThat(lock.isLocked()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void testLockTakenAsLeaseOfOtherThreadRunsOut(boolean withWaitTime) throws Exception {
        ExecutorService holder = Executors.newSingleThreadExecutor();
        try {
            for (int i = 0; i < 30; i++) {
                String group = "class:" + i;
                RLock other = redisson.getMultiLock(group, Arrays.asList("student:001", "student:002"));
                RLock lock = redisson.getMultiLock(group, Arrays.asList("student:001", "student:002"));
                holder.submit(() -> other.lock(40, TimeUnit.MILLISECONDS)).get(5, TimeUnit.SECONDS);

                // Asked again without a pause, so that the lock is often taken in the last
                // millisecond of the key: the lease of the holder is over, the key still exists
                // and has no time left.
                long deadline = System.currentTimeMillis() + 5000;
                boolean acquired = false;
                while (!acquired) {
                    assertThat(System.currentTimeMillis()).isLessThan(deadline);
                    if (withWaitTime) {
                        // the script that lock() and a tryLock with a wait time use
                        acquired = lock.tryLock(0, TimeUnit.MILLISECONDS);
                    } else {
                        acquired = lock.tryLock();
                    }
                }
                // the key got the time of the lock taken now and does not expire under it
                assertThat(redisson.getKeys().remainTimeToLive(group)).isPositive();

                lock.unlock();
                assertThat(lock.isLocked()).isFalse();
            }
        } finally {
            holder.shutdownNow();
        }
    }

    @Test
    public void testLockAfterLeaseRanOutIsReleasedByUnlock() throws InterruptedException {
        // another multilock of the group keeps the key, and with it what a hold leaves in it
        RLock keeper = redisson.getMultiLock("class:1000", Arrays.asList("student:003"));
        keeper.lock();
        RLock lock = redisson.getMultiLock("class:1000", Arrays.asList("student:001", "student:002"));
        lock.lock(300, TimeUnit.MILLISECONDS);
        Thread.sleep(600);
        assertThat(lock.isLocked()).isFalse();

        // The hold with the lease is over and was never unlocked. This one is the only hold of
        // the thread, so its unlock releases the lock.
        lock.lock();
        lock.unlock();
        assertThat(lock.isLocked()).isFalse();

        keeper.unlock();
    }

    @Test
    public void testTryLockAfterLeaseRanOutIsReleasedByUnlock() throws InterruptedException {
        RLock keeper = redisson.getMultiLock("class:1000", Arrays.asList("student:003"));
        keeper.lock();
        RLock lock = redisson.getMultiLock("class:1000", Arrays.asList("student:001", "student:002"));
        lock.lock(300, TimeUnit.MILLISECONDS);
        Thread.sleep(600);
        assertThat(lock.isLocked()).isFalse();

        assertThat(lock.tryLock()).isTrue();
        lock.unlock();
        assertThat(lock.isLocked()).isFalse();

        keeper.unlock();
    }

    // true if another thread can take the members now
    private boolean isFreeForOtherThread(RedissonClient r, String group, String... members) throws Exception {
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            return other.submit(() -> {
                RLock lock = r.getMultiLock(group, Arrays.<Object>asList(members));
                boolean acquired = lock.tryLock();
                if (acquired) {
                    lock.unlock();
                }
                return acquired;
            }).get(5, TimeUnit.SECONDS);
        } finally {
            other.shutdownNow();
        }
    }

    @Test
    public void testEveryHolderOfGroupIsRenewed() throws Exception {
        RedissonClient r = createInstanceWithShortWatchdog();
        ExecutorService holder = Executors.newSingleThreadExecutor();
        try {
            // two threads hold different members of one group, both without a lease
            RLock first = r.getMultiLock("class:1000", Arrays.asList("student:001", "student:002"));
            RLock second = r.getMultiLock("class:1000", Arrays.asList("student:003", "student:004"));
            holder.submit(() -> first.lock()).get(5, TimeUnit.SECONDS);
            second.lock();

            Thread.sleep(SHORT_WATCHDOG_TIMEOUT * 2);
            assertThat(isFreeForOtherThread(r, "class:1000", "student:001", "student:002")).isFalse();
            assertThat(isFreeForOtherThread(r, "class:1000", "student:003", "student:004")).isFalse();

            second.unlock();
            holder.submit(() -> first.unlock()).get(5, TimeUnit.SECONDS);
            assertThat(first.isLocked()).isFalse();
            assertThat(second.isLocked()).isFalse();
        } finally {
            holder.shutdownNow();
            r.shutdown();
        }
    }

    @Test
    public void testEveryLockOfThreadInGroupIsRenewed() throws Exception {
        RedissonClient r = createInstanceWithShortWatchdog();
        try {
            RLock first = r.getMultiLock("class:1000", Arrays.asList("student:001", "student:002"));
            RLock second = r.getMultiLock("class:1000", Arrays.asList("student:003", "student:004"));
            first.lock();
            second.lock();
            Thread.sleep(SHORT_WATCHDOG_TIMEOUT * 2);
            assertThat(isFreeForOtherThread(r, "class:1000", "student:001", "student:002")).isFalse();
            assertThat(isFreeForOtherThread(r, "class:1000", "student:003", "student:004")).isFalse();

            // the unlock of one lock takes its own hold out of the renewal, not the hold taken last
            first.unlock();
            Thread.sleep(SHORT_WATCHDOG_TIMEOUT * 2);
            assertThat(isFreeForOtherThread(r, "class:1000", "student:001", "student:002")).isTrue();
            assertThat(isFreeForOtherThread(r, "class:1000", "student:003", "student:004")).isFalse();

            second.unlock();
            assertThat(second.isLocked()).isFalse();
        } finally {
            r.shutdown();
        }
    }

    @Test
    public void testEveryHoldIsRenewedWithSmallBatchSize() throws Exception {
        Config config = createConfig();
        config.setLockWatchdogTimeout(SHORT_WATCHDOG_TIMEOUT);
        // five holds of one group, two per renewal script
        config.setLockWatchdogBatchSize(2);
        RedissonClient r = Redisson.create(config);
        try {
            RLock[] locks = new RLock[5];
            for (int i = 0; i < locks.length; i++) {
                locks[i] = r.getMultiLock("class:1000", Arrays.asList("student:00" + i));
                locks[i].lock();
            }

            Thread.sleep(SHORT_WATCHDOG_TIMEOUT * 2);
            for (int i = 0; i < locks.length; i++) {
                assertThat(isFreeForOtherThread(r, "class:1000", "student:00" + i)).isFalse();
            }

            for (RLock lock : locks) {
                lock.unlock();
            }
            assertThat(r.getKeys().countExists("class:1000")).isZero();
        } finally {
            r.shutdown();
        }
    }

    @Test
    public void testRenewalStopsForLockThatIsGone() throws Exception {
        RedissonClient r = createInstanceWithShortWatchdog();
        try {
            RLock gone = r.getMultiLock("class:1000", Arrays.asList("student:001", "student:002"));
            RLock kept = r.getMultiLock("class:1000", Arrays.asList("student:003", "student:004"));
            gone.lock();
            kept.lock();

            // released by another client: this one still has the lock in its renewal
            redisson.getMultiLock("class:1000", Arrays.asList("student:001", "student:002")).forceUnlock();

            Thread.sleep(SHORT_WATCHDOG_TIMEOUT * 2);
            assertThat(gone.isLocked()).isFalse();
            assertThat(isFreeForOtherThread(r, "class:1000", "student:003", "student:004")).isFalse();
            // the renewal has put nothing back for the lock that is gone: what is left are
            // the holder, the expire time and the count of the two members of the other lock
            assertThat(redisson.getMap("class:1000", StringCodec.INSTANCE).size()).isEqualTo(6);

            kept.unlock();
            assertThat(redisson.getKeys().countExists("class:1000")).isZero();
        } finally {
            r.shutdown();
        }
    }

    @Test
    public void testForceUnlockLeavesOtherLocksOfGroupRenewed() throws Exception {
        RedissonClient r = createInstanceWithShortWatchdog();
        ExecutorService holder = Executors.newSingleThreadExecutor();
        try {
            RLock lock = r.getMultiLock("class:1000", Arrays.asList("student:001", "student:002"));
            RLock forced = r.getMultiLock("class:1000", Arrays.asList("student:003", "student:004"));
            lock.lock();
            holder.submit(() -> forced.lock()).get(5, TimeUnit.SECONDS);

            forced.forceUnlock();
            Thread.sleep(SHORT_WATCHDOG_TIMEOUT * 2);
            assertThat(isFreeForOtherThread(r, "class:1000", "student:003", "student:004")).isTrue();
            assertThat(isFreeForOtherThread(r, "class:1000", "student:001", "student:002")).isFalse();

            lock.unlock();
            assertThat(lock.isLocked()).isFalse();
        } finally {
            holder.shutdownNow();
            r.shutdown();
        }
    }

    @Test
    public void testLeaseInsideHoldWithoutLeaseIsKept() throws Exception {
        RedissonClient r = createInstanceWithShortWatchdog();
        try {
            RLock lock = r.getMultiLock("class:1000", Arrays.asList("student:001", "student:002"));
            lock.lock();
            // taken again for a lease, inside the hold the watchdog keeps
            lock.lock(200, TimeUnit.MILLISECONDS);
            lock.unlock();

            Thread.sleep(SHORT_WATCHDOG_TIMEOUT * 2);
            assertThat(lock.isHeldByCurrentThread()).isTrue();
            assertThat(isFreeForOtherThread(r, "class:1000", "student:001", "student:002")).isFalse();

            lock.lockAsync(200, TimeUnit.MILLISECONDS, Thread.currentThread().getId())
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            lock.unlock();

            Thread.sleep(SHORT_WATCHDOG_TIMEOUT * 2);
            assertThat(lock.isHeldByCurrentThread()).isTrue();
            assertThat(isFreeForOtherThread(r, "class:1000", "student:001", "student:002")).isFalse();

            lock.unlock();
            assertThat(lock.isLocked()).isFalse();
        } finally {
            r.shutdown();
        }
    }

    @Test
    public void testLeaseOfOtherLockOfGroupIsApplied() throws Exception {
        RedissonClient r = createInstanceWithShortWatchdog();
        try {
            RLock lock = r.getMultiLock("class:1000", Arrays.asList("student:001", "student:002"));
            RLock leased = r.getMultiLock("class:1000", Arrays.asList("student:003", "student:004"));
            lock.lock();
            // another lock of the group: not a hold inside the one the watchdog keeps
            leased.lock(300, TimeUnit.MILLISECONDS);

            Thread.sleep(SHORT_WATCHDOG_TIMEOUT * 2);
            assertThat(leased.isHeldByCurrentThread()).isFalse();
            assertThat(isFreeForOtherThread(r, "class:1000", "student:003", "student:004")).isTrue();
            assertThat(lock.isHeldByCurrentThread()).isTrue();

            lock.unlock();
            assertThat(lock.isLocked()).isFalse();
        } finally {
            r.shutdown();
        }
    }

    @Test
    public void testLeaseInsideHoldWithoutLeaseIsNotApplied() throws Exception {
        RedissonClient r = createInstanceWithShortWatchdog();
        try {
            RLock lock = r.getMultiLock("class:1000", Arrays.asList("student:001", "student:002"));
            lock.lock();
            lock.lock(60, TimeUnit.SECONDS);
            lock.unlock();

            // the hold that is left is the watchdog's: its timeout is on the group, not the lease
            Thread.sleep(SHORT_WATCHDOG_TIMEOUT * 2);
            assertThat(lock.isHeldByCurrentThread()).isTrue();
            assertThat(r.getKeys().remainTimeToLive("class:1000")).isBetween(1L, (long) SHORT_WATCHDOG_TIMEOUT);

            lock.unlock();
            assertThat(lock.isLocked()).isFalse();
        } finally {
            r.shutdown();
        }
    }

    @Test
    public void testIsHeldAndIsLockedByThread(){
        String group = "class:1000";
        String field1 = "student:001";
        String field2 = "student:002";
        RMap<String, String> mapCache = redisson.getMap(group, StringCodec.INSTANCE);
        mapCache.delete();
        RLock lock = redisson.getMultiLock(group, Arrays.asList(field1, field2));
        lock.lock();
        assertThat(lock.isHeldByCurrentThread()).isTrue();
        assertThat(lock.isLocked()).isTrue();
        lock.unlock();
        assertThat(lock.isHeldByCurrentThread()).isFalse();
        assertThat(lock.isLocked()).isFalse();
    }

    static class LockWithoutBoolean extends Thread {
        private CountDownLatch latch;
        private RedissonClient redisson;

        public LockWithoutBoolean(String name, CountDownLatch latch, RedissonClient redisson) {
            super(name);
            this.latch = latch;
            this.redisson = redisson;
        }

        public void run() {
            RLock lock = redisson.getMultiLock("batchLock:thread", Arrays.asList("test1", "test2"));
            lock.lock(3, TimeUnit.SECONDS);
            System.out.println(Thread.currentThread().getName() + " gets lock. and interrupt: " + Thread.currentThread().isInterrupted());
            try {
                TimeUnit.MINUTES.sleep(1);
            } catch (InterruptedException e) {
                latch.countDown();
                Thread.currentThread().interrupt();
            } finally {
                try {
                    lock.unlock();
                } finally {
                    latch.countDown();
                }
            }
            System.out.println(Thread.currentThread().getName() + " ends.");
        }
    }

    public static class LockThread implements Runnable {

        AtomicBoolean hasFails;
        RedissonClient redissonClient;
        String lockName;

        public LockThread(AtomicBoolean hasFails, RedissonClient redissonClient, String lockName) {
            this.hasFails = hasFails;
            this.redissonClient = redissonClient;
            this.lockName = lockName;
        }

        @Override
        public void run() {
            RLock lock = redissonClient.getMultiLock(lockName,Arrays.asList("test1","test2"));
            try {
                boolean bLocked = lock.tryLock(100, -1, TimeUnit.MILLISECONDS);
                if (bLocked) {
                    lock.unlock();
                } else {
                    hasFails.set(true);
                }
            } catch (Exception ex) {
                hasFails.set(true);
            }
        }
    }

    @Test
    public void testSubscriptionsPerConnection() throws InterruptedException {
        Config config = createConfig();
        config.useSingleServer()
                .setSubscriptionConnectionPoolSize(1)
                .setSubscriptionConnectionMinimumIdleSize(1)
                .setSubscriptionsPerConnection(1)
                .setAddress(redisson.getConfig().useSingleServer().getAddress());

        RedissonClient redisson  = Redisson.create(config);
        ExecutorService e = Executors.newFixedThreadPool(32);
        AtomicInteger errors = new AtomicInteger();
        AtomicInteger ops = new AtomicInteger();
        for (int i = 0; i < 5000; i++) {
            e.submit(() -> {
                try {
                    String lockKey = "lock-" + ThreadLocalRandom.current().nextInt(5);
                    RLock lock = redisson.getMultiLock(lockKey, Arrays.asList("test1","test2"));
                    lock.lock();
                    Thread.sleep(ThreadLocalRandom.current().nextInt(20));
                    lock.unlock();
                    ops.incrementAndGet();
                } catch (Exception exception) {
                    exception.printStackTrace();
                    if(exception instanceof RedisTimeoutException){
                        return;
                    }
                    errors.incrementAndGet();
                }
            });
        }

        e.shutdown();
        assertThat(e.awaitTermination(150, TimeUnit.SECONDS)).isTrue();
        assertThat(errors.get()).isZero();

        RedisClientConfig cc = new RedisClientConfig();
        cc.setAddress(redisson.getConfig().useSingleServer().getAddress());
        RedisClient c = RedisClient.create(cc);
        RedisConnection ccc = c.connect();
        List<String> channels = ccc.sync(RedisCommands.PUBSUB_CHANNELS);
        assertThat(channels).isEmpty();
        c.shutdown();
    }

    @Test
    public void testSinglePubSub() throws InterruptedException, ExecutionException {
        Config config = createConfig();
        config.useSingleServer()
                .setSubscriptionConnectionPoolSize(1)
                .setSubscriptionsPerConnection(1);
        ExecutorService executorService = Executors.newFixedThreadPool(4);
        RedissonClient redissonClient = Redisson.create(config);
        AtomicBoolean hasFails = new AtomicBoolean();

        for (int i = 0; i < 2; i++) {
            Future<?> f1 = executorService.submit(new LockThread(hasFails, redissonClient, "Lock1_" + i));
            Future<?> f2 = executorService.submit(new LockThread(hasFails, redissonClient, "Lock1_" + i));
            Future<?> f3 = executorService.submit(new LockThread(hasFails, redissonClient, "Lock2_" + i));
            Future<?> f4 = executorService.submit(new LockThread(hasFails, redissonClient, "Lock2_" + i));
            f1.get();
            f2.get();
            f3.get();
            f4.get();
        }

        assertThat(hasFails).isFalse();
        redissonClient.shutdown();
    }

    @Test
    public void testLockIsNotRenewedAfterInterruptedTryLock() throws InterruptedException {
        final CountDownLatch countDownLatch = new CountDownLatch(1);
        RLock lock = redisson.getMultiLock("batchLock:" + UUID.randomUUID(), Arrays.asList("test1", "test2"));
        assertThat(lock.isLocked()).isFalse();

        Thread thread = new Thread(() -> {
            countDownLatch.countDown();
            if (!lock.tryLock()) {
                return;
            }
            lock.unlock();
        });
        thread.start();
        countDownLatch.await();
        // let the tcp request be sent out
        TimeUnit.MILLISECONDS.sleep(5);
        thread.interrupt();
        TimeUnit.SECONDS.sleep(45);

        assertThat(lock.isLocked()).isFalse();
    }

    @Test
    public void testRedisFailed() {
        GenericContainer<?> redis = createContainer();
        redis.start();

        Config config = createConfig(redis);
        RedissonClient redisson = Redisson.create(config);

        Assertions.assertThrows(RedisException.class, () -> {

            RLock lock = redisson.getMultiLock("batchLock:" + UUID.randomUUID(), Arrays.asList("test1", "test2"));
            // kill RedisServer while main thread is sleeping.
            redis.stop();
            Thread.sleep(3000);
            lock.tryLock(5, 10, TimeUnit.SECONDS);
        });

        redisson.shutdown();
    }


    @Test
    public void testLockUnInterruptibly() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(2);
        Thread thread_1 = new LockWithoutBoolean("thread-1", latch, redisson);
        Thread thread_2 = new LockWithoutBoolean("thread-2", latch, redisson);
        thread_1.start();

        TimeUnit.SECONDS.sleep(1); // let thread-1 get the lock
        thread_2.start();
        TimeUnit.SECONDS.sleep(1); // let thread_2 waiting for the lock
        thread_2.interrupt(); // interrupte the thread-2
        boolean res = latch.await(2, TimeUnit.SECONDS);
        assertThat(res).isFalse();
        TimeUnit.SECONDS.sleep(1);// let thread_2 get lock and release channel

    }

    @Test
    public void testExpire() throws InterruptedException {
        RLock lock = redisson.getMultiLock("testExpire",Arrays.asList("test1","test2"));
        lock.lock(2, TimeUnit.SECONDS);

        final long startTime = System.currentTimeMillis();
        Thread t = new Thread() {
            public void run() {
                RLock lock1 = redisson.getMultiLock("testExpire",Arrays.asList("test1","test2"));
                lock1.lock();
                long spendTime = System.currentTimeMillis() - startTime;
                Assertions.assertTrue(spendTime < 2020);
                lock1.unlock();
            };
        };

        t.start();
        t.join();
        org.assertj.core.api.Assertions.setMaxStackTraceElementsDisplayed(50);
        assertThatThrownBy(() -> {
            lock.unlock();
        }).isInstanceOf(IllegalMonitorStateException.class);
    }

    @Test
    public void testInCluster() throws Exception {
        testInCluster(redisson -> {
            for (int i = 0; i < 3; i++) {
                RLock lock = redisson.getMultiLock("testInCluster",Arrays.asList("test1","test2"));
                lock.lock();
                assertThat(lock.isLocked()).isTrue();
                lock.unlock();
                assertThat(lock.isLocked()).isFalse();
            }
        });
    }


    @Test
    public void testAutoExpire() throws InterruptedException {
        final CountDownLatch latch = new CountDownLatch(1);

        RedissonClient r = createInstance();

        Thread t = new Thread() {
            @Override
            public void run() {
                RLock lock = r.getMultiLock("testAutoExpire",Arrays.asList("test1","test2"));
                lock.lock();
                latch.countDown();
                try {
                    Thread.sleep(15000);
                } catch (InterruptedException e) {
                    // TODO Auto-generated catch block
                    e.printStackTrace();
                }
            }
        };

        t.start();

        Assertions.assertTrue(latch.await(1, TimeUnit.SECONDS));
        RLock lock = redisson.getMultiLock("testAutoExpire",Arrays.asList("test1","test2"));
        t.join();
        r.shutdown();

        await().atMost(redisson.getConfig().getLockWatchdogTimeout(), TimeUnit.MILLISECONDS).until(() -> !lock.isLocked());
    }


    @Test
    public void testIsHeldByCurrentThreadOtherThread() throws InterruptedException {
        RLock lock = redisson.getMultiLock("testIsHeldByCurrentThreadOtherThread",Arrays.asList("test1","test2"));
        lock.lock();

        Thread t = new Thread() {
            public void run() {
                RLock lock = redisson.getMultiLock("testIsHeldByCurrentThreadOtherThread",Arrays.asList("test1","test2"));
                Assertions.assertFalse(lock.isHeldByCurrentThread());
            };
        };

        t.start();
        t.join();
        lock.unlock();

        Thread t2 = new Thread() {
            public void run() {
                RLock lock = redisson.getMultiLock("testIsHeldByCurrentThreadOtherThread",Arrays.asList("test1","test2"));
                Assertions.assertFalse(lock.isHeldByCurrentThread());
            };
        };

        t2.start();
        t2.join();
    }

    @Test
    public void testIsHeldByCurrentThread() {
        RLock lock = redisson.getMultiLock("testIsHeldByCurrentThread",Arrays.asList("test1","test2"));
        Assertions.assertFalse(lock.isHeldByCurrentThread());
        lock.lock();
        Assertions.assertTrue(lock.isHeldByCurrentThread());
        lock.unlock();
        Assertions.assertFalse(lock.isHeldByCurrentThread());
    }

    @Test
    public void testIsHeldByThreadChecksEveryMember() throws Exception {
        ExecutorService holder = Executors.newSingleThreadExecutor();
        try {
            // one member, held by another thread
            RLock lock = redisson.getMultiLock("class:1000", Arrays.asList("student:001"));
            long holderId = holder.submit(() -> {
                lock.lock();
                return Thread.currentThread().getId();
            }).get(5, TimeUnit.SECONDS);
            assertThat(lock.isHeldByThread(holderId)).isTrue();
            assertThat(lock.isHeldByCurrentThread()).isFalse();
            assertThat(lock.isHeldByThread(holderId + 1000)).isFalse();

            // three members, and this thread holds all but one of them, each one in turn
            List<Object> members = Arrays.asList("student:002", "student:003", "student:004");
            RLock all = redisson.getMultiLock("class:1000", members);
            for (Object missing : members) {
                List<Object> others = new ArrayList<>(members);
                others.remove(missing);
                RLock two = redisson.getMultiLock("class:1000", others);
                two.lock();
                assertThat(two.isHeldByCurrentThread()).isTrue();
                assertThat(all.isHeldByCurrentThread()).isFalse();
                two.unlock();
            }

            all.lock();
            assertThat(all.isHeldByCurrentThread()).isTrue();
            all.unlock();
        } finally {
            holder.shutdownNow();
        }
    }

    @Test
    public void testIsLockedOtherThread() throws InterruptedException {
        RLock lock = redisson.getMultiLock("testIsLockedOtherThread",Arrays.asList("test1","test2"));
        lock.lock();

        Thread t = new Thread() {
            public void run() {
                RLock lock = redisson.getMultiLock("testIsLockedOtherThread",Arrays.asList("test1","test2"));
                Assertions.assertTrue(lock.isLocked());
            };
        };

        t.start();
        t.join();
        lock.unlock();

        Thread t2 = new Thread() {
            public void run() {
                RLock lock = redisson.getLock("lock");
                Assertions.assertFalse(lock.isLocked());
            };
        };

        t2.start();
        t2.join();
    }

    @Test
    public void testIsLocked() {
        RLock lock = redisson.getMultiLock("testIsLocked",Arrays.asList("test1","test2"));
        Assertions.assertFalse(lock.isLocked());
        lock.lock();
        Assertions.assertTrue(lock.isLocked());
        lock.unlock();
        Assertions.assertFalse(lock.isLocked());
    }

    @Test
    public void testUnlockFail() {
        Assertions.assertThrows(IllegalMonitorStateException.class, () -> {
            RLock lock = redisson.getMultiLock("testUnlockFail",Arrays.asList("test1","test2"));
            Thread t = new Thread() {
                public void run() {
                    RLock lock = redisson.getMultiLock("testUnlockFail",Arrays.asList("test1","test2"));
                    lock.lock();

                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException e) {
                        // TODO Auto-generated catch block
                        e.printStackTrace();
                    }

                    lock.unlock();
                };
            };

            t.start();
            t.join(400);

            try {
                lock.unlock();
            } catch (IllegalMonitorStateException e) {
                t.join();
                throw e;
            }
        });
    }


    @Test
    public void testReentrancy() throws InterruptedException {
        Lock lock = redisson.getMultiLock("testUnlockFail",Arrays.asList("test1","test2"));
        Assertions.assertTrue(lock.tryLock());
        Assertions.assertTrue(lock.tryLock());
        lock.unlock();
        Thread thread1 = new Thread() {
            @Override
            public void run() {
                RLock lock1 = redisson.getMultiLock("testUnlockFail",Arrays.asList("test1","test2"));
                Assertions.assertFalse(lock1.tryLock());
            }
        };
        thread1.start();
        thread1.join();
        lock.unlock();
    }


    @Test
    public void testConcurrency_SingleInstance() throws InterruptedException {
        final AtomicInteger lockedCounter = new AtomicInteger();

        int iterations = 15;
        testSingleInstanceConcurrency(iterations, r -> {
            Lock lock = r.getMultiLock("testConcurrency_SingleInstance",Arrays.asList("test1","test2"));
            lock.lock();
            lockedCounter.incrementAndGet();
            lock.unlock();
        });

        Assertions.assertEquals(iterations, lockedCounter.get());
    }

    @Test
    public void testConcurrencyLoop_MultiInstance() throws InterruptedException {
        final int iterations = 100;
        final AtomicInteger lockedCounter = new AtomicInteger();

        testMultiInstanceConcurrency(16, r -> {
            for (int i = 0; i < iterations; i++) {
                r.getMultiLock("testConcurrencyLoop_MultiInstance",Arrays.asList("test1","test2")).lock();
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    e.printStackTrace();
                }
                lockedCounter.incrementAndGet();
                r.getMultiLock("testConcurrencyLoop_MultiInstance",Arrays.asList("test1","test2")).unlock();
            }
        });

        Assertions.assertEquals(16 * iterations, lockedCounter.get());
    }

    @Test
    public void testConcurrency_MultiInstance() throws InterruptedException {
        int iterations = 100;
        final AtomicInteger lockedCounter = new AtomicInteger();

        testMultiInstanceConcurrency(iterations, r -> {
            Lock lock = r.getMultiLock("testConcurrency_MultiInstance2",Arrays.asList("test1","test2"));
            lock.lock();
            lockedCounter.incrementAndGet();
            lock.unlock();
        });

        Assertions.assertEquals(iterations, lockedCounter.get());
    }

    @Test
    public void testCancelledTryLockAsyncPassesTheUnlockMessageOn() throws Exception {
        RLock lock = redisson.getMultiLock("class:1000", Arrays.asList("student:001", "student:002"));
        assertThat(lock.tryLockAsync(0, -1, TimeUnit.MILLISECONDS, 1001L).get()).isTrue();

        RFuture<Boolean> waiter1 = lock.tryLockAsync(10, 30, TimeUnit.SECONDS, 1002L);
        Thread.sleep(300);
        RFuture<Boolean> waiter2 = lock.tryLockAsync(10, 30, TimeUnit.SECONDS, 1003L);
        Thread.sleep(300);

        waiter1.cancel(false);
        lock.unlockAsync(1001L).get();

        assertThat(waiter2.toCompletableFuture().get(3, TimeUnit.SECONDS)).isTrue();
        lock.unlockAsync(1003L).get();
    }

    @Test
    public void testTryLockAsyncWaitTimeEndsDuringSubscribe() throws Exception {
        RLock lock = redisson.getMultiLock("class:1000", Arrays.asList("student:001", "student:002"));
        assertThat(lock.tryLockAsync(0, -1, TimeUnit.MILLISECONDS, 1001L).get()).isTrue();

        CompletableFuture<RedissonLockEntry> subscription = new CompletableFuture<>();
        new MockUp<LockPubSub>() {
            @Mock
            public CompletableFuture<RedissonLockEntry> subscribe(String entryName, String channelName) {
                return subscription;
            }
        };
        RFuture<Boolean> waiter = lock.tryLockAsync(300, -1, TimeUnit.MILLISECONDS, 1002L);

        assertThat(waiter.toCompletableFuture().get(3, TimeUnit.SECONDS)).isFalse();
        await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> assertThat(subscription).isCancelled());
        lock.unlockAsync(1001L).get();
    }




}
