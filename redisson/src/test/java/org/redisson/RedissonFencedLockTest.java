package org.redisson;

import org.junit.jupiter.api.Test;
import org.redisson.api.RFencedLock;
import org.redisson.api.RFuture;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

public class RedissonFencedLockTest extends RedisDockerTest {

    @Test
    public void testTokenIncrease() {
        RFencedLock lock = redisson.getFencedLock("lock");
        Long token1 = lock.lockAndGetToken();
        assertThat(token1).isEqualTo(1);
        lock.unlock();
        assertThat(token1).isEqualTo(1);

        Long token2 = lock.lockAndGetToken();
        assertThat(token2).isEqualTo(2);
        lock.unlock();

        lock.lock();
        assertThat(lock.getToken()).isEqualTo(3);
        lock.unlock();

        lock.lock(10, TimeUnit.SECONDS);
        assertThat(lock.getToken()).isEqualTo(4);
        lock.unlock();

        Long token4 = lock.tryLockAndGetToken();
        assertThat(token4).isEqualTo(5);
    }

    @Test
    public void testCancelledTryLockAndGetTokenAsyncPassesTheUnlockMessageOn() throws Exception {
        RFencedLock lock = redisson.getFencedLock("lock");
        ExecutorService holder = Executors.newSingleThreadExecutor();
        ExecutorService executor1 = Executors.newSingleThreadExecutor();
        ExecutorService executor2 = Executors.newSingleThreadExecutor();
        try {
            holder.submit(() -> lock.lock()).get();

            RFuture<Long> waiter1 = executor1.submit(
                    () -> lock.tryLockAndGetTokenAsync(10, -1, TimeUnit.SECONDS)).get();
            Thread.sleep(300);
            RFuture<Long> waiter2 = executor2.submit(
                    () -> lock.tryLockAndGetTokenAsync(10, -1, TimeUnit.SECONDS)).get();
            Thread.sleep(300);

            waiter1.cancel(false);
            holder.submit(() -> lock.unlock()).get();

            assertThat(waiter2.toCompletableFuture().get(3, TimeUnit.SECONDS)).isNotNull();
            executor2.submit(() -> lock.unlock()).get();
        } finally {
            holder.shutdownNow();
            executor1.shutdownNow();
            executor2.shutdownNow();
        }
    }

    @Test
    public void testLockAndGetTokenWithLeaseTime() throws InterruptedException {
        RFencedLock lock = redisson.getFencedLock("lock");
        Long token = lock.lockAndGetToken(1, TimeUnit.SECONDS);
        assertThat(token).isEqualTo(1);
        // taken for the lease, and not for the watchdog timeout with a renewal
        assertThat(lock.remainTimeToLive()).isBetween(1L, 1000L);

        Thread.sleep(1500);
        assertThat(lock.isLocked()).isFalse();
    }

}
