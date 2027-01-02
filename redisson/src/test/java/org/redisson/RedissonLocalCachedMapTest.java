package org.redisson;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.awaitility.Awaitility;
import org.awaitility.Durations;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.redisson.api.RFuture;
import org.redisson.api.RLocalCachedMap;
import org.redisson.api.RMap;
import org.redisson.api.RTransaction;
import org.redisson.api.TransactionOptions;
import org.redisson.api.RedissonClient;
import org.redisson.api.listener.LocalCacheInvalidateListener;
import org.redisson.api.listener.LocalCacheUpdateListener;
import org.redisson.api.map.MapLoader;
import org.redisson.api.map.WriteMode;
import org.redisson.api.options.LocalCachedMapOptions;
import org.redisson.api.options.LocalCachedMapOptions.EvictionPolicy;
import org.redisson.api.options.LocalCachedMapOptions.ReconnectionStrategy;
import org.redisson.api.options.LocalCachedMapOptions.SyncStrategy;
import org.redisson.cache.LocalCachedMessageCodec;
import org.redisson.client.ChannelName;
import org.redisson.client.RedisClient;
import org.redisson.client.RedisClientConfig;
import org.redisson.client.RedisConnection;
import org.redisson.client.RedisPubSubConnection;
import org.redisson.client.RedisResponseTimeoutException;
import org.redisson.client.codec.Codec;
import org.redisson.client.codec.DoubleCodec;
import org.redisson.client.codec.IntegerCodec;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.client.protocol.pubsub.PubSubType;
import org.redisson.codec.CompositeCodec;
import org.redisson.codec.JsonJacksonCodec;
import org.redisson.codec.TypedJsonJacksonCodec;
import org.redisson.config.Config;
import org.redisson.config.NameMapper;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

public class RedissonLocalCachedMapTest extends BaseMapTest {

    public abstract class UpdateTest {

        RLocalCachedMap<String, Integer> map1;
        RLocalCachedMap<String, Integer> map2;
        Map<String, Integer> cache1;
        Map<String, Integer> cache2;
        
        public void execute() throws InterruptedException {
            LocalCachedMapOptions<String, Integer> options = LocalCachedMapOptions.<String, Integer>name("test2")
                    .evictionPolicy(EvictionPolicy.LFU)
                    .syncStrategy(SyncStrategy.UPDATE)
                    .reconnectionStrategy(ReconnectionStrategy.CLEAR)
                    .cacheSize(5);
            map1 = redisson.getLocalCachedMap(options);
            cache1 = map1.getCachedMap();
            
            map2 = redisson.getLocalCachedMap(options);
            cache2 = map2.getCachedMap();
            
            map1.put("1", 1);
            map1.put("2", 2);
            
            Thread.sleep(50);
            
            assertThat(cache1.size()).isEqualTo(2);
            assertThat(cache2.size()).isEqualTo(2);
            
            test();
        }
        
        public abstract void test() throws InterruptedException;
        
    }
    
    public abstract class InvalidationTest {

        RLocalCachedMap<String, Integer> map1;
        RLocalCachedMap<String, Integer> map2;
        Map<String, Integer> cache1;
        Map<String, Integer> cache2;
        
        public void execute() throws InterruptedException {
            LocalCachedMapOptions<String, Integer> options = LocalCachedMapOptions.<String, Integer>name("test")
                    .evictionPolicy(EvictionPolicy.LFU).cacheSize(5);
            map1 = redisson.getLocalCachedMap(options);
            cache1 = map1.getCachedMap();
            
            map2 = redisson.getLocalCachedMap(options);
            cache2 = map2.getCachedMap();
            
            map1.put("1", 1);
            map1.put("2", 2);
            
            assertThat(map2.get("1")).isEqualTo(1);
            assertThat(map2.get("2")).isEqualTo(2);
            
            assertThat(cache1.size()).isEqualTo(2);
            assertThat(cache2.size()).isEqualTo(2);
            
            test();
        }
        
        public abstract void test() throws InterruptedException;
        
    }

    @Test
    public void testUpdateStrategy() {
        LocalCachedMapOptions<String, String> options = LocalCachedMapOptions.<String, String>name("myMap11")
                .syncStrategy(LocalCachedMapOptions.SyncStrategy.UPDATE);

        RLocalCachedMap<String, String> cachedMap = redisson.getLocalCachedMap(options);
        cachedMap.put("a", "b");
        cachedMap.remove("a");
        String value = cachedMap.get("a");
        assertThat(value).isNull();
        assertThat(cachedMap.containsKey("a")).isFalse();
    }

    @Test
    public void testLoadAllCache() {
        Map<String, String> cache = new HashMap<String, String>();
        for (int i = 0; i < 100; i++) {
            cache.put("" + i, "" + (i*10 + i));
        }

        RLocalCachedMap<String, String> map = getLoaderTestMap("test", cache);

        assertThat(map.size()).isEqualTo(0);
        map.loadAll(false, 2);
        assertThat(map.size()).isEqualTo(100);



        for (int i = 0; i < 100; i++) {
            assertThat(map).containsKey("" + i);
            assertThat(map.getCachedMap()).containsKey("" + i);
        }

        destroy(map);
    }

