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

import io.netty.util.ReferenceCountUtil;
import io.netty.util.Timeout;
import org.redisson.api.BatchOptions;
import org.redisson.api.BatchOptions.ExecutionMode;
import org.redisson.api.BatchResult;
import org.redisson.api.RFuture;
import org.redisson.client.RedisClient;
import org.redisson.client.RedisConnection;
import org.redisson.client.RedisTimeoutException;
import org.redisson.client.codec.Codec;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.protocol.BatchCommandData;
import org.redisson.client.protocol.CommandData;
import org.redisson.client.protocol.RedisCommand;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.config.DelayStrategy;
import org.redisson.connection.ClientConnectionsEntry;
import org.redisson.connection.ConnectionManager;
import org.redisson.connection.MasterSlaveEntry;
import org.redisson.connection.NodeSource;
import org.redisson.connection.ServiceManager.ReadOnlyVariant;
import org.redisson.connection.ServiceManager.ReadOnlyVariantState;
import org.redisson.liveobject.core.RedissonObjectBuilder;
import org.redisson.misc.CompletableFutureWrapper;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 
 * @author Nikita Koksharov
 *
 */
public class CommandBatchService extends CommandAsyncService implements BatchService {

    public static class ConnectionEntry {

        boolean firstCommand = true;
        final CompletableFuture<RedisConnection> connectionFuture;
        Runnable cancelCallback;

        public ConnectionEntry(CompletableFuture<RedisConnection> connectionFuture) {
            this.connectionFuture = connectionFuture;
        }

        public CompletableFuture<RedisConnection> getConnectionFuture() {
            return connectionFuture;
        }

        public boolean isFirstCommand() {
            return firstCommand;
        }

        public void setFirstCommand(boolean firstCommand) {
            this.firstCommand = firstCommand;
        }

        public Runnable getCancelCallback() {
            return cancelCallback;
        }

        public void setCancelCallback(Runnable cancelCallback) {
            this.cancelCallback = cancelCallback;
        }

    }
    
    public static class Entry {

        final List<BatchCommandData<?, ?>> evalCommands = new ArrayList<>();
        final Deque<BatchCommandData<?, ?>> commands = new ConcurrentLinkedDeque<>();
        volatile boolean readOnlyMode = true;

        public void addCommand(BatchCommandData<?, ?> command) {
            if (RedisCommands.EVAL_OBJECT.getName().equals(command.getCommand().getName())) {
                evalCommands.add(command);
            }
            commands.add(command);
        }
        public List<BatchCommandData<?, ?>> getEvalCommands() {
            return evalCommands;
        }

        public void addFirstCommand(BatchCommandData<?, ?> command) {
            commands.addFirst(command);
        }

        public void add(BatchCommandData<?, ?> command) {
            commands.add(command);
        }

        public Deque<BatchCommandData<?, ?>> getCommands() {
            return commands;
        }

        public void sortCommands() {
            int index = 0;
            boolean sorted = true;
            for (BatchCommandData<?, ?> command : commands) {
                if (command.getIndex() > index) {
                    index = command.getIndex();
                } else {
                    sorted = false;
                    break;
                }
            }
            if (sorted) {
                return;
            }

            BatchCommandData<?, ?>[] cmds = commands.toArray(new BatchCommandData[0]);
            Arrays.sort(cmds);
            commands.clear();
            Collections.addAll(commands, cmds);
        }

        public void setReadOnlyMode(boolean readOnlyMode) {
            this.readOnlyMode = readOnlyMode;
        }

        public boolean isReadOnlyMode() {
            return readOnlyMode;
        }

        public boolean isNoRetry() {
            for (BatchCommandData<?, ?> command : commands) {
                if (command.isNoRetry()) {
                    return true;
                }
            }
            return false;
        }
        

        public void clearErrors() {
            for (BatchCommandData<?, ?> commandEntry : commands) {
                commandEntry.clearError();
            }
        }

    }

    private final AtomicInteger index = new AtomicInteger();

    private final ConcurrentMap<NodeSource, Entry> commands = new ConcurrentHashMap<>();
    private Map<MasterSlaveEntry, Entry> aggregatedCommands = Collections.emptyMap();
    private final ConcurrentMap<MasterSlaveEntry, ConnectionEntry> connections = new ConcurrentHashMap<>();
    private final AtomicBoolean aborted = new AtomicBoolean();
    
    private final BatchOptions options;
    
    private final Map<CompletableFuture<?>, List<CommandBatchService>> nestedServices = new ConcurrentHashMap<>();

    private final AtomicBoolean executed = new AtomicBoolean();

    private volatile boolean bitFieldReadUsed;
    private final AtomicBoolean bitFieldROChecked = new AtomicBoolean();
    private final AtomicReference<CompletableFuture<Void>> queuedCommandsFuture =
                                                new AtomicReference<>(CompletableFuture.completedFuture(null));

    private final DelayStrategy retryDelay;
    private final int retryAttempts;

    public CommandBatchService(CommandAsyncExecutor executor) {
        this(executor, RedissonObjectBuilder.ReferenceType.DEFAULT);
    }

    public CommandBatchService(CommandAsyncExecutor executor, RedissonObjectBuilder.ReferenceType referenceType) {
        this(executor.getConnectionManager(), BatchOptions.defaults(), executor.getObjectBuilder(), referenceType);
    }

