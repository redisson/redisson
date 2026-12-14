package org.redisson;

import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.redisson.config.Config;
import org.testcontainers.containers.GenericContainer;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

public class RedissonMultiLockTest extends RedisDockerTest {

    @Test
    void testLockUnlock() {
        RLock lock1 = redisson.getLock("lock1");
        RLock lock2 = redisson.getLock("lock2");
        RLock lock3 = redisson.getLock("lock3");

        RLock lock = redisson.getMultiLock(lock1, lock2, lock3);
        try {
            lock.lock(10, TimeUnit.SECONDS);
            assertThat(lock.isHeldByCurrentThread()).isTrue();
            assertThat(lock.isHeldByThread(Thread.currentThread().threadId())).isTrue();
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            lock.unlock();
        }
        assertThat(lock.isHeldByCurrentThread()).isFalse();
        assertThat(lock.isHeldByThread(Thread.currentThread().threadId())).isFalse();
    }

    @Test
    public void testLockLeaseTimeAfterRetry() throws InterruptedException {
        RLock lock1 = redisson.getLock("lock1");
        RLock lock2 = redisson.getLock("lock2");

        CountDownLatch locked = new CountDownLatch(1);
        Thread t = new Thread(() -> {
            lock1.lock(3, TimeUnit.SECONDS);
            locked.countDown();
        });
        t.start();
        locked.await();

        // lock1 is held for 3 seconds, so the first attempt fails and the lock is taken on a retry
        RLock lock = redisson.getMultiLock(lock1, lock2);
        lock.lock(2, TimeUnit.SECONDS);
        try {
            assertThat(lock1.remainTimeToLive()).isBetween(1L, 2000L);
            assertThat(lock2.remainTimeToLive()).isBetween(1L, 2000L);
        } finally {
            lock.unlock();
        }
    }

    @Test
    public void testWaitAndLeaseTimeouts() throws InterruptedException {
        RLock lock1 = redisson.getLock("lock1");
        RLock lock2 = redisson.getLock("lock2");
        RLock lock3 = redisson.getLock("lock3");

        ExecutorService executor = Executors.newFixedThreadPool(10);
        AtomicInteger counter = new AtomicInteger();
        for (int i = 0; i < 10; i++) {
            executor.submit(() -> {
                RedissonMultiLock lock = new RedissonMultiLock(lock1, lock2, lock3);
                try {
                    boolean res = lock.tryLock(-1, 10, TimeUnit.SECONDS);
                    if (res) {
                        counter.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    e.printStackTrace();
                }
            });
        }

        executor.shutdown();
        assertThat(executor.awaitTermination(1, TimeUnit.SECONDS)).isTrue();
        assertThat(counter.get()).isEqualTo(1);
    }
    
    @Test
    public void testMultiThreads() throws InterruptedException {
        RLock lock1 = redisson.getLock("lock1");
        RLock lock2 = redisson.getLock("lock2");
        RLock lock3 = redisson.getLock("lock3");
        
        Thread t = new Thread() {
            public void run() {
                RedissonMultiLock lock = new RedissonMultiLock(lock1, lock2, lock3);
                lock.lock();
                
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException e) {
                }
                
                lock.unlock();
            };
        };
        t.start();
        t.join(1000);

        RedissonMultiLock lock = new RedissonMultiLock(lock1, lock2, lock3);
        lock.lock();
        lock.unlock();
    }
    
