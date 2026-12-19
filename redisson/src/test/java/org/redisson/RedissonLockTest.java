package org.redisson;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import mockit.Mock;
import mockit.MockUp;
import org.joor.Reflect;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.redisson.api.*;
import org.redisson.client.*;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.config.Config;
import org.redisson.pubsub.LockPubSub;
import org.redisson.renewal.LockEntry;
import org.redisson.renewal.LockTask;
import org.testcontainers.containers.GenericContainer;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

public class RedissonLockTest extends BaseConcurrentTest {
    static class LockWithoutBoolean extends Thread {
        private CountDownLatch latch;
        private RedissonClient redisson;

        public LockWithoutBoolean(String name, CountDownLatch latch, RedissonClient redisson) {
            super(name);
            this.latch = latch;
            this.redisson = redisson;
        }

        public void run() {
            RLock lock = redisson.getLock("lock");
            lock.lock(10, TimeUnit.MINUTES);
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
            RLock lock = redissonClient.getLock(lockName);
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
            int j = i;
            e.submit(() -> {
                try {
                    String lockKey = "lock-" + ThreadLocalRandom.current().nextInt(5);
                    RLock lock = redisson.getLock(lockKey);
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

        redisson.shutdown();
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
        RLock lock = redisson.getLock("myLock");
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

            RLock lock = redisson.getLock("myLock");
            // kill RedisServer while main thread is sleeping.
            redis.stop();
            Thread.sleep(3000);
            lock.tryLock(5, 10, TimeUnit.SECONDS);
        });

        redisson.shutdown();
    }

    @Test
    public void testRemainTimeToLive2() {
        RLock lock = redisson.getLock("lock");
        lock.lock(10, TimeUnit.SECONDS);
        lock.lock(10, TimeUnit.SECONDS);
        lock.lock(10, TimeUnit.SECONDS);
        lock.unlock();
        lock.unlock();
        assertThat(lock.remainTimeToLive()).isBetween(9000L, 10000L);
    }

    @Test
    public void testTryLockWait() throws InterruptedException {
        testSingleInstanceConcurrency(1, r -> {
            RLock lock = r.getLock("lock");
            lock.lock();
        });

        RLock lock = redisson.getLock("lock");
        
        long startTime = System.currentTimeMillis();
        lock.tryLock(3, TimeUnit.SECONDS);
        assertThat(System.currentTimeMillis() - startTime).isBetween(2990L, 3350L);
    }
    
    @Test
    public void testLockUninterruptibly() throws InterruptedException {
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

        latch.await();
    }
    
    @Test
    public void testForceUnlock() {
        RLock lock = redisson.getLock("lock");
        lock.lock();
        lock.forceUnlock();
        Assertions.assertFalse(lock.isLocked());

        lock = redisson.getLock("lock");
        Assertions.assertFalse(lock.isLocked());
    }

    @Test
    public void testExpire() throws InterruptedException {
        RLock lock = redisson.getLock("lock");
        lock.lock(2, TimeUnit.SECONDS);

        final long startTime = System.currentTimeMillis();
        Thread t = new Thread() {
            public void run() {
                RLock lock1 = redisson.getLock("lock");
                lock1.lock();
                long spendTime = System.currentTimeMillis() - startTime;
                Assertions.assertTrue(spendTime < 2020);
                lock1.unlock();
            };
        };

        t.start();
        t.join();

        assertThatThrownBy(() -> {
            lock.unlock();
        }).isInstanceOf(IllegalMonitorStateException.class);
    }

    @Test
    public void testRemainTimeToLive() {
        RLock lock = redisson.getLock("test-lock:1");
        lock.lock(1, TimeUnit.HOURS);
        assertThat(lock.remainTimeToLive()).isBetween(TimeUnit.HOURS.toMillis(1) - 10, TimeUnit.HOURS.toMillis(1));
        lock.unlock();
        assertThat(lock.remainTimeToLive()).isEqualTo(-2);
        lock.lock();
        assertThat(lock.remainTimeToLive()).isBetween(redisson.getConfig().getLockWatchdogTimeout() - 10, redisson.getConfig().getLockWatchdogTimeout());
    }

    @Test
    public void testUpdateLeaseTime() {
        RLock lock = redisson.getLock("test-lock:1");
        lock.lock(5, TimeUnit.SECONDS);
        assertThat(lock.updateLeaseTime(Duration.ofSeconds(10))).isTrue();
        assertThat(lock.remainTimeToLive()).isBetween(9000L, 10000L);
        lock.unlock();

        assertThat(lock.isLocked()).isFalse();
        assertThat(lock.updateLeaseTime(Duration.ofSeconds(10))).isFalse();
        assertThat(lock.setLeaseTimeIfNotSet(Duration.ofSeconds(10))).isFalse();

        lock.lock();
        assertThat(lock.updateLeaseTime(Duration.ofSeconds(10))).isFalse();
        lock.unlock();
    }

    @Test
    public void testSetLeaseTimeIfNotSet() {
        RLock lock = redisson.getLock("test-lock:1");
        lock.lock();
        assertThat(lock.setLeaseTimeIfNotSet(Duration.ofSeconds(2))).isTrue();
        assertThat(lock.remainTimeToLive()).isBetween(1000L, 2000L);
        await().atMost(3, TimeUnit.SECONDS).until(() -> !lock.isLocked());

        lock.lock(5, TimeUnit.SECONDS);
        assertThat(lock.setLeaseTimeIfNotSet(Duration.ofSeconds(10))).isFalse();
        lock.unlock();
    }

    @Test
    public void testInCluster() throws Exception {
        testInCluster(redisson -> {
            for (int i = 0; i < 3; i++) {
                RLock lock = redisson.getLock("myLock");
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
                RLock lock = r.getLock("lock");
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
        RLock lock = redisson.getLock("lock");
        t.join();
        r.shutdown();
        
        await().atMost(redisson.getConfig().getLockWatchdogTimeout(), TimeUnit.MILLISECONDS).until(() -> !lock.isLocked());
    }

    @Test
    public void testGetHoldCount() {
        RLock lock = redisson.getLock("lock");
        Assertions.assertEquals(0, lock.getHoldCount());
        lock.lock();
        Assertions.assertEquals(1, lock.getHoldCount());
        lock.unlock();
        Assertions.assertEquals(0, lock.getHoldCount());

        lock.lock();
        lock.lock();
        Assertions.assertEquals(2, lock.getHoldCount());
        lock.unlock();
        Assertions.assertEquals(1, lock.getHoldCount());
        lock.unlock();
        Assertions.assertEquals(0, lock.getHoldCount());
    }

    @Test
    public void testIsHeldByCurrentThreadOtherThread() throws InterruptedException {
        RLock lock = redisson.getLock("lock");
        lock.lock();

        Thread t = new Thread() {
            public void run() {
                RLock lock = redisson.getLock("lock");
                Assertions.assertFalse(lock.isHeldByCurrentThread());
            };
        };

        t.start();
        t.join();
        lock.unlock();

        Thread t2 = new Thread() {
            public void run() {
                RLock lock = redisson.getLock("lock");
                Assertions.assertFalse(lock.isHeldByCurrentThread());
            };
        };

        t2.start();
        t2.join();
    }

    @Test
    public void testIsHeldByCurrentThread() {
        RLock lock = redisson.getLock("lock");
        Assertions.assertFalse(lock.isHeldByCurrentThread());
        lock.lock();
        Assertions.assertTrue(lock.isHeldByCurrentThread());
        lock.unlock();
        Assertions.assertFalse(lock.isHeldByCurrentThread());
    }

    @Test
    public void testIsLockedOtherThread() throws InterruptedException {
        RLock lock = redisson.getLock("lock");
        lock.lock();

        Thread t = new Thread() {
            public void run() {
                RLock lock = redisson.getLock("lock");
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
    public void testLockFailoverInCluster() {
        testInCluster(redisson -> {
            for (int i = 0; i < 30; i++) {
                RLock t = redisson.getLock("test_lock");
                if (t.tryLock()) {
                    t.unlock();
                }
            }
        });
    }

    @Test
    public void testIsLocked() {
        RLock lock = redisson.getLock("lock");
        Assertions.assertFalse(lock.isLocked());
        lock.lock();
        Assertions.assertTrue(lock.isLocked());
        lock.unlock();
        Assertions.assertFalse(lock.isLocked());
    }

    @Test
    public void testUnlockFail() {
        Assertions.assertThrows(IllegalMonitorStateException.class, () -> {
            RLock lock = redisson.getLock("lock");
            Thread t = new Thread() {
                public void run() {
                    RLock lock = redisson.getLock("lock");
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
    public void testLockUnlock() {
        Lock lock = redisson.getLock("lock1");
        lock.lock();
        lock.unlock();

        lock.lock();
        lock.unlock();
    }

    @Test
    public void testReentrancy() throws InterruptedException {
        Lock lock = redisson.getLock("lock1");
        Assertions.assertTrue(lock.tryLock());
        Assertions.assertTrue(lock.tryLock());
        lock.unlock();
        // next row  for test renew expiration tisk.
        //Thread.currentThread().sleep(TimeUnit.SECONDS.toMillis(RedissonLock.LOCK_EXPIRATION_INTERVAL_SECONDS*2));
        Thread thread1 = new Thread() {
            @Override
            public void run() {
                RLock lock1 = redisson.getLock("lock1");
                Assertions.assertFalse(lock1.tryLock());
            }
        };
        thread1.start();
        thread1.join();
        lock.unlock();
    }

    @Test
    public void testConcurrencyTryLockUnLock() throws InterruptedException {
        Redisson client =  (Redisson) redisson;

        AtomicBoolean emptyLockSet = new AtomicBoolean();

        RLock instrumentedLock = new RedissonLock(client.getCommandExecutor(), "1testConcurrencyTryLockUnLock") {
            @Override
            public RFuture<Void> unlockAsync(long threadId) {
                AtomicReference<LockTask> reference = Reflect.on(renewalScheduler).get("reference");
                LockTask task = reference.get();
                if (task != null) {
                    Map<String, LockEntry> name2entry = Reflect.on(task).get("name2entry");
                    if (name2entry.isEmpty()) {
                        // Expect lock set is not empty exists before unlocking, but found empty.
                        // Thus, background renewal task cannot see this lock name to refresh ttl
                        emptyLockSet.set(true);
                    }
                }

                return super.unlockAsync(threadId);
            }
        };

        int threads = 16;

        ExecutorService executorService = Executors.newFixedThreadPool(threads);
        for (int i = 0; i < threads; i++) {
            executorService.submit(() -> {
                for (int k = 0; k < 10_000; k++) {
                    if (instrumentedLock.tryLock()) {
                        instrumentedLock.unlock();
                    }
                }
            });
        }

        executorService.shutdown();
        executorService.awaitTermination(100, TimeUnit.SECONDS);

        assertThat(emptyLockSet.get()).isFalse();
    }


    @Test
    public void testConcurrency_SingleInstance() throws InterruptedException {
        final AtomicInteger lockedCounter = new AtomicInteger();

        int iterations = 15;
        testSingleInstanceConcurrency(iterations, r -> {
            Lock lock = r.getLock("testConcurrency_SingleInstance");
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
                r.getLock("testConcurrency_MultiInstance1").lock();
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    e.printStackTrace();
                }
                lockedCounter.incrementAndGet();
                r.getLock("testConcurrency_MultiInstance1").unlock();
            }
        });

        Assertions.assertEquals(16 * iterations, lockedCounter.get());
    }

    @Test
    public void testConcurrency_MultiInstance() throws InterruptedException {
        int iterations = 100;
        final AtomicInteger lockedCounter = new AtomicInteger();

        testMultiInstanceConcurrency(iterations, r -> {
            Lock lock = r.getLock("testConcurrency_MultiInstance2");
            lock.lock();
            lockedCounter.incrementAndGet();
            lock.unlock();
        });

        Assertions.assertEquals(iterations, lockedCounter.get());
    }

    @Test
    public void testLockListener() {
        testWithParams(redisson -> {
            RLock lock1 = redisson.getLock("lock1");
            CountDownLatch latch = new CountDownLatch(4);
            int listenerId1 = lock1.addListener((ExpiredObjectListener) name -> latch.countDown());
            int listenerId2 = lock1.addListener((DeletedObjectListener) name -> latch.countDown());

            lock1.lock(5, TimeUnit.SECONDS);
            lock1.unlock();
            assertThat(lock1.isLocked()).isFalse();
            assertThat(latch.getCount()).isEqualTo(3);

            try {
                lock1.lock(5, TimeUnit.SECONDS);
                Thread.sleep(6000);
                assertThat(latch.getCount()).isEqualTo(2);

                lock1.removeListener(listenerId1);
                lock1.lock(5, TimeUnit.SECONDS);
                Thread.sleep(5100);
                assertThat(latch.getCount()).isEqualTo(2);

                lock1.lock(5, TimeUnit.SECONDS);
                lock1.unlock();
                assertThat(lock1.isLocked()).isFalse();
                assertThat(latch.getCount()).isEqualTo(1);

                lock1.removeListener(listenerId2);
                lock1.lock(5, TimeUnit.SECONDS);
                lock1.unlock();
                assertThat(lock1.isLocked()).isFalse();
                assertThat(latch.getCount()).isEqualTo(1);

            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }

        }, NOTIFY_KEYSPACE_EVENTS, "Egx");
    }

    @Test
    public void testCancelledTryLockAsyncPassesTheUnlockMessageOn() throws Exception {
        RLock lock = redisson.getLock("lock");
        assertThat(lock.tryLockAsync(0, -1, TimeUnit.MILLISECONDS, 1001L).get()).isTrue();

        RFuture<Boolean> waiter1 = lock.tryLockAsync(10, -1, TimeUnit.SECONDS, 1002L);
        Thread.sleep(300);
        RFuture<Boolean> waiter2 = lock.tryLockAsync(10, -1, TimeUnit.SECONDS, 1003L);
        Thread.sleep(300);

        waiter1.cancel(false);
        lock.unlockAsync(1001L).get();

        assertThat(waiter2.toCompletableFuture().get(3, TimeUnit.SECONDS)).isTrue();
        lock.unlockAsync(1003L).get();
    }

    @Test
    public void testTryLockAsyncWaitTimeEndsDuringSubscribe() throws Exception {
        RLock lock = redisson.getLock("lock");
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

    @Test
    public void testTryLockAsyncWaitTimeEndsWhileSubscribeIsOnItsWay() throws Exception {
        AtomicBoolean subscribeSent = new AtomicBoolean();
        Config config = createConfig();
        // SUBSCRIBE is sent a second late, so the wait time ends while it is on its way
        config.setNettyHook(new DefaultNettyHook() {
            @Override
            public void afterChannelInitialization(Channel channel) {
                channel.pipeline().addFirst(new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                        if (msg instanceof ByteBuf
                                && ((ByteBuf) msg).toString(StandardCharsets.UTF_8).contains("\r\nSUBSCRIBE\r\n")) {
                            ctx.executor().schedule(() -> {
                                ctx.writeAndFlush(msg, promise);
                                subscribeSent.set(true);
                            }, 1, TimeUnit.SECONDS);
                            return;
                        }
                        super.write(ctx, msg, promise);
                    }
                });
            }
        });
        RedissonClient client = Redisson.create(config);
        try {
            RLock lock = client.getLock("lock");
            assertThat(lock.tryLockAsync(0, -1, TimeUnit.MILLISECONDS, 1001L).get()).isTrue();

            RFuture<Boolean> waiter = lock.tryLockAsync(300, -1, TimeUnit.MILLISECONDS, 1002L);
            assertThat(waiter.toCompletableFuture().get(3, TimeUnit.SECONDS)).isFalse();

            // SUBSCRIBE is answered after the wait time is over: the subscription is released
            await().atMost(3, TimeUnit.SECONDS).untilTrue(subscribeSent);
            RTopic channel = redisson.getTopic("redisson_lock__channel:{lock}");
            await().pollDelay(Duration.ofMillis(500)).atMost(3, TimeUnit.SECONDS)
                    .untilAsserted(() -> assertThat(channel.countSubscribers()).isZero());
            lock.unlockAsync(1001L).get();
        } finally {
            client.shutdown();
        }
    }
}
