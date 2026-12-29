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
package org.redisson.command;

import io.netty.buffer.ByteBuf;
import io.netty.util.ReferenceCountUtil;
import org.redisson.RedissonReference;
import org.redisson.SlotCallback;
import org.redisson.api.BatchOptions;
import org.redisson.api.BatchResult;
import org.redisson.api.NodeType;
import org.redisson.api.RFuture;
import org.redisson.api.options.ObjectParams;
import org.redisson.client.RedisClient;
import org.redisson.client.RedisException;
import org.redisson.client.RedisNoScriptException;
import org.redisson.client.RedisNodeNotFoundException;
import org.redisson.client.codec.Codec;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.protocol.RedisCommand;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.config.DefaultCommandMapper;
import org.redisson.config.DelayStrategy;
import org.redisson.config.ReadMode;
import org.redisson.connection.ConnectionManager;
import org.redisson.connection.MasterSlaveEntry;
import org.redisson.connection.NodeSource;
import org.redisson.connection.ServiceManager;
import org.redisson.connection.ServiceManager.ReadOnlyVariant;
import org.redisson.connection.ServiceManager.ReadOnlyVariantState;
import org.redisson.liveobject.core.RedissonObjectBuilder;
import org.redisson.misc.CompletableFutureWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.Map.Entry;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 *
 * @author Nikita Koksharov
 * @author Taewoong Kim
 *
 */
public class CommandAsyncService implements CommandAsyncExecutor {

    static final Logger log = LoggerFactory.getLogger(CommandAsyncService.class);

    /**
     * Non-blocking counterpart of every blocking command that {@link #pollFromAnyAsync} rotates
     * over, used to visit each name once before the rotation starts blocking and once after it
     * has stopped.
     */
    private static final Map<RedisCommand<?>, RedisCommand<?>> NON_BLOCKING_POLL_COMMANDS = nonBlockingPollCommands();

    private static Map<RedisCommand<?>, RedisCommand<?>> nonBlockingPollCommands() {
        Map<RedisCommand<?>, RedisCommand<?>> commands = new IdentityHashMap<>();
        commands.put(RedisCommands.BLPOP_VALUE, RedisCommands.LPOP);
        commands.put(RedisCommands.BLPOP_NAME, RedisCommands.LPOP);
        commands.put(RedisCommands.BRPOP_VALUE, RedisCommands.RPOP);
        commands.put(RedisCommands.BRPOP_NAME, RedisCommands.RPOP);
        commands.put(RedisCommands.BZPOPMIN_VALUE, RedisCommands.ZPOPMIN_VALUE);
        commands.put(RedisCommands.BZPOPMAX_VALUE, RedisCommands.ZPOPMAX_VALUE);
        return Collections.unmodifiableMap(commands);
    }

    final Codec codec;
    final ConnectionManager connectionManager;
    final RedissonObjectBuilder objectBuilder;
    final RedissonObjectBuilder.ReferenceType referenceType;
    private final int retryAttempts;
    private final DelayStrategy retryDelay;
    private final int responseTimeout;
    private final boolean trackChanges;
    private final ReadMode readMode;

    @Override
    public CommandAsyncExecutor copy(boolean trackChanges) {
        return new CommandAsyncService(this, trackChanges);
    }

    protected CommandAsyncService(CommandAsyncExecutor executor, boolean trackChanges) {
        CommandAsyncService service = (CommandAsyncService) executor;
        this.codec = service.codec;
        this.connectionManager = service.connectionManager;
        this.objectBuilder = service.objectBuilder;
        this.referenceType = service.referenceType;
        this.retryAttempts = service.retryAttempts;
        this.retryDelay = service.retryDelay;
        this.responseTimeout = service.responseTimeout;
        this.trackChanges = trackChanges;
        this.readMode = service.readMode;
    }

    @Override
    public CommandAsyncExecutor copy(ObjectParams objectParams) {
        return new CommandAsyncService(this, objectParams);
    }

    protected CommandAsyncService(CommandAsyncExecutor executor,
                               ObjectParams objectParams) {
        CommandAsyncService service = (CommandAsyncService) executor;
        this.codec = service.codec;
        this.connectionManager = service.connectionManager;
        this.objectBuilder = service.objectBuilder;
        this.referenceType = service.referenceType;

        if (objectParams.getRetryAttempts() >= 0) {
            this.retryAttempts = objectParams.getRetryAttempts();
        } else {
            this.retryAttempts = connectionManager.getServiceManager().getConfig().getRetryAttempts();
        }
        if (objectParams.getRetryDelay() != null) {
            this.retryDelay = objectParams.getRetryDelay();
        } else {
            this.retryDelay = connectionManager.getServiceManager().getConfig().getRetryDelay();
        }
        if (objectParams.getTimeout() > 0) {
            this.responseTimeout = objectParams.getTimeout();
        } else {
            this.responseTimeout = connectionManager.getServiceManager().getConfig().getTimeout();
        }
        this.trackChanges = false;
        this.readMode = objectParams.getReadMode();
        connectionManager.getServiceManager().checkClientAvailabilityZone(connectionManager.getServiceManager().getConfig(), readMode);
    }

    protected CommandAsyncService(ConnectionManager connectionManager, RedissonObjectBuilder objectBuilder,
                               RedissonObjectBuilder.ReferenceType referenceType) {
        this.connectionManager = connectionManager;
        this.objectBuilder = objectBuilder;
        this.referenceType = referenceType;
        this.codec = connectionManager.getServiceManager().getCfg().getCodec();
        this.retryAttempts = connectionManager.getServiceManager().getConfig().getRetryAttempts();
        this.retryDelay = connectionManager.getServiceManager().getConfig().getRetryDelay();
        this.responseTimeout = connectionManager.getServiceManager().getConfig().getTimeout();
        this.trackChanges = false;
        this.readMode = null;
    }

    @Override
    public ConnectionManager getConnectionManager() {
        return connectionManager;
    }

    @Override
    public ReadMode getReadMode() {
        return readMode;
    }

    private boolean isRedissonReferenceSupportEnabled() {
        return objectBuilder != null;
    }

