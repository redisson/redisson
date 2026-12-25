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
package org.redisson.api.options;

import java.time.Duration;

/**
 * {@link org.redisson.api.RMapCache} instance options.
 *
 * @author Nikita Koksharov
 *
 * @param <K> type of key
 * @param <V> type of value
 */
public interface MapCacheOptions<K, V> extends ExMapOptions<MapCacheOptions<K, V>, K, V> {

    /**
     * Creates options with the name of object instance
     *
     * @param name of object instance
     * @return options instance
     */
    static <K, V> MapCacheOptions<K, V> name(String name) {
        return new MapCacheParams<>(name);
    }

    /**
     * Sets the time to live for entries loaded by a {@link org.redisson.api.map.MapLoader}
     * or {@link org.redisson.api.map.MapLoaderAsync}, including bulk loads.
     * Does not affect explicit writes. Defaults to {@link Duration#ZERO} (no expiration).
     *
     * @param ttl zero or a duration of at least one millisecond
     * @return MapCacheOptions instance
     */
    MapCacheOptions<K, V> loaderTimeToLive(Duration ttl);

    /**
     * Removes eviction task from memory if map is empty
     * upon entries eviction process completion.
     *
     * @return MapCacheOptions instance
     */
    MapCacheOptions<K, V> removeEmptyEvictionTask();


}