    @Test
    public void test() throws IOException, InterruptedException {
        GenericContainer<?> redis1 = createContainer();
        GenericContainer<?> redis2 = createContainer();
        GenericContainer<?> redis3 = createContainer();

        redis1.start();
        redis2.start();
        redis3.start();

        RedissonClient client1 = createClient(redis1);
        RedissonClient client2 = createClient(redis2);
        RedissonClient client3 = createClient(redis3);

        final RLock lock1 = client1.getLock("lock1");
        final RLock lock2 = client2.getLock("lock2");
        final RLock lock3 = client3.getLock("lock3");

        RedissonMultiLock lock = new RedissonMultiLock(lock1, lock2, lock3);
        lock.lock();

        final AtomicBoolean executed = new AtomicBoolean();

        Thread t = new Thread() {
            @Override
            public void run() {
                RedissonMultiLock lock = new RedissonMultiLock(lock1, lock2, lock3);
                assertThat(lock.tryLock()).isFalse();
                assertThat(lock.tryLock()).isFalse();
                executed.set(true);
            }
        };
        t.start();
        t.join();

        await().atMost(5, TimeUnit.SECONDS).untilTrue(executed);

        lock.unlock();

        client1.shutdown();
        client2.shutdown();
        client3.shutdown();
        
        redis1.stop();
        redis2.stop();
        redis3.stop();
    }

    @Test
    public void testLockInterruptiblyThrowsWhenInterrupted() throws InterruptedException {
        RLock lock1 = redisson.getLock("lockInterruptibly1");
        RLock lock2 = redisson.getLock("lockInterruptibly2");
        holdInOtherThread(lock2, 10_000);

        // lock1 is taken first, then the attempt waits for lock2
        RLock lock = redisson.getMultiLock(lock1, lock2);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean interruptedAfterFailure = new AtomicBoolean(true);
        Thread t = new Thread(() -> {
            try {
                lock.lockInterruptibly();
                lock.unlock();
            } catch (Throwable e) {
                failure.set(e);
                interruptedAfterFailure.set(Thread.currentThread().isInterrupted());
            }
        });
        t.start();
        await().atMost(5, TimeUnit.SECONDS).until(lock1::isLocked);
        t.interrupt();
        t.join(5000);

        assertThat(t.isAlive()).isFalse();
        assertThat(failure.get()).isInstanceOf(InterruptedException.class);
        assertThat(interruptedAfterFailure).isFalse();
        // the attempt gave lock1 back
        assertThat(lock1.isLocked()).isFalse();
    }

    @Test
    public void testLockWaitsOnWhenInterruptedAndKeepsTheInterrupt() throws InterruptedException {
        RLock lock1 = redisson.getLock("lockWaitsOn1");
        RLock lock2 = redisson.getLock("lockWaitsOn2");
        holdInOtherThread(lock2, 3000);

        RLock lock = redisson.getMultiLock(lock1, lock2);
        AtomicBoolean locked = new AtomicBoolean();
        AtomicBoolean checked = new AtomicBoolean();
        AtomicBoolean interruptedAfterLock = new AtomicBoolean();
        AtomicBoolean interruptedAfterUnlock = new AtomicBoolean();
        AtomicReference<Throwable> unlockFailure = new AtomicReference<>();
        Thread t = new Thread(() -> {
            lock.lock();
            interruptedAfterLock.set(Thread.currentThread().isInterrupted());
            locked.set(true);
            // spins: a blocking wait would end at once, as the thread is interrupted
            while (!checked.get()) {
                Thread.onSpinWait();
            }
            try {
                lock.unlock();
            } catch (Throwable e) {
                unlockFailure.set(e);
            }
            interruptedAfterUnlock.set(Thread.currentThread().isInterrupted());
        });
        t.start();
        await().atMost(5, TimeUnit.SECONDS).until(lock1::isLocked);
        t.interrupt();

        await().atMost(10, TimeUnit.SECONDS).untilTrue(locked);
        try {
            // lock() returned once lock2's lease ran out, with both locks and with the interrupt
            assertThat(lock1.isHeldByThread(t.threadId())).isTrue();
            assertThat(lock2.isHeldByThread(t.threadId())).isTrue();
            assertThat(interruptedAfterLock).isTrue();
        } finally {
            checked.set(true);
        }
        t.join(5000);

        // unlock() of the interrupted thread released both locks
        assertThat(unlockFailure.get()).isNull();
        assertThat(interruptedAfterUnlock).isTrue();
        assertThat(lock1.isLocked()).isFalse();
        assertThat(lock2.isLocked()).isFalse();
    }

