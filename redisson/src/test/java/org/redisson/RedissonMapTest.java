package org.redisson;

import org.awaitility.Awaitility;
import org.awaitility.Durations;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.redisson.api.AsyncIterator;
import org.redisson.api.MapOptions;
import org.redisson.api.MapOptions.WriteMode;
import org.redisson.api.RMap;
import org.redisson.api.RedissonClient;
import org.redisson.api.map.MapLoader;
import org.redisson.api.map.MapLoaderAsync;
import org.redisson.api.map.MapWriter;
import org.redisson.api.listener.MapIncrListener;
import org.redisson.api.listener.MapPutListener;
import org.redisson.api.listener.MapRemoveListener;
import org.redisson.client.codec.Codec;
import org.redisson.client.codec.LongCodec;
import org.redisson.client.codec.StringCodec;
import org.redisson.codec.CompositeCodec;
import org.redisson.codec.JsonJacksonCodec;
import org.redisson.config.Config;
import org.testcontainers.containers.GenericContainer;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.AbstractMap;

public class RedissonMapTest extends BaseMapTest {

    @Test
    public void testLoadAllRefillsFreedSlot() throws Exception {
        checkLoadAllRefillsFreedSlot(true);
        checkLoadAllRefillsFreedSlot(false);
    }

    private void checkLoadAllRefillsFreedSlot(boolean explicitKeys) throws Exception {
        Map<Integer, Integer> values = new LinkedHashMap<>();
        values.put(1, 1);
        values.put(2, 2);
        values.put(3, 3);
        CompletableFuture<Integer> slow = new CompletableFuture<>();
        CountDownLatch third = new CountDownLatch(1);
        MapLoaderAsync<Integer, Integer> loader = new MapLoaderAsync<Integer, Integer>() {
            @Override
            public CompletionStage<Integer> load(Integer key) {
                if (key == 3) {
                    third.countDown();
                }
                if (key == 1) {
                    return slow;
                }
                return CompletableFuture.completedFuture(key);
            }

            @Override
            public AsyncIterator<Integer> loadAllKeys() {
                return createMapLoaderAsync(values).loadAllKeys();
            }
        };
        RMap<Integer, Integer> map = redisson.getMap(org.redisson.api.options.MapOptions
                .<Integer, Integer>name("refill" + explicitKeys).loaderAsync(loader));
        CompletableFuture<Void> result;
        if (explicitKeys) {
            result = map.loadAllAsync(values.keySet(), true, 2).toCompletableFuture();
        } else {
            result = map.loadAllAsync(true, 2).toCompletableFuture();
        }
        try {
            assertThat(third.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(result).isNotDone();
        } finally {
            slow.complete(1);
        }
        result.get(5, TimeUnit.SECONDS);
        assertThat(map.size()).isEqualTo(3);
    }

    @Test
    public void testLoadAllWaitsForPendingIteratorAfterConcurrentLoads() throws Exception {
        int parallelism = 4;
        CountDownLatch started = new CountDownLatch(parallelism);
        CompletableFuture<Void> release = new CompletableFuture<>();
        CompletableFuture<Boolean> lastRead = new CompletableFuture<>();
        AtomicInteger reads = new AtomicInteger();
        MapLoaderAsync<Integer, Integer> loader = new MapLoaderAsync<Integer, Integer>() {
            @Override
            public CompletionStage<Integer> load(Integer key) {
                started.countDown();
                return release.thenApply(r -> key);
            }

            @Override
            public AsyncIterator<Integer> loadAllKeys() {
                return new AsyncIterator<Integer>() {
                    private int key;

                    @Override
                    public CompletionStage<Boolean> hasNext() {
                        if (reads.incrementAndGet() <= parallelism) {
                            return CompletableFuture.completedFuture(true);
                        }
                        return lastRead;
                    }

                    @Override
                    public CompletionStage<Integer> next() {
                        return CompletableFuture.completedFuture(++key);
                    }
                };
            }
        };
        RMap<Integer, Integer> map = redisson.getMap(org.redisson.api.options.MapOptions
                .<Integer, Integer>name("pendingIterator").loaderAsync(loader));
        CompletableFuture<Void> result = map.loadAllAsync(true, parallelism).toCompletableFuture();
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(reads.get()).isEqualTo(parallelism);
            release.complete(null);
            Awaitility.await().atMost(Duration.ofSeconds(5))
                    .until(() -> reads.get() > parallelism && map.size() == parallelism);
            assertThat(result).isNotDone();
        } finally {
            release.complete(null);
            lastRead.complete(false);
        }
        result.get(5, TimeUnit.SECONDS);
        assertThat(reads.get()).isEqualTo(parallelism + 1);
        assertThat(map.readAllValues()).containsExactlyInAnyOrder(1, 2, 3, 4);
    }

