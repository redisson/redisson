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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import org.redisson.*;
import org.redisson.api.*;
import org.redisson.api.LocalCachedMapOptions.ReconnectionStrategy;
import org.redisson.api.LocalCachedMapOptions.SyncStrategy;
import org.redisson.api.listener.*;
import org.redisson.client.codec.ByteArrayCodec;
import org.redisson.client.codec.Codec;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.codec.CompositeCodec;
import org.redisson.command.BatchService;
import org.redisson.command.CommandAsyncExecutor;
import org.redisson.misc.CompletableFutureWrapper;
import org.redisson.misc.Hash;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 
 * @author Nikita Koksharov
 *
 */
public abstract class LocalCacheListener {

    public static final String TOPIC_SUFFIX = "topic";
    public static final String DISABLED_KEYS_SUFFIX = "disabled-keys";
    public static final String DISABLED_ACK_SUFFIX = ":topic";

    private ConcurrentMap<CacheKey, Set<String>> disabledKeys = new ConcurrentHashMap<>();
    private Set<String> cacheDisabled = ConcurrentHashMap.newKeySet();

    private static final Logger log = LoggerFactory.getLogger(LocalCacheListener.class);

    String name;
    CommandAsyncExecutor commandExecutor;
    private Map<CacheKey, ? extends CacheValue> cache;
    private Map<Object, CacheKey> cacheKeyMap;
    private RObject object;
    byte[] instanceId;
    private Codec codec;
    private LocalCachedMapOptions<?, ?> options;
    private final String keyeventPattern;

    private long cacheUpdateLogTime;
    private volatile long lastInvalidate;
    private RTopic invalidationTopic;
    private RPatternTopic patternTopic;
    private Map<Object, Integer> syncListenerIds = new HashMap<>(2);
    private Map<Object, Integer> reconnectionListenerIds = new HashMap<>(2);

    private int expireListenerId;

    private final Map<Integer, LocalCacheInvalidateListener<?, ?>> invalidateListeners = new ConcurrentHashMap<>();

    private final Map<Integer, LocalCacheUpdateListener<?, ?>> updateListeners = new ConcurrentHashMap<>();

    private boolean isSharded;

    public LocalCacheListener(String name, CommandAsyncExecutor commandExecutor,
                              RObject object, Codec codec, LocalCachedMapOptions<?, ?> options, long cacheUpdateLogTime, boolean isSharded) {
        super();
        this.name = name;
        this.commandExecutor = commandExecutor;
        this.object = object;
        this.codec = codec;
        this.options = options;
        this.cacheUpdateLogTime = cacheUpdateLogTime;
        this.isSharded = isSharded;
        this.keyeventPattern = "__keyspace@" + commandExecutor.getServiceManager().getConfig().getDatabase() + "__:" + name;

        instanceId = commandExecutor.getServiceManager().generateIdArray();
    }

    public byte[] getInstanceId() {
        return instanceId;
    }

    public void invalidate(CacheKey key, CacheValue current) {
        if (cache.get(key) != current) {
            return;
        }
        // CacheValue.equals compares only the payload. A same-value put is a new write.
        AtomicBoolean removed = new AtomicBoolean();
        cache.computeIfPresent(key, (k, value) -> {
            if (value != current) {
                return value;
            }
            removed.set(true);
            return null;
        });
        if (removed.get()) {
            if (options.isUseObjectAsCacheKey()) {
                cacheKeyMap.remove(current.getKey(), key);
            }
            notifyInvalidate(current);
        }
    }

    private boolean reconcileLocalWrites() {
        return options.getSyncStrategy() == SyncStrategy.UPDATE
                && options.getStoreMode() == LocalCachedMapOptions.StoreMode.LOCALCACHE_REDIS;
    }

    // A local put or remove may have completed before an earlier publication arrived.
    // Evict conflicting published values rather than replaying a possibly stale write.
    private void invalidateEarlierUpdate(CacheKey key) {
        CacheValue current = cache.get(key);
        if (current != null && current.isFromUpdate()) {
            invalidate(key, current);
        }
    }

    public boolean isDisabled(Object key) {
        return disabledKeys.containsKey(key) || !cacheDisabled.isEmpty();
    }

