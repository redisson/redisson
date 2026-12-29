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
package org.redisson;

import io.netty.util.Timeout;
import org.redisson.api.RFuture;
import org.redisson.api.RReliableTopic;
import org.redisson.api.RStream;
import org.redisson.api.stream.StreamMessageId;
import org.redisson.api.listener.MessageListener;
import org.redisson.api.stream.StreamReadGroupArgs;
import org.redisson.client.codec.Codec;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.codec.CompositeCodec;
import org.redisson.command.CommandAsyncExecutor;
import org.redisson.misc.CompletableFutureWrapper;
import org.redisson.misc.WrappedLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 *
 * @author Nikita Koksharov
 *
 */
public final class RedissonReliableTopic extends RedissonExpirable implements RReliableTopic {

    private static final Logger log = LoggerFactory.getLogger(RedissonReliableTopic.class);

    private static class Entry {

        private final Class<?> type;
        private final MessageListener<?> listener;

        Entry(Class<?> type, MessageListener<?> listener) {
            this.type = type;
            this.listener = listener;
        }

        public Class<?> getType() {
            return type;
        }

        public MessageListener<?> getListener() {
            return listener;
        }
    }

    private final Map<String, Entry> listeners = new ConcurrentHashMap<>();
    private final WrappedLock lock = new WrappedLock();
    private CompletionStage<String> registration;
    private volatile RFuture<Map<StreamMessageId, Map<String, Object>>> readFuture;
    private volatile Timeout timeoutTask;
    private final RStream<String, Object> stream;
    private final AtomicBoolean subscribed = new AtomicBoolean();
    private final AtomicLong subscriptionEpoch = new AtomicLong();
    private final String timeoutName;

    RedissonReliableTopic(Codec codec, CommandAsyncExecutor commandExecutor, String name) {
        super(codec, commandExecutor, name);
        stream = new RedissonStream<>(new CompositeCodec(StringCodec.INSTANCE, codec), commandExecutor, name);
        this.timeoutName = getTimeout(getRawName());
    }

    RedissonReliableTopic(CommandAsyncExecutor commandExecutor, String name) {
        this(commandExecutor.getServiceManager().getCfg().getCodec(), commandExecutor, name);
    }

    private String getTimeout(String name) {
        return suffixName(name, "timeout");
    }

    @Override
    public long publish(Object message) {
        return get(publishAsync(message));
    }

    @Override
    public <M> String addListener(Class<M> type, MessageListener<M> listener) {
        return get(addListenerAsync(type, listener));
    }

    @Override
    public void removeListener(String... listenerIds) {
        get(removeListenerAsync(listenerIds));
    }

    @Override
    public void removeAllListeners() {
        get(removeAllListenersAsync());
    }

    public RFuture<Void> removeAllListenersAsync() {
        return lock.execute(() -> {
            listeners.clear();
            return removeSubscriber(false);
        });
    }

    @Override
    public long size() {
        return get(sizeAsync());
    }

    public RFuture<Long> sizeAsync() {
        return stream.sizeAsync();
    }

    @Override
    public int countListeners() {
        return listeners.size();
    }

