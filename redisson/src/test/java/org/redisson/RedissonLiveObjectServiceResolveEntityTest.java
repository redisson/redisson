package org.redisson;

import org.junit.jupiter.api.Test;
import org.redisson.api.annotation.REntity;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * White-box tests for {@link RedissonLiveObjectService#resolveEntity}, which resolves
 * entity class names that arrive from Redis data (keyspace notification channels and
 * expired key names) and must not initialize arbitrary classes from them. No Redis
 * connection is needed.
 */
public class RedissonLiveObjectServiceResolveEntityTest {

    @REntity
    public static class TestEntity {
    }

    @Test
    void registeredEntityResolvesFromCache() {
        ConcurrentMap<Class<?>, Class<?>> cache = new ConcurrentHashMap<>();
        cache.put(TestEntity.class, TestEntity.class);

        assertThat(RedissonLiveObjectService.resolveEntity(cache,
                "__keyspace@0__:redisson_live_object:org.redisson.RedissonLiveObjectServiceResolveEntityTest$TestEntity"))
                .isEqualTo(TestEntity.class);
    }

    @Test
    void annotatedClassResolvesFromClasspath() {
        assertThat(RedissonLiveObjectService.resolveEntity(new ConcurrentHashMap<>(),
                "redisson_live_object:org.example.codec.YamlTestEntity"))
                .isEqualTo(org.example.codec.YamlTestEntity.class);
    }

    @Test
    void classWithoutREntityIsRejected() {
        assertThat(RedissonLiveObjectService.resolveEntity(new ConcurrentHashMap<>(),
                "redisson_live_object:java.lang.String"))
                .isNull();
    }

    @Test
    void unknownClassIsRejected() {
        assertThat(RedissonLiveObjectService.resolveEntity(new ConcurrentHashMap<>(),
                "redisson_live_object:org.example.DoesNotExist"))
                .isNull();
    }
}