    @Test
    public void testPutAfterDelete() {
        RMap<String, String> map = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));

        for (int i = 0; i < 1_000; i++) {
            map.delete();

            map.put("key", "val1");
            map.get("key");
            map.put("key", "val2");
            String val = map.get("key");
            assertThat(val).isEqualTo("val2");
        }
    }

    @Test
    public void testListeners() throws InterruptedException {
        RLocalCachedMap<String, String> map = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        Map<String, String> entries = new HashMap();
        map.addListener((LocalCacheInvalidateListener<String, String>) (key, value) -> {
            entries.put(key, value);
        });
        map.put("v1", "v2");
        map.put("v3", "v4");

        Thread.sleep(100);

        assertThat(entries.keySet()).containsOnly("v1", "v3");
        assertThat(entries.values()).containsOnly(null, null);
    }

    @Test
    public void testSubscriptionTimeout() {
        Config config = new Config();
        config.useSingleServer()
                .setSubscriptionsPerConnection(2)
                .setSubscriptionConnectionPoolSize(1)
                .setAddress(redisson.getConfig().useSingleServer().getAddress());
        RedissonClient redisson = Redisson.create(config);

        RLocalCachedMap<Object, Object> m1 = redisson.getLocalCachedMap(LocalCachedMapOptions.name("pubsub_test1"));
        ScheduledExecutorService e = Executors.newSingleThreadScheduledExecutor();
        e.schedule(() -> {
            m1.destroy();
        }, 1, TimeUnit.SECONDS);

        RLocalCachedMap<Object, Object> m2 = redisson.getLocalCachedMap(LocalCachedMapOptions.name("pubsub_test2"));

        redisson.shutdown();
    }

    @Test
    public void testExpiration() {
        testWithParams(redisson -> {
            RLocalCachedMap<String, String> m = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
            m.put("12", "32");
            assertThat(m.cachedEntrySet()).hasSize(1);
            m.expire(Duration.ofSeconds(1));
            try {
                Thread.sleep(1500);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
            assertThat(m.cachedEntrySet()).hasSize(0);
            assertThat(m.get("12")).isNull();
        }, NOTIFY_KEYSPACE_EVENTS, "EKx");
    }

    @Test
    public void testLocalCachedClear() throws InterruptedException {
        LocalCachedMapOptions<String, String> options = LocalCachedMapOptions.<String, String>name("test")
                .storeMode(LocalCachedMapOptions.StoreMode.LOCALCACHE);
        RMap<String, String> map1 =  redisson.getLocalCachedMap(options);
        RMap<String, String> map2 =  redisson.getLocalCachedMap(options);

        map1.put("1", "0");
        map1.put("2", "0");

        map2.put("3", "0");
        map2.put("4", "0");

        map1.clear();

        Thread.sleep(100);

        assertThat(map1.get("1")).isNull();
        assertThat(map1.get("2")).isNull();
        assertThat(map2.get("3")).isNull();
        assertThat(map2.get("4")).isNull();
    }

    @Test
    public void testMapLoaderGet() {
        Map<String, String> cache = new HashMap<>();
        cache.put("1", "11");
        cache.put("2", "22");
        cache.put("3", "33");

        LocalCachedMapOptions<String, String> options = LocalCachedMapOptions.<String, String>name("test")
                                                        .storeMode(LocalCachedMapOptions.StoreMode.LOCALCACHE).loader(createMapLoader(cache));
        RMap<String, String> map =  redisson.getLocalCachedMap(options);

        assertThat(map.size()).isEqualTo(0);
        assertThat(map.get("1")).isEqualTo("11");
        assertThat(map.size()).isEqualTo(1);
        assertThat(map.get("0")).isNull();
        map.put("0", "00");
        assertThat(map.get("0")).isEqualTo("00");
        assertThat(map.size()).isEqualTo(2);

        assertThat(map.containsKey("2")).isTrue();
        assertThat(map.size()).isEqualTo(3);

        Map<String, String> s = map.getAll(new HashSet<>(Arrays.asList("1", "2", "9", "3")));
        Map<String, String> expectedMap = new HashMap<>();
        expectedMap.put("1", "11");
        expectedMap.put("2", "22");
        expectedMap.put("3", "33");
        assertThat(s).isEqualTo(expectedMap);
        assertThat(map.size()).isEqualTo(4);
        destroy(map);
    }

    @Override
    protected <K, V> RMap<K, V> getMap(String name) {
        return redisson.getLocalCachedMap(LocalCachedMapOptions.name(name));
    }
    
    @Override
    protected <K, V> RMap<K, V> getMap(String name, Codec codec) {
        return redisson.getLocalCachedMap(LocalCachedMapOptions.<K, V>name(name).codec(codec));
    }
    
    @Override
    protected <K, V> RMap<K, V> getWriterTestMap(String name, Map<K, V> map) {
        LocalCachedMapOptions<K, V> options = LocalCachedMapOptions.<K, V>name(name).writer(createMapWriter(map));
        return redisson.getLocalCachedMap(options);
    }
    
    @Override
    protected <K, V> RMap<K, V> getWriteBehindTestMap(String name, Map<K, V> map) {
        LocalCachedMapOptions<K, V> options = LocalCachedMapOptions.<K, V>name(name)
                                    .writer(createMapWriter(map))
                                    .writeMode(WriteMode.WRITE_BEHIND);
        return redisson.getLocalCachedMap(options);
    }

    @Override
    protected <K, V> RMap<K, V> getWriteBehindAsyncTestMap(String name, Map<K, V> map) {
        LocalCachedMapOptions<K, V> options = LocalCachedMapOptions.<K, V>name(name)
                .writerAsync(createMapWriterAsync(map))
                .writeMode(WriteMode.WRITE_BEHIND);
        return redisson.getLocalCachedMap(options);
    }

    @Override
    protected <K, V, M extends RMap<K, V>> M getLoaderTestMap(String name, Map<K, V> map) {
        LocalCachedMapOptions<K, V> options = LocalCachedMapOptions.<K, V>name(name).loader(createMapLoader(map));
        return (M) redisson.getLocalCachedMap(options);
    }

    @Override
    protected <K, V> RMap<K, V> getLoaderAsyncTestMap(String name, Map<K, V> map) {
        LocalCachedMapOptions<K, V> options = LocalCachedMapOptions.<K, V>name(name).loaderAsync(createMapLoaderAsync(map));
        return redisson.getLocalCachedMap(options);
    }

    @Test
    public void testBigPutAll() {
        RLocalCachedMap<Object, Object> m = redisson.getLocalCachedMap(
                LocalCachedMapOptions.name("test").evictionPolicy(EvictionPolicy.LFU).syncStrategy(SyncStrategy.INVALIDATE));
        
        Map<Object, Object> map = new HashMap<>();
        for (int k = 0; k < 10000; k++) {
            map.put("" + k, "" + k);
        }
        m.putAll(map);
        
        assertThat(m.size()).isEqualTo(10000);
    }

    @Test
    public void testReadAllValues2() {
        ObjectMapper objectMapper = new JsonJacksonCodec().getObjectMapper()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        Codec codec = new TypedJsonJacksonCodec(String.class, SimpleValue.class, objectMapper);

        RLocalCachedMap<String, SimpleValue> map1 = redisson.getLocalCachedMap(LocalCachedMapOptions.<String, SimpleValue>name("test").codec(codec));
        RLocalCachedMap<String, SimpleValue> map2 = redisson.getLocalCachedMap(LocalCachedMapOptions.<String, SimpleValue>name("test").codec(codec));
        map1.put("key", new SimpleValue("3"));
        Collection<SimpleValue> s = map1.readAllValues();
        assertThat(s).hasSize(1);
        Collection<SimpleValue> s2 = map2.readAllValues();
        assertThat(s2).hasSize(1);
        map1.destroy();
        map2.destroy();
    }


    @Test
    public void testReadValuesAndEntries() {
        RLocalCachedMap<Object, Object> m = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        m.clear();
        m.put("a", 1);
        m.put("b", 2);
        m.put("c", 3);

        Set<Integer> expectedValuesSet = new HashSet<>();
        expectedValuesSet.add(1);
        expectedValuesSet.add(2);
        expectedValuesSet.add(3);
        Set<Object> actualValuesSet = new HashSet<>(m.readAllValues());
        Assertions.assertEquals(expectedValuesSet, actualValuesSet);
        Map<String, Integer> expectedMap = new HashMap<>();
        expectedMap.put("a", 1);
        expectedMap.put("b", 2);
        expectedMap.put("c", 3);
        Assertions.assertEquals(expectedMap.entrySet(), m.readAllEntrySet());
    }
    
    @Test
    public void testClearEmpty() {
        RLocalCachedMap<Object, Object> localCachedMap = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));

        localCachedMap.clear();
    }
    
    @Test
    public void testDelete() {
        RLocalCachedMap<String, String> localCachedMap = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));

        assertThat(localCachedMap.delete()).isFalse();
        localCachedMap.put("1", "2");
        assertThat(localCachedMap.delete()).isTrue();
    }

    @Test
    public void testInvalidationOnClear() throws InterruptedException {
        new InvalidationTest() {
            @Override
            public void test() throws InterruptedException {
                map1.clear();

                Thread.sleep(50);
                assertThat(cache1.size()).isZero();
                assertThat(cache2.size()).isZero();
                
                assertThat(map1.size()).isZero();
                assertThat(map2.size()).isZero();
            }
        }.execute();
    }

    @Test
    public void testInvalidationOnUpdateNonBinaryCodec() throws InterruptedException {
        LocalCachedMapOptions<String, String> options = LocalCachedMapOptions.<String, String>name("test")
                                                                                .codec(StringCodec.INSTANCE)
                                                                                .evictionPolicy(EvictionPolicy.LFU).cacheSize(5);
        RLocalCachedMap<String, String> map1 = redisson.getLocalCachedMap(options);
        Map<String, String> cache1 = map1.getCachedMap();
        
        RLocalCachedMap<String, String> map2 = redisson.getLocalCachedMap(options);
        Map<String, String> cache2 = map2.getCachedMap();
        
        map1.put("1", "1");
        map1.put("2", "2");
        
        assertThat(map2.get("1")).isEqualTo("1");
        assertThat(map2.get("2")).isEqualTo("2");
        
        assertThat(cache1.size()).isEqualTo(2);
        assertThat(cache2.size()).isEqualTo(2);

        map1.put("1", "3");
        map2.put("2", "4");
        Thread.sleep(50);
        
        assertThat(cache1.size()).isEqualTo(1);
        assertThat(cache2.size()).isEqualTo(1);
    }
    
    @Test
    public void testSyncOnUpdate() throws InterruptedException {
        new InvalidationTest() {
            @Override
            public void test() throws InterruptedException {
                map1.put("1", 3);
                map2.put("2", 4);
                Thread.sleep(50);
                
                assertThat(cache1.size()).isEqualTo(1);
                assertThat(cache2.size()).isEqualTo(1);
            }
        }.execute();
        
        new UpdateTest() {
            @Override
            public void test() throws InterruptedException {
                map1.put("1", 3);
                map2.put("2", 4);
                Thread.sleep(50);
                
                assertThat(cache1.size()).isEqualTo(2);
                assertThat(cache2.size()).isEqualTo(2);
            }
        }.execute();
    }

    @Test
    public void testNameMapper() throws InterruptedException {
        Config config = new Config();
        config.useSingleServer()
                .setNameMapper(new NameMapper() {
                    @Override
                    public String map(String name) {
                        return name + ":suffix:";
                    }

                    @Override
                    public String unmap(String name) {
                        return name.replace(":suffix:", "");
                    }
                })
              .setConnectionMinimumIdleSize(3)
              .setConnectionPoolSize(3)
              .setAddress(redisson.getConfig().useSingleServer().getAddress());

        RedissonClient redisson = Redisson.create(config);

        LocalCachedMapOptions<String, Integer> options = LocalCachedMapOptions.<String, Integer>name("test")
                .evictionPolicy(EvictionPolicy.LFU)
                .cacheSize(5);

        RLocalCachedMap<String, Integer> map1 = redisson.getLocalCachedMap(options);
        Map<String, Integer> cache1 = map1.getCachedMap();

        RLocalCachedMap<String, Integer> map2 = redisson.getLocalCachedMap(options);
        Map<String, Integer> cache2 = map2.getCachedMap();

        assertThat(map1.getName()).isEqualTo("test");
        assertThat(map2.getName()).isEqualTo("test");

        map1.put("1", 1);
        map1.put("2", 2);

        assertThat(map2.get("1")).isEqualTo(1);
        assertThat(map2.get("2")).isEqualTo(2);

        assertThat(cache1.size()).isEqualTo(2);
        assertThat(cache2.size()).isEqualTo(2);

        map1.put("1", 3);
        map2.put("2", 4);
        Thread.sleep(50);

        assertThat(redisson.getKeys().getKeys()).containsOnly("test");

        RedisClientConfig destinationCfg = new RedisClientConfig();
        destinationCfg.setAddress(redisson.getConfig().useSingleServer().getAddress());
        RedisClient client = RedisClient.create(destinationCfg);
        RedisConnection destinationConnection = client.connect();

        List<String> channels = destinationConnection.sync(RedisCommands.PUBSUB_CHANNELS);
        assertThat(channels).contains("{test:suffix:}:topic");
        client.shutdown();

        assertThat(cache1.size()).isEqualTo(1);
        assertThat(cache2.size()).isEqualTo(1);

        redisson.shutdown();
    }

    @Test
    public void testShardedSubscription() {
        testInCluster((clusterClient) -> {
            Set<String> issuedCommands = ConcurrentHashMap.newKeySet();

            Config config = clusterClient.getConfig();
            config.setCommandMapper(command -> {
                issuedCommands.add(command.toUpperCase(Locale.ENGLISH));
                return command;
            });

            RedissonClient client = Redisson.create(config);
            try {
                RLocalCachedMap<String, String> map = client.getLocalCachedMap(
                        LocalCachedMapOptions.<String, String>name("test")
                                .expirationEventPolicy(LocalCachedMapOptions.ExpirationEventPolicy.DONT_SUBSCRIBE));

                map.put("1", "1");
                assertThat(map.get("1")).isEqualTo("1");

                assertThat(issuedCommands).contains("SSUBSCRIBE")
                                          .doesNotContain("PSUBSCRIBE", "PUNSUBSCRIBE");
            } finally {
                client.shutdown();
            }
        });
    }

    @Test
    public void testPutAllSyncUpdate() {
        RLocalCachedMap<Object, Object> rLocalCachedMap1 = redisson.getLocalCachedMap(LocalCachedMapOptions.name("putAllSyncUpdate")
                .evictionPolicy(EvictionPolicy.NONE)
                .cacheSize(0)
                .syncStrategy(SyncStrategy.UPDATE)
                .reconnectionStrategy(ReconnectionStrategy.NONE)
                .writeMode(WriteMode.WRITE_BEHIND));
        Map<String, String> map = new HashMap<>();
        map.put("test", "123");
        try {
            rLocalCachedMap1.putAll(map);
        } finally {
            rLocalCachedMap1.destroy();
        }
    }

    @Test
    public void testNoInvalidationOnUpdate() throws InterruptedException {
        LocalCachedMapOptions<String, Integer> options = LocalCachedMapOptions.<String, Integer>name("test")
                .evictionPolicy(EvictionPolicy.LFU)
                .cacheSize(5)
                .syncStrategy(SyncStrategy.NONE);
        
        RLocalCachedMap<String, Integer> map1 = redisson.getLocalCachedMap(options);
        Map<String, Integer> cache1 = map1.getCachedMap();
        
        RLocalCachedMap<String, Integer> map2 = redisson.getLocalCachedMap(options);
        Map<String, Integer> cache2 = map2.getCachedMap();
        
        map1.put("1", 1);
        map1.put("2", 2);
        
        assertThat(map2.get("1")).isEqualTo(1);
        assertThat(map2.get("2")).isEqualTo(2);

        Thread.sleep(50);

        assertThat(cache1.size()).isEqualTo(2);
        assertThat(cache2.size()).isEqualTo(2);

        map1.put("1", 3);
        map2.put("2", 4);
        Thread.sleep(50);

        assertThat(cache1.size()).isEqualTo(2);
        assertThat(cache2.size()).isEqualTo(2);
    }

    @Test
    public void testLocalCacheState() {
        LocalCachedMapOptions<String, String> options = LocalCachedMapOptions.<String, String>name("test")
                .evictionPolicy(EvictionPolicy.LFU)
                .cacheSize(5)
                .syncStrategy(SyncStrategy.INVALIDATE);
        
        RLocalCachedMap<String, String> map = redisson.getLocalCachedMap(options);
        map.put("1", "11");
        map.put("2", "22");
        assertThat(map.cachedKeySet()).containsExactlyInAnyOrder("1", "2");
        assertThat(map.cachedValues()).containsExactlyInAnyOrder("11", "22");
        assertThat(map.getCachedMap().keySet()).containsExactlyInAnyOrder("1", "2");
        assertThat(map.getCachedMap().values()).containsExactlyInAnyOrder("11", "22");
    }

    
    @Test
    public void testLocalCacheClear() throws InterruptedException {
        LocalCachedMapOptions<String, Integer> options = LocalCachedMapOptions.<String, Integer>name("test")
                .evictionPolicy(EvictionPolicy.LFU)
                .cacheSize(5)
                .syncStrategy(SyncStrategy.INVALIDATE);

        Config c = redisson.getConfig();
        RedissonClient redisson2 = Redisson.create(c);

        RLocalCachedMap<String, Integer> map1 = redisson.getLocalCachedMap(options);
        Map<String, Integer> cache1 = map1.getCachedMap();
        
        RLocalCachedMap<String, Integer> map2 = redisson2.getLocalCachedMap(options);
        Map<String, Integer> cache2 = map2.getCachedMap();
        
        map1.put("1", 1);
        map1.put("2", 2);
        
        assertThat(map2.get("1")).isEqualTo(1);
        assertThat(map2.get("2")).isEqualTo(2);
        
        assertThat(cache1.size()).isEqualTo(2);
        assertThat(cache2.size()).isEqualTo(2);

        map1.clearLocalCache();

        Thread.sleep(100);

        assertThat(redisson.getKeys().count()).isEqualTo(1);

        assertThat(cache1.size()).isZero();
        assertThat(cache2.size()).isZero();

        redisson2.shutdown();
    }

    
    @Test
    public void testNoInvalidationOnRemove() throws InterruptedException {
        LocalCachedMapOptions<String, Integer> options = LocalCachedMapOptions.<String, Integer>name("test")
                .evictionPolicy(EvictionPolicy.LFU)
                .cacheSize(5)
                .syncStrategy(SyncStrategy.NONE);
        
        RLocalCachedMap<String, Integer> map1 = redisson.getLocalCachedMap(options);
        Map<String, Integer> cache1 = map1.getCachedMap();
        
        RLocalCachedMap<String, Integer> map2 = redisson.getLocalCachedMap(options);
        Map<String, Integer> cache2 = map2.getCachedMap();
        
        map1.put("1", 1);
        map1.put("2", 2);
        
        assertThat(map2.get("1")).isEqualTo(1);
        assertThat(map2.get("2")).isEqualTo(2);
        
        assertThat(cache1.size()).isEqualTo(2);
        assertThat(cache2.size()).isEqualTo(2);

        map1.remove("1");
        map2.remove("2");
        Thread.sleep(50);
        
        assertThat(cache1.size()).isEqualTo(1);
        assertThat(cache2.size()).isEqualTo(1);
    }
    
    @Test
    public void testSyncOnRemove() throws InterruptedException {
        new InvalidationTest() {
            @Override
            public void test() throws InterruptedException {
                map1.remove("1");
                map2.remove("2");
                Thread.sleep(50);
                
                assertThat(cache1.size()).isEqualTo(0);
                assertThat(cache2.size()).isEqualTo(0);
            }
        }.execute();
        
        new UpdateTest() {
            @Override
            public void test() throws InterruptedException {
                map1.remove("1");
                map2.remove("2");
                Thread.sleep(50);
                
                assertThat(cache1.size()).isEqualTo(0);
                assertThat(cache2.size()).isEqualTo(0);
            }
        }.execute();
    }
    
    @Test
    public void testLFU() {
        RLocalCachedMap<String, Integer> map = redisson.getLocalCachedMap(LocalCachedMapOptions.<String, Integer>name("test")
                                                                            .evictionPolicy(EvictionPolicy.LFU).cacheSize(5));
        Map<String, Integer> cache = map.getCachedMap();

        map.put("12", 1);
        map.put("14", 2);
        map.put("15", 3);
        map.put("16", 4);
        map.put("17", 5);
        map.put("18", 6);
        
        assertThat(cache.size()).isEqualTo(5);
        assertThat(map.size()).isEqualTo(6);
        assertThat(map.keySet()).containsOnly("12", "14", "15", "16", "17", "18");
        assertThat(map.values()).containsOnly(1, 2, 3, 4, 5, 6);
    }
    
    @Test
    public void testLRU() {
        RLocalCachedMap<String, Integer> map = redisson.getLocalCachedMap(LocalCachedMapOptions.<String, Integer>name("test").evictionPolicy(EvictionPolicy.LRU).cacheSize(5));
        Map<String, Integer> cache = map.getCachedMap();

        map.put("12", 1);
        map.put("14", 2);
        map.put("15", 3);
        map.put("16", 4);
        map.put("17", 5);
        map.put("18", 6);
        
        assertThat(cache.size()).isEqualTo(5);
        assertThat(map.size()).isEqualTo(6);
        assertThat(map.keySet()).containsOnly("12", "14", "15", "16", "17", "18");
        assertThat(map.values()).containsOnly(1, 2, 3, 4, 5, 6);
    }

    @Test
    public void testSizeCache() {
        RLocalCachedMap<String, Integer> map = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        Map<String, Integer> cache = map.getCachedMap();

        map.put("12", 1);
        map.put("14", 2);
        map.put("15", 3);
        
        assertThat(cache.size()).isEqualTo(3);
        assertThat(map.size()).isEqualTo(3);
    }

    @Test
    public void testInvalidationOnPut() throws InterruptedException {
        new InvalidationTest() {
            @Override
            public void test() throws InterruptedException {
                map1.put("1", 10);
                map1.put("2", 20);

                Thread.sleep(50);
                
                assertThat(cache1).hasSize(2);
                assertThat(cache2).isEmpty();
            }
        }.execute();
    }
    
    @Test
    public void testPutGetCache() {
        RLocalCachedMap<String, Integer> map = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        Map<String, Integer> cache = map.getCachedMap();

        map.put("12", 1);
        map.put("14", 2);
        map.put("15", 3);

        assertThat(cache).containsValues(1, 2, 3);
        assertThat(map.get("12")).isEqualTo(1);
        assertThat(map.get("14")).isEqualTo(2);
        assertThat(map.get("15")).isEqualTo(3);
        
        RLocalCachedMap<String, Integer> map1 = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        
        assertThat(map1.get("12")).isEqualTo(1);
        assertThat(map1.get("14")).isEqualTo(2);
        assertThat(map1.get("15")).isEqualTo(3);
    }

    @Test
    public void testGetStoringCacheMiss() {
        RLocalCachedMap<String, Integer> map = redisson.getLocalCachedMap(LocalCachedMapOptions.<String, Integer>name("test").storeCacheMiss(true));
        Map<String, Integer> cache = map.getCachedMap();

        assertThat(map.get("19")).isNull();

        Awaitility.await().atMost(Durations.ONE_SECOND)
                .untilAsserted(() -> assertThat(cache.size()).isEqualTo(1));
    }

    @Test
    public void testGetStoringCacheMissGetAll() {
        RLocalCachedMap<String, Integer> map = redisson.getLocalCachedMap(LocalCachedMapOptions.<String, Integer>name("test").storeCacheMiss(true).loader(new MapLoader<String, Integer>() {
            @Override
            public Integer load(String key) {
                return null;
            }

            @Override
            public Iterable<String> loadAllKeys() {
                return new ArrayList<>();
            }
        }));
        Map<String, Integer> cache = map.getCachedMap();

        Map<String, Integer> s1 = map.getAll(new HashSet<>(Arrays.asList("1", "2", "3")));
        assertThat(s1).isEmpty();

        Awaitility.await().atMost(Durations.ONE_SECOND)
                .untilAsserted(() -> assertThat(cache.size()).isEqualTo(3));

        Map<String, Integer> s2 = map.getAll(new HashSet<>(Arrays.asList("1", "2", "3")));
        assertThat(s2).isEmpty();

        Awaitility.await().atMost(Durations.ONE_SECOND)
                .untilAsserted(() -> assertThat(cache.size()).isEqualTo(3));
    }

    @Test
    public void testGetNotStoringCacheMiss() {
        RLocalCachedMap<String, Integer> map = redisson.getLocalCachedMap(LocalCachedMapOptions.<String, Integer>name("test").storeCacheMiss(false));
        Map<String, Integer> cache = map.getCachedMap();

        assertThat(map.get("19")).isNull();

        Awaitility.await().atMost(Durations.ONE_SECOND)
                .untilAsserted(() -> assertThat(cache.size()).isEqualTo(0));
    }

    @Test
    public void testUseObjectAsCacheKeyWithTransaction() {
        RLocalCachedMap<String, Integer> map = redisson.getLocalCachedMap(
                LocalCachedMapOptions.<String, Integer>name("testUseObjectAsCacheKeyWithTransaction")
                        .useObjectAsCacheKey(true)
                        .storeCacheMiss(true)
                        .syncStrategy(SyncStrategy.INVALIDATE));

        try {
            map.put("key1", 100);
            assertThat(map.get("missing")).isNull();
            assertThat(map.getCachedMap()).containsEntry("key1", 100).containsKey("missing");

            RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults()
                    .timeout(5, TimeUnit.SECONDS)
                    .responseTimeout(10, TimeUnit.SECONDS));
            RMap<String, Integer> txMap = transaction.getLocalCachedMap(map);
            txMap.put("key1", 200);
            txMap.put("missing", 300);
            transaction.commit();

            assertThat(map.get("key1")).isEqualTo(200);
            assertThat(map.get("missing")).isEqualTo(300);
        } finally {
            map.destroy();
        }
    }

    @Test
    public void testGetAllCache() {
        RLocalCachedMap<String, Integer> map = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        Map<String, Integer> cache = map.getCachedMap();
        map.put("1", 100);
        map.put("2", 200);
        map.put("3", 300);
        map.put("4", 400);

        assertThat(cache.size()).isEqualTo(4);
        Map<String, Integer> filtered = map.getAll(new HashSet<>(Arrays.asList("2", "3", "5")));

        Map<String, Integer> expectedMap = new HashMap<>();
        expectedMap.put("2", 200);
        expectedMap.put("3", 300);
        assertThat(filtered).isEqualTo(expectedMap);
        
        RMap<String, Integer> map1 = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        
        Map<String, Integer> filtered1 = map1.getAll(new HashSet<>(Arrays.asList("2", "3", "5")));

        assertThat(filtered1).isEqualTo(expectedMap);
    }

    @Test
    public void testInvalidationOnPutAll() throws InterruptedException {
        new InvalidationTest() {
            @Override
            public void test() throws InterruptedException {
                Map<String, Integer> entries = new HashMap<>();
                entries.put("1", 10);
                entries.put("2", 20);
                map1.putAll(entries);

                Thread.sleep(50);
                
                assertThat(cache1).hasSize(2);
                assertThat(cache2).isEmpty();
            }
        }.execute();
    }

    
    @Test
    public void testPutAllCache() throws InterruptedException {
        RLocalCachedMap<Integer, String> map = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        RLocalCachedMap<Integer, String> map1 = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        Map<Integer, String> cache = map.getCachedMap();
        Map<Integer, String> cache1 = map1.getCachedMap();
        map.put(1, "1");
        map.put(2, "2");
        map.put(3, "3");

        Map<Integer, String> joinMap = new HashMap<>();
        joinMap.put(4, "4");
        joinMap.put(5, "5");
        joinMap.put(6, "6");
        map.putAll(joinMap);

        assertThat(cache.size()).isEqualTo(6);
        assertThat(cache1.size()).isEqualTo(0);
        assertThat(map.keySet()).containsOnly(1, 2, 3, 4, 5, 6);
        
        map1.putAll(joinMap);
        
        // waiting for cache cleanup listeners triggering 
        Thread.sleep(500);
        
        assertThat(cache.size()).isEqualTo(3);
        assertThat(cache1.size()).isEqualTo(3);
    }

    @Test
    public void testGetBeforePut() {
        RLocalCachedMap<String, String> map1 = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        for (int i = 0; i < 1_000; i++) {
            map1.put("key" + i, "val");
        }

        RMap<String, String> map2 = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        for (int i = 0; i < 1_000; i++) {
            map2.get("key" + i);
            map2.put("key" + i, "value" + i);
            String cachedValue = map2.get("key" + i);
            assertThat(cachedValue).isEqualTo("value" + i);
        }
    }

    @ParameterizedTest
    @EnumSource(value = ReconnectionStrategy.class, names = {"CLEAR", "LOAD"})
    public void testAddAndGetUpdatesOtherLocalCaches(ReconnectionStrategy strategy) throws Exception {
        Codec codec = new CompositeCodec(redisson.getConfig().getCodec(), DoubleCodec.INSTANCE);
        LocalCachedMapOptions<String, Double> options = LocalCachedMapOptions.<String, Double>name("increments")
                .codec(codec).syncStrategy(SyncStrategy.UPDATE).reconnectionStrategy(strategy);
        RLocalCachedMap<String, Double> writer = redisson.getLocalCachedMap(options);
        RLocalCachedMap<String, Double> reader = redisson.getLocalCachedMap(options);
        try {
            Map<String, Double> cached = reader.getCachedMap();
            assertThat(writer.addAndGetAsync("count", 12.5).get(5, TimeUnit.SECONDS)).isEqualTo(12.5);
            Awaitility.await().atMost(Durations.FIVE_SECONDS)
                    .untilAsserted(() -> assertThat(cached.get("count")).isEqualTo(12.5));

            assertThat(writer.addAndGet("count", -13.75)).isEqualTo(-1.25);
            Awaitility.await().atMost(Durations.FIVE_SECONDS)
                    .untilAsserted(() -> assertThat(cached.get("count")).isEqualTo(-1.25));
            Awaitility.await().atMost(Durations.FIVE_SECONDS)
                    .untilAsserted(() -> assertThat(writer.getCachedMap().get("count")).isEqualTo(-1.25));
            assertThat(redisson.getMap("increments", codec).get("count")).isEqualTo(-1.25);
        } finally {
            reader.destroy();
            writer.destroy();
        }
    }

    @Test
    public void testAddAndGetWithDelayedUpdates() throws InterruptedException {
        Codec codec = new CompositeCodec(StringCodec.INSTANCE, IntegerCodec.INSTANCE);
        LocalCachedMapOptions<String, Integer> options = LocalCachedMapOptions.<String, Integer>name("increments")
                .codec(codec).syncStrategy(SyncStrategy.UPDATE);
        RLocalCachedMap<String, Integer> first = redisson.getLocalCachedMap(options);
        RLocalCachedMap<String, Integer> second = redisson.getLocalCachedMap(options);
        CountDownLatch[] paused = {new CountDownLatch(1), new CountDownLatch(1), new CountDownLatch(1)};
        CountDownLatch[] resume = {new CountDownLatch(1), new CountDownLatch(1), new CountDownLatch(1)};
        try {
            first.addListener((LocalCacheUpdateListener<String, Integer>) (key, value) -> {
                if ("pause".equals(key)) {
                    paused[value].countDown();
                    try {
                        resume[value].await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });

            // Delay pub/sub on the first map without delaying its command replies.
            second.put("pause", 0);
            assertThat(paused[0].await(5, TimeUnit.SECONDS)).isTrue();
            second.addAndGet("deleted", 1);
            first.delete();
            first.put("count", 4);
            assertThat(second.addAndGet("count", 1)).isEqualTo(5);
            second.put("pause", 1);
            assertThat(first.addAndGet("count", 1)).isEqualTo(6);
            // A read-through here could return a stale replica value.
            Integer immediate = first.getCachedMap().get("count");
            assertThat(first.get("count")).isEqualTo(6);

            second.addAndGet("replaced", 1);
            first.put("replaced", 42);
            second.addAndGet("removed", 1);
            first.remove("removed");
            first.addAndGet("own", 1);
            first.addAndGet("ownRemoved", 1);
            second.put("pause", 2);
            first.put("own", 9);
            first.remove("ownRemoved");
            second.put("barrier", 1);
            assertThat(first.getCachedMap()).doesNotContainKey("barrier");
            resume[0].countDown();

            // The peer's 5 has arrived, but our own 6 has not.
            assertThat(paused[1].await(5, TimeUnit.SECONDS)).isTrue();
            Integer afterPeer = first.getCachedMap().get("count");
            resume[1].countDown();

            // Our increments have arrived, but the subsequent put and remove have not.
            assertThat(paused[2].await(5, TimeUnit.SECONDS)).isTrue();
            Assertions.assertAll(
                    () -> assertThat(immediate).isEqualTo(6),
                    () -> assertThat(afterPeer).isEqualTo(6),
                    () -> assertThat(first.getCachedMap().get("own")).isEqualTo(9),
                    () -> assertThat(first.getCachedMap()).doesNotContainKey("ownRemoved"));
            resume[2].countDown();

            Awaitility.await().atMost(Durations.FIVE_SECONDS)
                    .untilAsserted(() -> assertThat(first.getCachedMap().get("barrier")).isEqualTo(1));
            assertThat(redisson.getMap("increments", codec).get("count")).isEqualTo(6);
            assertThat(first.get("count")).isEqualTo(6);
            assertThat(first.get("replaced")).isEqualTo(42);
            assertThat(first.get("removed")).isNull();
            assertThat(first.get("own")).isEqualTo(9);
            assertThat(first.get("ownRemoved")).isNull();
            assertThat(first.get("deleted")).isNull();
        } finally {
            for (CountDownLatch latch : resume) {
                latch.countDown();
            }
            second.destroy();
            first.destroy();
        }
    }

    @ParameterizedTest
    @EnumSource(SyncStrategy.class)
    public void testAddAndGetResponseTimeout(SyncStrategy strategy) throws Exception {
        Config config = createConfig();
        config.useSingleServer().setTimeout(500).setRetryAttempts(0);
        RedissonClient client = Redisson.create(config);
        Codec codec = new CompositeCodec(StringCodec.INSTANCE, IntegerCodec.INSTANCE);
        try {
            RLocalCachedMap<String, Integer> map = client.getLocalCachedMap(LocalCachedMapOptions
                    .<String, Integer>name("timeout").codec(codec).syncStrategy(strategy).useObjectAsCacheKey(true));
            RMap<String, Integer> remote = redisson.getMap("timeout", codec);
            remote.put("count", 10);
            assertThat(map.get("count")).isEqualTo(10);
            assertThat(map.getCachedMap().get("count")).isEqualTo(10);
            CONTAINER.execInContainer("redis-cli", "CLIENT", "PAUSE", "5000", "WRITE");
            try {
                Assertions.assertThrows(RedisResponseTimeoutException.class, () -> map.addAndGet("count", 1));
                assertThat(map.getCachedMap()).doesNotContainKey("count");
            } finally {
                CONTAINER.execInContainer("redis-cli", "CLIENT", "UNPAUSE");
            }
            // The timed-out command can still execute. Read independently before checking the local map.
            Awaitility.await().atMost(Durations.FIVE_SECONDS)
                    .untilAsserted(() -> assertThat(remote.get("count")).isEqualTo(11));
            assertThat(map.get("count")).isEqualTo(11);
        } finally {
            client.shutdown(0, 5, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest
    @EnumSource(ReconnectionStrategy.class)
    public void testAddAndGetDuringResubscription(ReconnectionStrategy strategy) throws Exception {
        Config config = createConfig();
        config.useSingleServer().setConnectionMinimumIdleSize(1).setConnectionPoolSize(1).setTimeout(15000);
        RedissonClient client = Redisson.create(config);
        Codec codec = new CompositeCodec(StringCodec.INSTANCE, IntegerCodec.INSTANCE);
        LocalCachedMapOptions<String, Integer> options = LocalCachedMapOptions.<String, Integer>name("reconnect")
                .codec(codec).syncStrategy(SyncStrategy.UPDATE).reconnectionStrategy(strategy);
        RLocalCachedMap<String, Integer> peer = redisson.getLocalCachedMap(options);
        try {
            redisson.getMap("reconnect", codec).put("running", 10);
            RLocalCachedMap<String, Integer> map = client.getLocalCachedMap(options);
            assertThat(map.get("running")).isEqualTo(10);

            // Drop the subscription while leaving the command connection available.
            String topic = RedissonObject.suffixName(map.getName(), RedissonLocalCachedMap.TOPIC_SUFFIX);
            ChannelName channel = new ChannelName(topic);
            var manager = ((Redisson) client).getCommandExecutor().getConnectionManager();
            RedisPubSubConnection subscription = manager.getSubscribeService()
                    .subscribe(LocalCachedMessageCodec.INSTANCE, channel).get(5, TimeUnit.SECONDS).get(0).getConnection();
            subscription.unsubscribe(PubSubType.UNSUBSCRIBE, channel);
            Awaitility.await().atMost(Durations.FIVE_SECONDS).until(() -> redisson.getTopic(topic).countSubscribers() == 1);
            assertThat(map.addAndGet("lost", 1)).isEqualTo(1);
            assertThat(map.addAndGet("mixed", 1)).isEqualTo(1);

            // Hold the only command connection through resubscription. For "mixed" both
            // a missing publication and a still queued command belong to the same key.
            var entry = manager.getEntrySet().iterator().next();
            RedisConnection connection = entry.connectionWriteOp(RedisCommands.CLIENT_TRACKING).get(5, TimeUnit.SECONDS);
            RFuture<Integer> running;
            RFuture<Integer> mixed;
            try {
                running = map.addAndGetAsync("running", 1);
                mixed = map.addAndGetAsync("mixed", 1);
                subscription.subscribe(LocalCachedMessageCodec.INSTANCE, channel);
                Awaitility.await().atMost(Durations.FIVE_SECONDS).until(() -> redisson.getTopic(topic).countSubscribers() == 2);
                peer.put("ready", 1);
                Awaitility.await().atMost(Durations.FIVE_SECONDS).until(() -> map.getCachedMap().containsKey("ready"));
                assertThat(running.isDone()).isFalse();
                assertThat(mixed.isDone()).isFalse();
            } finally {
                entry.releaseWrite(connection);
            }
            assertThat(running.get(5, TimeUnit.SECONDS)).isEqualTo(11);
            assertThat(mixed.get(5, TimeUnit.SECONDS)).isEqualTo(2);
            assertThat(map.getCachedMap().get("running")).isEqualTo(11);
            assertThat(map.getCachedMap().get("mixed")).isEqualTo(2);
            map.put("lost", 5);
            peer.put("lost", 7);
            peer.put("mixed", 12);
            peer.put("barrier", 1);
            Awaitility.await().atMost(Durations.FIVE_SECONDS).until(() -> map.getCachedMap().containsKey("barrier"));
            assertThat(map.getCachedMap().get("lost")).isEqualTo(7);
            assertThat(map.getCachedMap().get("mixed")).isEqualTo(12);
            assertThat(map.get("running")).isEqualTo(11);
        } finally {
            peer.destroy();
            client.shutdown(0, 5, TimeUnit.SECONDS);
        }
    }

    @Test
    public void testAddAndGetWithExpiredPublication() throws InterruptedException {
        Config config = new Config();
        config.useSingleServer().setTimeout(1000).setAddress(redisson.getConfig().useSingleServer().getAddress());
        RedissonClient client = Redisson.create(config);
        LocalCachedMapOptions<String, Integer> options = LocalCachedMapOptions.<String, Integer>name("lateIncrement")
                .codec(new CompositeCodec(StringCodec.INSTANCE, IntegerCodec.INSTANCE))
                .useObjectAsCacheKey(true).syncStrategy(SyncStrategy.UPDATE);
        RLocalCachedMap<String, Integer> first = client.getLocalCachedMap(options);
        RLocalCachedMap<String, Integer> second = redisson.getLocalCachedMap(options);
        CountDownLatch paused = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        try {
            first.addListener((LocalCacheUpdateListener<String, Integer>) (key, value) -> {
                if ("pause".equals(key)) {
                    paused.countDown();
                    try {
                        resume.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            second.put("pause", 1);
            assertThat(paused.await(5, TimeUnit.SECONDS)).isTrue();
            second.addAndGet("count", 5);
            first.addAndGet("count", 1);
            assertThat(first.getCachedMap().get("count")).isEqualTo(6);
            // The command succeeded, but no publication arrived before the timeout.
            Awaitility.await().atMost(Durations.FIVE_SECONDS)
                    .until(() -> !first.getCachedMap().containsKey("count"));
            second.put("barrier", 1);
            resume.countDown();
            Awaitility.await().atMost(Durations.FIVE_SECONDS)
                    .until(() -> first.getCachedMap().containsKey("barrier"));
            assertThat(first.get("count")).isEqualTo(6);
        } finally {
            resume.countDown();
            first.destroy();
            second.destroy();
            client.shutdown();
        }
    }

    @Test
    public void testAddAndGetInvalidatesOtherLocalCaches() {
        LocalCachedMapOptions<String, Integer> options = LocalCachedMapOptions.<String, Integer>name("increments")
                .codec(new CompositeCodec(StringCodec.INSTANCE, IntegerCodec.INSTANCE))
                .syncStrategy(SyncStrategy.INVALIDATE);
        RLocalCachedMap<String, Integer> writer = redisson.getLocalCachedMap(options);
        RLocalCachedMap<String, Integer> reader = redisson.getLocalCachedMap(options);
        try {
            reader.put("count", 10);
            assertThat(reader.getCachedMap().get("count")).isEqualTo(10);
            assertThat(writer.addAndGet("count", 2)).isEqualTo(12);
            Awaitility.await().atMost(Durations.FIVE_SECONDS)
                    .untilAsserted(() -> assertThat(reader.getCachedMap()).doesNotContainKey("count"));
            assertThat(reader.get("count")).isEqualTo(12);
        } finally {
            reader.destroy();
            writer.destroy();
        }
    }

    @Test
    public void testAddAndGet() {
        RLocalCachedMap<Integer, Integer> map = redisson.getLocalCachedMap(LocalCachedMapOptions.<Integer, Integer>name("test")
                                                            .codec(new CompositeCodec(redisson.getConfig().getCodec(), IntegerCodec.INSTANCE)));
        Map<Integer, Integer> cache = map.getCachedMap();
        map.put(1, 100);

        Integer res = map.addAndGet(1, 12);
        assertThat(cache.size()).isEqualTo(1);
        assertThat(res).isEqualTo(112);
        res = map.get(1);
        assertThat(res).isEqualTo(112);

        RMap<Integer, Double> map2 = redisson.getLocalCachedMap(LocalCachedMapOptions.<Integer, Double>name("test2")
                                                                                            .codec(new CompositeCodec(redisson.getConfig().getCodec(), DoubleCodec.INSTANCE)));
        map2.put(1, 100.2);

        Double res2 = map2.addAndGet(1, 12.1);
        assertThat(res2).isEqualTo(112.3);
        res2 = map2.get(1);
        assertThat(res2).isEqualTo(112.3);

        RMap<String, Integer> mapStr = redisson.getLocalCachedMap(LocalCachedMapOptions.<String, Integer>name("test3").codec(new CompositeCodec(redisson.getConfig().getCodec(), IntegerCodec.INSTANCE)));
        assertThat(mapStr.put("1", 100)).isNull();

        assertThat(mapStr.addAndGet("1", 12)).isEqualTo(112);
        assertThat(mapStr.get("1")).isEqualTo(112);
        assertThat(cache.size()).isEqualTo(1);
    }
    
    @Test
    public void testFastPutIfAbsent() throws Exception {
        RLocalCachedMap<SimpleKey, SimpleValue> map = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        Map<SimpleKey, SimpleValue> cache = map.getCachedMap();
        
        SimpleKey key = new SimpleKey("1");
        SimpleValue value = new SimpleValue("2");
        map.put(key, value);
        assertThat(map.fastPutIfAbsent(key, new SimpleValue("3"))).isFalse();
        assertThat(cache.size()).isEqualTo(1);
        assertThat(map.get(key)).isEqualTo(value);

        SimpleKey key1 = new SimpleKey("2");
        SimpleValue value1 = new SimpleValue("4");
        assertThat(map.fastPutIfAbsent(key1, value1)).isTrue();
        Thread.sleep(50);
        assertThat(cache.size()).isEqualTo(2);
        assertThat(map.get(key1)).isEqualTo(value1);
    }
    
    @Test
    public void testReadAllEntrySet() {
        RLocalCachedMap<SimpleKey, SimpleValue> map = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        Map<SimpleKey, SimpleValue> cache = map.getCachedMap();
        map.put(new SimpleKey("1"), new SimpleValue("2"));
        map.put(new SimpleKey("33"), new SimpleValue("44"));
        map.put(new SimpleKey("5"), new SimpleValue("6"));

        assertThat(map.readAllEntrySet().size()).isEqualTo(3);
        assertThat(cache.size()).isEqualTo(3);
        Map<SimpleKey, SimpleValue> testMap = new HashMap<>(map);
        assertThat(map.readAllEntrySet()).containsOnlyElementsOf(testMap.entrySet());
        
        RMap<SimpleKey, SimpleValue> map2 = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        assertThat(map2.readAllEntrySet()).containsOnlyElementsOf(testMap.entrySet());
    }

    @Test
    public void testPutIfExistsCache() throws Exception {
        LocalCachedMapOptions<SimpleKey, SimpleValue> options = LocalCachedMapOptions.<SimpleKey, SimpleValue>name("simple12").syncStrategy(SyncStrategy.UPDATE).storeCacheMiss(true);
        RLocalCachedMap<SimpleKey, SimpleValue> map = redisson.getLocalCachedMap(options);

        RLocalCachedMap<SimpleKey, SimpleValue> map2 = redisson.getLocalCachedMap(options);

        SimpleKey key1 = new SimpleKey("1");
        SimpleKey key2 = new SimpleKey("2");
        SimpleValue value1 = new SimpleValue("3");
        SimpleValue value11 = new SimpleValue("4");
        SimpleValue value2 = new SimpleValue("5");
        SimpleValue value21 = new SimpleValue("6");
        map.put(key1, value1);
        map.put(key2, value2);

        map.get(key1);
        map2.get(key1);
        map.get(key2);
        map2.get(key2);

        assertThat(map.putIfExists(key1, value11)).isEqualTo(value1);
        assertThat(map.fastPutIfExists(key2, value21)).isTrue();
        Assertions.assertEquals(value11, map.get(key1));
        Assertions.assertEquals(value21, map.get(key2));

        Thread.sleep(1000);

        Assertions.assertEquals(value11, map2.get(key1));
        Assertions.assertEquals(value21, map2.get(key2));

        map.destroy();
        map2.destroy();
    }

    @Test
    public void testPutIfAbsentUpdate() throws Exception {
        LocalCachedMapOptions<SimpleKey, SimpleValue> options = LocalCachedMapOptions.<SimpleKey, SimpleValue>name("simple12").syncStrategy(SyncStrategy.UPDATE).storeCacheMiss(true);
        RLocalCachedMap<SimpleKey, SimpleValue> map = redisson.getLocalCachedMap(options);

        RLocalCachedMap<SimpleKey, SimpleValue> map2 = redisson.getLocalCachedMap(options);

        SimpleKey key = new SimpleKey("1");
        SimpleKey key2 = new SimpleKey("2");
        SimpleValue value = new SimpleValue("3");
        SimpleValue value2 = new SimpleValue("4");

        assertThat(map.get(key)).isNull();
        assertThat(map2.get(key)).isNull();
        assertThat(map.get(key2)).isNull();
        assertThat(map2.get(key2)).isNull();
        assertThat(map.putIfAbsent(key, value)).isNull();
        assertThat(map.fastPutIfAbsent(key2, value2)).isTrue();
        Assertions.assertEquals(value, map.get(key));
        Assertions.assertEquals(value2, map.get(key2));

        Thread.sleep(100);

        Assertions.assertEquals(value2, map2.get(key2));
        Assertions.assertEquals(value, map2.get(key));

        map.destroy();
        map2.destroy();
    }

    @Test
    public void testPutIfAbsent() {
        RLocalCachedMap<SimpleKey, SimpleValue> map = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        Map<SimpleKey, SimpleValue> cache = map.getCachedMap();

        SimpleKey key = new SimpleKey("1");
        SimpleValue value = new SimpleValue("2");
        map.put(key, value);
        Assertions.assertEquals(value, map.putIfAbsent(key, new SimpleValue("3")));
        Assertions.assertEquals(value, map.get(key));

        SimpleKey key1 = new SimpleKey("2");
        SimpleValue value1 = new SimpleValue("4");
        Assertions.assertNull(map.putIfAbsent(key1, value1));
        Assertions.assertEquals(value1, map.get(key1));
        assertThat(cache.size()).isEqualTo(2);
    }
    
    @Test
    public void testInvalidationOnRemoveValue() throws InterruptedException {
        new InvalidationTest() {
            @Override
            public void test() throws InterruptedException {
                map1.remove("1", 1);
                map1.remove("2", 2);

                Thread.sleep(50);
                
                assertThat(cache1).isEmpty();
                assertThat(cache2).isEmpty();
            }
        }.execute();
    }

    
    @Test
    public void testRemoveValue() throws InterruptedException {
        RLocalCachedMap<SimpleKey, SimpleValue> map = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        Map<SimpleKey, SimpleValue> cache = map.getCachedMap();
        map.put(new SimpleKey("1"), new SimpleValue("2"));

        boolean res = map.remove(new SimpleKey("1"), new SimpleValue("2"));
        Assertions.assertTrue(res);

        Thread.sleep(50);

        SimpleValue val1 = map.get(new SimpleKey("1"));
        Assertions.assertNull(val1);

        Assertions.assertEquals(0, map.size());
        assertThat(cache.size()).isEqualTo(0);
    }

    @Test
    public void testRemoveValueFail() {
        RLocalCachedMap<SimpleKey, SimpleValue> map = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        Map<SimpleKey, SimpleValue> cache = map.getCachedMap();
        map.put(new SimpleKey("1"), new SimpleValue("2"));

        boolean res = map.remove(new SimpleKey("2"), new SimpleValue("1"));
        Assertions.assertFalse(res);

        boolean res1 = map.remove(new SimpleKey("1"), new SimpleValue("3"));
        Assertions.assertFalse(res1);

        SimpleValue val1 = map.get(new SimpleKey("1"));
        Assertions.assertEquals("2", val1.getValue());
        assertThat(cache.size()).isEqualTo(1);
    }
    
    @Test
    public void testInvalidationOnReplaceOldValue() throws InterruptedException {
        new InvalidationTest() {
            @Override
            public void test() throws InterruptedException {
                map1.replace("1", 1, 10);
                map1.replace("2", 2, 20);

                Thread.sleep(50);
                
                assertThat(cache1).hasSize(2);
                assertThat(cache2).isEmpty();
            }
        }.execute();
    }

    
    @Test
    public void testReplaceOldValueFail() {
        RLocalCachedMap<SimpleKey, SimpleValue> map = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        Map<SimpleKey, SimpleValue> cache = map.getCachedMap();
        map.put(new SimpleKey("1"), new SimpleValue("2"));

        boolean res = map.replace(new SimpleKey("1"), new SimpleValue("43"), new SimpleValue("31"));
        Assertions.assertFalse(res);

        SimpleValue val1 = map.get(new SimpleKey("1"));
        Assertions.assertEquals("2", val1.getValue());
        assertThat(cache.size()).isEqualTo(1);
    }

    @Test
    public void testReplaceOldValueSuccess() {
        RLocalCachedMap<SimpleKey, SimpleValue> map = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        Map<SimpleKey, SimpleValue> cache = map.getCachedMap();
        map.put(new SimpleKey("1"), new SimpleValue("2"));

        boolean res = map.replace(new SimpleKey("1"), new SimpleValue("2"), new SimpleValue("3"));
        Assertions.assertTrue(res);

        boolean res1 = map.replace(new SimpleKey("1"), new SimpleValue("2"), new SimpleValue("3"));
        Assertions.assertFalse(res1);

        SimpleValue val1 = map.get(new SimpleKey("1"));
        Assertions.assertEquals("3", val1.getValue());
        assertThat(cache.size()).isEqualTo(1);
    }
    
    @Test
    public void testInvalidationOnReplaceValue() throws InterruptedException {
        new InvalidationTest() {
            @Override
            public void test() throws InterruptedException {
                map1.replace("1", 10);
                map1.replace("2", 20);

                Thread.sleep(50);
                
                assertThat(cache1).hasSize(2);
                assertThat(cache2).isEmpty();
            }
        }.execute();
    }
    
    @Test
    public void testReplaceValue() {
        RLocalCachedMap<SimpleKey, SimpleValue> map = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        Map<SimpleKey, SimpleValue> cache = map.getCachedMap();
        map.put(new SimpleKey("1"), new SimpleValue("2"));

        SimpleValue res = map.replace(new SimpleKey("1"), new SimpleValue("3"));
        Assertions.assertEquals("2", res.getValue());
        assertThat(cache.size()).isEqualTo(1);

        SimpleValue val1 = map.get(new SimpleKey("1"));
        Assertions.assertEquals("3", val1.getValue());
    }
    
    @Test
    public void testReadAllValues() {
        RLocalCachedMap<SimpleKey, SimpleValue> map = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        Map<SimpleKey, SimpleValue> cache = map.getCachedMap();
        
        map.put(new SimpleKey("1"), new SimpleValue("2"));
        map.put(new SimpleKey("33"), new SimpleValue("44"));
        map.put(new SimpleKey("5"), new SimpleValue("6"));
        assertThat(cache.size()).isEqualTo(3);

        assertThat(map.readAllValues().size()).isEqualTo(3);
        Map<SimpleKey, SimpleValue> testMap = new HashMap<>(map);
        assertThat(map.readAllValues()).containsAll(testMap.values());
        
        RMap<SimpleKey, SimpleValue> map2 = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        assertThat(map2.readAllValues()).containsAll(testMap.values());
    }

    @Test
    public void testInvalidationOnFastRemove() throws InterruptedException {
        new InvalidationTest() {
            @Override
            public void test() throws InterruptedException {
                map1.fastRemove("1", "2", "3");

                Thread.sleep(50);
                
                assertThat(cache1).isEmpty();
                assertThat(cache2).isEmpty();
            }
        }.execute();
    }

    @Test
    public void testRemove() {
        RLocalCachedMap<String, Integer> map = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        Map<String, Integer> cache = map.getCachedMap();
        map.put("12", 1);

        assertThat(cache.size()).isEqualTo(1);
        
        assertThat(map.remove("12")).isEqualTo(1);
        
        assertThat(cache.size()).isEqualTo(0);
        
        assertThat(map.remove("14")).isNull();
    }

    @Test
    public void testFastRemove() {
        RLocalCachedMap<Integer, Integer> map = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        map.put(1, 3);
        map.put(2, 4);
        map.put(7, 8);

        assertThat(map.fastRemove(1, 2)).isEqualTo(2);
        assertThat(map.fastRemove(2)).isEqualTo(0);
        assertThat(map.size()).isEqualTo(1);
    }
    
    @Test
    public void testFastRemoveEmpty()  {
        LocalCachedMapOptions<String, Integer> options = LocalCachedMapOptions.<String, Integer>name("test")
                .evictionPolicy(EvictionPolicy.NONE)
                .cacheSize(3)
                .syncStrategy(SyncStrategy.NONE);
        RLocalCachedMap<String, Integer> map = redisson.getLocalCachedMap(options);
        assertThat(map.fastRemove("test")).isZero();
    }

    @Test
    public void testInvalidationOnFastPut() throws InterruptedException {
        new InvalidationTest() {
            @Override
            public void test() throws InterruptedException {
                map1.fastPut("1", 10);
                map1.fastPut("2", 20);

                Thread.sleep(50);
                
                assertThat(cache1).hasSize(2);
                assertThat(cache2).isEmpty();
            }
        }.execute();
    }


    @Test
    public void testFastPut() {
        RLocalCachedMap<String, Integer> map = redisson.getLocalCachedMap(LocalCachedMapOptions.name("test"));
        Assertions.assertTrue(map.fastPut("1", 2));
        assertThat(map.get("1")).isEqualTo(2);
        Assertions.assertFalse(map.fastPut("1", 3));
        assertThat(map.get("1")).isEqualTo(3);
        Assertions.assertEquals(1, map.size());
    }

    @Test
    public void testMerge() {
        LocalCachedMapOptions<String, Integer> options = LocalCachedMapOptions.<String, Integer>name("test")
        .loader(new MapLoader() {
            @Override
            public Object load(Object o) {
                return null;
            }

            @Override
            public Iterable loadAllKeys() {
                return null;
            }
        });

        RLocalCachedMap<String, Integer> localCachedMap = redisson.getLocalCachedMap(options);
        localCachedMap.merge("c", 2, (x, y) -> x * y);

        Integer counter = localCachedMap.get("c");
        assertThat(counter).isEqualTo(2);
    }
    
}
