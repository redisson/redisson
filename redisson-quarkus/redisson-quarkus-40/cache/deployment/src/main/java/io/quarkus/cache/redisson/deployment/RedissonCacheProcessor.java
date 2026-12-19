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
package io.quarkus.cache.redisson.deployment;

import io.quarkus.arc.deployment.UnremovableBeanBuildItem;
import io.quarkus.cache.CacheManagerInfo;
import io.quarkus.cache.CompositeCacheKey;
import io.quarkus.cache.redisson.runtime.RedissonCacheBuildRecorder;
import io.quarkus.cache.redisson.runtime.RedissonCachesConfig;
import io.quarkus.core.deployment.service.ServiceRegistrar;
import io.quarkus.deployment.annotations.BuildProducer;
import io.quarkus.deployment.annotations.BuildStep;
import io.quarkus.deployment.builditem.nativeimage.ReflectiveClassBuildItem;
import org.redisson.api.RedissonClient;

public class RedissonCacheProcessor {

    // Quarkus 4 deprecates CacheManagerInfoBuildItem for removal: the cache manager now takes every CacheManagerInfo
    // service, each named after its cache type, as Quarkus's own Redis cache registers its one. Quarkus copies the
    // action into the application as bytecode, so it may only call classes of the runtime module.
    @BuildStep
    void cacheManagerInfo(ServiceRegistrar serviceRegistrar) {
        serviceRegistrar.forService(CacheManagerInfo.class, RedissonCacheBuildRecorder.REDISSON_CACHE_TYPE)
                .require(RedissonCachesConfig.class)
                .onStart((context, cachesConfig) -> RedissonCacheBuildRecorder.getCacheManagerSupplier(cachesConfig));
    }

    @BuildStep
    UnremovableBeanBuildItem redissonClientUnremoveable() {
        return UnremovableBeanBuildItem.beanTypes(RedissonClient.class);
    }

    @BuildStep
    void nativeImage(BuildProducer<ReflectiveClassBuildItem> producer) {
        producer.produce(ReflectiveClassBuildItem.builder(CompositeCacheKey.class).methods(true).build());
    }

}