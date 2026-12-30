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
package org.redisson.cache;

import org.redisson.misc.WrappedLock;

import java.util.*;
import java.util.AbstractMap.SimpleEntry;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 *
 * @author Nikita Koksharov
 *
 * @param <K> key
 * @param <V> value
 */
public abstract class AbstractCacheMap<K, V> implements Cache<K, V> {

    final int size;
    private final WrappedLock admissionLock = new WrappedLock();
    private int pendingLoads;
    final ConcurrentMap<K, CachedValue<K, V>> map = new ConcurrentHashMap<>();
    private final long timeToLiveInMillis;
    private final long maxIdleInMillis;
    private Consumer<CachedValue<K, V>> removalListener;

    /**
     * the least expire time of entry in the map
     */
    private final AtomicLong leastExpireTime =  new AtomicLong(0L);

    public AbstractCacheMap(int size, long timeToLiveInMillis, long maxIdleInMillis) {
        if (size < 0) {
            throw new IllegalArgumentException("Size can't be " + size);
        }
        this.size = size;
        this.maxIdleInMillis = maxIdleInMillis;
        this.timeToLiveInMillis = timeToLiveInMillis;
    }

    protected void onValueRead(CachedValue<K, V> value) {

    }

    protected void onValueRemove(CachedValue<K, V> value) {
        if (removalListener != null) {
            removalListener.accept(value);
        }
    }

    public final void removalListener(Consumer<CachedValue<K, V>> removalListener) {
        this.removalListener = removalListener;
    }

    /*
     * (non-Javadoc)
     * @see java.util.Map#size()
     */
    @Override
    public int size() {
        return map.size();
    }

    /*
     * (non-Javadoc)
     * @see java.util.Map#isEmpty()
     */
    @Override
    public boolean isEmpty() {
        return map.isEmpty();
    }

    /*
     * (non-Javadoc)
     * @see java.util.Map#containsKey(java.lang.Object)
     */
    @Override
    public boolean containsKey(Object key) {
        if (key == null) {
            throw new NullPointerException();
        }

        CachedValue<K, V> entry = map.get(key);
        if (entry == null) {
            return false;
        }
        if (isValueExpired(entry)) {
            if (map.remove(key, entry)) {
                onValueRemove(entry);
                return false;
            }
            return containsKey(key);
        }
        return true;
    }

    private boolean isValueExpired(CachedValue<K, V> entry) {
        if (entry.isExpired()) {
            return true;
        }
        if (entry.getValue() instanceof ExpirableValue) {
            if (((ExpirableValue) entry.getValue()).isExpired()) {
                return true;
            }
        }
        return false;
    }

    /*
     * (non-Javadoc)
     * @see java.util.Map#containsValue(java.lang.Object)
     */
    @Override
    public boolean containsValue(Object value) {
        if (value == null) {
            throw new NullPointerException();
        }

        for (Map.Entry<K, CachedValue<K, V>> entry : map.entrySet()) {
            CachedValue<K, V> cachedValue = entry.getValue();
            if (cachedValue.getValue().equals(value)) {
                if (isValueExpired(cachedValue)) {
                    if (map.remove(cachedValue.getKey(), cachedValue)) {
                        onValueRemove(cachedValue);
                    }
                } else {
                    readValue(cachedValue);
                    return true;
                }
            }
        }
        return false;
    }

    /*
     * (non-Javadoc)
     * @see java.util.Map#get(java.lang.Object)
     */
    @Override
    public V get(Object key) {
        if (key == null) {
            throw new NullPointerException();
        }

        CachedValue<K, V> entry = map.get(key);
        if (entry == null) {
            return null;
        }
        if (isValueExpired(entry)) {
            if (map.remove(key, entry)) {
                onValueRemove(entry);
                return null;
            }
            return get(key);
        }
        return readValue(entry);
    }

    protected V readValue(CachedValue<K, V> entry) {
        onValueRead(entry);
        return (V) entry.getValue();
    }

    /*
     * (non-Javadoc)
     * @see java.util.Map#put(java.lang.Object, java.lang.Object)
     */
    @Override
    public V put(K key, V value) {
        return put(key, value, timeToLiveInMillis, TimeUnit.MILLISECONDS, maxIdleInMillis, TimeUnit.MILLISECONDS);
    }