    public CommandBatchService(CommandAsyncExecutor executor, BatchOptions options) {
        this(executor.getConnectionManager(), options, executor.getObjectBuilder(), RedissonObjectBuilder.ReferenceType.DEFAULT);
    }

    public CommandBatchService(CommandAsyncExecutor executor, BatchOptions options, RedissonObjectBuilder.ReferenceType referenceType) {
        this(executor.getConnectionManager(), options, executor.getObjectBuilder(), referenceType);
    }

    private CommandBatchService(ConnectionManager connectionManager, BatchOptions options,
                                    RedissonObjectBuilder objectBuilder, RedissonObjectBuilder.ReferenceType referenceType) {
        super(connectionManager, objectBuilder, referenceType);
        this.options = options;

        if (options.getRetryAttempts() >= 0) {
            this.retryAttempts = options.getRetryAttempts();
        } else {
            this.retryAttempts = connectionManager.getServiceManager().getConfig().getRetryAttempts();
        }

        if (options.getRetryDelay() != null) {
            this.retryDelay = this.options.getRetryDelay();
        } else {
            this.retryDelay = connectionManager.getServiceManager().getConfig().getRetryDelay();
        }
    }

    public BatchOptions getOptions() {
        return options;
    }

    public void add(CompletableFuture<?> future, List<CommandBatchService> services) {
        nestedServices.put(future, services);
    }
    
    @Override
    public <V, R> RFuture<R> async(boolean readOnlyMode, NodeSource nodeSource,
            Codec codec, RedisCommand<V> command, Object[] params, boolean ignoreRedirect, boolean noRetry) {
        CompletableFuture<R> mainPromise = createPromise();
        if (isRedisBasedQueue()) {
            addQueuedCommand(readOnlyMode, nodeSource, codec, command, params, mainPromise, noRetry);
        } else {
            if (readOnlyMode && isBitFieldROApplicable(command, params)) {
                bitFieldReadUsed = true;
            }
            RedisExecutor<V, R> executor = new RedisBatchExecutor<>(readOnlyMode, nodeSource, codec, command, params, mainPromise, 
                    false, connectionManager, objectBuilder, commands, options, index, executed, referenceType, noRetry);
            executor.execute();
        }
        return new CompletableFutureWrapper<>(mainPromise);
    }
        
    @Override
    public <T, R> RFuture<R> readRandomAsync(Codec codec, RedisCommand<T> command, Object... params) {
        List<MasterSlaveEntry> entries = new ArrayList<>(connectionManager.getEntrySet());
        MasterSlaveEntry entry = entries.get(ThreadLocalRandom.current().nextInt(entries.size()));
        return async(true, new NodeSource(entry, entry.getClient()), codec, command, params, false, false);
    }

    @Override
    public <R> CompletableFuture<R> createPromise() {
        if (isRedisBasedQueue()) {
            return new BatchPromise<>();
        }
        
        return new CompletableFuture<>();
    }

    public void discard() {
        get(discardAsync());
    }

    public void bindConnection(MasterSlaveEntry entry, RedisConnection connection) {
        if (options.getExecutionMode() != ExecutionMode.REDIS_WRITE_ATOMIC) {
            throw new IllegalStateException("Only a batch in REDIS_WRITE_ATOMIC mode can run on a given connection");
        }

        ConnectionEntry connectionEntry = new ConnectionEntry(new OrderedCompletableFuture<>(CompletableFuture.completedFuture(connection)));
        connectionEntry.setCancelCallback(() -> {
            connection.forceFastReconnectAsync().whenComplete((r, e) -> {
                entry.releaseWrite(connection);
            });
        });
        if (connections.putIfAbsent(entry, connectionEntry) != null) {
            throw new IllegalStateException("The batch already has a connection to " + entry.getClient().getAddr());
        }
    }

    public RFuture<Void> discardAsync() {
        if (executed.get()) {
            throw new IllegalStateException("Batch already executed!");
        }

        if (hasUnsentQueuedCommands()) {
            return afterQueuedCommands(this::discardAsync);
        }

        executed.set(true);
        if (isRedisBasedQueue()) {
            aggregatedCommands = new ConcurrentHashMap<>();
            List<CompletableFuture<Void>> futures = new ArrayList<>(connections.size());
            for (MasterSlaveEntry entry : connections.keySet()) {
                RFuture<Void> future = async(false, new NodeSource(entry), codec, RedisCommands.DISCARD, new Object[] {}, false, false);
                futures.add(future.toCompletableFuture());
            }
            CompletableFuture<Void> future = CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
            return new CompletableFutureWrapper<>(future);
        }

        commands.values().stream()
                        .flatMap(e -> e.getCommands().stream())
                        .flatMap(c -> Arrays.stream(c.getParams()))
                        .forEach(obj -> ReferenceCountUtil.safeRelease(obj));
        return CompletableFutureWrapper.completedNull();
    }
    
    public BatchResult<?> execute() {
        RFuture<BatchResult<?>> f = executeAsync();
        return get(f);
    }

    public RFuture<Void> executeAsyncVoid() {
        CompletableFuture<BatchResult<?>> resFuture = executeAsync().toCompletableFuture();
        CompletableFuture<Void> s = resFuture.thenApply(res -> null);
        return new CompletableFutureWrapper<>(s);
    }

    public boolean isExecuted() {
        return executed.get();
    }

    public boolean isAborted() {
        return aborted.get();
    }

