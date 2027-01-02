package org.redisson.spring.cache;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.redisson.api.RMap;
import org.redisson.api.RMapCache;
import org.redisson.api.RedissonClient;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.CachePut;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Service;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.io.Serializable;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

@SpringJUnitConfig
public class RedissonSpringCacheTest extends RedisDockerTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void testTtlOnlyReadsDoNotRefreshLruOrder(boolean ttlOnly) throws InterruptedException {
        RedissonClient redisson = createInstance();
        try {
            CacheConfig config = new CacheConfig(60000, 0);
            config.setMaxSize(2);
            config.setUseTTLOnlyRead(ttlOnly);
            RMapCache<Object, Object> map = redisson.getMapCache("ttl-only-lru-" + ttlOnly);
            map.setMaxSize(config.getMaxSize());
            RedissonCache cache = new RedissonCache(map, config, true);

            cache.put("first", "first");
            Thread.sleep(20);
            cache.put("second", "second");
            Thread.sleep(20);
            assertThat(cache.get("first", String.class)).isEqualTo("first");
            cache.put("third", "third");

            assertThat(cache.get(ttlOnly ? "first" : "second")).isNull();
            assertThat(cache.get(ttlOnly ? "second" : "first")).isNotNull();
        } finally {
            redisson.shutdown();
        }
    }

    public static class SampleObject implements Serializable {

        private String name;
        private String value;

        public SampleObject() {
        }

        public SampleObject(String name, String value) {
            super();
            this.name = name;
            this.value = value;
        }

        public String getName() {
            return name;
        }

        public String getValue() {
            return value;
        }

    }

    @Service
    public static class SampleBean {

        @Cacheable(cacheNames = "monoCache", sync = true)
        public Mono<String> readMono() {
            return Mono.delay(Duration.ofSeconds(1))
                    .map(i -> "Hello world")
                    .log();
        }

        @CachePut(cacheNames = "testMap", key = "#p0")
        public SampleObject store(String key, SampleObject object) {
            return object;
        }

        @CachePut(cacheNames = "testMap", key = "#p0")
        public SampleObject storeNull(String key) {
            return null;
        }

        @CacheEvict(cacheNames = "testMap", key = "#p0")
        public void remove(String key) {
        }

        @Cacheable(cacheNames = "testMap", key = "#p0")
        public SampleObject read(String key) {
            throw new IllegalStateException();
        }

        @Cacheable(cacheNames = "testMap", key = "#p0")
        public CompletableFuture<SampleObject> readAsync(String key) {
            throw new IllegalStateException("Unexpected cache miss for " + key);
        }

        @Cacheable(cacheNames = "testMap", key = "#p0")
        public SampleObject readNull(String key) {
            return null;
        }

    }

    @Configuration
    @ComponentScan
    @EnableCaching
    public static class Application {

        @Bean(destroyMethod = "shutdown")
        RedissonClient redisson() {
            return createInstance();
        }

        @Bean
        CacheManager cacheManager(RedissonClient redissonClient) throws IOException {
            Map<String, CacheConfig> config = new HashMap<String, CacheConfig>();
            config.put("testMap", new CacheConfig(24 * 60 * 1000, 12 * 60 * 1000));
            return new RedissonSpringCacheManager(redissonClient, config);
        }

    }

    @Configuration
    @ComponentScan
    @EnableCaching
    public static class YAMLConfigApplication {

        @Bean(destroyMethod = "shutdown")
        RedissonClient redisson() {
            return createInstance();
        }

        @Bean
        CacheManager cacheManager(RedissonClient redissonClient) throws IOException {
            return new RedissonSpringCacheManager(redissonClient, "classpath:/org/redisson/spring/cache/cache-config.yaml");
        }

    }

    private static Map<Class<?>, AnnotationConfigApplicationContext> contexts;

    public static List<Class<?>> data() {
        return Arrays.asList(Application.class, YAMLConfigApplication.class);
    }

    @BeforeAll
    public static void before() {
        contexts = data().stream().collect(Collectors.toMap(e -> e, e -> new AnnotationConfigApplicationContext(e)));
    }

    @AfterAll
    public static void after() {
        contexts.values().forEach(e -> e.close());
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testNull(Class<?> contextClass) {
        AnnotationConfigApplicationContext context = contexts.get(contextClass);
        SampleBean bean = context.getBean(SampleBean.class);
        bean.store("object1", null);
        assertThat(bean.readNull("object1")).isNull();
        bean.remove("object1");
        assertThat(bean.readNull("object1")).isNull();
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testRemove(Class<?> contextClass) {
        AnnotationConfigApplicationContext context = contexts.get(contextClass);
        SampleBean bean = context.getBean(SampleBean.class);
        bean.store("object1", new SampleObject("name1", "value1"));
        assertThat(bean.read("object1")).isNotNull();
        bean.remove("object1");
        assertThat(bean.readNull("object1")).isNull();
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testPutGet(Class<?> contextClass) {
        AnnotationConfigApplicationContext context = contexts.get(contextClass);
        SampleBean bean = context.getBean(SampleBean.class);
        bean.store("object1", new SampleObject("name1", "value1"));
        SampleObject s = bean.read("object1");
        assertThat(s.getName()).isEqualTo("name1");
        assertThat(s.getValue()).isEqualTo("value1");
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testAsyncCachedNull(Class<?> contextClass) {
        SampleBean bean = contexts.get(contextClass).getBean(SampleBean.class);
        String key = "async-cached-null";
        bean.storeNull(key);
        assertThat(bean.readAsync(key).join()).isNull();
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testMono(Class<?> contextClass) throws InterruptedException {
        AnnotationConfigApplicationContext context = contexts.get(contextClass);
        SampleBean bean = context.getBean(SampleBean.class);

        CacheManager cm = context.getBean(CacheManager.class);
        System.out.println(cm);
        ExecutorService e = Executors.newFixedThreadPool(2);
        for (int t = 0; t < 2; t++) {
            e.submit(() -> {
                for (int i = 0; i < 5; i++) {
                    Mono<String> m = bean.readMono();
                    m.block();
                }
            });
        }

        e.shutdown();
        assertThat(e.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    public void testRetrieveWithNativeManager() {
        RedissonClient redisson = createInstance();
        try {
            // only a cache with a ttl is backed by MapCacheNativeWrapper
            Map<String, CacheConfig> config = new HashMap<>();
            config.put("retrieve-native", new CacheConfig(60000, 0));
            RedissonCache cache = (RedissonCache) new RedissonSpringCacheNativeManager(redisson, config).getCache("retrieve-native");

            assertThat(cache.retrieve("k1", () -> CompletableFuture.completedFuture("v1")).join()).isEqualTo("v1");
            assertThat(redisson.getMapCacheNative("retrieve-native").remainTimeToLive("k1")).isBetween(1L, 60000L);

            // the value is in the cache now, so the loader isn't used
            assertThat(cache.retrieve("k1", () -> CompletableFuture.completedFuture("v2")).join()).isEqualTo("v1");
        } finally {
            redisson.shutdown();
        }
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testGet(Class<?> contextClass) {
        Assertions.assertThrows(IllegalStateException.class, () -> {
            AnnotationConfigApplicationContext context = contexts.get(contextClass);
            SampleBean bean = context.getBean(SampleBean.class);
            bean.read("object2");
        });
    }

    /**
     * Reproduces a bug in {@link RedissonCache#retrieve(Object, java.util.function.Supplier)}:
     * once a key has a cached null value (allowNullValues=true, i.e. negative caching),
     * every subsequent retrieve() call for that key returns the internal {@link NullValue}
     * sentinel object instead of unwrapping it back to a real null, because the inner
     * re-check under the per-key lock reads the raw stored value without calling
     * fromStoreValue().
     */
    @Test
    public void testRetrieveSecondCallOnCachedNullShouldReturnNullNotSentinel() throws Exception {
        RedissonClient redisson = createInstance();
        try {
            RMap<Object, Object> map = redisson.getMap("retrieve-null-test");
            RedissonCache cache = new RedissonCache(map, true);

            AtomicInteger loaderCalls = new AtomicInteger();

            // First call: cache miss, loader runs, returns business null -> stored as NullValue.INSTANCE
            Object first = cache.retrieve("k1", () -> {
                loaderCalls.incrementAndGet();
                return CompletableFuture.completedFuture(null);
            }).get();
            assertThat(first).as("first call should yield null").isNull();
            assertThat(loaderCalls.get()).isEqualTo(1);

            // Second call: key already has a cached null. Loader must NOT run again,
            // and the returned value must be null, not the NullValue sentinel object.
            Object second = cache.retrieve("k1", () -> {
                loaderCalls.incrementAndGet();
                fail("valueLoader should not be invoked again for an already-cached null value");
                return CompletableFuture.completedFuture("should-not-happen");
            }).get();

            assertThat(loaderCalls.get()).as("loader must not be invoked again").isEqualTo(1);
            assertThat(second).as("BUG: retrieve() returned " + second
                    + " instead of null for an already-cached negative entry").isNull();
        } finally {
            redisson.shutdown();
        }
    }

    @Test
    public void testRetrieveDoesNotStoreNullIfNullValuesNotAllowed() {
        RedissonClient redisson = createInstance();
        try {
            RMap<Object, Object> map = redisson.getMap("retrieve-null-not-allowed-map");
            RMapCache<Object, Object> mapCache = redisson.getMapCache("retrieve-null-not-allowed-mapcache");
            CacheConfig config = new CacheConfig(60000, 0);

            for (RedissonCache cache : Arrays.asList(new RedissonCache(map, false),
                                                        new RedissonCache(mapCache, config, false))) {
                assertThat(cache.retrieve("k1", () -> CompletableFuture.completedFuture(null)).join()).isNull();
                assertThat(cache.getNativeCache().isEmpty()).isTrue();
                assertThat(cache.getCachePuts()).isZero();

                // the value appeared later should be loaded and stored
                assertThat(cache.retrieve("k1", () -> CompletableFuture.completedFuture("v1")).join()).isEqualTo("v1");
                assertThat(cache.get("k1", String.class)).isEqualTo("v1");
                assertThat(cache.getCachePuts()).isEqualTo(1);
            }
        } finally {
            redisson.shutdown();
        }
    }

}