    private V put(K key, V value, long ttl, TimeUnit ttlUnit, long maxIdleTime, TimeUnit maxIdleUnit) {
        CachedValue<K, V> entry = create(key, value, ttlUnit.toMillis(ttl), maxIdleUnit.toMillis(maxIdleTime));
        makeRoom(key);

        AtomicReference<CachedValue<K, V>> replaced = new AtomicReference<>();
        map.compute(key, (k, current) -> {
            replaced.set(current);
            onValueCreate(entry);
            return entry;
        });
        CachedValue<K, V> prevCachedValue = replaced.get();
        if (prevCachedValue != null) {
            onValueRemove(prevCachedValue);
            if (!isValueExpired(prevCachedValue)) {
                return (V) prevCachedValue.getValue();
            }
        }
        return null;
    }

    protected CachedValue<K, V> create(K key, V value, long ttl, long maxIdleTime) {
        return new StdCachedValue<K, V>(key, value, ttl, maxIdleTime);
    }

    protected void onValueCreate(CachedValue<K, V> entry) {
    }

    protected boolean removeExpiredEntries() {
        if (timeToLiveInMillis == 0 && maxIdleInMillis == 0) {
            return false;
        }
        if (this.leastExpireTime.get() > System.currentTimeMillis()) {
            return false;
        }
        long newLeastExpireTime = Long.MAX_VALUE;
        boolean removed = false;
        // TODO optimize
        for (CachedValue<K, V> value : map.values()) {
            if (isValueExpired(value)) {
                if (map.remove(value.getKey(), value)) {
                    onValueRemove(value);
                    removed = true;
                }
            } else {
                newLeastExpireTime = Math.min(newLeastExpireTime, value.getExpireTime());
            }
        }
        updateLeastExpireTime(newLeastExpireTime);
        return removed;
    }
    private void updateLeastExpireTime(long newLeastExpireTime) {
       for (;;){
           long currentLeastExpireTime = leastExpireTime.get();
           if (newLeastExpireTime <= currentLeastExpireTime) {
               break;
           }
           if (leastExpireTime.compareAndSet(currentLeastExpireTime, newLeastExpireTime)) {
               break;
           }

       }
    }

    protected abstract void onMapFull();

    private void makeRoom(K key) {
        if (!isFull(key)) {
            return;
        }
        if (removeExpiredEntries()) {
            return;
        }

        int sizeBefore;
        do {
            sizeBefore = map.size();
            onMapFull();
        } while (map.size() < sizeBefore && map.size() >= size);
    }

    protected boolean isFull(K key) {
        if (size == 0) {
            return false;
        }
        if (map.size() >= size) {
            return !map.containsKey(key);
        }
        return false;
    }

    /*
     * (non-Javadoc)
     * @see java.util.Map#remove(java.lang.Object)
     */
    @Override
    public V remove(Object key) {
        CachedValue<K, V> entry = map.remove(key);
        if (entry != null) {
            onValueRemove(entry);
            if (!isValueExpired(entry)) {
                return (V) entry.getValue();
            }
        }
        return null;
    }

    /*
     * (non-Javadoc)
     * @see java.util.Map#putAll(java.util.Map)
     */
    @Override
    public void putAll(Map<? extends K, ? extends V> m) {
        removeExpiredEntries();
        for (Map.Entry<? extends K, ? extends V> entry : m.entrySet()) {
            put(entry.getKey(), entry.getValue());
        }
    }

    /*
     * (non-Javadoc)
     * @see java.util.Map#clear()
     */
    @Override
    public void clear() {
        map.clear();
    }

    /*
     * (non-Javadoc)
     * @see java.util.Map#keySet()
     */
    @Override
    public Set<K> keySet() {
        removeExpiredEntries();
        return new KeySet();
    }

    /*
     * (non-Javadoc)
     * @see java.util.Map#values()
     */
    @Override
    public Collection<V> values() {
        removeExpiredEntries();
        return new Values();
    }

    /*
     * (non-Javadoc)
     * @see java.util.Map#entrySet()
     */
    @Override
    public Set<Map.Entry<K, V>> entrySet() {
        removeExpiredEntries();
        return new EntrySet();
    }

    abstract class MapIterator<M> implements Iterator<M> {

        private final Iterator<Map.Entry<K, CachedValue<K, V>>> keyIterator = map.entrySet().iterator();

        Map.Entry<K, CachedValue<K, V>> mapEntry;

