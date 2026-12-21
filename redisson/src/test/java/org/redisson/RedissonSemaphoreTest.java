package org.redisson;

import mockit.Mock;
import mockit.MockUp;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.redisson.api.RFuture;
import org.redisson.api.RSemaphore;
import org.redisson.pubsub.SemaphorePubSub;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class RedissonSemaphoreTest extends BaseConcurrentTest {

    @Test
    public void testAcquireAfterAddPermits() throws InterruptedException {
        RSemaphore s = redisson.getSemaphore("test");

        CountDownLatch l = new CountDownLatch(1);
        Thread t1 = new Thread(() -> {
            s.addPermits(1);
            try {
                s.acquire(2);
                l.countDown();
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
        });

        t1.start();
        t1.join(1000);
        assertThat(l.await(1, TimeUnit.SECONDS)).isFalse();
        s.acquire();
        Thread.sleep(1000);
        s.release();
        assertThat(l.await(1, TimeUnit.SECONDS)).isFalse();
        s.addPermits(1);
        assertThat(l.await(1, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    public void testZero() throws InterruptedException {
        RSemaphore s = redisson.getSemaphore("test");
        assertThat(s.tryAcquire(0, Duration.ofMinutes(10))).isTrue();
        s.release(0);
        assertThat(s.availablePermits()).isZero();
    }
    
    @Test
    public void testAcquireWithoutSetPermits() throws InterruptedException {
        RSemaphore s = redisson.getSemaphore("test");
        s.release();
        s.release();
        s.acquire(2);
    }
    
    @Test
    public void testTrySetPermits() throws InterruptedException {
        RSemaphore s = redisson.getSemaphore("test");
        assertThat(s.trySetPermits(10)).isTrue();
        assertThat(s.availablePermits()).isEqualTo(10);
        assertThat(s.trySetPermits(15)).isFalse();
        assertThat(s.availablePermits()).isEqualTo(10);
        s.delete();

        assertThat(s.isExists()).isFalse();
        assertThat(s.trySetPermits(1, Duration.ofSeconds(2))).isTrue();
        Thread.sleep(1000);
        assertThat(s.availablePermits()).isEqualTo(1);
        Thread.sleep(1000);
        assertThat(s.availablePermits()).isZero();
        assertThat(s.isExists()).isFalse();
    }

    @Test
    public void testAddPermits() throws InterruptedException {
        RSemaphore s = redisson.getSemaphore("test");
        s.trySetPermits(10);

        s.acquire(10);
        assertThat(s.availablePermits()).isEqualTo(0);
        s.addPermits(4);
        assertThat(s.availablePermits()).isEqualTo(4);
        s.release(10);
        assertThat(s.availablePermits()).isEqualTo(14);
        s.acquire(5);
        assertThat(s.availablePermits()).isEqualTo(9);
    }

    @Test
    public void testReducePermits() throws InterruptedException {
        RSemaphore s = redisson.getSemaphore("test2");
        s.trySetPermits(10);
        
        s.acquire(10);
        s.addPermits(-5);
        assertThat(s.availablePermits()).isEqualTo(-5);
        s.release(10);
        assertThat(s.availablePermits()).isEqualTo(5);
        s.acquire(5);
        assertThat(s.availablePermits()).isEqualTo(0);
    }
    
    @Test
    public void testBlockingAcquire() throws InterruptedException {
        RSemaphore s = redisson.getSemaphore("test");
        s.trySetPermits(1);
        s.acquire();

        Thread t = new Thread() {
            @Override
            public void run() {
                RSemaphore s = redisson.getSemaphore("test");
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    // TODO Auto-generated catch block
                    e.printStackTrace();
                }
                s.release();
            }
        };

        t.start();

        assertThat(s.availablePermits()).isEqualTo(0);
        s.acquire();
        assertThat(s.tryAcquire()).isFalse();
        assertThat(s.availablePermits()).isEqualTo(0);
    }

    @Test
    @Timeout(5)
    public void testBlockingNAcquire() throws InterruptedException {
        RSemaphore s = redisson.getSemaphore("test");
        s.trySetPermits(5);
        s.acquire(3);

        Thread t = new Thread() {
            @Override
            public void run() {
                RSemaphore s = redisson.getSemaphore("test");
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    // TODO Auto-generated catch block
                    e.printStackTrace();
                }
                s.release();
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    // TODO Auto-generated catch block
                    e.printStackTrace();
                }
                s.release();
            }
        };

        assertThat(s.availablePermits()).isEqualTo(2);
        t.start();

        s.acquire(4);
        assertThat(s.availablePermits()).isEqualTo(0);
    }

    @Test
    public void testTryNAcquire() throws InterruptedException {
        RSemaphore s = redisson.getSemaphore("test");
        s.trySetPermits(5);
        assertThat(s.tryAcquire(3)).isTrue();

        Thread t = new Thread() {
            @Override
            public void run() {
                RSemaphore s = redisson.getSemaphore("test");
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    // TODO Auto-generated catch block
                    e.printStackTrace();
                }
                s.release();
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    // TODO Auto-generated catch block
                    e.printStackTrace();
                }
                s.release();
            }
        };

        assertThat(s.tryAcquire(4)).isFalse();

        t.start();
        t.join(1);

        Awaitility.await().between(Duration.ofMillis(900), Duration.ofMillis(1200)).untilAsserted(() -> {
            assertThat(s.tryAcquire(4, Duration.ofSeconds(2))).isTrue();
        });

        assertThat(s.availablePermits()).isEqualTo(0);
    }

    @Test
    public void testReleaseWithoutPermits() {
        RSemaphore s = redisson.getSemaphore("test");
        s.release();

        assertThat(s.availablePermits()).isEqualTo(1);
    }

    @Test
    public void testDrainPermits() throws InterruptedException {
        RSemaphore s = redisson.getSemaphore("test");
        assertThat(s.drainPermits()).isZero();

        s.trySetPermits(10);
        s.acquire(3);

        assertThat(s.drainPermits()).isEqualTo(7);
        assertThat(s.availablePermits()).isEqualTo(0);
    }

    @Test
    public void testReleaseAcquire() throws InterruptedException {
        RSemaphore s = redisson.getSemaphore("test");
        s.trySetPermits(10);
        s.acquire();
        assertThat(s.availablePermits()).isEqualTo(9);
        s.release();
        assertThat(s.availablePermits()).isEqualTo(10);
        s.acquire(5);
        assertThat(s.availablePermits()).isEqualTo(5);
        s.release(5);
        assertThat(s.availablePermits()).isEqualTo(10);
    }

    @Test
    public void testReleaseIfExists() throws InterruptedException {
        RSemaphore s = redisson.getSemaphore("test");
        s.trySetPermits(10);
        s.acquire();
        assertThat(s.availablePermits()).isEqualTo(9);
        assertThat(s.releaseIfExists(1)).isTrue();
        assertThat(s.availablePermits()).isEqualTo(10);

        RSemaphore s1 = redisson.getSemaphore("test2");
        assertThat(s1.releaseIfExists(1)).isFalse();
    }


    @Test
    public void testConcurrency_SingleInstance() throws InterruptedException {
        final AtomicInteger lockedCounter = new AtomicInteger();

        RSemaphore s = redisson.getSemaphore("test");
        s.trySetPermits(1);

        int iterations = 15;
        testSingleInstanceConcurrency(iterations, r -> {
            RSemaphore s1 = r.getSemaphore("test");
            try {
                s1.acquire();
            }catch (InterruptedException e) {
                // TODO Auto-generated catch block
                e.printStackTrace();
            }
            int value = lockedCounter.get();
            lockedCounter.set(value + 1);
            s1.release();
        });

        assertThat(lockedCounter.get()).isEqualTo(iterations);
    }

    @Test
    public void testConcurrencyLoopMax_MultiInstance() throws InterruptedException {
        final int iterations = 10;
        final AtomicInteger lockedCounter = new AtomicInteger();

        RSemaphore s = redisson.getSemaphore("test");
        s.trySetPermits(Integer.MAX_VALUE);

        testMultiInstanceConcurrency(4, r -> {
            for (int i = 0; i < iterations; i++) {
                int v = Integer.MAX_VALUE;
                if (ThreadLocalRandom.current().nextBoolean()) {
                    v = 1;
                }
                try {
                    r.getSemaphore("test").acquire(v);
                }catch (InterruptedException e1) {
                    // TODO Auto-generated catch block
                    e1.printStackTrace();
                }
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    e.printStackTrace();
                }
                lockedCounter.incrementAndGet();
                r.getSemaphore("test").release(v);
            }
        });

        assertThat(lockedCounter.get()).isEqualTo(4 * iterations);
    }

    @Test
    public void testConcurrencyLoop_MultiInstance() throws InterruptedException {
        final int iterations = 100;
        final AtomicInteger lockedCounter = new AtomicInteger();

        RSemaphore s = redisson.getSemaphore("test");
        s.trySetPermits(1);

        testMultiInstanceConcurrency(16, r -> {
            for (int i = 0; i < iterations; i++) {
                try {
                    r.getSemaphore("test").acquire();
                }catch (InterruptedException e1) {
                    // TODO Auto-generated catch block
                    e1.printStackTrace();
                }
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    e.printStackTrace();
                }
                int value = lockedCounter.get();
                lockedCounter.set(value + 1);
                r.getSemaphore("test").release();
            }
        });

        assertThat(lockedCounter.get()).isEqualTo(16 * iterations);
    }

    @Test
    public void testConcurrency_MultiInstance_1_permits() throws InterruptedException {
        int iterations = 30;
        final AtomicInteger lockedCounter = new AtomicInteger();

        RSemaphore s = redisson.getSemaphore("test");
        s.trySetPermits(1);

        testMultiInstanceConcurrency(iterations, r -> {
            RSemaphore s1 = r.getSemaphore("test");
            try {
                s1.acquire();
            }catch (InterruptedException e) {
                // TODO Auto-generated catch block
                e.printStackTrace();
            }
            int value = lockedCounter.get();
            lockedCounter.set(value + 1);
            s1.release();
        });

        assertThat(lockedCounter.get()).isEqualTo(iterations);
    }

    @Test
    public void testTrySetPermitsWithTTLRejectsInvalidDuration() {
        RSemaphore semaphore = redisson.getSemaphore("testTrySetPermitsWithTTLRejectsInvalidDuration");

        // Zero duration
        assertThatThrownBy(() -> semaphore.trySetPermits(10, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("timeToLive must be at least 1 ms");

        // Negative duration
        assertThatThrownBy(() -> semaphore.trySetPermits(10, Duration.ofMillis(-100)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("timeToLive must be at least 1 ms");

        // Positive but below 1 ms: toMillis() truncates to 0, which would be sent as 'PX 0'
        assertThatThrownBy(() -> semaphore.trySetPermits(10, Duration.ofNanos(500_000)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("timeToLive must be at least 1 ms");

        assertThat(semaphore.isExists()).isFalse();

        // Smallest valid value is still accepted
        assertThat(semaphore.trySetPermits(10, Duration.ofMillis(1))).isTrue();
    }

    @Test
    public void testCancelledTryAcquireAsyncPassesTheReleaseMessageOn() throws Exception {
        RSemaphore s = redisson.getSemaphore("test");
        s.trySetPermits(1);
        s.acquire();

        RFuture<Boolean> waiter1 = s.tryAcquireAsync(1, 10, TimeUnit.SECONDS);
        Thread.sleep(300);
        RFuture<Boolean> waiter2 = s.tryAcquireAsync(1, 10, TimeUnit.SECONDS);
        Thread.sleep(300);

        waiter1.cancel(false);
        s.release();

        assertThat(waiter2.toCompletableFuture().get(3, TimeUnit.SECONDS)).isTrue();
        s.release();
    }

    @Test
    public void testCancelledAcquireAsyncPassesTheReleaseMessageOn() throws Exception {
        RSemaphore s = redisson.getSemaphore("test");
        s.trySetPermits(1);
        s.acquire();

        RFuture<Void> waiter1 = s.acquireAsync(1);
        Thread.sleep(300);
        RFuture<Void> waiter2 = s.acquireAsync(1);
        Thread.sleep(300);

        waiter1.cancel(false);
        s.release();

        waiter2.toCompletableFuture().get(3, TimeUnit.SECONDS);
        s.release();
    }

    @Test
    public void testReleaseOfTwoPermitsWakesTwoAsyncWaiters() throws Exception {
        RSemaphore s = redisson.getSemaphore("test");
        s.trySetPermits(2);
        s.acquire(2);

        RFuture<Void> waiter1 = s.acquireAsync(1);
        RFuture<Void> waiter2 = s.acquireAsync(1);
        Thread.sleep(300);

        s.release(2);

        try {
            waiter1.toCompletableFuture().get(3, TimeUnit.SECONDS);
            waiter2.toCompletableFuture().get(3, TimeUnit.SECONDS);
        } finally {
            // a waiter that was not woken would take a permit of a later test
            waiter1.cancel(false);
            waiter2.cancel(false);
        }
        s.release(2);
    }

    @Test
    public void testAddPermitsWakesAnAsyncWaiterForEachPermit() throws Exception {
        RSemaphore s = redisson.getSemaphore("test");
        s.trySetPermits(0);

        RFuture<Boolean> waiter1 = s.tryAcquireAsync(1, 10, TimeUnit.SECONDS);
        RFuture<Boolean> waiter2 = s.tryAcquireAsync(1, 10, TimeUnit.SECONDS);
        RFuture<Boolean> waiter3 = s.tryAcquireAsync(1, 10, TimeUnit.SECONDS);
        Thread.sleep(300);

        s.addPermits(3);

        try {
            assertThat(waiter1.toCompletableFuture().get(3, TimeUnit.SECONDS)).isTrue();
            assertThat(waiter2.toCompletableFuture().get(3, TimeUnit.SECONDS)).isTrue();
            assertThat(waiter3.toCompletableFuture().get(3, TimeUnit.SECONDS)).isTrue();
        } finally {
            // a waiter that was not woken would take a permit of a later test
            waiter1.cancel(false);
            waiter2.cancel(false);
            waiter3.cancel(false);
        }
        s.release(3);
    }

    @Test
    public void testTryAcquireAsyncWaitTimeEndsDuringSubscribe() throws Exception {
        RSemaphore s = redisson.getSemaphore("test");
        s.trySetPermits(1);
        s.acquire();

        CompletableFuture<RedissonSemaphoreEntry> subscription = new CompletableFuture<>();
        new MockUp<SemaphorePubSub>() {
            @Mock
            public CompletableFuture<RedissonSemaphoreEntry> subscribe(String entryName, String channelName) {
                return subscription;
            }
        };
        RFuture<Boolean> waiter = s.tryAcquireAsync(1, 300, TimeUnit.MILLISECONDS);

        assertThat(waiter.toCompletableFuture().get(3, TimeUnit.SECONDS)).isFalse();
        Awaitility.await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> assertThat(subscription).isCancelled());
        s.release();
    }

    @Test
    public void testAsyncWaiterBehindOneThatWantsMoreGetsThePermit() throws Exception {
        RSemaphore s = redisson.getSemaphore("test");
        s.trySetPermits(0);

        RFuture<Void> waiter1 = s.acquireAsync(3);
        Thread.sleep(300);
        RFuture<Void> waiter2 = s.acquireAsync(1);
        Thread.sleep(300);

        // the message wakes waiter 1: one permit is not enough for it
        s.release();

        try {
            waiter2.toCompletableFuture().get(3, TimeUnit.SECONDS);
            assertThat(waiter1.toCompletableFuture()).isNotDone();
            assertThat(s.availablePermits()).isZero();
        } finally {
            // a waiter that was not woken would take a permit of a later test
            waiter1.cancel(false);
            waiter2.cancel(false);
        }
    }

    @Test
    public void testBlockedWaiterBehindOneThatWantsMoreGetsThePermit() throws Exception {
        RSemaphore s = redisson.getSemaphore("test");
        s.trySetPermits(0);

        AtomicBoolean acquired = new AtomicBoolean();
        Thread waiter1 = new Thread(() -> {
            try {
                s.acquire(3);
            } catch (InterruptedException e) {
                // the test ends the wait
            }
        });
        Thread waiter2 = new Thread(() -> {
            try {
                acquired.set(s.tryAcquire(1, 10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                // the test ends the wait
            }
        });
        waiter1.start();
        Thread.sleep(300);
        waiter2.start();
        Thread.sleep(300);

        // the message wakes waiter 1: one permit is not enough for it
        s.release();

        try {
            waiter2.join(3_000);
            assertThat(acquired).isTrue();
            assertThat(s.availablePermits()).isZero();
        } finally {
            // a waiter that was not woken would take a permit of a later test
            waiter1.interrupt();
            waiter2.interrupt();
            waiter1.join();
            waiter2.join();
        }
    }
}
