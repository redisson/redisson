package io.quarkus.cache.redisson;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.util.List;
import java.util.logging.Level;
import java.util.stream.Collectors;

import jakarta.inject.Inject;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.quarkus.cache.Cache;
import io.quarkus.cache.CacheName;
import io.quarkus.cache.redisson.runtime.RedissonCacheBuildRecorder;
import io.quarkus.test.QuarkusExtensionTest;
import io.quarkus.test.common.WithTestResource;

/**
 * A setting left under cache.redisson, the prefix the settings were read from before, is reported instead
 * of being dropped without a word.
 */
@WithTestResource(RedisTestResource.class)
public class LegacyCacheConfigTest {

    @RegisterExtension
    static final QuarkusExtensionTest TEST = new QuarkusExtensionTest()
            .overrideConfigKey("cache.redisson.legacy.max-size", "100")
            .setLogRecordPredicate(record -> RedissonCacheBuildRecorder.class.getName().equals(record.getLoggerName()))
            .assertLogRecords(records -> {
                // a record of LOGGER.warnf() holds the printf format and its arguments
                List<String> warnings = records.stream()
                        .filter(record -> record.getLevel().intValue() == Level.WARNING.intValue())
                        .map(record -> String.format(record.getMessage(), record.getParameters()))
                        .collect(Collectors.toList());
                assertEquals(List.of("cache.redisson.legacy.max-size is ignored, the Redisson cache settings are read "
                        + "from quarkus.cache.redisson. Rename it to quarkus.cache.redisson.legacy.max-size"), warnings);
            });

    @Inject
    @CacheName("legacy")
    Cache legacy;

    // the warning is logged when the cache manager is built, which the cache injected here requires
    @Test
    public void testCacheWorks() {
        assertEquals("value", legacy.get("key", key -> "value").await().atMost(Duration.ofSeconds(10)));
    }

}
