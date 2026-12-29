package org.redisson;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.redisson.api.Entry;
import org.redisson.api.RBlockingQueue;
import org.redisson.api.RFuture;
import org.redisson.api.RQueue;
import org.redisson.api.RScoredSortedSet;
import org.redisson.api.queue.QueueMoveElementsArgs;
import org.redisson.api.RedissonClient;
import org.redisson.client.protocol.ScoredEntry;
import org.redisson.config.Config;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.ContainerState;
import org.testcontainers.containers.GenericContainer;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

public class RedissonBlockingQueueTest extends RedissonQueueTest {

    @Override
    <T> RBlockingQueue<T> getQueue() {
        return redisson.getBlockingQueue("queue");
    }
    
    <T> RBlockingQueue<T> getQueue(String name) {
        return redisson.getBlockingQueue(name);
    }
    
    <T> RBlockingQueue<T> getQueue(RedissonClient redisson) {
        return redisson.getBlockingQueue("queue");
    }
    
    @Test
    public void testPollWithBrokenConnection() throws InterruptedException, ExecutionException {
        GenericContainer<?> redis = createContainer();
        redis.start();

        Config config = createConfig(redis);
        RedissonClient redisson = Redisson.create(config);
        RBlockingQueue<Integer> queue1 = getQueue(redisson);
        RFuture<Integer> f = queue1.pollAsync(5, TimeUnit.SECONDS);

        Assertions.assertThrows(TimeoutException.class, () -> {
            f.toCompletableFuture().get(1, TimeUnit.SECONDS);
        });
        redis.stop();

        long start = System.currentTimeMillis();
        assertThat(f.get()).isNull();
        assertThat(System.currentTimeMillis() - start).isGreaterThan(3800);
        
        redisson.shutdown();
    }
    
    @Test
    public void testMoveWithBrokenConnection() throws InterruptedException, ExecutionException, TimeoutException {
        GenericContainer<?> redis = createContainer();
        redis.start();

        Config config = createConfig(redis);
        RedissonClient redisson = Redisson.create(config);
        RBlockingQueue<Integer> queue1 = redisson.getBlockingQueue("queue");
        RFuture<List<Integer>> f = queue1.moveAsync(Duration.ofSeconds(5),
                                            QueueMoveElementsArgs.to("destination")
                                                                 .count(1));

        Assertions.assertThrows(TimeoutException.class, () -> {
            f.toCompletableFuture().get(1, TimeUnit.SECONDS);
        });
        redis.stop();

        assertThat(f.get(10, TimeUnit.SECONDS)).isEmpty();

        redisson.shutdown();
    }

    @Test
    @Timeout(3)
    public void testShortPoll() throws InterruptedException {
        RBlockingQueue<Integer> queue = getQueue();
        queue.poll(500, TimeUnit.MILLISECONDS);
        queue.poll(10, TimeUnit.MICROSECONDS);
    }