    public RFuture<BatchResult<?>> executeAsync() {
        if (executed.get()) {
            throw new IllegalStateException("Batch already executed!");
        }

        if (hasUnsentQueuedCommands()) {
            return afterQueuedCommands(this::executeAsync);
        }

        if (commands.isEmpty() && nestedServices.isEmpty()) {
            executed.set(true);
            connections.values().forEach(c -> c.getCancelCallback().run());
            BatchResult<Object> result = new BatchResult<>(Collections.emptyList(), 0);
            return new CompletableFutureWrapper<>(result);
        }

        if (isRedisBasedQueue()) {
            return executeRedisBasedQueue();
        }

        CompletableFuture<BatchResult<?>> promise = new CompletableFuture<>();
        CompletableFuture<Map<NodeSource, Entry>> voidPromise = new CompletableFuture<>();
        if (this.options.isSkipResult()
                && this.options.getSyncSlaves() == 0) {
            voidPromise.whenComplete((res, ex) -> {
                executed.set(true);

                if (ex != null) {
                    for (Entry e : commands.values()) {
                        e.getCommands().forEach(t -> t.tryFailure(ex));
                    }

                    promise.completeExceptionally(ex);

                    commands.clear();
                    nestedServices.clear();
                    return;
                }

                commands.clear();
                nestedServices.clear();
                promise.complete(new BatchResult<>(Collections.emptyList(), 0));
            });
        } else {
            voidPromise.whenComplete((res, ex) -> {
                executed.set(true);
                if (ex != null) {
                    for (Entry e : commands.values()) {
                        e.getCommands().forEach(t -> t.tryFailure(ex));
                    }

                    promise.completeExceptionally(ex);

                    commands.clear();
                    nestedServices.clear();
                    return;
                }

                try {
                    List<Object> responses = new ArrayList<>();
                    int syncedSlaves = 0;
                    int minSyncedSlaves = Integer.MAX_VALUE;
                    int waitCommandsCount = 0;

                    if (!res.isEmpty()) {
                        List<BatchCommandData> entries = new ArrayList<BatchCommandData>();
                        for (Entry e : res.values()) {
                            entries.addAll(e.getCommands());
                        }
                        Collections.sort(entries);
                        for (BatchCommandData<?, ?> commandEntry : entries) {
                            if (isWaitCommand(commandEntry)) {
                                waitCommandsCount++;
                                int synced;
                                if (commandEntry.getCommand().getName().equals(RedisCommands.WAIT.getName())) {
                                    synced = ((CompletableFuture<Integer>) commandEntry.getPromise()).getNow(0);
                                } else {
                                    List<Integer> list = ((CompletableFuture<List<Integer>>) commandEntry.getPromise()).getNow(Arrays.asList(0, 0));
                                    synced = list.get(1);
                                }
                                syncedSlaves += synced;
                                minSyncedSlaves = Math.min(minSyncedSlaves, synced);
                            } else if (!commandEntry.getCommand().getName().equals(RedisCommands.MULTI.getName())
                                    && !commandEntry.getCommand().getName().equals(RedisCommands.EXEC.getName())
                                    && !this.options.isSkipResult()) {

                                if (commandEntry.getPromise().isCancelled()) {
                                    continue;
                                }

                                Object entryResult = commandEntry.getPromise().getNow(null);
                                try {
                                    if (objectBuilder != null) {
                                        entryResult = objectBuilder.tryHandleReference(entryResult, referenceType);
                                    }
                                } catch (ReflectiveOperationException exc) {
                                    log.error("Unable to handle reference from {}", entryResult, exc);
                                }
                                responses.add(entryResult);
                            }
                        }
                    }
                    if (!nestedServices.isEmpty()) {
                        for (CompletableFuture<?> f : nestedServices.keySet()) {
                            responses.add(f.getNow(null));
                        }
                    }

                    if (waitCommandsCount == 0) {
                        minSyncedSlaves = 0;
                    }

                    BatchResult<Object> result = new BatchResult<>(responses, syncedSlaves, minSyncedSlaves);
                    promise.complete(result);
                } catch (Exception e) {
                    promise.completeExceptionally(ex);
                    throw e;
                }

                commands.clear();
                nestedServices.clear();
            });
        }

        execute(voidPromise);
        return new CompletableFutureWrapper<>(promise);
    }