    public void add(Map<CacheKey, ? extends CacheValue> cache, Map<Object, CacheKey> cacheKeyMap) {
        this.cache = cache;
        this.cacheKeyMap = cacheKeyMap;
        createTopic(name, commandExecutor);

        if (options.getExpirationEventPolicy() == LocalCachedMapOptions.ExpirationEventPolicy.SUBSCRIBE_WITH_KEYEVENT_PATTERN) {
            RPatternTopic topic = new RedissonPatternTopic(StringCodec.INSTANCE, commandExecutor, "__keyevent@*:expired");
            expireListenerId = topic.addListener(String.class, (pattern, channel, msg) -> {
                if (msg.equals(name)) {
                    cache.clear();
                    if (options.isUseObjectAsCacheKey()) {
                        cacheKeyMap.clear();
                    }
                }
            });
        } else if (options.getExpirationEventPolicy() == LocalCachedMapOptions.ExpirationEventPolicy.SUBSCRIBE_WITH_KEYSPACE_CHANNEL) {
            RTopic topic = new RedissonTopic(StringCodec.INSTANCE, commandExecutor, keyeventPattern);
            expireListenerId = topic.addListener(String.class, (channel, msg) -> {
                if (msg.equals("expired")) {
                    cache.clear();
                    if (options.isUseObjectAsCacheKey()) {
                        cacheKeyMap.clear();
                    }
                }
            });
        }

        // Even with NONE, an UPDATE writer must stop waiting for publications lost during a disconnect.
        if (options.getReconnectionStrategy() != ReconnectionStrategy.NONE || reconcileLocalWrites()) {
            addReconnectionListener();
        }

        if (options.getSyncStrategy() != SyncStrategy.NONE) {
            addMessageListener();

            if (commandExecutor instanceof BatchService) {
                return;
            }

            String disabledCachesName = RedissonObject.suffixName(name, RedissonLocalCachedMap.DISABLED_CACHES_SUFFIX);
            CompositeCodec localCacheCodec = new CompositeCodec(LocalCachedMessageCodec.INSTANCE, StringCodec.INSTANCE, StringCodec.INSTANCE);
            RSetCache<LocalCachedMapDisabledKey> setCache = new RedissonSetCache<>(LocalCachedMessageCodec.INSTANCE, null, commandExecutor, disabledCachesName, null);
            for (LocalCachedMapDisabledKey key : setCache.readAll()) {
                disableCache(key.getRequestId(), key.getTimeout());
            }

            String disabledKeysName = RedissonObject.suffixName(name, DISABLED_KEYS_SUFFIX);
            RListMultimapCache<LocalCachedMapDisabledKey, String> multimap =
                    new RedissonListMultimapCache<>(null, localCacheCodec, commandExecutor, disabledKeysName);

            for (LocalCachedMapDisabledKey key : multimap.readAllKeySet()) {
                Set<CacheKey> keysToDisable = new HashSet<>();
                for (String hash : multimap.getAll(key)) {
                    CacheKey cacheKey = new CacheKey(ByteBufUtil.decodeHexDump(hash));
                    keysToDisable.add(cacheKey);
                }

                disableKeys(key.getRequestId(), keysToDisable, key.getTimeout());
            }
        }
    }
    
    void createTopic(String name, CommandAsyncExecutor commandExecutor) {
        if (isSharded) {
            invalidationTopic = RedissonShardedTopic.createRaw(LocalCachedMessageCodec.INSTANCE, commandExecutor, getInvalidationTopicName());
            if (options.isUseTopicPattern()) {
                patternTopic = new RedissonPatternTopic(LocalCachedMessageCodec.INSTANCE, commandExecutor, "*:topic");
            }
        } else if (options.isUseTopicPattern()) {
            patternTopic = new RedissonPatternTopic(LocalCachedMessageCodec.INSTANCE, commandExecutor, "*:topic");
        } else {
            invalidationTopic = RedissonTopic.createRaw(LocalCachedMessageCodec.INSTANCE, commandExecutor, getInvalidationTopicName());
        }
    }
    
    void addMessageListener() {
        if (patternTopic != null) {
            syncListenerIds.put(patternTopic, patternTopic.addListener(Object.class,
                    (pattern, channel, msg) -> {
                        if (!getInvalidationTopicName().equals(channel.toString())) {
                            return;
                        }
                        LocalCacheListener.this.onMessage(msg);
                    }));
        }
        if (invalidationTopic != null) {
            syncListenerIds.put(invalidationTopic, invalidationTopic.addListener(Object.class,
                    (channel, msg) -> LocalCacheListener.this.onMessage(msg)));
        }
    }
    
