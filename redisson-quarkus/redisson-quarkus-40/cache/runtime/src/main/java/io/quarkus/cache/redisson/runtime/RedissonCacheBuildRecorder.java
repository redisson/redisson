/**
 * Copyright (c) 2013-2026 Nikita Koksharov
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.quarkus.cache.redisson.runtime;

import io.quarkus.cache.Cache;
import io.quarkus.cache.CacheManager;
import io.quarkus.cache.CacheManagerInfo;
import io.quarkus.cache.runtime.CacheManagerImpl;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jboss.logging.Logger;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * No longer a bytecode recorder, which Quarkus 4 deprecates: the CacheManagerInfo service registered by
 * RedissonCacheProcessor calls it at startup. The name is kept from the modules for earlier Quarkus versions, as
 * Quarkus kept the name of its own RedisCacheBuildRecorder.
 *
 * @author Nikita Koksharov
 *
 */
public class RedissonCacheBuildRecorder {

    /**
     * The value of quarkus.cache.type that selects these caches, and the name of their CacheManagerInfo service.
     */
    public static final String REDISSON_CACHE_TYPE = "redisson";

    private static final Logger LOGGER = Logger.getLogger(RedissonCacheBuildRecorder.class);

    public static CacheManagerInfo getCacheManagerSupplier(RedissonCachesConfig cachesConfig) {
        return new CacheManagerInfo() {
            @Override
            public boolean supports(Context context) {
                return context.cacheEnabled() && REDISSON_CACHE_TYPE.equals(context.cacheType());
            }

            @Override
            @SuppressWarnings({ "rawtypes", "unchecked" })
            public Supplier<CacheManager> get(Context context) {
                return () -> {
                    // RedissonCachesConfig used to read the settings from cache.redisson instead of the documented
                    // quarkus.cache.redisson. Name any setting still left under the old prefix rather than drop it
                    // without a word.
                    for (String name : ConfigProvider.getConfig().getPropertyNames()) {
                        if (name.startsWith("cache.redisson.")) {
                            LOGGER.warnf("%s is ignored, the Redisson cache settings are read from quarkus.cache.redisson. "
                                    + "Rename it to quarkus.%s", name, name);
                        }
                    }

                    Set<RedissonCacheInfo> cacheInfos = RedissonCacheInfoBuilder.build(context.cacheNames(), cachesConfig);
                    if (cacheInfos.isEmpty()) {
                        return new CacheManagerImpl(Collections.emptyMap());
                    } else {
                        // The number of caches is known at build time so we can use fixed initialCapacity and loadFactor for the caches map.
                        Map<String, Cache> caches = new HashMap<>(cacheInfos.size() + 1, 1.0F);
                        for (RedissonCacheInfo cacheInfo : cacheInfos) {
                            if (LOGGER.isDebugEnabled()) {
                                LOGGER.debugf(
                                        "Building Redis cache [%s] with [expireAfterAccess=%s], [expireAfterWrite=%s], [maxSize=%s]",
                                        cacheInfo.name, cacheInfo.expireAfterAccess, cacheInfo.expireAfterWrite, cacheInfo.maxSize);
                            }

                            RedissonCacheImpl cache = new RedissonCacheImpl(cacheInfo);
                            caches.put(cacheInfo.name, cache);
                        }
                        return new CacheManagerImpl(caches);
                    }
                };
            }
        };
    }

}