    private void execute(CompletableFuture<Map<NodeSource, Entry>> voidPromise) {
        AtomicInteger attempt = new AtomicInteger();
        CompletableFuture<Map<NodeSource, Entry>> future = new CompletableFuture<>();
        resolveCommandsInMemory(attempt, future);
        future.whenComplete((r, ex) -> {
            try {
                if (ex != null) {
                    voidPromise.completeExceptionally(ex);
                    return;
                }

                AtomicInteger slots = new AtomicInteger(r.size());

                for (Map.Entry<CompletableFuture<?>, List<CommandBatchService>> entry : nestedServices.entrySet()) {
                    slots.incrementAndGet();
                    for (CommandBatchService service : entry.getValue()) {
                        service.executeAsync();
                    }

                    entry.getKey().whenComplete((res, e) -> {
                        if (e == null) {
                            if (slots.decrementAndGet() == 0) {
                                voidPromise.complete(r);
                            }
                        } else {
                            if (entry.getKey().isCancelled()) {
                                voidPromise.completeExceptionally(e);
                            } else {
                                voidPromise.completeExceptionally(e.getCause());
                            }
                        }
                    });
                }

                CompletionStage<Void> f = loadScripts(r);
                if (bitFieldReadUsed) {
                    f = f.thenCompose(v -> resolveBitFieldCommands(r));
                }
                f.whenComplete((res, ex1) -> {
                    try {
                        if (ex1 != null) {
                            voidPromise.completeExceptionally(ex1.getCause());
                            return;
                        }

                        for (Map.Entry<NodeSource, Entry> e : r.entrySet()) {
                            Entry entry = e.getValue();
                            if (this.options.getExecutionMode() != ExecutionMode.IN_MEMORY) {
                                BatchCommandData<?, ?> multiCommand = new BatchCommandData<>(RedisCommands.MULTI, new Object[] {}, index.incrementAndGet());
                                entry.addFirstCommand(multiCommand);
                                BatchCommandData<?, ?> execCommand = new BatchCommandData<>(RedisCommands.EXEC, new Object[] {}, index.incrementAndGet());
                                entry.add(execCommand);
                            }

                            if (this.options.isSkipResult()) {
                                BatchCommandData<?, ?> offCommand = new BatchCommandData<>(RedisCommands.CLIENT_REPLY, new Object[] { "OFF" }, index.incrementAndGet());
                                entry.addFirstCommand(offCommand);
                                BatchCommandData<?, ?> onCommand = new BatchCommandData<>(RedisCommands.CLIENT_REPLY, new Object[] { "ON" }, index.incrementAndGet());
                                entry.add(onCommand);
                            }

                            if (this.options.getSyncSlaves() > 0) {
                                BatchCommandData<?, ?> waitCommand;
                                if (this.options.isSyncAOF()) {
                                    waitCommand = new BatchCommandData<>(RedisCommands.WAITAOF,
                                            new Object[]{this.options.getSyncLocals(), this.options.getSyncSlaves(), this.options.getSyncTimeout()}, index.incrementAndGet());
                                } else {
                                    waitCommand = new BatchCommandData<>(RedisCommands.WAIT,
                                            new Object[]{this.options.getSyncSlaves(), this.options.getSyncTimeout()}, index.incrementAndGet());
                                }
                                entry.add(waitCommand);
                            }

                            BatchOptions options = BatchOptions.defaults()
                                    .executionMode(this.options.getExecutionMode())
                                    .responseTimeout(this.options.getResponseTimeout(), TimeUnit.MILLISECONDS)
                                    .retryAttempts(Math.max(0, retryAttempts - attempt.get()))
                                    .retryDelay(retryDelay);

                            if (this.options.isSkipResult()) {
                                options.skipResult();
                            }

                            if (this.options.isSyncAOF()) {
                                options.syncAOF(this.options.getSyncLocals(), this.options.getSyncSlaves(), Duration.ofMillis(this.options.getSyncTimeout()));
                            } else {
                                options.sync(this.options.getSyncSlaves(), Duration.ofMillis(this.options.getSyncTimeout()));
                            }

                            CompletableFuture<Void> mainPromise = new CompletableFuture<>();
                            mainPromise.whenComplete((res1, ex2) -> {
                                if (ex2 != null) {
                                    voidPromise.completeExceptionally(ex2);
                                    return;
                                }

                                voidPromise.complete(r);
                            });
                            RedisCommonBatchExecutor executor = new RedisCommonBatchExecutor(e.getKey(), mainPromise,
                                    connectionManager, options, e.getValue(), slots, referenceType, e.getValue().isNoRetry());
                            executor.execute();
                        }
                    } catch (Exception e) {
                        voidPromise.completeExceptionally(e);
                    }
                });
            } catch (Exception e) {
                voidPromise.completeExceptionally(e);
            }
        });
    }

    private CompletionStage<Void> loadScripts(Map<NodeSource, Entry> r) {
        if (!connectionManager.getServiceManager().getCfg().isUseScriptCache()) {
            return CompletableFuture.completedFuture(null);
        }

        // TODO BatchOptions.defaults().skipResult() for Redis 3.2+
        CommandBatchService bb = new CommandBatchService(connectionManager, BatchOptions.defaults(), objectBuilder, referenceType);
        Map<MasterSlaveEntry, Set<String>> newScripts = new HashMap<>();
        for (Map.Entry<NodeSource, Entry> e : r.entrySet()) {
            for (BatchCommandData<?, ?> data : e.getValue().getEvalCommands()) {
                RedisCommand<?> command = data.getCommand();

                String script = (String) data.getParams()[0];
                MasterSlaveEntry entry = e.getKey().getEntry();
                if (!connectionManager.getServiceManager().isCached(entry.getClient().getAddr(), script)) {
                    Set<String> newShas = newScripts.computeIfAbsent(entry, k -> new HashSet<>());
                    if (newShas.add(script)) {
                        if (e.getValue().isReadOnlyMode()) {
                            bb.executeAllAsync(entry, RedisCommands.SCRIPT_LOAD, script);
                        } else {
                            bb.writeAsync(entry, StringCodec.INSTANCE, RedisCommands.SCRIPT_LOAD, script);
                        }
                    }
                }

                RedisCommand cmd = new RedisCommand(command, "EVALSHA");
                data.updateCommand(cmd);
                String sha1 = getServiceManager().calcSHA(script);
                data.getParams()[0] = sha1;
            }
        }

        return bb.executeAsync().thenAccept(res -> {
            for (Map.Entry<MasterSlaveEntry, Set<String>> e : newScripts.entrySet()) {
                connectionManager.getServiceManager().cacheScripts(e.getKey().getClient().getAddr(), e.getValue());
            }
        });
    }