    void addReconnectionListener() {
        if (patternTopic != null) {
            reconnectionListenerIds.put(patternTopic, patternTopic.addListener(new PatternStatusListener() {
                @Override
                public void onPSubscribe(String pattern) {
                    LocalCacheListener.this.onSubscribe();
                }
                
                @Override
                public void onPUnsubscribe(String pattern) {
                    // skip
                }
            }));
        }
        if (invalidationTopic != null) {
            reconnectionListenerIds.put(invalidationTopic, invalidationTopic.addListener(new BaseStatusListener() {
                @Override
                public void onSubscribe(String channel) {
                    LocalCacheListener.this.onSubscribe();
                }
            }));
        }
    }

    final void onMessage(Object msg) {
        if (msg instanceof LocalCachedMapDisable) {
            LocalCachedMapDisable m = (LocalCachedMapDisable) msg;
            String requestId = m.getRequestId();
            Set<CacheKey> keysToDisable = new HashSet<>();
            for (byte[] keyHash : ((LocalCachedMapDisable) msg).getKeyHashes()) {
                CacheKey key = new CacheKey(keyHash);
                keysToDisable.add(key);
            }

            disableKeys(requestId, keysToDisable, m.getTimeout());
            if (m.isDisableCache()) {
                disableCache(requestId, m.getTimeout());
            }

            RedissonTopic topic = RedissonTopic.createRaw(LocalCachedMessageCodec.INSTANCE,
                    commandExecutor, RedissonObject.suffixName(name, requestId + DISABLED_ACK_SUFFIX));
            topic.publishAsync(new LocalCachedMapDisableAck());
        }

        if (msg instanceof LocalCachedMapEnable) {
            LocalCachedMapEnable m = (LocalCachedMapEnable) msg;
            for (byte[] keyHash : m.getKeyHashes()) {
                CacheKey key = new CacheKey(keyHash);
                disabledKeys.compute(key, (k, v) -> {
                    if (v == null) {
                        return null;
                    }
                    v.remove(m.getRequestId());
                    if (v.isEmpty()) {
                        return null;
                    }
                    return v;
                });
            }

            if (m.isEnableCache()) {
                cacheDisabled.remove(m.getRequestId());
            }
        }

        if (msg instanceof LocalCachedMapClear) {
            LocalCachedMapClear clearMsg = (LocalCachedMapClear) msg;
            if (!Arrays.equals(clearMsg.getExcludedId(), instanceId)) {
                cache.clear();
                if (options.isUseObjectAsCacheKey()) {
                    cacheKeyMap.clear();
                }
                if (clearMsg.isReleaseSemaphore()) {
                    RSemaphore semaphore = getClearSemaphore(clearMsg.getRequestId());
                    semaphore.releaseIfExistsAsync(1);
                }
            } else if (reconcileLocalWrites()) {
                // Publications preceding our delete may have repopulated the cache.
                cache.forEach((key, value) -> {
                    if (value.isFromUpdate()) {
                        invalidate(key, value);
                    }
                });
            }
        }

        if (msg instanceof LocalCachedMapInvalidate) {
            LocalCachedMapInvalidate invalidateMsg = (LocalCachedMapInvalidate) msg;
            boolean own = Arrays.equals(invalidateMsg.getExcludedId(), instanceId);
            if (!own || reconcileLocalWrites()) {
                for (byte[] keyHash : invalidateMsg.getKeyHashes()) {
                    CacheKey key = new CacheKey(keyHash);
                    if (own) {
                        invalidateEarlierUpdate(key);
                        continue;
                    }
                    CacheValue value = cache.remove(key);
                    if (value == null) {
                        continue;
                    }
                    if (options.isUseObjectAsCacheKey()) {
                        cacheKeyMap.remove(value.getKey());
                    }
                    notifyInvalidate(value);
                }
            }
        }

        if (msg instanceof LocalCachedMapUpdate) {
            LocalCachedMapUpdate updateMsg = (LocalCachedMapUpdate) msg;

            boolean own = Arrays.equals(updateMsg.getExcludedId(), instanceId);
            if (!own || reconcileLocalWrites()) {
                for (LocalCachedMapUpdate.Entry entry : updateMsg.getEntries()) {
                    ByteBuf keyBuf = Unpooled.wrappedBuffer(entry.getKey());
                    ByteBuf valueBuf = Unpooled.wrappedBuffer(entry.getValue());
                    try {
                        if (own) {
                            invalidateEarlierUpdate(new CacheKey(Hash.hash128toArray(keyBuf)));
                            continue;
                        }
                        CacheValue value = updateCache(keyBuf, valueBuf, updateMsg.getExcludedId());
                        if (value != null) {
                            notifyUpdate(value);
                        }
                    } catch (IOException e) {
                        log.error("Can't decode map entry", e);
                    } finally {
                        keyBuf.release();
                        valueBuf.release();
                    }
                }
            }
        }

        if (options.getReconnectionStrategy() == ReconnectionStrategy.LOAD) {
            lastInvalidate = System.currentTimeMillis();
        }
    }

