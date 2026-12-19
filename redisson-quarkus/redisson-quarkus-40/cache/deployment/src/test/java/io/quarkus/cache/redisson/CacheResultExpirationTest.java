package io.quarkus.cache.redisson;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.UUID;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.redisson.api.RedissonClient;

import io.quarkus.cache.CacheResult;
import io.quarkus.test.QuarkusExtensionTest;
import io.quarkus.test.common.WithTestResource;
import io.smallrye.mutiny.Uni;

/**
 * A value stored by @CacheResult gets the cache's expire-after-write and expire-after-access settings,
 * whichever cache implementation holds it and whether the method returns the value or a Uni of it.
 */
@WithTestResource(RedisTestResource.class)
public class CacheResultExpirationTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @RegisterExtension
    static final QuarkusExtensionTest TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(CachedService.class))
            .overrideConfigKey("quarkus.cache.redisson.written.expire-after-write", "10s")
            .overrideConfigKey("quarkus.cache.redisson.accessed.expire-after-access", "10s")
            .overrideConfigKey("quarkus.cache.redisson.writtenNative.implementation", "native")
            .overrideConfigKey("quarkus.cache.redisson.writtenNative.expire-after-write", "10s")
            .overrideConfigKey("quarkus.cache.redisson.writtenUni.expire-after-write", "10s");

    @Inject
    CachedService cachedService;

    @Inject
    RedissonClient redisson;

    @Test
    public void testExpireAfterWrite() {
        String value = cachedService.written("key");
        assertEquals(value, cachedService.written("key"));

        long ttl = redisson.getMapCache("written").remainTimeToLive("key");
        assertTrue(ttl > 0 && ttl <= 10_000, "remaining time to live: " + ttl);
    }

    @Test
    public void testExpireAfterAccess() {
        String value = cachedService.accessed("key");
        assertEquals(value, cachedService.accessed("key"));

        // without expire-after-write, what remains is the max idle time
        long ttl = redisson.getMapCache("accessed").remainTimeToLive("key");
        assertTrue(ttl > 0 && ttl <= 10_000, "remaining time to live: " + ttl);
    }

    @Test
    public void testExpireAfterWriteOfNativeImplementation() {
        String value = cachedService.writtenNative("key");
        assertEquals(value, cachedService.writtenNative("key"));

        long ttl = redisson.getMapCacheNative("writtenNative").remainTimeToLive("key");
        assertTrue(ttl > 0 && ttl <= 10_000, "remaining time to live: " + ttl);
    }

    // a method returning a Uni is cached through Cache.getAsync(), the others through Cache.get()
    @Test
    public void testExpireAfterWriteOfUni() {
        String value = cachedService.writtenUni("key").await().atMost(TIMEOUT);
        assertEquals(value, cachedService.writtenUni("key").await().atMost(TIMEOUT));

        long ttl = redisson.getMapCache("writtenUni").remainTimeToLive("key");
        assertTrue(ttl > 0 && ttl <= 10_000, "remaining time to live: " + ttl);
    }

    @ApplicationScoped
    public static class CachedService {

        @CacheResult(cacheName = "written")
        public String written(String key) {
            return UUID.randomUUID().toString();
        }

        @CacheResult(cacheName = "accessed")
        public String accessed(String key) {
            return UUID.randomUUID().toString();
        }

        @CacheResult(cacheName = "writtenNative")
        public String writtenNative(String key) {
            return UUID.randomUUID().toString();
        }

        @CacheResult(cacheName = "writtenUni")
        public Uni<String> writtenUni(String key) {
            return Uni.createFrom().item(UUID.randomUUID().toString());
        }
    }

}