    // batch commands can't be retried one by one, so BITFIELD_RO is checked with a single read
    // before a batch with BITFIELD reads is sent
    private CompletionStage<Void> resolveBitFieldCommands(Map<NodeSource, Entry> entries) {
        if (getServiceManager().getReadOnlyVariantState(ReadOnlyVariant.BITFIELD_RO) == ReadOnlyVariantState.UNKNOWN) {
            for (Map.Entry<NodeSource, Entry> e : entries.entrySet()) {
                for (BatchCommandData<?, ?> data : e.getValue().getCommands()) {
                    if (isBitFieldROApplicable(data.getCommand(), data.getParams())) {
                        return checkBitFieldRO(e.getKey(), data.getParams()[0])
                                .thenRun(() -> updateBitFieldCommands(entries));
                    }
                }
            }
        }

        updateBitFieldCommands(entries);
        return CompletableFuture.completedFuture(null);
    }

    private void updateBitFieldCommands(Map<NodeSource, Entry> entries) {
        ReadOnlyVariantState state = getServiceManager().getReadOnlyVariantState(ReadOnlyVariant.BITFIELD_RO);
        for (Entry entry : entries.values()) {
            // the state stays unknown if the check has failed with an unrelated error.
            // BITFIELD_RO is used then only for a batch of reads, since a replica rejects BITFIELD
            boolean useBitFieldRO = state == ReadOnlyVariantState.AVAILABLE
                    || (state == ReadOnlyVariantState.UNKNOWN && entry.isReadOnlyMode());
            for (BatchCommandData<?, ?> data : entry.getCommands()) {
                if (!isBitFieldROApplicable(data.getCommand(), data.getParams())) {
                    continue;
                }

                if (useBitFieldRO) {
                    data.updateCommand(new RedisCommand<>(data.getCommand(), ReadOnlyVariant.BITFIELD_RO.name()));
                } else {
                    // BITFIELD is a write command and has to be sent to the master
                    data.updateCommand(new RedisCommand<>(data.getCommand(), "BITFIELD"));
                    entry.setReadOnlyMode(false);
                }
            }
        }
    }

    // a queued command is sent as soon as it's added, so BITFIELD_RO is checked before the first BITFIELD read
    // if its availability isn't known. Commands added during the check wait for it,
    // otherwise they would be sent ahead of that read
    private <V, R> void addQueuedCommand(boolean readOnlyMode, NodeSource nodeSource, Codec codec, RedisCommand<V> command,
                                            Object[] params, CompletableFuture<R> mainPromise, boolean noRetry) {
        boolean checkRequired = readOnlyMode && isBitFieldROApplicable(command, params)
                                    && getServiceManager().getReadOnlyVariantState(ReadOnlyVariant.BITFIELD_RO) == ReadOnlyVariantState.UNKNOWN
                                    && bitFieldROChecked.compareAndSet(false, true);
        if (!checkRequired && !hasUnsentQueuedCommands()) {
            sendQueuedCommand(readOnlyMode, nodeSource, codec, command, params, mainPromise, noRetry);
            return;
        }

        CompletableFuture<Void> current = new CompletableFuture<>();
        CompletionStage<Void> previous = queuedCommandsFuture.getAndSet(current);
        if (checkRequired) {
            previous = previous.thenCompose(v -> checkQueuedBitFieldRO(nodeSource, params[0]));
        }
        // each command is sent by a separate task, so a long batch doesn't nest calls and the order of writes is kept
        previous.whenCompleteAsync((r, e) -> {
            try {
                sendQueuedCommand(readOnlyMode, nodeSource, codec, command, params, mainPromise, noRetry);
            } finally {
                // if the executor throws, it has already failed the promise of the command
                current.complete(null);
            }
        }, getServiceManager().getGroup());
    }

    // a batch that already holds a connection to the node checks BITFIELD_RO over a connection of its own.
    // Batches holding every connection of the pool would wait for each other if they took another one from it
    private CompletionStage<Void> checkQueuedBitFieldRO(NodeSource nodeSource, Object key) {
        MasterSlaveEntry entry = getEntry(nodeSource);
        ConnectionEntry connectionEntry = null;
        if (entry != null) {
            connectionEntry = connections.get(entry);
        }
        if (connectionEntry == null) {
            return checkBitFieldRO(nodeSource, key);
        }

        CompletableFuture<Void> result = new CompletableFuture<>();
        connectionEntry.getConnectionFuture().whenComplete((connection, e) -> {
            // another batch may have finished the check while this one was waiting for its connection
            if (e != null || getServiceManager().getReadOnlyVariantState(ReadOnlyVariant.BITFIELD_RO) != ReadOnlyVariantState.UNKNOWN) {
                result.complete(null);
                return;
            }
            checkBitFieldROViaNewConnection(connection.getRedisClient(), key)
                    .whenComplete((r, ex) -> result.complete(null));
        });
        return result;
    }

