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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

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

    private final class Subscription {

        private final String id = getServiceManager().generateId();
        private CompletionStage<Void> ready;
        private volatile RFuture<?> readFuture;
        private volatile Timeout timeoutTask;

        boolean isActive() {
            return subscription == this;
        }

        boolean stop() {
            return lock.execute(() -> {
                if (!isActive()) {
                    return false;
                }

                subscription = null;
                if (readFuture != null) {
                    readFuture.cancel(false);
                }
                if (timeoutTask != null) {
                    timeoutTask.cancel();
                }
                return true;
            });
        }
    }

    private final Map<String, Entry> listeners = new ConcurrentHashMap<>();
    private final WrappedLock lock = new WrappedLock();
    private volatile Subscription subscription;
    private final RStream<String, Object> stream;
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
            return removeSubscriber();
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
        CompletionStage<Void> ready = lock.execute(() -> {
            if (subscription == null) {
                return subscribe(id, entry);
            }
            listeners.put(id, entry);
            return subscription.ready;
        });

        CompletionStage<String> f = ready.whenComplete((r, e) -> {
            if (e != null) {
                listeners.remove(id);
            }
        }).thenApply(r -> id);
        return new CompletableFutureWrapper<>(f);
    }

    private CompletionStage<Void> subscribe(String listenerId, Entry entry) {
        Subscription sub = new Subscription();
        RFuture<Void> addFuture = commandExecutor.evalWriteNoRetryAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.EVAL_VOID,
                "redis.call('zadd', KEYS[2], ARGV[3], ARGV[2]); "
                + "local result = redis.pcall('xgroup', 'create', KEYS[1], ARGV[2], ARGV[1], 'MKSTREAM'); "
                + "if result.err then "
                    + "redis.call('zrem', KEYS[2], ARGV[2]); "
                    + "return result; "
                + "end;",
                Arrays.asList(getRawName(), timeoutName),
                StreamMessageId.ALL, sub.id, System.currentTimeMillis() + getServiceManager().getCfg().getReliableTopicWatchdogTimeout());

        listeners.put(listenerId, entry);
        subscription = sub;
        sub.ready = addFuture.thenRun(() -> {
            if (sub.isActive()) {
                renewExpiration(sub, getServiceManager().getCfg().getReliableTopicWatchdogTimeout() / 3);
                poll(sub);
            }
        }).whenComplete((r, e) -> {
            if (e == null) {
                return;
            }

            sub.stop();
            if (!addFuture.toCompletableFuture().isCompletedExceptionally()) {
                destroyGroup(sub.id).whenComplete((v, error) -> {
                    if (error != null && !getServiceManager().isShuttingDown(error)) {
                        log.error("Unable to remove subscriber {}", sub.id, error);
                    }
                });
            }
        });
        return sub.ready;
    }

    private void poll(Subscription sub) {
        if (!sub.isActive() || getServiceManager().isShuttingDown()) {
            return;
        }

        String id = sub.id;
        RFuture<Map<StreamMessageId, Map<String, Object>>> f = stream.pendingRangeAsync(id, StreamMessageId.MIN, StreamMessageId.MAX, 100);
        CompletionStage<Map<StreamMessageId, Map<String, Object>>> ff = f.thenCompose(r -> {
            if (r.isEmpty() && sub.isActive()) {
                RFuture<Map<StreamMessageId, Map<String, Object>>> read = stream.readGroupAsync(id, "consumer",
                        StreamReadGroupArgs.neverDelivered().timeout(Duration.ofSeconds(0)));
                sub.readFuture = read;
                if (!sub.isActive()) {
                    read.cancel(false);
                }
                return read;
            }
            return CompletableFuture.completedFuture(r);
        });

        ff.whenComplete((res, ex) -> {
            if (!sub.isActive()) {
                return;
            }
            if (ex != null) {
                if (getServiceManager().isShuttingDown(ex)) {
                    return;
                }

                Throwable cause = ex.getCause();
                if (cause == null) {
                    cause = ex;
                }
                if (cause.getMessage() != null && cause.getMessage().contains("NOGROUP")) {
                    checkGroupAsync(sub, cause);
                    return;
                }

                log.error("Unable to poll a new element. Subscriber id: {}", id, cause);
                schedulePoll(sub);
                return;
            }

            CompletableFuture<Void> done = CompletableFuture.completedFuture(null);
            if (!listeners.isEmpty()) {
                done = CompletableFuture.runAsync(() -> {
                    for (Map.Entry<StreamMessageId, Map<String, Object>> entry : res.entrySet()) {
                        Object m = entry.getValue().get("m");
                        listeners.values().forEach(e -> {
                            if (sub.isActive() && e.getType().isInstance(m)) {
                                ((MessageListener<Object>) e.getListener()).onMessage(getRawName(), m);
                                stream.ack(id, entry.getKey());
                            }
                        });
                    }
                }, getServiceManager().getExecutor());
            }

            done.whenComplete((r, listenerException) -> {
                if (!sub.isActive()) {
                    return;
                }
                if (listenerException != null) {
                    if (getServiceManager().isShuttingDown(listenerException)) {
                        return;
                    }

                    log.error("Unable to process a message. Subscriber id: {}", id, listenerException);
                    schedulePoll(sub);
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
                                + "local groups = redis.call('xinfo', 'groups', KEYS[1]); "
                                + "if #groups == 0 then "
                                    + "redis.call('zrem', KEYS[2], ARGV[1]); "
                                    + "return 0; "
                                + "end; "
                                + "for i, v in ipairs(groups) do "
                                     + "local id1, id2 = string.match(v[8], '(.*)%-(.*)'); "
                                     + "score = math.min(tonumber(id1), score); "
                                + "end; " +

                                  "score = tostring(score) .. '-0';"
                                + "local range = redis.call('xrange', KEYS[1], score, '+'); "
                                + "if #range == 0 or (#range == 1 and range[1][1] == score) then "
                                    + "redis.call('xtrim', KEYS[1], 'maxlen', 0); "
                                + "else "
                                    + "redis.call('xtrim', KEYS[1], 'maxlen', #range); "
                                + "end; "
                                + "if r == false then "
                                    + "redis.call('xgroup', 'destroy', KEYS[1], ARGV[1]); "
                                    + "return 0; "
                                + "end; "
                                + "return 1;",
                        Arrays.asList(getRawName(), timeoutName),
                        id, time);

                updateFuture.whenComplete((registered, exc) -> {
                    if (!sub.isActive() || getServiceManager().isShuttingDown(exc)) {
                        return;
                    }
                    if (exc != null) {
                        log.error("Unable to update subscriber status", exc);
                        schedulePoll(sub);
                    } else if (registered) {
                        poll(sub);
                    } else {
                        registrationLost(sub);
                    }
                });
            });
        });
    }

    private void checkGroupAsync(Subscription sub, Throwable cause) {
        RFuture<Boolean> future = commandExecutor.evalWriteAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.EVAL_BOOLEAN,
                "if redis.call('exists', KEYS[1]) == 1 then "
                    + "local groups = redis.call('xinfo', 'groups', KEYS[1]); "
                    + "for i, v in ipairs(groups) do "
                        + "if v[2] == ARGV[1] then return 1; end; "
                    + "end; "
                + "end; "
                + "redis.call('zrem', KEYS[2], ARGV[1]); "
                + "return 0;",
                Arrays.asList(getRawName(), timeoutName), sub.id);
        future.whenComplete((exists, exc) -> {
            if (!sub.isActive() || getServiceManager().isShuttingDown(exc)) {
                return;
            }
            if (exc != null) {
                log.error("Unable to check consumer group state. Subscriber id: {}", sub.id, exc);
            } else if (exists) {
                log.error("Unable to poll a new element. Subscriber id: {}", sub.id, cause);
            } else {
                registrationLost(sub);
                return;
            }
            schedulePoll(sub);
        });
    }

    private void registrationLost(Subscription sub) {
        if (sub.stop()) {
            log.error("Reliable topic {} lost subscription {}", getRawName(), sub.id);
        }
    }

    private void schedulePoll(Subscription sub) {
        getServiceManager().newTimeout(task -> poll(sub), 1, TimeUnit.SECONDS);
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
        return lock.execute(() -> {
            listeners.keySet().removeAll(Arrays.asList(listenerIds));
            if (listeners.isEmpty()) {
                return removeSubscriber();
            }
            return CompletableFutureWrapper.completedNull();
        });
    }

    private RFuture<Void> removeSubscriber() {
        Subscription sub = subscription;
        if (sub == null) {
            return CompletableFutureWrapper.completedNull();
        }

        sub.stop();
        return new CompletableFutureWrapper<>(sub.ready.thenCompose(r -> destroyGroup(sub.id)));
    }

    private RFuture<Void> destroyGroup(String id) {
        return commandExecutor.evalWriteAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.EVAL_VOID,
                "if redis.call('exists', KEYS[1]) == 1 then "
                    + "redis.call('xgroup', 'destroy', KEYS[1], ARGV[1]); "
                + "end; "
                + "redis.call('zrem', KEYS[2], ARGV[1]); ",
                Arrays.asList(getRawName(), timeoutName), id);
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

    private void renewExpiration(Subscription sub, long delay) {
        sub.timeoutTask = getServiceManager().newTimeout(t -> {
            if (!sub.isActive() || getServiceManager().isShuttingDown()) {
                return;
            }

            RFuture<Boolean> future = commandExecutor.evalWriteAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.EVAL_BOOLEAN,
                    "if redis.call('zscore', KEYS[2], ARGV[1]) == false then "
                        + "if redis.call('exists', KEYS[1]) == 1 then "
                            + "redis.call('xgroup', 'destroy', KEYS[1], ARGV[1]); "
                        + "end; "
                        + "return 0; "
                    + "end; "
                    + "redis.call('zadd', KEYS[2], ARGV[2], ARGV[1]); "
                    + "return 1;",
                    Arrays.asList(getRawName(), timeoutName),
                    sub.id, System.currentTimeMillis() + getServiceManager().getCfg().getReliableTopicWatchdogTimeout());
            future.whenComplete((registered, e) -> {
                if (!sub.isActive() || getServiceManager().isShuttingDown(e)) {
                    return;
                }
                long interval = getServiceManager().getCfg().getReliableTopicWatchdogTimeout() / 3;
                if (e != null) {
                    log.error("Can't update reliable topic {} expiration time", getRawName(), e);
                    interval = Math.min(1000, interval);
                } else if (!registered) {
                    registrationLost(sub);
                    return;
                }
                renewExpiration(sub, interval);
            });
        }, delay, TimeUnit.MILLISECONDS);
        if (!sub.isActive()) {
            sub.timeoutTask.cancel();
        }
    }

}