    @Test
    public void testLoadAllDoesNotRequireSharedExecutor() throws Exception {
        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        RedissonClient client = Redisson.create(new Config(redisson.getConfig()).setExecutor(executor));
        try {
            RMap<Integer, Integer> map = client.getMap(org.redisson.api.options.MapOptions
                    .<Integer, Integer>name("fromExecutor").loader(createMapLoader(Map.of(1, 10, 2, 20))));
            java.util.concurrent.Future<?> result = executor.submit(() -> map.loadAll(true, 1));
            try {
                result.get(5, TimeUnit.SECONDS);
                assertThat(map.size()).isEqualTo(2);
            } finally {
                result.cancel(true);
            }
        } finally {
            client.shutdown();
            executor.shutdownNow();
        }
    }

    @Test
    public void testLoadAllReleasesIdleWorkersWhileWaitingForKeyLock() throws Exception {
        int refreshes = 4;
        CountDownLatch otherKeys = new CountDownLatch(refreshes);
        CountDownLatch lockedKeys = new CountDownLatch(refreshes);
        Queue<Thread> workers = new ConcurrentLinkedQueue<>();
        MapLoader<Integer, Integer> loader = new MapLoader<Integer, Integer>() {
            @Override
            public Integer load(Integer key) {
                if (key == 1) {
                    lockedKeys.countDown();
                } else {
                    workers.add(Thread.currentThread());
                    otherKeys.countDown();
                }
                return key;
            }

            @Override
            public Iterable<Integer> loadAllKeys() {
                workers.add(Thread.currentThread());
                return List.of(1, 2);
            }
        };
        RMap<Integer, Integer> map = redisson.getMap(org.redisson.api.options.MapOptions
                .<Integer, Integer>name("refreshWhileLocked").loader(loader));
        RedissonClient owner = Redisson.create(new Config(redisson.getConfig()));
        List<CompletableFuture<Void>> calls = new ArrayList<>();
        try {
            RedissonLock lock = (RedissonLock) owner.getMap(map.getName()).getLock(1);
            lock.lock();
            try {
                for (int i = 0; i < refreshes; i++) {
                    calls.add(map.loadAllAsync(true, 2).toCompletableFuture());
                }
                assertThat(otherKeys.await(5, TimeUnit.SECONDS)).isTrue();
                Awaitility.await().atMost(5, TimeUnit.SECONDS)
                        .until(() -> workers.stream().noneMatch(Thread::isAlive));
                assertThat(lockedKeys.getCount()).isEqualTo(refreshes);
                assertThat(calls).allMatch(call -> !call.isDone());
            } finally {
                lock.unlock();
            }

            CompletableFuture.allOf(calls.toArray(new CompletableFuture<?>[0])).get(10, TimeUnit.SECONDS);
            assertThat(lockedKeys.getCount()).isZero();
            assertThat(map.readAllMap()).containsExactlyInAnyOrderEntriesOf(Map.of(1, 1, 2, 2));
        } finally {
            owner.shutdown();
        }
    }

    @Test
    public void testLoadAllShutdownWhileWaitingForKeyLock() throws Exception {
        CompletableFuture<Thread> worker = new CompletableFuture<>();
        MapLoader<Integer, Integer> loader = new MapLoader<Integer, Integer>() {
            @Override
            public Integer load(Integer key) {
                return key;
            }

            @Override
            public Iterable<Integer> loadAllKeys() {
                worker.complete(Thread.currentThread());
                return List.of(1);
            }
        };
        RedissonClient client = Redisson.create(new Config(redisson.getConfig()));
        RMap<Integer, Integer> map = client.getMap(org.redisson.api.options.MapOptions
                .<Integer, Integer>name("waitingForLoad").loader(loader));
        RedissonLock lock = (RedissonLock) redisson.getMap(map.getName()).getLock(1);
        lock.lock();
        try {
            CompletableFuture<Void> result = map.loadAllAsync(true, 1).toCompletableFuture();
            try {
                Thread thread = worker.get(5, TimeUnit.SECONDS);
                Awaitility.await().atMost(5, TimeUnit.SECONDS)
                        .until(() -> redisson.getTopic(lock.getChannelName()).countSubscribers() > 0);
                client.shutdown(0, 2, TimeUnit.SECONDS);
                ExecutionException failure = Assertions.assertThrows(ExecutionException.class,
                        () -> result.get(3, TimeUnit.SECONDS));
                assertThat(failure.getCause()).isInstanceOf(RedissonShutdownException.class);
                assertThat(thread.isDaemon()).isTrue();
                Awaitility.await().atMost(3, TimeUnit.SECONDS).until(() -> !thread.isAlive());
                assertThat(map.loadAllAsync(Set.of(1), true, 1).toCompletableFuture()).isCompletedExceptionally();
            } finally {
                result.cancel(false);
            }
        } finally {
            lock.unlock();
            client.shutdown();
        }
    }