    // checks BITFIELD_RO as checkBitFieldRO() does, but over a connection of its own to the node of the given client,
    // which isn't taken from the pool.
    // Batches share the check that is already running and don't wait for it longer than the response timeout
    CompletionStage<Void> checkBitFieldROViaNewConnection(RedisClient client, Object key) {
        AtomicReference<CompletableFuture<Void>> running = getServiceManager().getBitFieldROCheck();
        CompletableFuture<Void> check = new CompletableFuture<>();
        while (!running.compareAndSet(null, check)) {
            CompletableFuture<Void> existing = running.get();
            if (existing != null) {
                return existing;
            }
        }

        long timeout = getServiceManager().getConfig().getTimeout();
        // the connection may take longer than that to open. The batches go on then,
        // and the check marks the availability once it's finished
        Timeout waitTimeout = getServiceManager().newTimeout(t -> check.complete(null), timeout, TimeUnit.MILLISECONDS);
        CompletionStage<Object> future = client.connectAsync().thenCompose(connection -> {
            RFuture<Object> f = connection.async(timeout, StringCodec.INSTANCE, RedisCommands.BITFIELD_RO_LONG_LIST, key);
            // closed as an idle connection, so connection listeners aren't notified of a disconnect
            return f.whenComplete((r, e) -> connection.closeIdleAsync());
        });
        future.whenComplete((value, error) -> {
            waitTimeout.cancel();
            Throwable cause = error;
            if (cause instanceof CompletionException) {
                cause = cause.getCause();
            }
            if (cause == null) {
                getServiceManager().markReadOnlyVariantAvailable(ReadOnlyVariant.BITFIELD_RO);
            } else if (isReadOnlyVariantUnavailable(cause, ReadOnlyVariant.BITFIELD_RO)) {
                getServiceManager().markReadOnlyVariantUnavailable(ReadOnlyVariant.BITFIELD_RO);
            }
            running.set(null);
            check.complete(null);
        });
        return check;
    }

    private <V, R> void sendQueuedCommand(boolean readOnlyMode, NodeSource nodeSource, Codec codec, RedisCommand<V> command,
                                            Object[] params, CompletableFuture<R> mainPromise, boolean noRetry) {
        boolean isReadOnly = options.getExecutionMode() == ExecutionMode.REDIS_READ_ATOMIC;
        RedisCommand<V> queuedCommand = resolveQueuedBitFieldCommand(readOnlyMode, command, params);
        RedisExecutor<V, R> executor = new RedisQueuedBatchExecutor<>(isReadOnly, nodeSource, codec, queuedCommand, params, mainPromise,
                false, connectionManager, objectBuilder, commands, connections, options, index, executed,
                referenceType, noRetry, aggregatedCommands);
        executor.execute();
    }

    private boolean hasUnsentQueuedCommands() {
        return !queuedCommandsFuture.get().isDone();
    }

    // commands waiting for the BITFIELD_RO check have to be sent before a queued batch is executed or discarded
    private <T> RFuture<T> afterQueuedCommands(Supplier<RFuture<T>> action) {
        CompletableFuture<T> promise = new CompletableFuture<>();
        queuedCommandsFuture.get().whenComplete((r, e) -> {
            try {
                transfer(action.get(), promise);
            } catch (Exception ex) {
                promise.completeExceptionally(ex);
            }
        });
        return new CompletableFutureWrapper<>(promise);
    }

    private <V> RedisCommand<V> resolveQueuedBitFieldCommand(boolean readOnlyMode, RedisCommand<V> command, Object[] params) {
        if (!readOnlyMode || !isBitFieldROApplicable(command, params)) {
            return command;
        }

        ReadOnlyVariantState state = getServiceManager().getReadOnlyVariantState(ReadOnlyVariant.BITFIELD_RO);
        if (state == ReadOnlyVariantState.UNAVAILABLE) {
            return new RedisCommand<>(command, "BITFIELD");
        }
        if (state == ReadOnlyVariantState.AVAILABLE) {
            return new RedisCommand<>(command, ReadOnlyVariant.BITFIELD_RO.name());
        }

        // the state stays unknown if the check has failed with an unrelated error or hasn't finished in time
        return command;
    }

    private void resolveCommands(AtomicInteger attempt, CompletableFuture<Map<MasterSlaveEntry, Entry>> future) {
        Map<MasterSlaveEntry, Entry> result = new HashMap<>();
        for (Map.Entry<NodeSource, Entry> e : commands.entrySet()) {
            MasterSlaveEntry entry = getEntry(e.getKey());
            if (entry == null) {
                if (attempt.get() == retryAttempts) {
                    future.completeExceptionally(connectionManager.getServiceManager().createNodeNotFoundException(e.getKey()));
                    return;
                }

                Duration timeout = retryDelay.calcDelay(attempt.get());

                attempt.incrementAndGet();

                connectionManager.getServiceManager().newTimeout(task -> {
                    resolveCommands(attempt, future);
                }, timeout.toMillis(), TimeUnit.MILLISECONDS);
                return;
            }
            Entry ee = result.computeIfAbsent(entry, k -> new Entry());
            if (!e.getValue().isReadOnlyMode()) {
                ee.setReadOnlyMode(false);
            }
            ee.getCommands().addAll(e.getValue().getCommands());
            ee.getEvalCommands().addAll(e.getValue().getEvalCommands());
        }
        for (Entry entry : result.values()) {
            entry.sortCommands();
        }
        future.complete(result);
    }

