package org.redisson;

import org.awaitility.Awaitility;
import org.awaitility.Durations;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.redisson.api.AsyncIterator;
import org.redisson.api.MapOptions;
import org.redisson.api.MapOptions.WriteMode;
import org.redisson.api.RMap;
import org.redisson.api.RedissonClient;
import org.redisson.api.map.MapLoader;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.AbstractMap;

public class RedissonMapTest extends BaseMapTest {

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

    private static class StoreWriter implements MapWriter<String, String> {

        private final Map<String, String> store = new ConcurrentHashMap<>();
        private final Queue<String> calls = new ConcurrentLinkedQueue<>();
        private final AtomicInteger failedDeletes;

        StoreWriter(int failedDeletes) {
            this.failedDeletes = new AtomicInteger(failedDeletes);
        }

        @Override
        public void write(Map<String, String> values) {
            calls.add("write " + values);
            store.putAll(values);
        }

        @Override
        public void delete(Collection<String> keys) {
            calls.add("delete " + keys);
            if (failedDeletes.getAndDecrement() > 0) {
                throw new IllegalStateException("Unable to delete");
            }
            keys.forEach(store::remove);
        }

        void assertCalls(String... expected) {
            Awaitility.await()
                    .during(Duration.ofMillis(500))
                    .atMost(Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(calls).containsExactly(expected));
        }

    }

    // the default delay of 1000 ms puts all calls of a test into one batch
    private RMap<String, String> getWriteBehindMap(String name, StoreWriter writer, int batchSize) {
        return redisson.getMap(name, MapOptions.<String, String>defaults()
                .writer(writer)
                .writeMode(WriteMode.WRITE_BEHIND)
                .writeBehindBatchSize(batchSize));
    }

    @Test
    public void testWriteBehindRemoveAfterPut() {
        StoreWriter writer = new StoreWriter(0);
        RMap<String, String> map = getWriteBehindMap("testWriteBehindRemoveAfterPut", writer, 50);

        map.put("1", "11");
        map.put("2", "22");
        map.remove("1");

        writer.assertCalls("delete [1]", "write {2=22}");
        assertThat(writer.store).isEqualTo(Map.of("2", "22"));
        destroy(map);
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 50})
    public void testWriteBehindPutAfterRemove(int batchSize) {
        StoreWriter writer = new StoreWriter(0);
        RMap<String, String> map = getWriteBehindMap("testWriteBehindPutAfterRemove" + batchSize, writer, batchSize);

        map.remove("1");
        map.put("1", "11");
        map.put("2", "22");

        // the delete is needed as well, a writer that uses INSERT can't replace a row
        writer.assertCalls("delete [1]", "write {1=11, 2=22}");
        assertThat(writer.store).isEqualTo(Map.of("1", "11", "2", "22"));
        destroy(map);
    }

    @Test
    public void testWriteBehindPutAfterFailedDelete() {
        StoreWriter writer = new StoreWriter(1);
        RMap<String, String> map = getWriteBehindMap("testWriteBehindPutAfterFailedDelete", writer, 2);

        map.remove("1");
        map.put("1", "11");
        map.put("2", "22");

        // another attempt to delete the key would remove the new entry
        writer.assertCalls("delete [1]", "write {1=11, 2=22}");
        assertThat(writer.store).isEqualTo(Map.of("1", "11", "2", "22"));
        destroy(map);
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