    @Override
    public <V> V getNow(CompletableFuture<V> future) {
        try {
            return future.getNow(null);
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public <V> void transfer(CompletionStage<V> future1, CompletableFuture<V> future2) {
        future1.whenComplete((res, e) -> {
            if (e != null) {
                future2.completeExceptionally(e);
                return;
            }

            future2.complete(res);
        });
    }

    @Override
    public <V> V get(RFuture<V> future) {
        if (connectionManager.getServiceManager().isNettyThread()) {
            throw new IllegalStateException("Sync methods can't be invoked from async/rx/reactive listeners");
        }

        try {
            return future.toCompletableFuture().get();
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new RedisException(e);
        } catch (ExecutionException e) {
            throw convertException(e);
        }
    }

    @Override
    public <V> V get(CompletableFuture<V> future) {
        if (connectionManager.getServiceManager().isNettyThread()) {
            throw new IllegalStateException("Sync methods can't be invoked from async/rx/reactive listeners");
        }

        try {
            return future.get();
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new RedisException(e);
        } catch (ExecutionException e) {
            throw convertException(e);
        }
    }

    @Override
    public <V> V getInterrupted(RFuture<V> future) throws InterruptedException {
        try {
            return future.toCompletableFuture().get();
        } catch (InterruptedException e) {
            future.toCompletableFuture().completeExceptionally(e);
            throw e;
        } catch (ExecutionException e) {
            throw convertException(e);
        }
    }

    @Override
    public <V> V getInterrupted(CompletableFuture<V> future) throws InterruptedException {
        try {
            return future.get();
        } catch (InterruptedException e) {
            future.completeExceptionally(e);
            throw e;
        } catch (ExecutionException e) {
            throw convertException(e);
        }
    }

    protected <R> CompletableFuture<R> createPromise() {
        return new CompletableFuture<R>();
    }

    @Override
    public <T, R> RFuture<R> readAsync(RedisClient client, MasterSlaveEntry entry, Codec codec, RedisCommand<T> command, Object... params) {
        return async(true, new NodeSource(entry, client), codec, command, params, false, false);
    }
    
    @Override
    public <T, R> RFuture<R> readAsync(RedisClient client, String name, Codec codec, RedisCommand<T> command, Object... params) {
        int slot = connectionManager.calcSlot(name);
        return async(true, new NodeSource(slot, client), codec, command, params, false, false);
    }
    
    public <T, R> RFuture<R> readAsync(RedisClient client, byte[] key, Codec codec, RedisCommand<T> command, Object... params) {
        int slot = connectionManager.calcSlot(key);
        return async(true, new NodeSource(slot, client), codec, command, params, false, false);
    }

    @Override
    public <T, R> RFuture<R> readAsync(RedisClient client, Codec codec, RedisCommand<T> command, Object... params) {
        return async(true, new NodeSource(client), codec, command, params, false, false);
    }

    @Override
    public <T, R> RFuture<R> readRandomAsync(Codec codec, RedisCommand<T> command, Object... params) {
        CompletableFuture<R> mainPromise = createPromise();
        List<RedisClient> nodes = connectionManager.getEntrySet().stream().map(e -> e.getClient()).collect(Collectors.toList());
        Collections.shuffle(nodes);

        retryReadRandomAsync(codec, command, mainPromise, nodes, params);
        return new CompletableFutureWrapper<>(mainPromise);
    }

    @Override
    public <T, R> RFuture<R> readRandomAsync(RedisClient client, Codec codec, RedisCommand<T> command, Object... params) {
        CompletableFuture<R> mainPromise = createPromise();
        List<RedisClient> list = new ArrayList<>(1);
        list.add(client);
        retryReadRandomAsync(codec, command, mainPromise, list, params);
        return new CompletableFutureWrapper<>(mainPromise);
    }

    @Override
    public <T, R> RFuture<R> readRoundRobinAsync(Codec codec, RedisCommand<T> command, Object... params) {
        MasterSlaveEntry entry = connectionManager.getNextEntry();
        return async(true, new NodeSource(entry), codec, command, params, false, false);
    }

    @Override
    public <T, R> RFuture<R> writeRoundRobinAsync(Codec codec, RedisCommand<T> command, Object... params) {
        MasterSlaveEntry entry = connectionManager.getNextEntry();
        return async(false, new NodeSource(entry), codec, command, params, false, false);
    }

    private <R, T> void retryReadRandomAsync(Codec codec, RedisCommand<T> command, CompletableFuture<R> mainPromise,
            List<RedisClient> nodes, Object... params) {
        RedisClient client = nodes.remove(0);
        MasterSlaveEntry masterSlaveEntry = connectionManager.getEntry(client);
        RFuture<R> attemptPromise  = async(true, new NodeSource(masterSlaveEntry, client), codec, command, params, false, false);
        attemptPromise.whenComplete((res, e) -> {
            if (e == null) {
                if (res == null) {
                    if (nodes.isEmpty()) {
                        mainPromise.complete(null);
                    } else {
                        retryReadRandomAsync(codec, command, mainPromise, nodes, params);
                    }
                } else {
                    mainPromise.complete(res);
                }
            } else {
                mainPromise.completeExceptionally(e);
            }
        });
    }

    @Override
    public <T> RFuture<Void> writeAllVoidAsync(RedisCommand<T> command, Object... params) {
        List<CompletableFuture<Void>> futures = writeAllAsync(StringCodec.INSTANCE, command, params);
        CompletableFuture<Void> f = CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
        return new CompletableFutureWrapper<>(f);
    }

    @Override
    public <R> List<CompletableFuture<R>> writeAllAsync(RedisCommand<?> command, Object... params) {
        return writeAllAsync(codec, command, params);
    }

    @Override
    public <R> List<CompletableFuture<R>> writeAllAsync(Codec codec, RedisCommand<?> command, Object... params) {
        List<CompletableFuture<R>> futures = connectionManager.getEntrySet().stream().map(e -> {
            // a command releases the buffers in its parameters, and a batch replaces the script of EVAL in them
            Object[] nodeParams = params.clone();
            retain(nodeParams);
            RFuture<R> f = async(false, new NodeSource(e),
                    codec, command, nodeParams, true, false);
            return f.toCompletableFuture();
        }).collect(Collectors.toList());
        free(params);
        return futures;
    }

    @Override
    public <R> List<CompletableFuture<R>> readAllAsync(Codec codec, RedisCommand<?> command, Object... params) {
        List<CompletableFuture<R>> futures = connectionManager.getEntrySet().stream().map(e -> {
            // a command releases the buffers in its parameters, and a batch replaces the script of EVAL in them
            Object[] nodeParams = params.clone();
            retain(nodeParams);
            RFuture<R> f = async(true, new NodeSource(e), codec, command, nodeParams, true, false);
            return f.toCompletableFuture();
        }).collect(Collectors.toList());
        free(params);
        return futures;
    }

    @Override
    public <R> List<CompletableFuture<R>> readAllAsync(RedisCommand<?> command, Object... params) {
        return readAllAsync(codec, command, params);
    }

    @Override
    public <R> List<CompletableFuture<R>> executeAllAsync(MasterSlaveEntry entry, RedisCommand<?> command, Object... params) {
        List<CompletableFuture<R>> futures = new ArrayList<>();
        RFuture<R> promise = async(false, new NodeSource(entry),
                                    codec, command, params, true, false);
        futures.add(promise.toCompletableFuture());

        entry.getAllEntries().stream()
                .filter(c -> c.getNodeType() == NodeType.SLAVE
                                    && !c.isFreezed())
                .forEach(c -> {
                    RFuture<R> slavePromise = async(true, new NodeSource(entry, c.getClient()),
                                                     codec, command, params, true, false);
                    futures.add(slavePromise.toCompletableFuture());
        });
        return futures;
    }

    @Override
    public <R> List<CompletableFuture<R>> executeAllAsync(RedisCommand<?> command, Object... params) {
        Collection<MasterSlaveEntry> nodes = connectionManager.getEntrySet();
        List<CompletableFuture<R>> futures = new ArrayList<>();
        nodes.forEach(e -> {
            RFuture<R> promise = async(false, new NodeSource(e),
                    codec, command, params, true, false);
            futures.add(promise.toCompletableFuture());

            e.getAllEntries().stream().filter(c -> c.getNodeType() == NodeType.SLAVE && !c.isFreezed()).forEach(c -> {
                RFuture<R> slavePromise = async(true, new NodeSource(e, c.getClient()),
                        codec, command, params, true, false);
                futures.add(slavePromise.toCompletableFuture());
            });
        });
        return futures;
    }

    public RedisException convertException(ExecutionException e) {
        if (e.getCause() instanceof RedisException) {
            return (RedisException) e.getCause();
        }
        return new RedisException("Unexpected exception while processing command", e.getCause());
    }

    private NodeSource getNodeSource(String key) {
        int slot = connectionManager.calcSlot(key);
        return new NodeSource(slot);
    }

    private NodeSource getNodeSource(byte[] key) {
        int slot = connectionManager.calcSlot(key);
        return new NodeSource(slot);
    }

    private NodeSource getNodeSource(ByteBuf key) {
        int slot = connectionManager.calcSlot(key);
        return new NodeSource(slot);
    }

    @Override
    public <T, R> RFuture<R> readAsync(String key, Codec codec, RedisCommand<T> command, Object... params) {
        NodeSource source = getNodeSource(key);
        return async(true, source, codec, command, params, false, false);
    }
    
    @Override
    public <T, R> RFuture<R> readAsync(byte[] key, Codec codec, RedisCommand<T> command, Object... params) {
        NodeSource source = getNodeSource(key);
        return async(true, source, codec, command, params, false, false);
    }

    @Override
    public <T, R> RFuture<R> readAsync(ByteBuf key, Codec codec, RedisCommand<T> command, Object... params) {
        NodeSource source = getNodeSource(key);
        return async(true, source, codec, command, params, false, false);
    }

    public <T, R> RFuture<R> readAsync(MasterSlaveEntry entry, Codec codec, RedisCommand<T> command, Object... params) {
        return async(true, new NodeSource(entry), codec, command, params, false, false);
    }

    @Override
    public <T, R> RFuture<R> writeAsync(RedisClient client, Codec codec, RedisCommand<T> command, Object... params) {
        MasterSlaveEntry entry = getConnectionManager().getEntry(client);
        return async(false, new NodeSource(entry, client), codec, command, params, false, false);
    }

    @Override
    public <T, R> RFuture<R> writeAsync(MasterSlaveEntry entry, Codec codec, RedisCommand<T> command, Object... params) {
        return async(false, new NodeSource(entry), codec, command, params, false, false);
    }

    @Override
    public <T, R> RFuture<R> readAsync(String key, RedisCommand<T> command, Object... params) {
        return readAsync(key, codec, command, params);
    }

    @Override
    public <T, R> RFuture<R> evalReadAsync(String key, Codec codec, RedisCommand<T> evalCommandType, String script, List<Object> keys, Object... params) {
        NodeSource source = getNodeSource(key);
        return evalAsync(source, true, codec, evalCommandType, script, keys, false, params);
    }

    @Override
    public <T, R> RFuture<R> evalReadAsync(MasterSlaveEntry entry, Codec codec, RedisCommand<T> evalCommandType, String script, List<Object> keys, Object... params) {
        return evalAsync(new NodeSource(entry), true, codec, evalCommandType, script, keys, false, params);
    }

    @Override
    public <T, R> RFuture<R> evalReadAsync(RedisClient client, String name, Codec codec, RedisCommand<T> evalCommandType, String script, List<Object> keys, Object... params) {
        int slot = connectionManager.calcSlot(name);
        return evalAsync(new NodeSource(slot, client), true, codec, evalCommandType, script, keys, false, params);
    }

    @Override
    public <T, R> RFuture<R> evalReadAsync(RedisClient client, MasterSlaveEntry entry, Codec codec, RedisCommand<T> evalCommandType, String script, List<Object> keys, Object... params) {
        return evalAsync(new NodeSource(entry, client), true, codec, evalCommandType, script, keys, false, params);
    }

    @Override
    public <T, R> RFuture<R> evalWriteAsync(String key, Codec codec, RedisCommand<T> evalCommandType, String script, List<Object> keys, Object... params) {
        NodeSource source = getNodeSource(key);
        return evalAsync(source, false, codec, evalCommandType, script, keys, false, params);
    }

    @Override
    public <T, R> RFuture<R> evalWriteAsync(ByteBuf key, Codec codec, RedisCommand<T> evalCommandType, String script, List<Object> keys, Object... params) {
        NodeSource source = getNodeSource(key);
        return evalAsync(source, false, codec, evalCommandType, script, keys, false, params);
    }

    @Override
    public <T, R> RFuture<R> evalReadAsync(ByteBuf key, Codec codec, RedisCommand<T> evalCommandType, String script, List<Object> keys, Object... params) {
        NodeSource source = getNodeSource(key);
        return evalAsync(source, true, codec, evalCommandType, script, keys, false, params);
    }

    @Override
    public <T, R> RFuture<R> evalWriteNoRetryAsync(String key, Codec codec, RedisCommand<T> evalCommandType, String script, List<Object> keys, Object... params) {
        NodeSource source = getNodeSource(key);
        return evalAsync(source, false, codec, evalCommandType, script, keys, true, params);
    }

    public <T, R> RFuture<R> evalWriteAsync(MasterSlaveEntry entry, Codec codec, RedisCommand<T> evalCommandType, String script, List<Object> keys, Object... params) {
        return evalAsync(new NodeSource(entry), false, codec, evalCommandType, script, keys, false, params);
    }

    private RFuture<String> loadScript(RedisClient client, String script) {
        MasterSlaveEntry entry = getConnectionManager().getEntry(client);
        if (entry.getClient().equals(client)) {
            return writeAsync(entry, StringCodec.INSTANCE, RedisCommands.SCRIPT_LOAD, script);
        }
        return readAsync(client, StringCodec.INSTANCE, RedisCommands.SCRIPT_LOAD, script);
    }
    
    protected boolean isEvalCacheActive() {
        return connectionManager.getServiceManager().getCfg().isUseScriptCache();
    }

    protected final List<Object> copy(List<Object> params) {
        List<Object> result = new ArrayList<>(params.size());
        for (Object object : params) {
            if (object instanceof ByteBuf) {
                ByteBuf b = (ByteBuf) object;
                ByteBuf nb = b.copy();
                result.add(nb);
            } else {
                result.add(object);
            }
        }
        return result;
    }

    private static String trunc(String input) {
        final int maxLength = 200;

        if (input == null) {
            return null;
        }

        if (input.length() <= maxLength) {
            return input;
        }

        return input.substring(0, maxLength) + "...";
    }

    protected final Object[] copy(Object[] params) {
        return copy(Arrays.asList(params)).toArray();
    }

    private List<String> waitSupportedCommands;

    private static final Pattern COMMANDS_PATTERN = Pattern.compile("redis\\.call\\(['\"]{1}([\\w.]+)['\"]{1}");

    private String map(String script) {
        if (getServiceManager().getCommandMapper() instanceof DefaultCommandMapper) {
            return script;
        }

        Matcher matcher = COMMANDS_PATTERN.matcher(script);
        Set<String> mappedCommands = new HashSet<>();
        while (matcher.find()) {

            String command = matcher.group(1);
            if (mappedCommands.contains(command)) {
                continue;
            }
            String mapped = getServiceManager().getCommandMapper().map(command);
            if (!command.equalsIgnoreCase(mapped)) {
                script = script.replace(command, mapped);
                mappedCommands.add(command);
            }
        }
        return script;
    }

    public <T, R> RFuture<R> evalAsync(NodeSource nodeSource, boolean readOnlyMode, Codec codec, RedisCommand<T> evalCommandType,
                                       String script, List<Object> keys, boolean noRetry, Object... params) {

        String mappedScript = map(script);

        if (isEvalCacheActive() && evalCommandType.getName().equals("EVAL")) {
            CompletableFuture<R> mainPromise = new CompletableFuture<>();

            List<Object> keysCopy = copy(keys);
            Object[] paramsCopy = copy(params);

            CompletableFuture<R> promise = new CompletableFuture<>();
            String sha1 = getServiceManager().calcSHA(mappedScript);
            RedisCommand cmd;
            if (readOnlyMode
                    && getServiceManager().getReadOnlyVariantState(ReadOnlyVariant.EVALSHA_RO) != ReadOnlyVariantState.UNAVAILABLE) {
                cmd = new RedisCommand(evalCommandType, ReadOnlyVariant.EVALSHA_RO.name(), trunc(mappedScript));
            } else {
                cmd = new RedisCommand(evalCommandType, "EVALSHA", trunc(mappedScript));
            }
            List<Object> args = new ArrayList<Object>(2 + keys.size() + params.length);
            args.add(sha1);
            args.add(keys.size());
            args.addAll(keys);
            args.addAll(Arrays.asList(params));

            RedisExecutor<T, R> executor = new RedisExecutor(readOnlyMode, nodeSource, codec, cmd,
                    args.toArray(), promise, false,
                    connectionManager, objectBuilder, referenceType, noRetry,
                    retryAttempts, retryDelay, responseTimeout, trackChanges, readMode);
            executor.execute();

            promise.whenComplete((res, e) -> {
                if (e != null) {
                    if (cmd.getName().equals(ReadOnlyVariant.EVALSHA_RO.name())
                            && isReadOnlyVariantUnavailable(e, ReadOnlyVariant.EVALSHA_RO)) {
                        getServiceManager().markReadOnlyVariantUnavailable(ReadOnlyVariant.EVALSHA_RO);
                        RFuture<R> future = evalAsync(nodeSource, readOnlyMode, codec, evalCommandType, mappedScript, keysCopy, noRetry, paramsCopy);
                        transfer(future.toCompletableFuture(), mainPromise);
                    } else if (e.getMessage() != null && e.getMessage().startsWith("NOSCRIPT")) {
                        RFuture<String> loadFuture = loadScript(executor.getRedisClient(), mappedScript);
                        loadFuture.whenComplete((r, ex) -> {
                            if (ex != null) {
                                free(keysCopy);
                                free(paramsCopy);
                                mainPromise.completeExceptionally(ex);
                                return;
                            }

                            List<Object> newargs = new ArrayList<Object>(2 + keys.size() + params.length);
                            newargs.add(sha1);
                            newargs.add(keys.size());
                            newargs.addAll(keysCopy);
                            newargs.addAll(Arrays.asList(paramsCopy));

                            NodeSource ns = nodeSource;
                            if (ns.getRedisClient() == null) {
                                ns = new NodeSource(nodeSource, executor.getRedisClient());
                            }

                            RFuture<R> future = asyncNoScript(readOnlyMode, ns, codec, cmd, newargs.toArray(), false, noRetry);
                            transfer(future.toCompletableFuture(), mainPromise);
                        });
                    } else {
                        free(keysCopy);
                        free(paramsCopy);
                        mainPromise.completeExceptionally(e);
                    }
                    return;
                }
                free(keysCopy);
                free(paramsCopy);
                mainPromise.complete(res);
            });
            return new CompletableFutureWrapper<>(mainPromise);
        }

        List<Object> args = new ArrayList<Object>(2 + keys.size() + params.length);
        args.add(mappedScript);
        args.add(keys.size());
        args.addAll(keys);
        args.addAll(Arrays.asList(params));
        return async(readOnlyMode, nodeSource, codec, evalCommandType, args.toArray(), false, noRetry);
    }

    protected <V, R> RFuture<R> asyncNoScript(boolean readOnlyMode, NodeSource source, Codec codec,
                                              RedisCommand<V> command, Object[] params, boolean ignoreRedirect, boolean noRetry) {
        return async(readOnlyMode, source, codec, command, params, ignoreRedirect, noRetry);
    }

    @Override
    public <T, R> RFuture<R> writeAsync(String key, RedisCommand<T> command, Object... params) {
        return writeAsync(key, codec, command, params);
    }

    @Override
    public <T, R> RFuture<R> writeAsync(String key, Codec codec, RedisCommand<T> command, Object... params) {
        NodeSource source = getNodeSource(key);
        return async(false, source, codec, command, params, false, false);
    }

    public <T, R> RFuture<R> writeAsync(byte[] key, Codec codec, RedisCommand<T> command, Object... params) {
        NodeSource source = getNodeSource(key);
        return async(false, source, codec, command, params, false, false);
    }

    @Override
    public <T, R> RFuture<R> writeAsync(ByteBuf key, Codec codec, RedisCommand<T> command, Object... params) {
        NodeSource source = getNodeSource(key);
        return async(false, source, codec, command, params, false, false);
    }

    public <V, R> RFuture<R> async(boolean readOnlyMode, NodeSource source, Codec codec,
            RedisCommand<V> command, Object[] params, boolean ignoreRedirect, boolean noRetry) {
        RedisCommand<V> cmnd = getServiceManager().resp3(command);

        ReadOnlyVariant readOnlyVariant = null;
        if (readOnlyMode) {
            if (cmnd.getName().equals("SORT")) {
                readOnlyVariant = ReadOnlyVariant.SORT_RO;
            } else if (cmnd.getName().equals("EVALSHA")) {
                readOnlyVariant = ReadOnlyVariant.EVALSHA_RO;
            } else if (isBitFieldROApplicable(cmnd, params)) {
                readOnlyVariant = ReadOnlyVariant.BITFIELD_RO;
                cmnd = new RedisCommand<>(cmnd, "BITFIELD");
            }
        }
        if (readOnlyVariant != null) {
            return readOnlyVariantAsync(readOnlyVariant, source, codec, cmnd, params, ignoreRedirect, noRetry);
        }

        CompletableFuture<R> mainPromise = createPromise();
        executeCommand(readOnlyMode, source, codec, cmnd, params, ignoreRedirect, noRetry, mainPromise);
        return new CompletableFutureWrapper<>(mainPromise);
    }

    // BITFIELD read is sent as BITFIELD_RO only if it may be routed to a replica
    // and all its subcommands are GET
    boolean isBitFieldROApplicable(RedisCommand<?> command, Object[] params) {
        if (command.getName().equals(ReadOnlyVariant.BITFIELD_RO.name())) {
            return true;
        }
        if (!command.getName().equals("BITFIELD")) {
            return false;
        }

        ReadMode mode = readMode;
        if (mode == null) {
            mode = getServiceManager().getConfig().getReadMode();
        }
        if (mode == ReadMode.MASTER) {
            return false;
        }

        // params are the key followed by subcommands, each GET takes three of them: GET <encoding> <offset>
        for (int i = 1; i < params.length; i += 3) {
            if (!"GET".equalsIgnoreCase(String.valueOf(params[i]))) {
                return false;
            }
        }
        return true;
    }

    // A read-only variant of a command is missing in older Redis versions (BITFIELD_RO prior to 6.0,
    // SORT_RO and EVALSHA_RO prior to 7.0) and may be denied to the user by ACL rules
    static boolean isReadOnlyVariantUnavailable(Throwable error, ReadOnlyVariant variant) {
        if (!(error instanceof RedisException) || error.getMessage() == null) {
            return false;
        }
        String message = error.getMessage();
        return message.startsWith("ERR unknown command")
                || (message.startsWith("NOPERM") && message.contains("'" + variant.name().toLowerCase(Locale.ENGLISH) + "'"));
    }

    private <V, R> RFuture<R> readOnlyVariantAsync(ReadOnlyVariant variant, NodeSource source, Codec codec, RedisCommand<V> command,
                                                   Object[] params, boolean ignoreRedirect, boolean noRetry) {
        // a replica runs EVALSHA as well. SORT and BITFIELD have to go to the master
        boolean replicaRunsCommand = variant == ReadOnlyVariant.EVALSHA_RO;
        CompletableFuture<R> result = createPromise();
        ReadOnlyVariantState state = getServiceManager().getReadOnlyVariantState(variant);
        if (state == ReadOnlyVariantState.UNAVAILABLE) {
            executeCommand(replicaRunsCommand, source, codec, command, params, ignoreRedirect, noRetry, result);
            return new CompletableFutureWrapper<>(result);
        }

        // the variant releases the buffers in params when it is answered. This reference keeps them for the command
        retain(params);
        CompletableFuture<R> readPromise = new CompletableFuture<>();
        result.whenComplete((value, error) -> {
            if (result.isCancelled()) {
                readPromise.cancel(false);
            }
        });
        readPromise.whenComplete((value, error) -> {
            if (isReadOnlyVariantUnavailable(error, variant)) {
                getServiceManager().markReadOnlyVariantUnavailable(variant);
                executeCommand(replicaRunsCommand, source, codec, command, params, ignoreRedirect, noRetry, result);
                return;
            }

            // the command isn't sent
            free(params);
            if (error != null) {
                result.completeExceptionally(error);
                return;
            }
            // the state is read before the variant is sent, so that it isn't written on each read
            if (state == ReadOnlyVariantState.UNKNOWN) {
                getServiceManager().markReadOnlyVariantAvailable(variant);
            }
            result.complete(value);
        });

        RedisCommand<V> readCommand = new RedisCommand<>(command, variant.name());
        executeCommand(true, source, codec, readCommand, params, ignoreRedirect, noRetry, readPromise);
        return new CompletableFutureWrapper<>(result);
    }

    // sends BITFIELD_RO without subcommands and marks it as available or unavailable for the client
    CompletionStage<Void> checkBitFieldRO(NodeSource source, Object key) {
        CompletableFuture<Object> promise = new CompletableFuture<>();
        executeCommand(true, source, StringCodec.INSTANCE, RedisCommands.BITFIELD_RO_LONG_LIST,
                new Object[] {key}, false, false, promise);
        return promise.handle((value, error) -> {
            if (error == null) {
                getServiceManager().markReadOnlyVariantAvailable(ReadOnlyVariant.BITFIELD_RO);
            } else if (isReadOnlyVariantUnavailable(error, ReadOnlyVariant.BITFIELD_RO)) {
                getServiceManager().markReadOnlyVariantUnavailable(ReadOnlyVariant.BITFIELD_RO);
            }
            return null;
        });
    }

    private <V, R> void executeCommand(boolean readOnlyMode, NodeSource source, Codec codec, RedisCommand<V> cmnd,
                                       Object[] params, boolean ignoreRedirect, boolean noRetry, CompletableFuture<R> mainPromise) {
        CompletableFuture<R> commandPromise = mainPromise;
        if (!readOnlyMode && getServiceManager().hasCachingInstances()) {
            String name = Arrays.stream(params)
                    .filter(r -> r instanceof String)
                    .map(m -> (String) m)
                    .findFirst()
                    .orElse(null);
            if (name != null) {
                CompletableFuture<R> promise = new CompletableFuture<>();
                mainPromise.whenComplete((r, e) -> {
                    if (e != null) {
                        promise.completeExceptionally(e);
                    }
                });
                promise.whenComplete((r, e) -> {
                    if (e != null) {
                        mainPromise.completeExceptionally(e);
                        return;
                    }
                    try {
                        getServiceManager().evictClientSideCaching(name);
                    } finally {
                        mainPromise.complete(r);
                    }
                });
                commandPromise = promise;
            }
        }
        RedisExecutor<V, R> executor = new RedisExecutor<>(readOnlyMode, source, codec, cmnd, params, commandPromise,
                                                            ignoreRedirect, connectionManager, objectBuilder, referenceType, noRetry,
                                                            retryAttempts, retryDelay, responseTimeout, trackChanges, readMode);
        executor.execute();
    }

    private void retain(Object[] params) {
        for (Object obj : params) {
            ReferenceCountUtil.retain(obj);
        }
    }

    private void free(Object[] params) {
        for (Object obj : params) {
            ReferenceCountUtil.safeRelease(obj);
        }
    }

    private void free(List<Object> params) {
        for (Object obj : params) {
            ReferenceCountUtil.safeRelease(obj);
        }
    }

    @Override
    public <T, R> RFuture<R> readBatchedAsync(Codec codec, RedisCommand<T> command, SlotCallback<T, R> callback, Object... keys) {
        return executeBatchedAsync(true, codec, command, callback, keys);
    }

    @Override
    public <T, R> RFuture<R> writeBatchedAsync(Codec codec, RedisCommand<T> command, SlotCallback<T, R> callback, Object... keys) {
        return executeBatchedAsync(false, codec, command, callback, keys);
    }

    @Override
    public <T, R> RFuture<R> evalWriteBatchedAsync(Codec codec, RedisCommand<T> command, String script, List<Object> keys, SlotCallback<T, R> callback) {
        return evalBatchedAsync(false, codec, command, script, keys, callback);
    }

    @Override
    public <T, R> RFuture<R> evalReadBatchedAsync(Codec codec, RedisCommand<T> command, String script, List<Object> keys, SlotCallback<T, R> callback) {
        return evalBatchedAsync(true, codec, command, script, keys, callback);
    }

    private <T, R> RFuture<R> evalBatchedAsync(boolean readOnly, Codec codec, RedisCommand<T> command, String script, List<Object> keys, SlotCallback<T, R> callback) {
        if (!getServiceManager().getCfg().isClusterConfig()) {
            Object[] keysArray = callback.createKeys(null, keys);
            Object[] paramsArray = callback.createParams(Collections.emptyList());
            if (readOnly) {
                return evalReadAsync((String) null, codec, command, script, Arrays.asList(keysArray), paramsArray);
            }
            return evalWriteAsync((String) null, codec, command, script, Arrays.asList(keysArray), paramsArray);
        }

        Map<MasterSlaveEntry, Map<Integer, List<Object>>> entry2keys;
        if (keys.isEmpty()) {
            entry2keys = connectionManager.getEntrySet().stream()
                    .collect(Collectors.toMap(Function.identity(),
                            e -> Collections.singletonMap(0, new ArrayList<>())));
        } else {
            entry2keys = keys.stream().collect(
                    Collectors.groupingBy(k -> {
                        int slot;
                        if (k instanceof String) {
                            slot = connectionManager.calcSlot((String) k);
                        } else if (k instanceof ByteBuf) {
                            slot = connectionManager.calcSlot((ByteBuf) k);
                        } else {
                            throw new IllegalArgumentException();
                        }
                        return connectionManager.getWriteEntry(slot);
                    }, Collectors.groupingBy(k -> {
                        if (k instanceof String) {
                            return connectionManager.calcSlot((String) k);
                        } else if (k instanceof ByteBuf) {
                            return connectionManager.calcSlot((ByteBuf) k);
                        } else {
                            throw new IllegalArgumentException();
                        }
                    }, Collectors.toList())));
        }

        List<CompletableFuture<?>> futures = new ArrayList<>();
        for (Entry<MasterSlaveEntry, Map<Integer, List<Object>>> entry : entry2keys.entrySet()) {
            // executes in batch due to CROSSLOT error
            CommandBatchService executorService;
            if (this instanceof CommandBatchService) {
                executorService = (CommandBatchService) this;
            } else {
                executorService = new CommandBatchService(this);
            }

            for (List<Object> groupedKeys : entry.getValue().values()) {
                RedisCommand<T> c = command;
                RedisCommand<T> newCommand = callback.createCommand(groupedKeys);
                if (newCommand != null) {
                    c = newCommand;
                }
                Object[] keysArray = callback.createKeys(entry.getKey(), groupedKeys);
                Object[] paramsArray = callback.createParams(Collections.emptyList());
                RFuture<T> f;
                if (readOnly) {
                    f = executorService.evalReadAsync(entry.getKey(), codec, c, script, Arrays.asList(keysArray), paramsArray);
                } else {
                    f = executorService.evalWriteAsync(entry.getKey(), codec, c, script, Arrays.asList(keysArray), paramsArray);
                }
                futures.add(f.toCompletableFuture());
            }

            if (!(this instanceof CommandBatchService)) {
                executorService.executeAsync();
            }
        }

        CompletableFuture<Void> future = CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
        CompletableFuture<R> result = future.thenApply(r -> {
            List<T> res = futures.stream()
                                          .map(e -> (T) e.join())
                                          .collect(Collectors.toList());
            return callback.onResult(res);
        });

        return new CompletableFutureWrapper<>(result);
    }

    private <T, R> RFuture<R> executeBatchedAsync(boolean readOnly, Codec codec, RedisCommand<T> command, SlotCallback<T, R> callback, Object[] keys) {
        if (!getServiceManager().getCfg().isClusterConfig()) {
            Object[] params = callback.createParams(Arrays.asList(keys));
            CompletionStage<R> f;
            if (readOnly) {
                f = readAsync((String) null, codec, command, params);
            } else {
                f = writeAsync((String) null, codec, command, params);
            }
            f = f.thenApply(r -> {
                return callback.onResult(Collections.singletonList((T) r));
            });
            return new CompletableFutureWrapper<>(f);
        }

        Map<MasterSlaveEntry, Map<Integer, List<Object>>> entry2keys = Arrays.stream(keys).collect(
                Collectors.groupingBy(k -> {
                    int slot;
                    if (k instanceof String) {
                        slot = connectionManager.calcSlot((String) k);
                    } else if (k instanceof ByteBuf) {
                        slot = connectionManager.calcSlot((ByteBuf) k);
                    } else if (k instanceof byte[]) {
                        slot = connectionManager.calcSlot((byte[]) k);
                    } else {
                        throw new IllegalArgumentException();
                    }
                    return connectionManager.getWriteEntry(slot);
                }, Collectors.groupingBy(k -> {
                    if (k instanceof String) {
                        return connectionManager.calcSlot((String) k);
                    } else if (k instanceof ByteBuf) {
                        return connectionManager.calcSlot((ByteBuf) k);
                    } else if (k instanceof byte[]) {
                        return connectionManager.calcSlot((byte[]) k);
                    } else {
                        throw new IllegalArgumentException();
                    }
                }, Collectors.toList())));

        List<CompletableFuture<?>> futures = new ArrayList<>();
        List<CompletableFuture<?>> mainFutures = new ArrayList<>();
        for (Entry<MasterSlaveEntry, Map<Integer, List<Object>>> entry : entry2keys.entrySet()) {
            // executes in batch due to CROSSLOT error
            CommandBatchService executorService;
            if (this instanceof CommandBatchService) {
                executorService = (CommandBatchService) this;
            } else {
                executorService = new CommandBatchService(this);
            }

            for (List<Object> groupedKeys : entry.getValue().values()) {
                RedisCommand<T> c = command;
                RedisCommand<T> newCommand = callback.createCommand(groupedKeys);
                if (newCommand != null) {
                    c = newCommand;
                }
                Object[] params = callback.createParams(groupedKeys);
                RFuture<T> f;
                if (readOnly) {
                    f = executorService.readAsync(entry.getKey(), codec, c, params);
                } else {
                    f = executorService.writeAsync(entry.getKey(), codec, c, params);
                }
                futures.add(f.toCompletableFuture());
            }

            if (!(this instanceof CommandBatchService)) {
                RFuture<BatchResult<?>> f = executorService.executeAsync();
                mainFutures.add(f.toCompletableFuture());
            }
        }

        CompletableFuture<Void> future;
        if (!mainFutures.isEmpty()) {
            future = CompletableFuture.allOf(mainFutures.toArray(new CompletableFuture[0]));
        } else {
            future = CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
        }
        CompletableFuture<R> result = future.thenApply(r -> {
            List<T> res = futures.stream()
                                          .filter(e -> !e.isCompletedExceptionally() && e.getNow(null) != null)
                                          .map(e -> (T) e.join())
                                          .collect(Collectors.toList());

            return callback.onResult(res);
        });

        return new CompletableFutureWrapper<>(result);
    }

    
    @Override
    public RedissonObjectBuilder getObjectBuilder() {
        return objectBuilder;
    }

    public ServiceManager getServiceManager() {
        return connectionManager.getServiceManager();
    }

    @Override
    public ByteBuf encode(Codec codec, Object value) {
        if (isRedissonReferenceSupportEnabled()) {
            RedissonReference reference = getObjectBuilder().toReference(value);
            if (reference != null) {
                value = reference;
            }
        }

        try {
            return codec.getValueEncoder().encode(value);
        } catch (IOException e) {
            throw new IllegalArgumentException(e);
        }
    }

    @Override
    public ByteBuf encodeMapKey(Codec codec, Object value) {
        if (isRedissonReferenceSupportEnabled()) {
            RedissonReference reference = getObjectBuilder().toReference(value);
            if (reference != null) {
                value = reference;
            }
        }

        try {
            return codec.getMapKeyEncoder().encode(value);
        } catch (IOException e) {
            throw new IllegalArgumentException(e);
        }
    }

    @Override
    public ByteBuf encodeMapValue(Codec codec, Object value) {
        if (isRedissonReferenceSupportEnabled()) {
            RedissonReference reference = getObjectBuilder().toReference(value);
            if (reference != null) {
                value = reference;
            }
        }

        try {
            return codec.getMapValueEncoder().encode(value);
        } catch (IOException e) {
            throw new IllegalArgumentException(e);
        }
    }

    @Override
    public <V> RFuture<V> pollFromAnyAsync(String name, Codec codec, RedisCommand<?> command, long secondsTimeout, String... queueNames) {
        List<String> mappedNames = Arrays.stream(queueNames).map(m -> connectionManager.getServiceManager().getNameMapper().map(m)).collect(Collectors.toList());
        if (getServiceManager().getCfg().isClusterConfig() && queueNames.length > 0) {
            List<String> names = new ArrayList<>();
            names.add(name);
            names.addAll(mappedNames);

            // On a cluster the names can live on different nodes, so one blocking command cannot
            // cover them all and each name is polled in turn with a 1 second block. That makes the
            // timeout a budget of attempts, and the rotation leaves a name unwatched as soon as it
            // moves on. A timeout shorter than the number of names runs out before the last names
            // are polled even once, and a name the rotation has already passed is not looked at
            // again, so an element in either of them is reported as absent. A single node does not
            // behave that way: BLPOP covers every key at once, inspecting them all before it blocks
            // and waking on a push to any of them. Take a non-blocking pass over the names before
            // the rotation starts waiting, and take it once more before reporting the queues as
            // empty, so that an element that was already there and an element that arrived during
            // the wait are both found. Neither pass blocks, so the timeout stays an upper bound.
            CompletionStage<V> result = this.<V>sweep(codec, names, 0, command).thenCompose(res -> {
                if (res != null) {
                    return CompletableFuture.completedFuture(res);
                }

                AtomicReference<Iterator<String>> ref = new AtomicReference<>();
                ref.set(names.iterator());
                AtomicLong counter = new AtomicLong(secondsTimeout);
                return this.<V>poll(codec, ref, names, counter, command);
            }).thenCompose(res -> {
                if (res != null) {
                    return CompletableFuture.completedFuture(res);
                }
                return this.<V>sweep(codec, names, 0, command);
            });
            return new CompletableFutureWrapper<>(result);
        } else {
            List<Object> params = new ArrayList<>(queueNames.length + 1);
            params.add(name);
            params.addAll(mappedNames);
            params.add(secondsTimeout);
            return writeAsync(name, codec, command, params.toArray());
        }
    }

    private <V> CompletionStage<V> sweep(Codec codec, List<String> names, int index, RedisCommand<?> command) {
        RedisCommand<?> nonBlocking = NON_BLOCKING_POLL_COMMANDS.get(command);
        if (nonBlocking == null || index >= names.size()) {
            // a command without a non-blocking counterpart simply skips the pass and is left
            // with the plain rotation, which still reaches every name when the timeout allows it
            return CompletableFuture.completedFuture(null);
        }

        String currentName = names.get(index);
        RFuture<Object> future = writeAsync(currentName, codec, nonBlocking, currentName);
        return future.thenCompose(res -> {
            if (res != null) {
                if (command == RedisCommands.BLPOP_NAME || command == RedisCommands.BRPOP_NAME) {
                    // the blocking commands report which name the element came from, the
                    // non-blocking ones return the element alone and the name is known here
                    return CompletableFuture.completedFuture((V) new org.redisson.api.Entry<>(currentName, res));
                }
                return CompletableFuture.completedFuture((V) res);
            }
            return this.<V>sweep(codec, names, index + 1, command);
        });
    }

    private <V> CompletionStage<V> poll(Codec codec, AtomicReference<Iterator<String>> ref,
                                        List<String> names, AtomicLong counter, RedisCommand<?> command) {
        if (ref.get().hasNext()) {
            String currentName = ref.get().next();
            RFuture<V> future = writeAsync(currentName, codec, command, currentName, 1);
            return future.thenCompose(res -> {
                if (res != null) {
                    return CompletableFuture.completedFuture(res);
                }

                if (counter.decrementAndGet() == 0) {
                    return CompletableFuture.completedFuture(null);
                }
                return poll(codec, ref, names, counter, command);
            });
        }
        ref.set(names.iterator());
        return poll(codec, ref, names, counter, command);
    }

    @Override
    public <T> CompletionStage<T> handleNoSync(CompletionStage<T> stage, Function<Throwable, CompletionStage<?>> supplier) {
        CompletionStage<T> s = stage.handle((r, ex) -> {
            if (ex != null) {
                if (ex.getCause() instanceof NoSyncedSlavesException) {
                    return supplier.apply(ex.getCause()).handle((r1, e) -> {
                        if (e != null) {
                            if (e.getCause() instanceof NoSyncedSlavesException) {
                                throw new CompletionException(ex.getCause());
                            }
                            if (e.getCause() != null) {
                                e.getCause().addSuppressed(ex.getCause());
                            } else {
                                e.addSuppressed(ex.getCause());
                            }
                        }
                        throw new CompletionException(ex.getCause());
                    });
                } else {
                    if (ex.getCause() != null) {
                        throw new CompletionException(ex.getCause());
                    }
                    throw new CompletionException(ex);
                }
            }
            return CompletableFuture.completedFuture(r);
        }).thenCompose(f -> (CompletionStage<T>) f);
        return s;
    }

    @Override
    public <T> RFuture<T> syncedEvalWithRetry(String key, Codec codec, RedisCommand<T> evalCommandType, String script, List<Object> keys, Object... params) {
        return getServiceManager().execute(() -> syncedEval(key, codec, evalCommandType, script, keys, params));
    }

    @Override
    public <T> RFuture<T> syncedEvalNoRetry(String key, Codec codec, RedisCommand<T> evalCommandType, String script, List<Object> keys, Object... params) {
        return syncedEval(getServiceManager().getCfg().getSlavesSyncTimeout(),
                            SyncMode.WAIT, false, key, codec, evalCommandType, script, keys, params);
    }

    @Override
    public <T> RFuture<T> syncedEval(String key, Codec codec, RedisCommand<T> evalCommandType, String script, List<Object> keys, Object... params) {
        return syncedEval(getServiceManager().getCfg().getSlavesSyncTimeout(),
                            SyncMode.WAIT, true, key, codec, evalCommandType, script, keys, params);
    }

    @Override
    public <T> RFuture<T> syncedEvalNoRetry(long timeout, SyncMode syncMode, String key, Codec codec, RedisCommand<T> evalCommandType, String script, List<Object> keys, Object... params) {
        return syncedEval(timeout, syncMode, false, key, codec, evalCommandType, script, keys, params);
    }

    @Override
    public <T> RFuture<T> syncedEvalWithRetry(long timeout, SyncMode syncMode, String key, Codec codec, RedisCommand<T> evalCommandType, String script, List<Object> keys, Object... params) {
        return syncedEval(timeout, syncMode, true, key, codec, evalCommandType, script, keys, params);
    }

    private <T> RFuture<T> syncedEval(long timeout, SyncMode syncMode, boolean retry, String key, Codec codec, RedisCommand<T> evalCommandType,
                                      String script, List<Object> keys, Object... params) {
        if (getServiceManager().getCfg().isSingleConfig()
                || this instanceof CommandBatchService
                   || (waitSupportedCommands != null && waitSupportedCommands.isEmpty() && syncMode == SyncMode.AUTO)
                    || (waitSupportedCommands != null && !waitSupportedCommands.contains(RedisCommands.WAIT.getName()) && syncMode == SyncMode.WAIT)
                        || (waitSupportedCommands != null && !waitSupportedCommands.contains(RedisCommands.WAITAOF.getName()) && syncMode == SyncMode.WAIT_AOF)
                ) {
            if (retry) {
                return evalWriteAsync(key, codec, evalCommandType, script, keys, params);
            }
            return evalWriteNoRetryAsync(key, codec, evalCommandType, script, keys, params);
        }

        CompletionStage<BatchResult<?>> waitFuture = CompletableFuture.completedFuture(null);
        if (waitSupportedCommands == null) {
            CommandBatchService ee = createCommandBatchService(BatchOptions.defaults());
            ee.writeAsync(key, RedisCommands.WAIT, 0, 0);
            ee.writeAsync(key, RedisCommands.WAITAOF, 0, 0, 0);
            waitFuture = ee.executeAsync();
        }
        CompletionStage<T> resFuture = waitFuture.handle((r2, ex2) -> {
            if (ex2 != null) {
                List<String> commands = new ArrayList<>(Arrays.asList(RedisCommands.WAITAOF.getName(), RedisCommands.WAIT.getName()));

                List<String> msgs = new ArrayList<>(2);
                if (ex2.getCause() != null) {
                    msgs.add(ex2.getCause().getMessage());
                } else {
                    msgs.add(ex2.getMessage());
                }
                for (Throwable throwable : ex2.getSuppressed()) {
                    if (throwable.getCause() != null) {
                        msgs.add(throwable.getCause().getMessage());
                    } else {
                        msgs.add(throwable.getMessage());
                    }
                }

                for (String msg : msgs) {
                    Iterator<String> iterator = commands.iterator();
                    while (iterator.hasNext()) {
                        String command = iterator.next();
                        if (msg.startsWith("ERR unknown command")
                                && msg.toUpperCase(Locale.ENGLISH).contains(command)) {
                            iterator.remove();
                            break;
                        }
                    }
                }

                if (commands.size() == 2) {
                    throw new CompletionException(ex2);
                } else {
                    waitSupportedCommands = commands;
                }

                if (commands.isEmpty()) {
                    CompletionStage<T> f = evalWriteAsync(key, codec, evalCommandType, script, keys, params);
                    return f;
                }
            }

            if (waitSupportedCommands == null) {
                waitSupportedCommands = Arrays.asList(RedisCommands.WAIT.getName(), RedisCommands.WAITAOF.getName());
            }

            MasterSlaveEntry e = connectionManager.getEntry(key);
            if (e == null) {
                throw new CompletionException(new RedisNodeNotFoundException("entry for " + key + " hasn't been discovered yet"));
            }
            CompletionStage<Map<String, String>> replicationFuture;
            int slaves = e.getAvailableSlaves();
            if (slaves != -1) {
                Map<String, String> map = new HashMap<>(2);
                map.put("connected_slaves", "" + slaves);
                if (e.isAofEnabled()) {
                    map.put("aof_enabled", "1");
                } else {
                    map.put("aof_enabled", "0");
                }
                replicationFuture = CompletableFuture.completedFuture(map);
            } else {
                replicationFuture = writeAsync(e, StringCodec.INSTANCE, RedisCommands.INFO_ALL);
            }

            CompletionStage<T> resultFuture = replicationFuture.thenCompose(r -> {
                int availableSlaves;
                boolean aofEnabled;
                if (waitSupportedCommands.contains(RedisCommands.WAIT.getName())) {
                    availableSlaves = Integer.parseInt(r.getOrDefault("connected_slaves", "0"));
                } else {
                    availableSlaves = 0;
                }
                if (waitSupportedCommands.contains(RedisCommands.WAITAOF.getName())
                        && (syncMode == SyncMode.WAIT_AOF || syncMode == SyncMode.AUTO)) {
                    aofEnabled = "1".equals(r.getOrDefault("aof_enabled", "0"));
                } else {
                    aofEnabled = false;
                }
                e.setAvailableSlaves(availableSlaves);
                e.setAofEnabled(aofEnabled);

                CommandBatchService executorService = createCommandBatchService(availableSlaves, aofEnabled, timeout);
                RFuture<T> result = executorService.evalWriteAsync(key, codec, evalCommandType, script, keys, params);
                if (executorService == this) {
                    return result;
                }

                RFuture<BatchResult<?>> future = executorService.executeAsync();
                CompletionStage<T> sf = future.handle((res, ex) -> {
                    if (ex != null) {
                        if (ex instanceof RedisNoScriptException) {
                            MasterSlaveEntry entry = connectionManager.getEntry(key);
                            return loadScript(entry.getClient(), script).thenCompose(r3 ->
                                        syncedEval(timeout, syncMode, retry, key, codec, evalCommandType, script, keys, params));
                        }

                        CompletableFuture<T> ef = new CompletableFuture<>();
                        ef.completeExceptionally(ex);
                        return ef;
                    }
                    if (res.getSyncedSlaves() < availableSlaves
                            || res.getSyncedSlaves() > availableSlaves) {
                        e.setAvailableSlaves(-1);
                    }
                    if (getServiceManager().getCfg().isCheckLockSyncedSlaves()
                            && res.getSyncedSlaves() == 0 && availableSlaves > 0) {
                        throw new CompletionException(
                                new NoSyncedSlavesException("None of slaves were synced. Try to increase slavesSyncTimeout setting or set checkLockSyncedSlaves = false."));
                    }

                    return result;
                }).thenCompose(f -> f);
                return sf;
            });
            return resultFuture;
        }).thenCompose(f -> f);

        return new CompletableFutureWrapper<>(resFuture);
    }

    protected CommandBatchService createCommandBatchService(int availableSlaves, boolean aofEnabled, long timeout) {
        BatchOptions options = BatchOptions.defaults();
        if (aofEnabled) {
            options.syncAOF(1, availableSlaves, Duration.ofMillis(timeout));
        } else {
            options.sync(availableSlaves, Duration.ofMillis(timeout));
        }
        return createCommandBatchService(options);
    }

    @Override
    public CommandBatchService createCommandBatchService(BatchOptions options) {
        return new CommandBatchService(this, options);
    }

    @Override
    public boolean isTrackChanges() {
        return trackChanges;
    }
}