    private void resolveCommandsInMemory(AtomicInteger attempt, CompletableFuture<Map<NodeSource, Entry>> future) {
        Map<NodeSource, Entry> result = new HashMap<>();
        for (Map.Entry<NodeSource, Entry> e : commands.entrySet()) {
            MasterSlaveEntry entry = getEntry(e.getKey());
            if (entry == null) {
                if (attempt.get() == retryAttempts) {
                    future.completeExceptionally(connectionManager.getServiceManager().createNodeNotFoundException(e.getKey()));
                    return;
                }

                Duration timeout = retryDelay.calcDelay(attempt.get());

                attempt.incrementAndGet();

                connectionManager.getServiceManager().newTimeout(task -> {
                    resolveCommandsInMemory(attempt, future);
                }, timeout.toMillis(), TimeUnit.MILLISECONDS);
                return;
            }

            RedisClient client = e.getKey().getRedisClient();
            boolean readOnlyMode = e.getValue().isReadOnlyMode();
            if (client != null) {
                ClientConnectionsEntry ce = entry.getEntry(client);
                if (ce == null || ce.isFreezed()) {
                    client = null;
                } else if (client.equals(entry.getClient())) {
                    client = null;
                    readOnlyMode = false;
                }
            }

            Entry ee = result.computeIfAbsent(new NodeSource(entry, client), k -> new Entry());
            if (!readOnlyMode) {
                ee.setReadOnlyMode(false);
            }
            ee.getCommands().addAll(e.getValue().getCommands());
            ee.getEvalCommands().addAll(e.getValue().getEvalCommands());
        }
        for (Entry entry : result.values()) {
            entry.sortCommands();
        }
        future.complete(result);
    }

    private MasterSlaveEntry getEntry(NodeSource source) {
        if (source.getSlot() != null) {
            return connectionManager.getWriteEntry(source.getSlot());
        }
        return source.getEntry();
    }

    protected Throwable cause(CompletableFuture<?> future) {
        try {
            future.getNow(null);
            return null;
        } catch (CompletionException ex2) {
            return ex2.getCause();
        } catch (CancellationException ex1) {
            return ex1;
        }
    }

