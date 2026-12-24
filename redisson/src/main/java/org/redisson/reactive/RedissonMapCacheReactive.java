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
package org.redisson.reactive;

import org.reactivestreams.Publisher;
import org.redisson.RedissonMap;
import org.redisson.api.RMap;
import reactor.core.publisher.Mono;
import reactor.util.context.ContextView;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Function;

/**
 *
 * @author Nikita Koksharov
 *
 * @param <K> key
 * @param <V> value
 */
public class RedissonMapCacheReactive<K, V> extends RedissonMapReactive<K, V> {

    private final RedissonMap<K, V> cache;
    private final ConcurrentMap<K, Mono<V>> loads = new ConcurrentHashMap<>();

    public RedissonMapCacheReactive(RMap<K, V> map, CommandReactiveExecutor commandExecutor) {
        super(map, commandExecutor);
        this.cache = (RedissonMap<K, V>) map;
    }

    public Mono<V> computeIfAbsentReactive(K key, Function<? super K, ? extends Publisher<? extends V>> mappingFunction) {
        return Mono.fromCompletionStage(() -> cache.getAsync(key))
                .switchIfEmpty(Mono.deferContextual(ctx ->
                        loads.computeIfAbsent(key, k -> load(k, mappingFunction, ctx))));
    }

    private Mono<V> load(K key, Function<? super K, ? extends Publisher<? extends V>> mappingFunction,
                         ContextView context) {
        // Subscriptions on the same thread must not reenter each other's lock.
        return Mono.fromCompletionStage(() -> cache.computeIfAbsentAsync(key, cache.getServiceManager().generateValue(),
                        k -> Mono.<V>from(mappingFunction.apply(k)).contextWrite(context).toFuture()))
                .doOnTerminate(() -> loads.remove(key))
                .cache();
    }

}