    @Test
    public void testConcurrentLoadAllSerializesRefreshOfSameKey() throws Exception {
        CompletableFuture<Integer> first = new CompletableFuture<>();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch second = new CountDownLatch(1);
        MapLoaderAsync<Integer, Integer> loader = new MapLoaderAsync<Integer, Integer>() {
            @Override
            public CompletionStage<Integer> load(Integer key) {
                if (started.getCount() != 0) {
                    started.countDown();
                    return first;
                }
                second.countDown();
                return CompletableFuture.completedFuture(2);
            }

            @Override
            public AsyncIterator<Integer> loadAllKeys() {
                return createMapLoaderAsync(Map.of(1, 1)).loadAllKeys();
            }
        };
        RedissonClient client = Redisson.create(new Config(redisson.getConfig()).setThreads(1));
        try {
            RMap<Integer, Integer> map = client.getMap(org.redisson.api.options.MapOptions
                    .<Integer, Integer>name("refresh").loaderAsync(loader));
            CompletableFuture<Void> a = map.loadAllAsync(Set.of(1), true, 1).toCompletableFuture();
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            CompletableFuture<Void> b = map.loadAllAsync(Set.of(1), true, 1).toCompletableFuture();
            try {
                assertThat(second.await(500, TimeUnit.MILLISECONDS)).isFalse();
            } finally {
                first.complete(1);
            }
            CompletableFuture.allOf(a, b).get(5, TimeUnit.SECONDS);
            assertThat(map.get(1)).isEqualTo(2);
        } finally {
            client.shutdown();
        }
    }