    @Test
    public void testShortPollFromAnyDuration() {
        RBlockingQueue<Integer> queue = redisson.getBlockingQueue("queue");
        Duration timeout = Duration.ofMillis(500);

        Assertions.assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
            assertThat(queue.pollFirstFromAny(timeout, 2)).isNull();
        });
        Assertions.assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
            assertThat(queue.pollLastFromAny(timeout, 2)).isNull();
        });
    }
    
    @Test
    public void testPollReattach() throws InterruptedException {
        GenericContainer<?> redis = createContainer("--requirepass", "1234");
        redis.start();

        Config config = createConfig(redis);
        config.useSingleServer().setPassword("1234");
        RedissonClient redisson = Redisson.create(config);
        
        final AtomicBoolean executed = new AtomicBoolean();
        
        Thread t = new Thread() {
            public void run() {
                try {
                    RBlockingQueue<Integer> queue1 = getQueue(redisson);
                    long start = System.currentTimeMillis();
                    Integer res = queue1.poll(10, TimeUnit.SECONDS);
                    assertThat(System.currentTimeMillis() - start).isGreaterThan(2000);
                    assertThat(res).isEqualTo(123);
                    executed.set(true);
                } catch (InterruptedException e) {
                    // TODO Auto-generated catch block
                    e.printStackTrace();
                }
            };
        };
        
        t.start();
        t.join(1000);

        restart(redis);

        Thread.sleep(1000);

        RBlockingQueue<Integer> queue1 = getQueue(redisson);
        queue1.put(123);
        
        t.join();
        
        await().atMost(7, TimeUnit.SECONDS).untilTrue(executed);
        
        redisson.shutdown();
        redis.stop();
    }
    
    @Test
    public void testPollAsyncReattach() throws InterruptedException, ExecutionException, TimeoutException {
        GenericContainer<?> redis = createContainer();
        redis.start();

        Config config = createConfig(redis);
        RedissonClient redisson = Redisson.create(config);
        
        RBlockingQueue<Integer> queue1 = getQueue(redisson);
        RFuture<Integer> f = queue1.pollAsync(10, TimeUnit.SECONDS);
        try {
            f.toCompletableFuture().get(1, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException e) {
            // skip
        }

        restart(redis);
        Thread.sleep(4000);

        queue1.put(123);
        
        // check connection rotation
        for (int i = 0; i < 10; i++) {
            queue1.put(i);
        }
        assertThat(queue1.size()).isEqualTo(10);
        
        Integer result = f.get(1, TimeUnit.SECONDS);
        assertThat(result).isEqualTo(123);
        
        redisson.shutdown();
        redis.stop();
    }

    @Test
    public void testTakeReattachCluster() {
        withNewCluster((nodes, redisson) -> {
            List<RFuture<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                RBlockingQueue<Integer> queue = redisson.getBlockingQueue("queue" + i);
                RFuture<Integer> f = queue.takeAsync();
                futures.add(f);
            }

            try {
                TimeUnit.SECONDS.sleep(1);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }

            List<ContainerState> masters = getMasterNodes(nodes);
            stop(masters.get(0));

            try {
                Thread.sleep(TimeUnit.SECONDS.toMillis(30));
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }

            for (int i = 0; i < 10; i++) {
                RBlockingQueue<Integer> queue = redisson.getBlockingQueue("queue" + i);
                try {
                    queue.put(i * 100);
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }
            }

            for (int i = 0; i < 10; i++) {
                RFuture<Integer> f = futures.get(i);
                try {
                    f.toCompletableFuture().get(20, TimeUnit.SECONDS);
                } catch (Exception e) {
                    // skip
                }
                Integer result = f.toCompletableFuture().getNow(null);
                assertThat(result).isEqualTo(i * 100);
            }

            redisson.shutdown();

        });
    }

    @Test
    public void testTakeReattachSentinel() throws InterruptedException {
        withSentinel((nodes, config) -> {
            RedissonClient redisson = Redisson.create(config);

            RBlockingQueue<Integer> queue1 = getQueue(redisson);
            RFuture<Integer> f = queue1.takeAsync();
            try {
                f.toCompletableFuture().get(1, TimeUnit.SECONDS);
            } catch (ExecutionException | TimeoutException | InterruptedException e) {
                // skip
            }

            nodes.get(0).stop();

            try {
                Thread.sleep(TimeUnit.SECONDS.toMillis(30));
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }

            try {
                queue1.put(123);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }

            // check connection rotation
            for (int i = 0; i < 10; i++) {
                try {
                    queue1.put(i + 10000);
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }
            }
            assertThat(queue1.size()).isEqualTo(10);

            Integer result = null;
            try {
                result = f.get(80, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            assertThat(result).isEqualTo(123);

            redisson.shutdown();
        }, 2);
    }

    @Test
    public void testTakeReattach() throws Exception {
        GenericContainer<?> redis = createContainer();
        redis.start();

        Config config = createConfig(redis);
        RedissonClient redisson = Redisson.create(config);

        RBlockingQueue<Integer> queue1 = getQueue(redisson);
        RFuture<Integer> f = queue1.takeAsync();
        Assertions.assertThrowsExactly(TimeoutException.class, () -> {
            f.toCompletableFuture().get(1, TimeUnit.SECONDS);
        });

        restart(redis);
        Thread.sleep(4000);

        queue1.put(123);
        
        // check connection rotation
        for (int i = 0; i < 10; i++) {
            queue1.put(i + 10000);
        }
        assertThat(queue1.size()).isEqualTo(10);
        
        Integer result = f.get(1, TimeUnit.SECONDS);
        assertThat(result).isEqualTo(123);

        redisson.shutdown();
        redis.stop();
    }
    
    @Test
    public void testTakeInterrupted() throws InterruptedException {
        final AtomicBoolean interrupted = new AtomicBoolean();
        
        Thread t = new Thread() {
            public void run() {
                try {
                    RBlockingQueue<Integer> queue1 = getQueue(redisson);
                    queue1.take();
                } catch (InterruptedException e) {
                    interrupted.set(true);
                }
            };
        };

        t.start();
        t.join(1000);

        t.interrupt();
        Awaitility.await().atMost(Duration.ofSeconds(1)).untilTrue(interrupted);

        RBlockingQueue<Integer> q = getQueue(redisson);
        q.add(1);
        Thread.sleep(1000);
        assertThat(q.contains(1)).isTrue();
    }

    @Test
    public void testPollInterrupted() throws InterruptedException {
        final AtomicBoolean interrupted = new AtomicBoolean();
        
        Thread t = new Thread() {
            public void run() {
                try {
                    RBlockingQueue<Integer> queue1 = getQueue(redisson);
                    queue1.poll(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    interrupted.set(true);
                }
            };
        };
        
        t.start();
        t.join(1000);
        
        t.interrupt();
        Awaitility.await().atMost(Duration.ofSeconds(1)).untilTrue(interrupted);
    }
    
    @Test
    public void testTakeAsyncCancel() {
        Config config = createConfig();
        config.useSingleServer().setConnectionMinimumIdleSize(1).setConnectionPoolSize(1);

        RedissonClient redisson = Redisson.create(config);
        RBlockingQueue<Integer> queue1 = getQueue(redisson);
        for (int i = 0; i < 10; i++) {
            RFuture<Integer> f = queue1.takeAsync();
            f.cancel(true);
        }
        assertThat(queue1.add(1)).isTrue();
        assertThat(queue1.add(2)).isTrue();
        assertThat(queue1.size()).isEqualTo(2);
        
        redisson.shutdown();
    }
    
    @Test
    public void testPollAsyncCancel() {
        Config config = createConfig();
        config.useSingleServer().setConnectionMinimumIdleSize(1).setConnectionPoolSize(1);

        RedissonClient redisson = Redisson.create(config);
        RBlockingQueue<Integer> queue1 = getQueue(redisson);
        for (int i = 0; i < 10; i++) {
            RFuture<Integer> f = queue1.pollAsync(1, TimeUnit.SECONDS);
            f.cancel(true);
        }
        assertThat(queue1.add(1)).isTrue();
        assertThat(queue1.add(2)).isTrue();
        assertThat(queue1.size()).isEqualTo(2);
        
        redisson.shutdown();
    }

    @Test
    public void testTimeoutOfCommandsWithCount() throws Exception {
        RBlockingQueue<Integer> queue = redisson.getBlockingQueue("queue:timeout");
        RBlockingQueue<Integer> source = redisson.getBlockingQueue("queue:timeout:source");
        RQueue<Integer> destination = redisson.getQueue("queue:timeout:destination");
        RScoredSortedSet<Integer> set = redisson.getScoredSortedSet("queue:timeout:set");

        RFuture<Map<String, List<Integer>>> polled = queue.pollFirstFromAnyAsync(Duration.ofSeconds(10), 1);
        RFuture<List<Integer>> moved = source.moveAsync(Duration.ofSeconds(10),
                                            QueueMoveElementsArgs.to(destination.getName())
                                                                 .count(1));
        RFuture<List<ScoredEntry<Integer>>> entries = set.pollFirstEntriesAsync(Duration.ofSeconds(10), 1);
        // the timeout of BLMPOP, BLMOVEM and BZMPOP is neither their last parameter nor their count:
        // read from the count, it would end the wait after 1 + 3 seconds
        Thread.sleep(4500);
        assertThat(polled.isDone()).isFalse();
        assertThat(moved.isDone()).isFalse();
        assertThat(entries.isDone()).isFalse();

        queue.add(1);
        source.add(2);
        set.add(1, 3);
        assertThat(polled.get(5, TimeUnit.SECONDS)).containsExactly(Map.entry("queue:timeout", List.of(1)));
        assertThat(moved.get(5, TimeUnit.SECONDS)).containsExactly(2);
        assertThat(destination).containsExactly(2);
        assertThat(entries.get(5, TimeUnit.SECONDS)).extracting(ScoredEntry::getValue).containsExactly(3);
    }

    @Test
    public void testPollFromAnyInCluster() {
        testInCluster(redissonClient -> {
            RBlockingQueue<Integer> queue1 = redisson.getBlockingQueue("queue:pollany");
            Executors.newSingleThreadScheduledExecutor().schedule(() -> {
                RBlockingQueue<Integer> queue2 = redisson.getBlockingQueue("queue:pollany1");
                RBlockingQueue<Integer> queue3 = redisson.getBlockingQueue("queue:pollany2");
                try {
                    queue3.put(2);
                    queue1.put(1);
                    queue2.put(3);
                } catch (InterruptedException e) {
                    Assertions.fail();
                }
            }, 3, TimeUnit.SECONDS);

            Awaitility.await().between(Duration.ofSeconds(2), Duration.ofSeconds(4)).untilAsserted(() -> {
                int value = queue1.pollFromAny(4, TimeUnit.SECONDS, "queue:pollany1", "queue:pollany2");
                assertThat(value).isEqualTo(1);
            });
        });
    }
    
    @Test
    public void testPollFromAny() throws InterruptedException {
        final RBlockingQueue<Integer> queue1 = redisson.getBlockingQueue("queue:pollany");
        Executors.newSingleThreadScheduledExecutor().schedule(() -> {
            RBlockingQueue<Integer> queue2 = redisson.getBlockingQueue("queue:pollany1");
            RBlockingQueue<Integer> queue3 = redisson.getBlockingQueue("queue:pollany2");
            Assertions.assertDoesNotThrow(() -> {
                queue3.put(2);
                queue1.put(1);
                queue2.put(3);
            });
        }, 3, TimeUnit.SECONDS);

        long s = System.currentTimeMillis();
        int l = queue1.pollFromAny(4, TimeUnit.SECONDS, "queue:pollany1", "queue:pollany2");

        Assertions.assertEquals(2, l);
        Assertions.assertTrue(System.currentTimeMillis() - s > 2000);
    }

    @Test
    public void testPollFromAnyWithName() throws InterruptedException {
        final RBlockingQueue<Integer> queue1 = redisson.getBlockingQueue("queue:pollany");
        Executors.newSingleThreadScheduledExecutor().schedule(() -> {
            RBlockingQueue<Integer> queue2 = redisson.getBlockingQueue("queue:pollany1");
            RBlockingQueue<Integer> queue3 = redisson.getBlockingQueue("queue:pollany2");
            Assertions.assertDoesNotThrow(() -> {
                queue3.put(2);
                queue1.put(1);
                queue2.put(3);
            });
        }, 3, TimeUnit.SECONDS);

        long s = System.currentTimeMillis();
        Entry<String, Integer> r = queue1.pollFromAnyWithName(Duration.ofSeconds(4), "queue:pollany1", "queue:pollany2");

        assertThat(r.getKey()).isEqualTo("queue:pollany2");
        assertThat(r.getValue()).isEqualTo(2);
        Assertions.assertTrue(System.currentTimeMillis() - s > 2000);
    }

    @Test
    @Timeout(60)
    public void testPollFromAnyWithNameReachesLastQueueOnCluster() {
        // On a cluster every name is polled in turn with a 1 second block, so the timeout doubles
        // as a budget of attempts. With a timeout shorter than the number of names the last ones
        // were never polled at all and an element sitting there was reported as absent. A single
        // node answers straight away here, because BLPOP inspects every key before it blocks.
        testInCluster(client -> {
            RBlockingQueue<String> first = client.getBlockingQueue("queue:clusterPollAny1");
            RBlockingQueue<String> second = client.getBlockingQueue("queue:clusterPollAny2");
            RBlockingQueue<String> third = client.getBlockingQueue("queue:clusterPollAny3");
            first.clear();
            second.clear();
            third.clear();
            // only the queue that the old rotation could never reach holds an element
            third.add("hello");

            long startTime = System.currentTimeMillis();
            Entry<String, String> r;
            try {
                r = first.pollFromAnyWithName(Duration.ofSeconds(2),
                        "queue:clusterPollAny2", "queue:clusterPollAny3");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }

            assertThat(r).isNotNull();
            assertThat(r.getKey()).isEqualTo("queue:clusterPollAny3");
            assertThat(r.getValue()).isEqualTo("hello");
            // an element that is already there is returned without blocking on the names before it
            assertThat(System.currentTimeMillis() - startTime).isLessThan(1000);
        });
    }

    @Test
    @Timeout(60)
    public void testPollFromAnyWithNameSeesElementAddedWhileWaitingOnCluster() {
        // The case above is an element that is already in a queue when the call starts. This one
        // arrives while the call is waiting, in a name the rotation does not get to, and the call
        // returned null at the deadline with the element still sitting there. testPollFromAnyWithName
        // is the single node counterpart and passes, because there one BLPOP covers every key and
        // the push itself wakes it.
        testInCluster(client -> {
            RBlockingQueue<String> first = client.getBlockingQueue("queue:clusterPollAnyLate1");
            RBlockingQueue<String> second = client.getBlockingQueue("queue:clusterPollAnyLate2");
            RBlockingQueue<String> third = client.getBlockingQueue("queue:clusterPollAnyLate3");
            first.clear();
            second.clear();
            third.clear();

            Executors.newSingleThreadScheduledExecutor().schedule(
                    () -> third.add("hello"), 500, TimeUnit.MILLISECONDS);

            long startTime = System.currentTimeMillis();
            Entry<String, String> r;
            try {
                r = first.pollFromAnyWithName(Duration.ofSeconds(2),
                        "queue:clusterPollAnyLate2", "queue:clusterPollAnyLate3");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }

            assertThat(r).isNotNull();
            assertThat(r.getKey()).isEqualTo("queue:clusterPollAnyLate3");
            assertThat(r.getValue()).isEqualTo("hello");
            assertThat(System.currentTimeMillis() - startTime).isLessThan(4000);
        });
    }

    @Test
    @Timeout(60)
    public void testPollFromAnyWithNameStopsAtTimeoutOnCluster() {
        // Reaching every name must not cost a blocking attempt per name, otherwise the timeout
        // turns from an upper bound into a lower one: five empty names would keep a two second
        // poll busy for five seconds. Contract is "waiting up to the specified wait time".
        testInCluster(client -> {
            String[] others = {"queue:clusterPollAnyEmpty2", "queue:clusterPollAnyEmpty3",
                               "queue:clusterPollAnyEmpty4", "queue:clusterPollAnyEmpty5"};
            RBlockingQueue<String> first = client.getBlockingQueue("queue:clusterPollAnyEmpty1");
            first.clear();
            for (String other : others) {
                client.getBlockingQueue(other).clear();
            }

            long startTime = System.currentTimeMillis();
            Entry<String, String> r;
            try {
                r = first.pollFromAnyWithName(Duration.ofSeconds(2), others);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }

            assertThat(r).isNull();
            assertThat(System.currentTimeMillis() - startTime).isBetween(1900L, 4000L);
        });
    }

    @Test
    public void testPollLastFromAnyWithName() throws InterruptedException {
        RBlockingQueue<Integer> queue1 = redisson.getBlockingQueue("queue:polLast");
        RBlockingQueue<Integer> queue2 = redisson.getBlockingQueue("queue:polLast1");
        RBlockingQueue<Integer> queue3 = redisson.getBlockingQueue("queue:polLast2");
        queue3.put(1);
        queue3.put(2);
        queue3.put(3);
        queue1.put(4);
        queue1.put(5);
        queue1.put(6);
        queue2.put(7);

        Entry<String, Integer> r = queue1.pollLastFromAnyWithName(Duration.ofSeconds(4), "queue:polLast1", "queue:polpolLast2");
        assertThat(r.getKey()).isEqualTo("queue:polLast");
        assertThat(r.getValue()).isEqualTo(6);

        Entry<String, Integer> r2 = queue2.pollLastFromAnyWithName(Duration.ofSeconds(4), "queue:polLast", "queue:polLast2");
        assertThat(r2.getKey()).isEqualTo("queue:polLast1");
        assertThat(r2.getValue()).isEqualTo(7);

        Entry<String, Integer> r3 = queue2.pollLastFromAnyWithName(Duration.ofSeconds(4), "queue:polLast2", "queue:polLast");
        assertThat(r3.getKey()).isEqualTo("queue:polLast2");
        assertThat(r3.getValue()).isEqualTo(3);

    }

    @Test
    public void testPollFirstFromAny() throws InterruptedException {
        RBlockingQueue<Integer> queue1 = redisson.getBlockingQueue("queue:pollany");
        RBlockingQueue<Integer> queue2 = redisson.getBlockingQueue("queue:pollany1");
        RBlockingQueue<Integer> queue3 = redisson.getBlockingQueue("queue:pollany2");
        Assertions.assertDoesNotThrow(() -> {
            queue3.put(1);
            queue3.put(2);
            queue3.put(3);
            queue1.put(4);
            queue1.put(5);
            queue1.put(6);
            queue2.put(7);
            queue2.put(8);
            queue2.put(9);
        });

        Map<String, List<Integer>> res = queue1.pollFirstFromAny(Duration.ofSeconds(4), 2, "queue:pollany1", "queue:pollany2");
        assertThat(res.get("queue:pollany")).containsExactly(4, 5);
        queue1.clear();
        Map<String, List<Integer>> res2 = queue1.pollFirstFromAny(Duration.ofSeconds(4), 2);
        assertThat(res2).isNull();
    }

    @Test
    public void testPollLastFromAny() throws InterruptedException {
        RBlockingQueue<Integer> queue1 = redisson.getBlockingQueue("queue:pollany");
        RBlockingQueue<Integer> queue2 = redisson.getBlockingQueue("queue:pollany1");
        RBlockingQueue<Integer> queue3 = redisson.getBlockingQueue("queue:pollany2");
        queue3.put(1);
        queue3.put(2);
        queue3.put(3);
        queue1.put(4);
        queue1.put(5);
        queue1.put(6);
        queue2.put(7);
        queue2.put(8);
        queue2.put(9);

        Map<String, List<Integer>> res = queue1.pollLastFromAny(Duration.ofSeconds(4), 2, "queue:pollany1", "queue:pollany2");
        assertThat(res.get("queue:pollany")).containsExactly(6, 5);
    }

    @Test
    public void testTake() throws InterruptedException {
        RBlockingQueue<Integer> queue1 = getQueue();
        Executors.newSingleThreadScheduledExecutor().schedule(() -> {
            RBlockingQueue<Integer> queue = getQueue();
            try {
                queue.put(3);
            } catch (InterruptedException e) {
                // TODO Auto-generated catch block
                e.printStackTrace();
            }
        }, 10, TimeUnit.SECONDS);

        long s = System.currentTimeMillis();
        int l = queue1.take();

        Assertions.assertEquals(3, l);
        Assertions.assertTrue(System.currentTimeMillis() - s > 9000);
    }

    @Test
    public void testPoll() throws InterruptedException {
        RBlockingQueue<Integer> queue1 = getQueue();
        queue1.put(1);
        Assertions.assertEquals((Integer)1, queue1.poll(2, TimeUnit.SECONDS));

        long s = System.currentTimeMillis();
        Assertions.assertNull(queue1.poll(5, TimeUnit.SECONDS));
        Assertions.assertTrue(System.currentTimeMillis() - s > 4900);
    }
    @Test
    public void testAwait() throws InterruptedException {
        RBlockingQueue<Integer> queue1 = getQueue();
        queue1.put(1);

        Assertions.assertEquals((Integer)1, queue1.poll(10, TimeUnit.SECONDS));
    }

    @Test
    public void testPollLastAndOfferFirstTo() throws InterruptedException {
        final RBlockingQueue<Integer> queue1 = redisson.getBlockingQueue("{queue}1");
        Executors.newSingleThreadScheduledExecutor().schedule(() -> {
            try {
                queue1.put(3);
            } catch (InterruptedException e) {
                // TODO Auto-generated catch block
                e.printStackTrace();
            }
        }, 5, TimeUnit.SECONDS);

        RBlockingQueue<Integer> queue2 = redisson.getBlockingQueue("{queue}2");
        queue2.put(4);
        queue2.put(5);
        queue2.put(6);

        Integer value = queue1.pollLastAndOfferFirstTo(queue2.getName(), 5, TimeUnit.SECONDS);
        assertThat(value).isEqualTo(3);
        assertThat(queue2).containsExactly(3, 4, 5, 6);

        RBlockingQueue<Integer> queue3 = redisson.getBlockingQueue("{queue}1");
        Integer value1 = queue3.pollLastAndOfferFirstTo(queue2.getName(), 1, TimeUnit.SECONDS);
        assertThat(value1).isNull();
    }
    
    @Test
    public void testTakeLastAndOfferFirstTo() throws InterruptedException {
        final RBlockingQueue<Integer> queue1 = redisson.getBlockingQueue("{queue}1");
        Executors.newSingleThreadScheduledExecutor().schedule(() -> {
            try {
                queue1.put(3);
            } catch (InterruptedException e) {
                // TODO Auto-generated catch block
                e.printStackTrace();
            }
        }, 3, TimeUnit.SECONDS);

        RBlockingQueue<Integer> queue2 = redisson.getBlockingQueue("{queue}2");
        queue2.put(4);
        queue2.put(5);
        queue2.put(6);

        long startTime = System.currentTimeMillis();
        Integer value = queue1.takeLastAndOfferFirstTo(queue2.getName());
        assertThat(System.currentTimeMillis() - startTime).isBetween(2900L, 3500L);
        assertThat(value).isEqualTo(3);
        assertThat(queue2).containsExactly(3, 4, 5, 6);
    }

    @Test
    public void testDrainToSingle() {
        RBlockingQueue<Integer> queue = getQueue();
        Assertions.assertTrue(queue.add(1));
        Assertions.assertEquals(1, queue.size());
        Set<Integer> batch = new HashSet<Integer>();
        int count = queue.drainTo(batch);
        Assertions.assertEquals(1, count);
        Assertions.assertEquals(1, batch.size());
        Assertions.assertTrue(queue.isEmpty());
    }
    
    @Test
    public void testDrainTo() {
        RBlockingQueue<Integer> queue = getQueue();
        for (int i = 0 ; i < 100; i++) {
            queue.offer(i);
        }
        Assertions.assertEquals(100, queue.size());
        Set<Integer> batch = new HashSet<Integer>();
        int count = queue.drainTo(batch, 10);
        Assertions.assertEquals(10, count);
        Assertions.assertEquals(10, batch.size());
        Assertions.assertEquals(90, queue.size());
        queue.drainTo(batch, 10);
        queue.drainTo(batch, 20);
        queue.drainTo(batch, 60);
        Assertions.assertEquals(0, queue.size());
    }

    @Test
    public void testDrainToCollection() throws Exception {
        RBlockingQueue<Object> queue1 = getQueue();
        queue1.put(1);
        queue1.put(2L);
        queue1.put("e");

        ArrayList<Object> dst = new ArrayList<Object>();
        queue1.drainTo(dst);
        assertThat(dst).containsExactly(1, 2L, "e");
        Assertions.assertEquals(0, queue1.size());
    }

    @Test
    public void testDrainToCollectionLimited() throws Exception {
        RBlockingQueue<Object> queue1 = getQueue();
        queue1.put(1);
        queue1.put(2L);
        queue1.put("e");

        ArrayList<Object> dst = new ArrayList<Object>();
        queue1.drainTo(dst, 2);
        assertThat(dst).containsExactly(1, 2L);
        Assertions.assertEquals(1, queue1.size());

        dst.clear();
        queue1.drainTo(dst, 2);
        assertThat(dst).containsExactly("e");
    }
    
    @Test
    public void testSingleCharAsKeyName() {
        String value = "Long Test Message;Long Test Message;Long Test Message;"
                + "Long Test Message;Long Test Message;Long Test Message;Long "
                + "Test Message;Long Test Message;Long Test Message;Long Test "
                + "Message;Long Test Message;Long Test Message;Long Test Messa"
                + "ge;Long Test Message;Long Test Message;Long Test Message;Lo"
                + "ng Test Message;Long Test Message;Long Test Message;Long Te"
                + "st Message;Long Test Message;Long Test Message;Long Test Me"
                + "ssage;Long Test Message;Long Test Message;Long Test Message"
                + ";Long Test Message;Long Test Message;Long Test Message;Long"
                + " Test Message;Long Test Message;Long Test Message;Long Test"
                + " Message;Long Test Message;Long Test Message;Long Test Mess"
                + "age;";
        try {
            for (int i = 0; i < 10; i++) {
                System.out.println("Iteration: " + i);
                RBlockingQueue<String> q = getQueue(String.valueOf(i));
                q.add(value);
                System.out.println("Message added to [" + i + "]");
                q.expire(Duration.ofMinutes(1));
                System.out.println("Expiry set to [" + i + "]");
                String poll = q.poll(1, TimeUnit.SECONDS);
                System.out.println("Message polled from [" + i + "]" + poll);
                Assertions.assertEquals(value, poll);
            }
        } catch (Exception e) {
            Assertions.fail(e.getLocalizedMessage());
        }
    }

    @Test
    public void testSubscribeOnElements() {
        RBlockingQueue<Integer> q = redisson.getBlockingQueue("test");
        Set<Integer> values = new HashSet<>();
        int listnerId = q.subscribeOnElements(v -> {
            values.add(v);
        });

        for (int i = 0; i < 10; i++) {
            q.add(i);
        }

        Awaitility.await().atMost(Duration.ofSeconds(2)).until(() -> {
            return values.size() == 10;
        });

        q.unsubscribe(listnerId);

        q.add(11);
        q.add(12);

        assertThat(values).hasSize(10);
    }

    @Test
    public void testSubscribeOnElementsConsumerCancellationException() {
        Logger logger = (Logger) LoggerFactory.getLogger(ElementsSubscribeService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            RBlockingQueue<Integer> q = getQueue("test-cancellation");
            Set<Integer> values = Collections.synchronizedSet(new HashSet<>());
            AtomicBoolean first = new AtomicBoolean(true);
            int listenerId = q.subscribeOnElements(v -> {
                if (first.compareAndSet(true, false)) {
                    // The consumer stage completes exceptionally with a
                    // CancellationException while the listener stays registered:
                    // polling must continue instead of stopping silently.
                    return CompletableFuture.failedFuture(new CancellationException());
                }
                values.add(v);
                return CompletableFuture.completedFuture(null);
            });

            q.add(1);
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> !first.get());

            q.add(2);
            q.add(3);

            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> {
                return values.contains(2) && values.contains(3);
            });

            // A CancellationException from the consumer itself is a real failure
            // and must be logged at ERROR, unlike a cancelled poll.
            assertThat(appender.list)
                    .anyMatch(event -> event.getLevel() == Level.ERROR);

            q.unsubscribe(listenerId);
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    public void testUnsubscribeWhilePollPendingDoesNotLogError() throws InterruptedException {
        Logger logger = (Logger) LoggerFactory.getLogger(ElementsSubscribeService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            RBlockingQueue<Integer> q = getQueue("test-unsubscribe");
            // Function variant: the one that logs poll failures at ERROR.
            // The queue stays empty, so the poll is still pending at unsubscribe.
            int listenerId = q.subscribeOnElements(v -> { return CompletableFuture.completedFuture(null); });

            Thread.sleep(500);
            q.unsubscribe(listenerId);

            // On master the cancelled poll is logged at ERROR immediately and a
            // resubscribe is scheduled 1 second later; wait past both.
            Thread.sleep(1500);
            assertThat(appender.list)
                    .noneMatch(event -> event.getLevel() == Level.ERROR);
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    public void testConsumerFailureAfterUnsubscribeIsLogged() throws InterruptedException {
        Logger logger = (Logger) LoggerFactory.getLogger(ElementsSubscribeService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            RBlockingQueue<Integer> q = getQueue("test-unsubscribe-consumer-failure");
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            int listenerId = q.subscribeOnElements(v -> {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return CompletableFuture.failedFuture(
                        new RuntimeException("consumer failure after unsubscribe"));
            });

            q.add(1);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            // The element is already removed from the queue and the consumer
            // is still processing it; unsubscribing now must not silently
            // drop the consumer failure that follows.
            q.unsubscribe(listenerId);
            release.countDown();

            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() ->
                    appender.list.stream()
                            .anyMatch(event -> event.getLevel() == Level.ERROR));
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    public void testMoveTimeout() {
        RBlockingQueue<Integer> queue = getQueue();
        RQueue<Integer> destination = redisson.getQueue("destination");

        long start = System.currentTimeMillis();
        List<Integer> elements = queue.move(Duration.ofSeconds(1),
                                            QueueMoveElementsArgs.to(destination.getName())
                                                                 .count(1));
        long elapsed = System.currentTimeMillis() - start;

        assertThat(elements).isEmpty();
        assertThat(elapsed).isGreaterThanOrEqualTo(900);
        assertThat(destination).isEmpty();
    }

    @Test
    @Timeout(30)
    public void testMoveSubSecondTimeout() {
        RBlockingQueue<Integer> queue = getQueue();
        RQueue<Integer> destination = redisson.getQueue("destination");

        // sub-second timeouts must round up to 1 second rather than truncate
        // to 0, which BLMOVEM treats as "block indefinitely"
        List<Integer> elements = queue.move(Duration.ofMillis(500),
                                            QueueMoveElementsArgs.to(destination.getName())
                                                                 .count(1));

        assertThat(elements).isEmpty();
        assertThat(destination).isEmpty();
    }

    @Test
    public void testMoveWaitsForElement() {
        RBlockingQueue<Integer> queue = getQueue();
        RQueue<Integer> destination = redisson.getQueue("destination");

        Executors.newSingleThreadScheduledExecutor().schedule(() -> {
            queue.addAll(Arrays.asList(1, 2, 3));
        }, 2, TimeUnit.SECONDS);

        List<Integer> elements = queue.move(Duration.ofSeconds(10),
                                            QueueMoveElementsArgs.to(destination.getName())
                                                                 .count(2));

        assertThat(elements).isNotEmpty();
        assertThat(destination).isNotEmpty();
    }

    @Test
    public void testMoveExactlyWaitsForEnoughElements() {
        RBlockingQueue<Integer> queue = getQueue();
        RQueue<Integer> destination = redisson.getQueue("destination");
        queue.add(1);

        List<Integer> tooFew = queue.move(Duration.ofSeconds(1),
                                          QueueMoveElementsArgs.to(destination.getName())
                                                               .exactly(3));
        assertThat(tooFew).isEmpty();
        assertThat(queue).containsExactly(1);

        Executors.newSingleThreadScheduledExecutor().schedule(() -> {
            queue.addAll(Arrays.asList(2, 3));
        }, 2, TimeUnit.SECONDS);

        List<Integer> elements = queue.move(Duration.ofSeconds(10),
                                            QueueMoveElementsArgs.to(destination.getName())
                                                                 .exactly(3));

        assertThat(elements).containsExactly(1, 2, 3);
        assertThat(queue).isEmpty();
        assertThat(destination).containsExactly(1, 2, 3);
    }

}
