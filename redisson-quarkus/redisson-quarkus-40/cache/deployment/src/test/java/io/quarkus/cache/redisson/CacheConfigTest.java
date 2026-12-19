package io.quarkus.cache.redisson;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;

import jakarta.inject.Inject;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.redisson.api.RedissonClient;

import io.quarkus.cache.Cache;
import io.quarkus.cache.CacheName;
import io.quarkus.cache.redisson.runtime.RedissonCache;
import io.quarkus.test.QuarkusExtensionTest;
import io.quarkus.test.common.WithTestResource;

/**
 * The cache settings are read from the documented quarkus.cache.redisson prefix, both the default ones
 * and those of a named cache. The values are written with RedissonCache.put(), which applied the settings
 * already, so only the prefix is under test here.
 */
@WithTestResource(RedisTestResource.class)
public class CacheConfigTest {

    @RegisterExtension
    static final QuarkusExtensionTest TEST = new QuarkusExtensionTest()
            .overrideConfigKey("quarkus.cache.redisson.expire-after-write", "10s")
            .overrideConfigKey("quarkus.cache.redisson.configNamed.implementation", "native");

    @Inject
    @CacheName("configDefault")
    Cache configDefault;

    @Inject
    @CacheName("configNamed")
    Cache configNamed;

    @Inject
    RedissonClient redisson;

    @Test
    public void testDefaultSetting() {
        configDefault.as(RedissonCache.class).put("key", "value").await().atMost(Duration.ofSeconds(10));

        long ttl = redisson.getMapCache("configDefault").remainTimeToLive("key");
        assertTrue(ttl > 0 && ttl <= 10_000, "remaining time to live: " + ttl);
    }

    @Test
    public void testNamedCacheSetting() {
        configNamed.as(RedissonCache.class).put("key", "value").await().atMost(Duration.ofSeconds(10));

        // the native implementation keeps the time to live on the hash field, where HPTTL reads it
        long ttl = redisson.getMapCacheNative("configNamed").remainTimeToLive("key");
        assertTrue(ttl > 0 && ttl <= 10_000, "remaining time to live: " + ttl);
    }

}