    @Test
    public void testUnlockReleasesEveryLockWhenThreadIsInterrupted() {
        RLock lock1 = redisson.getLock("unlockInterrupted1");
        RLock lock2 = redisson.getLock("unlockInterrupted2");
        RLock lock = redisson.getMultiLock(lock1, lock2);
        lock.lock();

        Thread.currentThread().interrupt();
        try {
            lock.unlock();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            // the next test runs in this thread
            Thread.interrupted();
        }
        assertThat(lock1.isLocked()).isFalse();
        assertThat(lock2.isLocked()).isFalse();
    }

    @Test
    public void testUnlockReleasesTheOtherLocksWhenOneFails() {
        RLock lock1 = redisson.getLock("unlockFails1");
        RLock lock2 = redisson.getLock("unlockFails2");
        RLock lock = redisson.getMultiLock(lock1, lock2);
        lock.lock();
        // lock1 is gone, as after a failover that lost it
        lock1.forceUnlock();

        assertThatThrownBy(lock::unlock).isInstanceOf(IllegalMonitorStateException.class);
        assertThat(lock2.isLocked()).isFalse();
    }

    @Test
    public void testInterruptedThreadTakesNoLock() {
        RLock lock1 = redisson.getLock("interruptedThread1");
        RLock lock2 = redisson.getLock("interruptedThread2");
        RLock lock = redisson.getMultiLock(lock1, lock2);

        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> lock.tryLock(1, TimeUnit.SECONDS)).isInstanceOf(InterruptedException.class);
            assertThat(Thread.currentThread().isInterrupted()).isFalse();

            Thread.currentThread().interrupt();
            assertThatThrownBy(lock::lockInterruptibly).isInstanceOf(InterruptedException.class);

            Thread.currentThread().interrupt();
            assertThat(lock.tryLock()).isFalse();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            // the next test runs in this thread
            Thread.interrupted();
        }
        // no script was sent, so Redis granted nothing
        assertThat(lock1.isLocked()).isFalse();
        assertThat(lock2.isLocked()).isFalse();
    }

    @Test
    public void testInterruptWhileWaitingForReplyGivesBackTakenLocks() {
        RLock lock1 = redisson.getLock("replyInterrupted1");
        RLock lock2 = redisson.getLock("replyInterrupted2");
        // fails the way a lock's sync call fails when the thread is interrupted while it waits for the reply
        RLock interruptedLock = (RLock) java.lang.reflect.Proxy.newProxyInstance(RLock.class.getClassLoader(),
                new Class<?>[] {RLock.class}, (proxy, method, args) -> {
                    if ("tryLock".equals(method.getName())) {
                        Thread.currentThread().interrupt();
                        throw new RedisException(new InterruptedException());
                    }
                    throw new UnsupportedOperationException(method.getName());
                });

        // two of the three locks are enough for the red lock, and both are taken before the interrupt
        RLock lock = new RedissonRedLock(lock1, lock2, interruptedLock);
        try {
            assertThatThrownBy(() -> lock.tryLock(1, TimeUnit.SECONDS))
                    .isInstanceOf(InterruptedException.class)
                    .hasCauseInstanceOf(RedisException.class);
            assertThat(Thread.currentThread().isInterrupted()).isFalse();
        } finally {
            // the next test runs in this thread
            Thread.interrupted();
        }
        assertThat(lock1.isLocked()).isFalse();
        assertThat(lock2.isLocked()).isFalse();
    }

    // takes the lock in a thread that ends at once, so the lock stays held until its lease runs out
    private static void holdInOtherThread(RLock lock, long leaseMillis) throws InterruptedException {
        Thread holder = new Thread(() -> lock.lock(leaseMillis, TimeUnit.MILLISECONDS));
        holder.start();
        holder.join();
    }

    private RedissonClient createClient(GenericContainer<?> redis) {
        Config config = createConfig(redis);
        return Redisson.create(config);
    }
    
}