    protected void onSubscribe() {
        if (options.getReconnectionStrategy() == ReconnectionStrategy.CLEAR) {
            cache.clear();
            if (options.isUseObjectAsCacheKey()) {
                cacheKeyMap.clear();
            }
        }
        if (options.getReconnectionStrategy() == ReconnectionStrategy.LOAD
                // check if instance has already been used
                && lastInvalidate > 0) {

            loadAfterReconnection();
        }
    }

    public void notifyUpdate(CacheValue value) {
        for (LocalCacheUpdateListener listener : updateListeners.values()) {
            listener.onUpdate(value.getKey(), value.getValue());
        }
    }

    public void notifyInvalidate(CacheValue value) {
        for (LocalCacheInvalidateListener listener : invalidateListeners.values()) {
            listener.onInvalidate(value.getKey(), value.getValue());
        }
    }

    public RFuture<Void> clearLocalCacheAsync() {
        cache.clear();
        if (options.isUseObjectAsCacheKey()) {
            cacheKeyMap.clear();
        }
        if (syncListenerIds.isEmpty()) {
            return CompletableFutureWrapper.completedNull();
        }

        byte[] id = commandExecutor.getServiceManager().generateIdArray();
        RSemaphore semaphore = getClearSemaphore(id);
        CompletionStage<Void> f = semaphore.trySetPermitsAsync(0, Duration.ofSeconds(60))
                .thenCompose(r -> publishAsync(id))
                .thenCompose(res -> {
                    if (res == 0) {
                        return semaphore.deleteAsync()
                                        .thenApply(r -> null);
                    }

                    return semaphore.tryAcquireAsync(res.intValue() - 1, 40, TimeUnit.SECONDS)
                                    .thenCompose(r -> semaphore.deleteAsync()
                                                               .thenApply(re -> null));
                });
        return new CompletableFutureWrapper<>(f);
    }

    RFuture<Long> publishAsync(byte[] id) {
        return publishAsync(new LocalCachedMapClear(instanceId, id, true));
    }

    public RFuture<Long> publishAsync(Object msg) {
        return invalidationTopic.publishAsync(msg);
    }

    public String getPublishCommand() {
        if (isSharded && !options.isUseTopicPattern()) {
            return RedisCommands.SPUBLISH.getName();
        }
        return RedisCommands.PUBLISH.getName();
    }

    public String getInvalidationTopicName() {
        return RedissonObject.suffixName(name, TOPIC_SUFFIX);
    }

    protected CacheValue updateCache(ByteBuf keyBuf, ByteBuf valueBuf, byte[] id) throws IOException {
        return updateCache(keyBuf, valueBuf);
    }

    protected abstract CacheValue updateCache(ByteBuf keyBuf, ByteBuf valueBuf) throws IOException;

    private void disableCache(final String requestId, long timeout) {
        cacheDisabled.add(requestId);

        cache.clear();
        if (options.isUseObjectAsCacheKey()) {
            cacheKeyMap.clear();
        }

        commandExecutor.getServiceManager().newTimeout(t -> {
            cacheDisabled.remove(requestId);
        }, timeout, TimeUnit.MILLISECONDS);
    }