        private Map.Entry<K, CachedValue<K, V>> lastReturned;

        final Map.Entry<K, CachedValue<K, V>> nextEntry() {
            // hasNext() is what advances the cursor, so call it when next() is used alone
            if (mapEntry == null && !hasNext()) {
                throw new NoSuchElementException();
            }
            lastReturned = mapEntry;
            mapEntry = null;
            return lastReturned;
        }

        @Override
        public void remove() {
            if (lastReturned == null) {
                throw new IllegalStateException();
            }
            CachedValue<K, V> value = lastReturned.getValue();
            if (map.remove(lastReturned.getKey(), value)) {
                onValueRemove(value);
            }
            lastReturned = null;
        }

        @Override
        public boolean hasNext() {
            if (mapEntry != null) {
                return true;
            }
            mapEntry = null;
            while (keyIterator.hasNext()) {
                Map.Entry<K, CachedValue<K, V>> entry = keyIterator.next();
                if (isValueExpired(entry.getValue())) {
                    continue;
                }
                mapEntry = entry;
                break;
            }
            return mapEntry != null;
        }

        public CachedValue<K, V> cursorValue() {
            if (mapEntry == null) {
                throw new IllegalStateException();
            }
            return mapEntry.getValue();
        }
    }

    final class KeySet extends AbstractSet<K> {

        @Override
        public Iterator<K> iterator() {
            return new MapIterator<K>() {
                @Override
                public K next() {
                    return nextEntry().getKey();
                }
            };
        }

        @Override
        public boolean contains(Object o) {
            return AbstractCacheMap.this.containsKey(o);
        }

        @Override
        public boolean remove(Object o) {
            return AbstractCacheMap.this.remove(o) != null;
        }

        @Override
        public int size() {
            return AbstractCacheMap.this.size();
        }

        @Override
        public void clear() {
            AbstractCacheMap.this.clear();
        }

    }

    final class Values extends AbstractCollection<V> {

        @Override
        public Iterator<V> iterator() {
            return new MapIterator<V>() {
                @Override
                public V next() {
                    return readValue(nextEntry().getValue());
                }
            };
        }

        @Override
        public boolean contains(Object o) {
            return AbstractCacheMap.this.containsValue(o);
        }

        @Override
        public int size() {
            return AbstractCacheMap.this.size();
        }

        @Override
        public void clear() {
            AbstractCacheMap.this.clear();
        }

    }

    final class EntrySet extends AbstractSet<Map.Entry<K, V>> {

        public Iterator<Map.Entry<K, V>> iterator() {
            return new MapIterator<Map.Entry<K, V>>() {
                @Override
                public Map.Entry<K, V> next() {
                    Map.Entry<K, CachedValue<K, V>> entry = nextEntry();
                    return new SimpleEntry<K, V>(entry.getKey(), readValue(entry.getValue()));
                }
            };
        }

        public boolean contains(Object o) {
            if (!(o instanceof Map.Entry))
                return false;
            Map.Entry<?, ?> e = (Map.Entry<?, ?>) o;
            V value = get(e.getKey());
            return value != null && value.equals(e.getValue());
        }

        public boolean remove(Object o) {
            if (o instanceof Map.Entry) {
                Map.Entry<?, ?> e = (Map.Entry<?, ?>) o;
                return AbstractCacheMap.this.remove(e.getKey(), e.getValue());
            }
            return false;
        }

        public int size() {
            return AbstractCacheMap.this.size();
        }

        public void clear() {
            AbstractCacheMap.this.clear();
        }

    }

    @Override
    public V putIfAbsent(K key, V value) {
        CachedValue<K, V> entry = create(key, value, timeToLiveInMillis, maxIdleInMillis);
        CachedValue<K, V> mapped = computeEntryIfAbsent(key, k -> entry);
        if (mapped != entry) {
            return mapped.getValue();
        }
        return null;
    }