    @SuppressWarnings("MethodLength")
    private <R> RFuture<R> executeRedisBasedQueue() {
        CompletableFuture<R> resultPromise = new CompletableFuture<R>();
        long responseTimeout;
        if (options.getResponseTimeout() > 0) {
            responseTimeout = options.getResponseTimeout();
        } else {
            responseTimeout = connectionManager.getServiceManager().getConfig().getTimeout();
        }

        Timeout timeout = connectionManager.getServiceManager().newTimeout(timeout1 -> {
            connections.values().forEach(c -> {
                c.getCancelCallback().run();
            });

            resultPromise.completeExceptionally(new RedisTimeoutException("Response timeout for queued commands " + responseTimeout + ": " +
                    commands.values().stream()
                            .flatMap(e -> e.getCommands().stream().map(d -> d.getCommand()))
                            .collect(Collectors.toList())));
        }, responseTimeout, TimeUnit.MILLISECONDS);

        CompletableFuture<Void> allFutures = CompletableFuture.allOf(commands.values().stream()
                                                                            .flatMap(m -> m.getCommands()
                                                                                                .stream().map(c -> ((BatchPromise) c.getPromise()).getSentPromise()))
                                                                            .toArray(CompletableFuture[]::new));

        allFutures.whenComplete((fr, exc) -> {
                if (!timeout.cancel()) {
                    return;
                }

                for (Entry entry : commands.values()) {
                    for (BatchCommandData<?, ?> command : entry.getCommands()) {
                        if (command.getPromise().isDone() && command.getPromise().isCompletedExceptionally()) {

                            resultPromise.completeExceptionally(cause(command.getPromise()));
                            break;
                        }
                    }
                }
                
                if (resultPromise.isDone()) {
                    return;
                }
                
                Map<MasterSlaveEntry, List<Object>> result = new ConcurrentHashMap<>();
                AtomicInteger attempt = new AtomicInteger();
                CompletableFuture<Map<MasterSlaveEntry, Entry>> resolvedEntriesFuture = new CompletableFuture<>();
                resolveCommands(attempt, resolvedEntriesFuture);
                resolvedEntriesFuture.whenComplete((map, ee) -> {
                    if (ee != null) {
                        resultPromise.completeExceptionally(ee);
                        return;
                    }

                    AtomicInteger slots = new AtomicInteger(nestedServices.size());
                    CompletableFuture<Void> nestedServicesFuture;
                    if (nestedServices.isEmpty()) {
                        nestedServicesFuture = CompletableFuture.completedFuture(null);
                    } else {
                        nestedServicesFuture = new CompletableFuture<>();
                    }

                    for (Map.Entry<CompletableFuture<?>, List<CommandBatchService>> entry : nestedServices.entrySet()) {
                        for (CommandBatchService service : entry.getValue()) {
                            service.executeAsync();
                        }

                        entry.getKey().whenComplete((res, e) -> {
                            if (e == null) {
                                if (slots.decrementAndGet() == 0) {
                                    nestedServicesFuture.complete(null);
                                }
                            } else {
                                if (entry.getKey().isCancelled()) {
                                    nestedServicesFuture.completeExceptionally(e);
                                } else {
                                    nestedServicesFuture.completeExceptionally(e.getCause());
                                }
                            }
                        });
                    }

                    nestedServicesFuture.whenComplete((r1, exc2) -> {
                        if (exc2 != null) {
                            resultPromise.completeExceptionally(exc2);
                            return;
                        }

                        aggregatedCommands = map;

                        List<CompletableFuture<Void>> futures = new ArrayList<>(map.size());
                        for (Map.Entry<MasterSlaveEntry, Entry> entry : aggregatedCommands.entrySet()) {
                            boolean isReadOnly = options.getExecutionMode() == ExecutionMode.REDIS_READ_ATOMIC;
                            CompletableFuture<List<Object>> execPromise = createPromise();
                            RedisExecutor<List<Object>, List<Object>> executor = new RedisQueuedBatchExecutor<>(isReadOnly, new NodeSource(entry.getKey()), codec,
                                    RedisCommands.EXEC, new Object[] {}, execPromise,
                                    false, connectionManager, objectBuilder, commands, connections,
                                    options, index, executed, referenceType, entry.getValue().isNoRetry(), aggregatedCommands);
                            executor.execute();

                            CompletionStage<Void> f = execPromise.thenCompose(r -> {
                                BatchCommandData<?, ?> lastCommand = entry.getValue().getCommands().peekLast();
                                if (!options.isSkipResult() && (r == null || r.isEmpty())) {
                                    aborted.set(true);
                                    result.put(entry.getKey(), Collections.emptyList());
                                } else {
                                    result.put(entry.getKey(), r);
                                }

                                if (RedisCommands.WAIT.getName().equals(lastCommand.getCommand().getName())) {
                                    return lastCommand.getPromise().thenApply(i -> null);
                                }
                                return CompletableFuture.completedFuture(null);
                            });
                            futures.add(f.toCompletableFuture());
                        }

                        CompletableFuture<Void> future = CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
                        future.whenComplete((res, ex) -> {
                            executed.set(true);
                            if (ex != null) {
                                resultPromise.completeExceptionally(ex);
                                return;
                            }

                            try {
                                for (java.util.Map.Entry<MasterSlaveEntry, List<Object>> entry : result.entrySet()) {
                                    Entry commandEntry = aggregatedCommands.get(entry.getKey());
                                    Iterator<Object> resultIter = entry.getValue().iterator();
                                    for (BatchCommandData<?, ?> data : commandEntry.getCommands()) {
                                        if (data.getCommand().getName().equals(RedisCommands.EXEC.getName())) {
                                            break;
                                        }

                                        CompletableFuture<Object> promise = (CompletableFuture<Object>) data.getPromise();
                                        if (resultIter.hasNext()) {
                                            promise.complete(resultIter.next());
                                        } else {
                                            // fix for https://github.com/redisson/redisson/issues/2212
                                            promise.complete(null);
                                        }
                                    }
                                }

                                List<BatchCommandData> entries = new ArrayList<>();
                                for (Entry e : aggregatedCommands.values()) {
                                    entries.addAll(e.getCommands());
                                }
                                Collections.sort(entries);
                                List<Object> responses = new ArrayList<>(entries.size());
                                int syncedSlaves = 0;
                                int minSyncedSlaves = Integer.MAX_VALUE;
                                int waitCommandsCount = 0;
                                for (BatchCommandData<?, ?> commandEntry : entries) {
                                    if (isWaitCommand(commandEntry)) {
                                        waitCommandsCount++;
                                        int synced;
                                        if (commandEntry.getCommand().getName().equals(RedisCommands.WAIT.getName())) {
                                            synced = ((CompletableFuture<Integer>) commandEntry.getPromise()).getNow(0);
                                        } else {
                                            List<Integer> list = ((CompletableFuture<List<Integer>>) commandEntry.getPromise()).getNow(Arrays.asList(0, 0));
                                            synced = list.get(1);
                                        }
                                        syncedSlaves += synced;
                                        minSyncedSlaves = Math.min(minSyncedSlaves, synced);
                                    } else if (!commandEntry.getCommand().getName().equals(RedisCommands.MULTI.getName())
                                            && !commandEntry.getCommand().getName().equals(RedisCommands.EXEC.getName())) {
                                        Object entryResult = commandEntry.getPromise().getNow(null);
                                        if (objectBuilder != null) {
                                            entryResult = objectBuilder.tryHandleReference(entryResult, referenceType);
                                        }
                                        responses.add(entryResult);
                                    }
                                }

                                if (!nestedServices.isEmpty()) {
                                    for (CompletableFuture<?> f : nestedServices.keySet()) {
                                        responses.add(f.getNow(null));
                                    }
                                }

                                if (waitCommandsCount == 0) {
                                    minSyncedSlaves = 0;
                                }

                                BatchResult<Object> r = new BatchResult<>(responses, syncedSlaves, minSyncedSlaves);
                                resultPromise.complete((R) r);
                            } catch (Exception e) {
                                resultPromise.completeExceptionally(e);
                            }
                        });
                    });
                });
        });
        return new CompletableFutureWrapper<>(resultPromise);
    }

    protected boolean isRedisBasedQueue() {
        return options != null && (options.getExecutionMode() == ExecutionMode.REDIS_READ_ATOMIC 
                                    || options.getExecutionMode() == ExecutionMode.REDIS_WRITE_ATOMIC);
    }

    protected boolean isWaitCommand(CommandData<?, ?> c) {
        return c.getCommand().getName().equals(RedisCommands.WAIT.getName())
                || c.getCommand().getName().equals(RedisCommands.WAITAOF.getName());
    }

    @Override
    protected boolean isEvalCacheActive() {
        return false;
    }

    @Override
    protected CommandBatchService createCommandBatchService(int availableSlaves, boolean aofEnabled, long timeout) {
        return this;
    }

}