    private void disableKeys(final String requestId, final Set<CacheKey> keys, long timeout) {
        for (CacheKey key : keys) {
            disabledKeys.compute(key, (k, v) -> {
                if (v == null) {
                    v = new HashSet<>();
                }
                v.add(requestId);
                return v;
            });
            CacheValue cacheValue = cache.remove(key);
            if (options.isUseObjectAsCacheKey() && cacheValue != null) {
                cacheKeyMap.remove(cacheValue.getKey());
            }
        }

        commandExecutor.getServiceManager().newTimeout(t -> {
            for (CacheKey cacheKey : keys) {
                disabledKeys.compute(cacheKey, (k, v) -> {
                    if (v == null) {
                        return null;
                    }
                    v.remove(requestId);
                    if (v.isEmpty()) {
                        return null;
                    }
                    return v;
                });
            }
        }, timeout, TimeUnit.MILLISECONDS);
    }

    public void remove() {
        removeAsync();

        if (options.getExpirationEventPolicy() == LocalCachedMapOptions.ExpirationEventPolicy.SUBSCRIBE_WITH_KEYEVENT_PATTERN) {
            RPatternTopic topic = new RedissonPatternTopic(StringCodec.INSTANCE, commandExecutor, "__keyevent@*:expired");
            topic.removeListenerAsync(expireListenerId);
        } else if (options.getExpirationEventPolicy() == LocalCachedMapOptions.ExpirationEventPolicy.SUBSCRIBE_WITH_KEYSPACE_CHANNEL) {
            RTopic topic = new RedissonTopic(StringCodec.INSTANCE, commandExecutor, keyeventPattern);
            topic.removeListenerAsync(expireListenerId);
        }
    }

    void removeAsync() {
        List<Integer> ids = getIds(patternTopic);
        if (!ids.isEmpty()) {
            patternTopic.removeListenerAsync(ids.toArray(new Integer[0]));
        }
        ids = getIds(invalidationTopic);
        if (!ids.isEmpty()) {
            invalidationTopic.removeListenerAsync(ids.toArray(new Integer[0]));
        }
    }
    
    private List<Integer> getIds(Object topic) {
        if (topic == null) {
            return Collections.emptyList();
        }
        List<Integer> ids = new ArrayList<>(2);
        if (syncListenerIds.containsKey(topic)) {
            ids.add(syncListenerIds.get(topic));
        }
        if (reconnectionListenerIds.containsKey(topic)) {
            ids.add(reconnectionListenerIds.get(topic));
        }
        return ids;
    }

    public String getUpdatesLogName() {
        return RedissonObject.prefixName("redisson__cache_updates_log", name);
    }

    private void loadAfterReconnection() {
        if (System.currentTimeMillis() - lastInvalidate > cacheUpdateLogTime) {
            cache.clear();
            if (options.isUseObjectAsCacheKey()) {
                cacheKeyMap.clear();
            }
            return;
        }

        object.isExistsAsync().whenComplete((res, e) -> {
            if (e != null) {
                log.error("Can't check existence", e);
                return;
            }

            if (!res) {
                cache.clear();
                if (options.isUseObjectAsCacheKey()) {
                    cacheKeyMap.clear();
                }
                return;
            }

            RScoredSortedSet<byte[]> logs = new RedissonScoredSortedSet<>(ByteArrayCodec.INSTANCE, commandExecutor, getUpdatesLogName(), null);
            logs.valueRangeAsync(lastInvalidate, true, Double.POSITIVE_INFINITY, true)
                    .whenComplete((r, ex) -> {
                        if (ex != null) {
                            log.error("Can't load update log", ex);
                            return;
                        }

                        for (byte[] entry : r) {
                            byte[] keyHash = Arrays.copyOf(entry, 16);
                            CacheKey key = new CacheKey(keyHash);
                            CacheValue cacheValue = cache.remove(key);
                            if (options.isUseObjectAsCacheKey() && cacheValue != null) {
                                cacheKeyMap.remove(cacheValue.getKey());
                            }
                        }
                    });
        });
    }

    private RSemaphore getClearSemaphore(byte[] requestId) {
        String id = ByteBufUtil.hexDump(requestId);
        return new RedissonSemaphore(commandExecutor, name + ":clear:" + id);
    }

    public <K, V> int addListener(LocalCacheInvalidateListener<K, V> listener) {
        int listenerId = System.identityHashCode(listener);
        invalidateListeners.put(listenerId, listener);
        return listenerId;
    }

    public <K, V> int addListener(LocalCacheUpdateListener<K, V> listener) {
        int listenerId = System.identityHashCode(listener);
        updateListeners.put(listenerId, listener);
        return listenerId;
    }

    public void removeListener(int listenerId) {
        updateListeners.remove(listenerId);
        invalidateListeners.remove(listenerId);
    }

}