    private CachedValue<K, V> computeEntryIfAbsent(K key, Function<K, CachedValue<K, V>> factory) {
        if (isFull(key)) {
            removeExpiredEntries();
        }
        CachedValue<K, V> current = map.get(key);
        if (current != null && !isValueExpired(current)) {
            return current;
        }

        AtomicBoolean pending = new AtomicBoolean();
        // Recheck under the per-key update in case another thread installed a live entry.
        CachedValue<K, V> loaded = map.compute(key, (k, existing) -> {
            if (existing != null && !isValueExpired(existing)) {
                return existing;
            }

            CachedValue<K, V> entry = factory.apply(k);
            if (existing != null) {
                onValueRemove(existing);
            }
            if (entry != null && existing == null && size > 0) {
                admissionLock.execute(() -> pendingLoads++);
                pending.set(true);
            } else if (entry != null) {
                onValueCreate(entry);
            }
            return entry;
        });
        if (pending.get()) {
            try {
                admit(key, loaded);
            } finally {
                finishLoad();
            }
        }
        return loaded;
    }

    private void admit(K key, CachedValue<K, V> loaded) {
        // Evict outside the map callback, before the new value becomes an LFU candidate.
        try {
            if (map.size() > size) {
                onMapFull();
            }
        } finally {
            map.computeIfPresent(key, (k, entry) -> {
                if (entry == loaded) {
                    onValueCreate(entry);
                }
                return entry;
            });
        }
    }

    private void finishLoad() {
        // Loads that found no eviction candidate can now evict registered entries.
        int current = Integer.MAX_VALUE;
        try {
            while (true) {
                current = reserveEviction(current);
                if (current == 0) {
                    return;
                }
                // Removal may block on an unrelated map bin. Keep it outside the lock.
                onMapFull();
            }
        } finally {
            if (current > 0) {
                // An exception interrupted eviction before the load was released.
                admissionLock.execute(() -> pendingLoads--);
            }
        }
    }

    private int reserveEviction(int previous) {
        return admissionLock.execute(() -> {
            int current = map.size();
            // Leave one eviction per other pending load and stop if no progress was made.
            if (current - size < pendingLoads || current >= previous) {
                pendingLoads--;
                return 0;
            }
            return current;
        });
    }

    @Override
    public boolean remove(Object key, Object value) {
        AtomicBoolean result = new AtomicBoolean();
        map.computeIfPresent((K) key, (k, entry) -> {
            if (entry.getValue().equals(value)
                    && !isValueExpired(entry)) {
                onValueRemove(entry);
                result.set(true);
                return null;
            }
            return entry;
        });
        return result.get();
    }

    @Override
    public boolean replace(K key, V oldValue, V newValue) {
        AtomicBoolean result = new AtomicBoolean();
        map.computeIfPresent(key, (k, entry) -> {
            if (entry.getValue().equals(oldValue)
                    && !isValueExpired(entry)) {
                onValueRemove(entry);
                result.set(true);
                CachedValue<K, V> newEntry = create(key, newValue, timeToLiveInMillis, maxIdleInMillis);
                onValueCreate(newEntry);
                return newEntry;
            }
            return entry;
        });
        return result.get();
    }

    @Override
    public V replace(K key, V value) {
        AtomicReference<V> result = new AtomicReference<>();
        map.computeIfPresent(key, (k, entry) -> {
            if (!isValueExpired(entry)) {
                onValueRemove(entry);
                result.set(entry.getValue());
                CachedValue<K, V> newEntry = create(key, value, timeToLiveInMillis, maxIdleInMillis);
                onValueCreate(newEntry);
                return newEntry;
            }
            return entry;
        });
        return result.get();
    }

    @Override
    public V computeIfAbsent(K key, Function<? super K, ? extends V> mappingFunction) {
        CachedValue<K, V> v = computeEntryIfAbsent(key, k -> {
            V value = mappingFunction.apply(k);
            if (value == null) {
                return null;
            }
            return create(key, value, timeToLiveInMillis, maxIdleInMillis);
        });
        if (v != null) {
            return v.getValue();
        }
        return null;
    }

    @Override
    public V computeIfPresent(K key, BiFunction<? super K, ? super V, ? extends V> remappingFunction) {
        CachedValue<K, V> v = map.computeIfPresent(key, (k, e) -> {
            if (isValueExpired(e)) {
                onValueRemove(e);
                return null;
            }
            V value = remappingFunction.apply(k, e.getValue());
            // every path below drops `e` from the map, so it must always be retired -
            // otherwise it is orphaned in the subclass's eviction bookkeeping
            onValueRemove(e);
            if (value == null) {
                return null;
            }
            CachedValue<K, V> entry = create(key, value, timeToLiveInMillis, maxIdleInMillis);
            onValueCreate(entry);
            return entry;
        });
        if (v != null) {
            return v.getValue();
        }
        return null;
    }

}