    @Test
    public void testLoadAllLimitsConcurrentLoads() throws Exception {
        CountDownLatch firstTwo = new CountDownLatch(2);
        CountDownLatch third = new CountDownLatch(3);
        CountDownLatch release = new CountDownLatch(1);
        MapLoader<Integer, Integer> loader = new MapLoader<Integer, Integer>() {
            @Override
            public Integer load(Integer key) {
                firstTwo.countDown();
                third.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Loader was not released");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                return key;
            }

            @Override
            public Iterable<Integer> loadAllKeys() {
                return Arrays.asList(1, 2, 3, 4, 5);
            }
        };
        RMap<Integer, Integer> map = redisson.getMap(org.redisson.api.options.MapOptions
                .<Integer, Integer>name("limited").loader(loader));
        CompletableFuture<Void> result = map.loadAllAsync(true, 2).toCompletableFuture();
        try {
            assertThat(firstTwo.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(third.await(500, TimeUnit.MILLISECONDS)).isFalse();
        } finally {
            release.countDown();
        }
        result.get(10, TimeUnit.SECONDS);
        assertThat(map.readAllValues()).containsExactlyInAnyOrder(1, 2, 3, 4, 5);
    }

    @Test
    public void testLoadAllExplicitKeysSkipsNullAndKeepsExistingValues() {
        RMap<Integer, Integer> map = getLoaderTestMap("specified", Map.of(1, 10, 2, 20, 3, 30));
        map.put(1, 100);
        map.loadAll(new LinkedHashSet<>(Arrays.asList(1, null, 2)), false, 1);
        assertThat(map.readAllMap()).containsExactlyInAnyOrderEntriesOf(Map.of(1, 100, 2, 20));
    }

    @Test
    public void testLoadAllSkipsNullAsyncKeyAndContinues() throws Exception {
        Map<Integer, Integer> values = new LinkedHashMap<>();
        values.put(null, 0);
        for (int i = 1; i <= 256; i++) {
            values.put(i, i);
        }
        RMap<Integer, Integer> map = getLoaderAsyncTestMap("asyncKeys", values);
        map.loadAllAsync(true, 4).toCompletableFuture().get(15, TimeUnit.SECONDS);
        assertThat(map.size()).isEqualTo(256);
        assertThat(map.readAllMap()).containsEntry(256, 256);
    }

    @Test
    public void testLoadAllPropagatesIteratorFailure() {
        RMap<Integer, Integer> map = getLoaderTestMap("failedIterator", Map.of(1, 10));
        Set<Integer> keys = new HashSet<Integer>() {
            @Override
            public Iterator<Integer> iterator() {
                throw new IllegalStateException("unavailable");
            }
        };
        ExecutionException failure = Assertions.assertThrows(ExecutionException.class, () ->
                map.loadAllAsync(keys, true, 2).toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertThat(failure.getCause()).isInstanceOf(IllegalStateException.class).hasMessage("unavailable");
    }

    @Test
    public void testLoadAllRejectsNonPositiveParallelism() {
        RMap<Integer, Integer> map = getLoaderTestMap("invalid", Map.of(1, 10));
        Assertions.assertThrows(IllegalArgumentException.class, () -> map.loadAllAsync(true, 0));
        Assertions.assertThrows(IllegalArgumentException.class, () -> map.loadAllAsync(Set.of(1), true, -1));

        RMap<Integer, Integer> asyncMap = getLoaderAsyncTestMap("invalidAsync", Map.of());
        Assertions.assertThrows(IllegalArgumentException.class, () -> asyncMap.loadAllAsync(true, 0));
        Assertions.assertThrows(IllegalArgumentException.class, () -> asyncMap.loadAllAsync(false, -1));
    }

    @Test
    public void testAddAndGetMixedNumberTypes() {
        RMap<String, Object> map = redisson.getMap("testAddAndGetMixedNumberTypes", StringCodec.INSTANCE);

        map.put("key1", 10);
        assertThat(map.addAndGet("key1", 1)).isEqualTo(11);

        map.put("key2", 10.1);
        assertThat(map.addAndGet("key2", 1)).isEqualTo(11.1);

        map.put("key3", 20.1);
        assertThat(map.addAndGet("key3", -10L)).isEqualTo(10.1);

        map.put("key4", 20L);
        assertThat(map.addAndGet("key4", -10L)).isEqualTo(10L);

        map.put("key5", 10.5f);
        assertThat(map.addAndGet("key5", 1)).isEqualTo(11.5);

        assertThat(map.addAndGet("key6", 1)).isEqualTo(1);
    }

    @Test
    public void testAddAndGetJsonCodec() {
        CompositeCodec codec = new CompositeCodec(StringCodec.INSTANCE, JsonJacksonCodec.INSTANCE, JsonJacksonCodec.INSTANCE);
        RMap<String, Object> map = redisson.getMap("testAddAndGetJsonCodec", codec);

        map.put("key1", 10);
        assertThat(map.addAndGet("key1", 1)).isEqualTo(11);

        map.put("key2", 10.1);
        assertThat(map.addAndGet("key2", 1)).isEqualTo(11.1);

        map.put("key3", 10.1);
        assertThat(map.addAndGet("key3", -10)).isEqualTo(0.1);

        map.put("key4", 20.1);
        assertThat(map.addAndGet("key4", -10L)).isEqualTo(10.1);
    }

    @Test
    public void testAddAndGetMapWriter() {
        Map<Long, Long> storage = new HashMap<>();
        storage.put(1L, 1L);
        storage.put(2L, 2L);
        storage.put(3L, 3L);

        RMap<Long, Long> map = getWriteBehindAsyncTestMap("test", storage);

        map.addAndGet(1L, 10L);
        Awaitility.waitAtMost(Durations.TWO_SECONDS).until(() -> storage.get(1L).equals(10L));
    }

    @Test
    public void testIncrListener() {
        testWithParams(redisson -> {
            Queue<String> nfs = new ConcurrentLinkedQueue<>();
            RMap<String, Double> map = redisson.getMap("testIncrListener", StringCodec.INSTANCE);

            int id = map.addListener((MapIncrListener) (name, fieldName) -> nfs.add(name + ":" + fieldName));

            map.addAndGet("1", 1D);
            Awaitility.waitAtMost(Durations.ONE_SECOND)
                    .untilAsserted(() -> assertThat(nfs).contains("testIncrListener:1"));

            nfs.clear();
            map.removeListener(id);
            map.addAndGet("1", 1D);

            Awaitility.await()
                    .during(Duration.ofMillis(500))
                    .atMost(Duration.ofSeconds(1))
                    .until(nfs::isEmpty);
        }, NOTIFY_KEYSPACE_EVENTS, "Th");
    }

    @Test
    public void testIncrListenerAsync() {
        testWithParams(redisson -> {
            Queue<String> nfs = new ConcurrentLinkedQueue<>();
            RMap<String, Double> map = redisson.getMap("testIncrListenerAsync", StringCodec.INSTANCE);

            int id = map.addListenerAsync((MapIncrListener) (name, fieldName) -> nfs.add(name + ":" + fieldName))
                    .toCompletableFuture().join();

            map.addAndGet("1", 1D);
            Awaitility.waitAtMost(Durations.ONE_SECOND)
                    .untilAsserted(() -> assertThat(nfs).contains("testIncrListenerAsync:1"));

            nfs.clear();
            map.removeListenerAsync(id).toCompletableFuture().join();
            map.addAndGet("1", 1D);

            Awaitility.await()
                    .during(Duration.ofMillis(500))
                    .atMost(Duration.ofSeconds(1))
                    .until(nfs::isEmpty);
        }, NOTIFY_KEYSPACE_EVENTS, "Th");
    }

    @Test
    public void testPutRemoveListener() {
        testWithParams(redisson -> {
            Queue<String> nfs = new ConcurrentLinkedQueue<>();
            RMap<String, String> map = redisson.getMap("testPutRemoveListener", StringCodec.INSTANCE);

            map.addListener((MapPutListener) (name, fieldName) -> nfs.add("put:" + name + ":" + fieldName));
            map.addListener((MapRemoveListener) (name, fieldName) -> nfs.add("remove:" + name + ":" + fieldName));

            map.put("1", "2");
            map.remove("1");

            Awaitility.waitAtMost(Durations.ONE_SECOND)
                    .untilAsserted(() -> assertThat(nfs)
                            .contains("put:testPutRemoveListener:1", "remove:testPutRemoveListener:1"));
        }, NOTIFY_KEYSPACE_EVENTS, "Th");
    }

    @Test
    public void testPutListenerWithKeyevent() {
        testWithParams(redisson -> {
            Queue<String> nfs = new ConcurrentLinkedQueue<>();
            RMap<String, String> map = redisson.getMap("testPutListenerWithKeyevent", StringCodec.INSTANCE);

            map.addListener((MapPutListener) (name, fieldName) -> nfs.add(name + ":" + fieldName));

            map.put("1", "2");

            Awaitility.waitAtMost(Durations.ONE_SECOND)
                    .untilAsserted(() -> assertThat(nfs).contains("testPutListenerWithKeyevent:null"));
        }, NOTIFY_KEYSPACE_EVENTS, "Eh");
    }

    @Test
    public void testPutListenerWithKeyeventAndSubkeyevent() {
        testWithParams(redisson -> {
            Queue<String> nfs = new ConcurrentLinkedQueue<>();
            RMap<String, String> map = redisson.getMap("testPutListenerWithKeyeventAndSubkeyevent", StringCodec.INSTANCE);

            map.addListener((MapPutListener) (name, fieldName) -> nfs.add(name + ":" + fieldName));

            map.put("1", "2");

            Awaitility.waitAtMost(Durations.ONE_SECOND)
                    .untilAsserted(() -> assertThat(nfs).containsExactly("testPutListenerWithKeyeventAndSubkeyevent:1"));
            Awaitility.await()
                    .during(Duration.ofMillis(200))
                    .atMost(Duration.ofSeconds(1))
                    .untilAsserted(() -> assertThat(nfs).containsExactly("testPutListenerWithKeyeventAndSubkeyevent:1"));
        }, NOTIFY_KEYSPACE_EVENTS, "TEh");
    }

    protected <K, V> MapWriter<K, V> createMapWriter(Map<K, V> map) {
        return new MapWriter<K, V>() {

            @Override
            public void write(Map<K, V> values) {
                map.putAll(values);
                System.out.println("map " + map);
            }

            @Override
            public void delete(Collection<K> keys) {
                for (K key : keys) {
                    map.remove(key);
                }
                System.out.println("delete " + keys + " map " + map);
            }

        };
    }

    protected <K, V> MapLoader<K, V> createMapLoader(Map<K, V> map) {
        return new MapLoader<K, V>() {
            @Override
            public V load(K key) {
                return map.get(key);
            }

            @Override
            public Iterable<K> loadAllKeys() {
                return map.keySet();
            }
        };
    }

    protected <K, V> RMap<K, V> getWriteBehindTestMap2(String name, Map<K, V> map) {
        MapOptions<K, V> options = MapOptions.<K, V>defaults()
                .writer(createMapWriter(map))
                .writeMode(WriteMode.WRITE_BEHIND);
        return redisson.getMap(name, LongCodec.INSTANCE, options);
    }

        @Override
    protected <K, V> RMap<K, V> getMap(String name) {
        return redisson.getMap(name);
    }

        @Override
    protected <K, V> RMap<K, V> getMap(String name, Codec codec) {
        return redisson.getMap(name, codec);
    }

    @Override
    protected <K, V, M extends RMap<K, V>> M getLoaderTestMap(String name, Map<K, V> map) {
        MapOptions<K, V> options = MapOptions.<K, V>defaults().loader(createMapLoader(map));
        return (M) redisson.getMap("test", options);
    }

    @Override
    protected <K, V> RMap<K, V> getLoaderAsyncTestMap(String name, Map<K, V> map) {
        MapOptions<K, V> options = MapOptions.<K, V>defaults().loaderAsync(createMapLoaderAsync(map));
        return redisson.getMap("test", options);
    }

    @Override
    protected <K, V> RMap<K, V> getWriterTestMap(String name, Map<K, V> map) {
        MapOptions<K, V> options = MapOptions.<K, V>defaults().writer(createMapWriter(map));
        return redisson.getMap("test", options);        
    }
    
    @Override
    protected <K, V> RMap<K, V> getWriteBehindTestMap(String name, Map<K, V> map) {
        MapOptions<K, V> options = MapOptions.<K, V>defaults()
                                    .writer(createMapWriter(map))
                                    .writeMode(WriteMode.WRITE_BEHIND);
        return redisson.getMap("test", options);        
    }

    @Override
    protected <K, V> RMap<K, V> getWriteBehindAsyncTestMap(String name, Map<K, V> map) {
        MapOptions<K, V> options = MapOptions.<K, V>defaults()
                .writerAsync(createMapWriterAsync(map))
                .writeMode(WriteMode.WRITE_BEHIND);
        return redisson.getMap("test", options);
    }

    @Test
    public void testEntrySet() {
        Map<Integer, String> map = redisson.getMap("simple12");
        map.put(1, "12");
        map.put(2, "33");
        map.put(3, "43");

        assertThat(map.entrySet().size()).isEqualTo(3);
        Map<Integer, String> testMap = new HashMap<Integer, String>(map);
        assertThat(map.entrySet()).containsExactlyElementsOf(testMap.entrySet());
    }

    @Test
    public void testValuesAsync() {
        RMap<Integer, String> map = redisson.getMap("simple12");
        map.put(1, "12");
        map.put(2, "33");
        map.put(3, "43");

        List<String> list = new ArrayList<>();
        AsyncIterator<String> iterator = map.valuesAsync();
        CompletionStage<Void> f = iterateAll(iterator, list);
        f.toCompletableFuture().join();

        assertThat(map.size()).isEqualTo(list.size());

    }

    @Test
    public void testValuesByCountAsync() {
        RMap<Integer, String> map = redisson.getMap("simple12");
        map.put(1, "12");
        map.put(2, "33");
        map.put(3, "43");

        List<String> list = new ArrayList<>();
        AsyncIterator<String> iterator = map.valuesAsync(2);
        CompletionStage<Void> f = iterateAll(iterator, list);
        f.toCompletableFuture().join();

        assertThat(list.size()).isEqualTo(3);

    }

    @Test
    public void testKeysAsync() {
        RMap<Integer, String> map = redisson.getMap("simple12");
        map.put(1, "12");
        map.put(2, "33");
        map.put(3, "43");

        List<Integer> list = new ArrayList<>();
        AsyncIterator<Integer> iterator = map.keysAsync();
        CompletionStage<Void> f = iterateAll(iterator, list);
        f.toCompletableFuture().join();

        assertThat(map.size()).isEqualTo(list.size());
        assertThat(list).containsExactlyInAnyOrder(1, 2, 3);
    }

    @Test
    public void testKeysByCountAsync() {
        RMap<Integer, String> map = redisson.getMap("simple12");
        map.put(1, "12");
        map.put(2, "33");
        map.put(3, "43");

        List<Integer> list = new ArrayList<>();
        AsyncIterator<Integer> iterator = map.keysAsync(2);
        CompletionStage<Void> f = iterateAll(iterator, list);
        f.toCompletableFuture().join();

        assertThat(list).containsExactlyInAnyOrder(1, 2, 3);
    }

    @Test
    public void testValuesByPatternAsync() {
        RMap<String, String> map = getMap("simple", StringCodec.INSTANCE);
        map.put("10", "100");
        map.put("20", "200");
        map.put("30", "300");

        List<String> list = new ArrayList<>();

        AsyncIterator<String> iterator = map.valuesAsync("?0");
        CompletionStage<Void> f = iterateAll(iterator, list);
        f.toCompletableFuture().join();
        assertThat(list).containsExactlyInAnyOrder("100", "200", "300");

        list.clear();
        AsyncIterator<String> iterator2 = map.valuesAsync("1");
        CompletionStage<Void> f2 = iterateAll(iterator2, list);
        f2.toCompletableFuture().join();
        assertThat(list.isEmpty()).isTrue();

        list.clear();
        AsyncIterator<String> iterator3 = map.valuesAsync("10");
        CompletionStage<Void> f3 = iterateAll(iterator3, list);
        f3.toCompletableFuture().join();
        assertThat(list).containsExactlyInAnyOrder("100");

    }

    @Test
    public void testEntrySetByCountAsync() {
        RMap<Integer, String> map = redisson.getMap("simple12");
        map.put(1, "12");
        map.put(2, "33");
        map.put(3, "43");

        List<java.util.Map.Entry<Integer, String>> list = new ArrayList<>();
        AsyncIterator<java.util.Map.Entry<Integer, String>> iterator = map.entrySetAsync(2);
        CompletionStage<Void> f = iterateAll(iterator, list);
        f.toCompletableFuture().join();

        assertThat(list.size()).isEqualTo(3);

    }

    @Test
    public void testEntrySetAsync() {
        RMap<Integer, String> map = redisson.getMap("simple12");
        map.put(1, "12");
        map.put(2, "33");
        map.put(3, "43");

        List<java.util.Map.Entry<Integer, String>> list = new ArrayList<>();
        AsyncIterator<java.util.Map.Entry<Integer, String>> iterator = map.entrySetAsync();
        CompletionStage<Void> f = iterateAll(iterator, list);
        f.toCompletableFuture().join();

        assertThat(map.size()).isEqualTo(list.size());

    }

    @Test
    public void testVEntrySetByPatternAsync() {
        RMap<String, String> map = getMap("simple", StringCodec.INSTANCE);
        map.put("10", "100");
        map.put("20", "200");
        map.put("30", "300");

        List<java.util.Map.Entry<String, String>> list = new ArrayList<>();

        AsyncIterator<java.util.Map.Entry<String, String>> iterator = map.entrySetAsync("?0");
        CompletionStage<Void> f = iterateAll(iterator, list);
        f.toCompletableFuture().join();
        assertThat(list.size()).isEqualTo(3);

        list.clear();
        AsyncIterator<java.util.Map.Entry<String, String>> iterator2 = map.entrySetAsync("1");
        CompletionStage<Void> f2 = iterateAll(iterator2, list);
        f2.toCompletableFuture().join();
        assertThat(list.isEmpty()).isTrue();

        list.clear();
        AsyncIterator<java.util.Map.Entry<String, String>> iterator3 = map.entrySetAsync("10");
        CompletionStage<Void> f3 = iterateAll(iterator3, list);
        f3.toCompletableFuture().join();
        assertThat(list.size()).isEqualTo(1);

    }

    public CompletionStage<Void> iterateAll(AsyncIterator<?> iterator, List list) {
        return iterator.hasNext().thenCompose(r -> {
            if (r) {
                return iterator.next().thenCompose(k -> {
                    list.add(k);
                    return iterateAll(iterator, list);
                });
            } else {
                return CompletableFuture.completedFuture(null);
            }
        });
    }

    @Test
    public void testReadAllEntrySet() {
        RMap<Integer, String> map = redisson.getMap("simple12");
        map.put(1, "12");
        map.put(2, "33");
        map.put(3, "43");

        assertThat(map.readAllEntrySet().size()).isEqualTo(3);
        Map<Integer, String> testMap = new HashMap<Integer, String>(map);
        assertThat(map.readAllEntrySet()).containsExactlyElementsOf(testMap.entrySet());
    }

    @Test
    public void testReadAllEntrySetWithPattern() throws ExecutionException, InterruptedException {
        RMap<String, String> map = redisson.getMap("simple12", StringCodec.INSTANCE);
        map.put("10", "12");
        map.put("12", "33");
        map.put("21", "43");

        assertThat((map.readAllEntrySetAsync("1?")).get().size()).isEqualTo(2);
    }

    @Test
    public void testReadAllKeySetWithPattern() throws ExecutionException, InterruptedException {
        RMap<String, String> map = redisson.getMap("simple12", StringCodec.INSTANCE);
        map.put("10", "12");
        map.put("12", "33");
        map.put("21", "43");

        assertThat((map.readAllKeySetAsync("1?")).get()).containsOnly("10", "12");
    }

    @Test
    public void testReadAllValuesWithPattern() throws ExecutionException, InterruptedException {
        RMap<String, String> map = redisson.getMap("simple12", StringCodec.INSTANCE);
        map.put("10", "12");
        map.put("12", "33");
        map.put("21", "43");

        assertThat((map.readAllValuesAsync("1?")).get()).containsOnly("12", "33");
    }

    @Test
    public void testSimpleTypes() {
        Map<Integer, String> map = redisson.getMap("simple12");
        map.put(1, "12");
        map.put(2, "33");
        map.put(3, "43");

        String val = map.get(2);
        assertThat(val).isEqualTo("33");
    }

    @Test
    public void testEntrySetContains() {
        RMap<String, String> map = redisson.getMap("simple");
        map.put("1", "2");

        assertThat(map.entrySet().contains(new AbstractMap.SimpleEntry<>("1", "2"))).isTrue();
        assertThat(map.entrySet().contains(new AbstractMap.SimpleEntry<>("1", "3"))).isFalse();
    }

    @Test
    public void testKeySet() {
        Map<SimpleKey, SimpleValue> map = redisson.getMap("simple");
        map.put(new SimpleKey("1"), new SimpleValue("2"));
        map.put(new SimpleKey("33"), new SimpleValue("44"));
        map.put(new SimpleKey("5"), new SimpleValue("6"));

        assertThat(map.keySet()).containsOnly(new SimpleKey("33"), new SimpleKey("1"), new SimpleKey("5"));
    }
    
    @Test
    public void testKeyIterator() {
        RMap<Integer, Integer> map = redisson.getMap("simple");
        map.put(1, 0);
        map.put(3, 5);
        map.put(4, 6);
        map.put(7, 8);

        Collection<Integer> keys = map.keySet();
        assertThat(keys).containsOnly(1, 3, 4, 7);
        for (Iterator<Integer> iterator = map.keySet().iterator(); iterator.hasNext();) {
            Integer value = iterator.next();
            if (!keys.remove(value)) {
                Assertions.fail("value can't be removed");
            }
        }

        assertThat(keys.size()).isEqualTo(0);
    }

    @Test
    public void testKeyIteratorWithoutNovalues() {
        GenericContainer<?> redis = createContainerByImage("redis:6.2");
        redis.start();

        RedissonClient client = Redisson.create(createConfig(redis));
        try {
            RMap<Integer, Integer> map = client.getMap("simple");
            map.put(1, 0);
            map.put(3, 5);
            map.put(4, 6);
            map.put(7, 8);

            Collection<Integer> keys = map.keySet();
            assertThat(keys).containsOnly(1, 3, 4, 7);
            for (Iterator<Integer> iterator = map.keySet().iterator(); iterator.hasNext(); ) {
                Integer value = iterator.next();
                if (!keys.remove(value)) {
                    Assertions.fail("value can't be removed");
                }
            }

            assertThat(keys.size()).isEqualTo(0);
        } finally {
            client.shutdown();
            redis.stop();
        }
    }

    @Test
    public void testAsyncIteratorException() {
        GenericContainer<?> redis = createContainer();
        redis.start();

        Config config = createConfig(redis);
        RedissonClient rc = Redisson.create(config);

        RMap<Integer, String> map = rc.getMap("simple12");
        map.put(1, "12");
        map.put(2, "33");
        map.put(3, "43");

        List<java.util.Map.Entry<Integer, String>> list = new ArrayList<>();
        AsyncIterator<java.util.Map.Entry<Integer, String>> iterator = map.entrySetAsync(2);

        redis.stop();

        CompletionStage<Void> f = iterateAll(iterator, list);
        Assertions.assertThrows(CompletionException.class, () -> {
            f.toCompletableFuture().join();
        });

        rc.shutdown();
    }
            }