    @Override
    public RFuture<Long> publishAsync(Object message) {
        return commandExecutor.evalWriteAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.EVAL_LONG,
                "redis.call('xadd', KEYS[1], '*', 'm', ARGV[1]); "
                    + "local v = redis.call('xinfo', 'groups', KEYS[1]); "
                    + "return #v;",
                Arrays.asList(getRawName()),
                encode(message));
    }

    @Override
    public <M> RFuture<String> addListenerAsync(Class<M> type, MessageListener<M> listener) {
        String id = getServiceManager().generateId();
        Entry entry = new Entry(type, listener);
        CompletionStage<String> result = lock.execute(() -> {
            if (subscribed.get()) {
                listeners.put(id, entry);
            } else {
                registration = subscribe(id, entry);
            }
            return registration.thenApply(group -> id);
        });
        result.whenComplete((r, e) -> {
            if (e instanceof CancellationException) {
                removeListeners(true, id);
            }
        });
        return new CompletableFutureWrapper<>(result);
    }

    private CompletionStage<String> subscribe(String listenerId, Entry entry) {
        String subscriberId = getServiceManager().generateId();
        RFuture<Void> addFuture = commandExecutor.evalWriteNoRetryAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.EVAL_VOID,
                "redis.call('zadd', KEYS[2], ARGV[3], ARGV[2]); "
                + "local result = redis.pcall(ARGV[4], 'create', KEYS[1], ARGV[2], ARGV[1], 'MKSTREAM'); "
                + "if result.err then "
                    + "redis.call('zrem', KEYS[2], ARGV[2]); "
                    + "return result; "
                + "end;",
                Arrays.asList(getRawName(), timeoutName),
                StreamMessageId.ALL, subscriberId, System.currentTimeMillis() + getServiceManager().getCfg().getReliableTopicWatchdogTimeout(),
                getServiceManager().getCommandMapper().map("xgroup"));

        listeners.put(listenerId, entry);
        long epoch = subscriptionEpoch.incrementAndGet();
        subscribed.set(true);
        return addFuture.thenApply(r -> {
            if (subscribed.get() && subscriptionEpoch.get() == epoch) {
                renewExpiration(subscriberId, epoch);
                poll(subscriberId, epoch);
            }
            return subscriberId;
        }).whenComplete((r, e) -> {
            if (e == null) {
                return;
            }
            lock.execute(() -> {
                if (subscriptionEpoch.get() == epoch) {
                    subscribed.set(false);
                    listeners.clear();
                }
            });
            cleanupRegistration(subscriberId);
        });
    }

    private void poll(String id, long subscriptionEpoch) {
        if (!subscribed.get() || this.subscriptionEpoch.get() != subscriptionEpoch) {
            return;
        }
        RFuture<Map<StreamMessageId, Map<String, Object>>> f = stream.pendingRangeAsync(id, StreamMessageId.MIN, StreamMessageId.MAX, 100);
        CompletionStage<Map<StreamMessageId, Map<String, Object>>> ff = f.thenCompose(r -> {
            if (!subscribed.get() || this.subscriptionEpoch.get() != subscriptionEpoch) {
                return CompletableFuture.completedFuture(r);
            }

            if (r.isEmpty()) {
                readFuture = stream.readGroupAsync(id, "consumer",
                                        StreamReadGroupArgs.neverDelivered().timeout(Duration.ofSeconds(0)));
                return readFuture;
            }
            return CompletableFuture.completedFuture(r);
        });

        ff.whenComplete((res, ex) -> {
            if (!subscribed.get() || this.subscriptionEpoch.get() != subscriptionEpoch) {
                return;
            }
            if (ex != null) {
                if (getServiceManager().isShuttingDown(ex)) {
                    return;
                }

                if (ex.getCause() != null
                        && ex.getCause().getMessage().contains("NOGROUP")) {
                    return;
                }

                log.error("Unable to poll a new element. Subscriber id: {}", id, ex.getCause());

                getServiceManager().newTimeout(task -> {
                    if (getServiceManager().isShuttingDown()) {
                        return;
                    }

                    poll(id, subscriptionEpoch);
                }, 1, TimeUnit.SECONDS);
                return;
            }

            CompletableFuture<Void> done = CompletableFuture.completedFuture(null);
            if (!listeners.isEmpty()) {
                done = CompletableFuture.runAsync(() -> {
                    for (Map.Entry<StreamMessageId, Map<String, Object>> entry : res.entrySet()) {
                        Object m = entry.getValue().get("m");
                        boolean matched = false;
                        for (Entry e : listeners.values()) {
                            if (e.getType().isInstance(m)) {
                                matched = true;
                                ((MessageListener<Object>) e.getListener()).onMessage(getRawName(), m);
                                ack(id, entry.getKey(), subscriptionEpoch);
                            }
                        }
                        if (!matched) {
                            ack(id, entry.getKey(), subscriptionEpoch);
                        }
                    }
                }, getServiceManager().getExecutor());
            }

            done.whenComplete((r, listenerException) -> {
                if (!subscribed.get() || this.subscriptionEpoch.get() != subscriptionEpoch) {
                    return;
                }
                if (listenerException != null) {
                    if (getServiceManager().isShuttingDown(listenerException)) {
                        return;
                    }

                    log.error("Unable to process a message. Subscriber id: {}", id, listenerException);

                    getServiceManager().newTimeout(task -> {
                        if (getServiceManager().isShuttingDown()) {
                            return;
                        }

                        poll(id, subscriptionEpoch);
                    }, 1, TimeUnit.SECONDS);
                    return;
                }

                long time = System.currentTimeMillis();
                RFuture<Boolean> updateFuture = commandExecutor.evalWriteAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.EVAL_BOOLEAN,
                                "local expired = redis.call('zrangebyscore', KEYS[2], 0, tonumber(ARGV[2]) - 1); "
                                + "for i, v in ipairs(expired) do "
                                    + "redis.call('xgroup', 'destroy', KEYS[1], v); "
                                    + "redis.call('zrem', KEYS[2], v); "
                                + "end; "
                                + "local r = redis.call('zscore', KEYS[2], ARGV[1]); "

                                + "local score = 92233720368547758;"
                                + "local groups = redis.call('xinfo', 'groups', KEYS[1]); " +
                                  "for i, v in ipairs(groups) do "
                                     + "local id1, id2 = string.match(v[8], '(.*)%-(.*)'); "
                                     + "score = math.min(tonumber(id1), score); "
                                + "end; " +

                                  "score = tostring(score) .. '-0';"
                                + "local range = redis.call('xrange', KEYS[1], score, '+'); "
                                + "if #range == 0 or (#range == 1 and range[1][1] == score) then "
                                    + "redis.call('xtrim', KEYS[1], 'maxlen', 0); "
                                + "else "
                                    + "redis.call('xtrim', KEYS[1], 'maxlen', #range); "
                                + "end;"
                                + "return r ~= false; ",
                        Arrays.asList(getRawName(), timeoutName),
                        id, time);

                updateFuture.whenComplete((re, exc) -> {
                    if (exc != null) {
                        if (getServiceManager().isShuttingDown(exc)) {
                            return;
                        }
                        log.error("Unable to update subscriber status", exc);
                        return;
                    }

                    if (!re || !subscribed.get() || this.subscriptionEpoch.get() != subscriptionEpoch) {
                        return;
                    }

                    poll(id, subscriptionEpoch);
                });
            });

        });
    }

    private void ack(String id, StreamMessageId entryId, long subscriptionEpoch) {
        if (subscribed.get() && this.subscriptionEpoch.get() == subscriptionEpoch) {
            stream.ack(id, entryId);
        }
    }

    @Override
    public RFuture<Boolean> deleteAsync() {
        return deleteAsync(getRawName(), timeoutName);
    }

    @Override
    public RFuture<Long> sizeInMemoryAsync() {
        return super.sizeInMemoryAsync(Arrays.asList(getRawName(), timeoutName));
    }

    @Override
    public RFuture<Boolean> copyAsync(List<Object> keys, int database, boolean replace) {
        String newName = (String) keys.get(1);
        List<Object> kks = Arrays.asList(getRawName(), timeoutName,
                newName, getTimeout(newName));
        return super.copyAsync(kks, database, replace);
    }

    @Override
    public RFuture<Boolean> expireAsync(long timeToLive, TimeUnit timeUnit, String param, String... keys) {
        return super.expireAsync(timeToLive, timeUnit, param, getRawName(), timeoutName);
    }

    @Override
    protected RFuture<Boolean> blessKeysAsync(String subcommand, String... keys) {
        return super.blessKeysAsync(subcommand, getRawName(), timeoutName);
    }

    @Override
    protected RFuture<Boolean> expireAtAsync(long timestamp, String param, String... keys) {
        return super.expireAtAsync(timestamp, param, getRawName(), timeoutName);
    }

    @Override
    public RFuture<Boolean> clearExpireAsync() {
        return clearExpireAsync(getRawName(), timeoutName);
    }

    @Override
    public RFuture<Void> removeListenerAsync(String... listenerIds) {
        return removeListeners(false, listenerIds);
    }

    private RFuture<Void> removeListeners(boolean cancelledAdd, String... listenerIds) {
        return lock.execute(() -> {
            listeners.keySet().removeAll(Arrays.asList(listenerIds));
            if (listeners.isEmpty()) {
                return removeSubscriber(cancelledAdd);
            }
            return CompletableFutureWrapper.completedNull();
        });
    }

    private RFuture<Void> removeSubscriber(boolean cancelledAdd) {
        if (!subscribed.compareAndSet(true, false)) {
            return CompletableFutureWrapper.completedNull();
        }

        RFuture<Map<StreamMessageId, Map<String, Object>>> rf = readFuture;
        if (rf != null) {
            rf.cancel(false);
        }
        Timeout tt = timeoutTask;
        if (tt != null) {
            tt.cancel();
        }

        CompletableFuture<Void> result = new CompletableFuture<>();
        CompletionStage<Void> removal = registration.thenCompose(id -> {
            if (cancelledAdd || result.isCancelled()) {
                return cleanupRegistration(id);
            }
            return destroyGroup(id);
        });
        commandExecutor.transfer(removal, result);
        return new CompletableFutureWrapper<>(result);
    }

    private RFuture<Void> destroyGroup(String subscriberId) {
        return commandExecutor.evalWriteAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.EVAL_VOID,
                "redis.call('xgroup', 'destroy', KEYS[1], ARGV[1]); "
                      + "redis.call('zrem', KEYS[2], ARGV[1]); ",
                Arrays.asList(getRawName(), timeoutName), subscriberId);
    }

    private RFuture<Void> cleanupRegistration(String subscriberId) {
        RFuture<Void> result = commandExecutor.evalWriteAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.EVAL_VOID,
                "if redis.call('type', KEYS[1]).ok == 'stream' then "
                    + "redis.call('xgroup', 'destroy', KEYS[1], ARGV[1]); "
                + "end; "
                + "if redis.call('type', KEYS[2]).ok == 'zset' then "
                    + "redis.call('zrem', KEYS[2], ARGV[1]); "
                + "end;",
                Arrays.asList(getRawName(), timeoutName), subscriberId);
        result.whenComplete((r, e) -> {
            if (e != null && !getServiceManager().isShuttingDown(e)) {
                log.error("Unable to remove subscriber {}", subscriberId, e);
            }
        });
        return result;
    }

    @Override
    public int countSubscribers() {
        return get(countSubscribersAsync());
    }

    @Override
    public RFuture<Integer> countSubscribersAsync() {
        return commandExecutor.evalReadAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.EVAL_INTEGER,
                        "local v = redis.call('xinfo', 'groups', KEYS[1]); " +
                              "return #v;",
                Arrays.asList(getRawName()));
    }

    private void renewExpiration(String subscriberId, long epoch) {
        timeoutTask = getServiceManager().newTimeout(t -> {
            if (!subscribed.get() || subscriptionEpoch.get() != epoch || getServiceManager().isShuttingDown()) {
                return;
            }

            RFuture<Boolean> future = commandExecutor.evalWriteAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.EVAL_BOOLEAN,
                  "if redis.call('zscore', KEYS[1], ARGV[2]) == false then "
                         + "return 0; "
                      + "end; "
                      + "redis.call('zadd', KEYS[1], ARGV[1], ARGV[2]); "
                      + "return 1; ",
                Arrays.asList(timeoutName),
                System.currentTimeMillis() + getServiceManager().getCfg().getReliableTopicWatchdogTimeout(), subscriberId);
            future.whenComplete((res, e) -> {
                if (e != null) {
                    log.error("Can't update reliable topic {} expiration time", getRawName(), e);
                    return;
                }

                if (res && subscriptionEpoch.get() == epoch) {
                    renewExpiration(subscriberId, epoch);
                }
            });
        }, getServiceManager().getCfg().getReliableTopicWatchdogTimeout() / 3, TimeUnit.MILLISECONDS);
    }


}
