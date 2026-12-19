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
package org.redisson.renewal;

import io.netty.util.Timeout;
import io.netty.util.TimerTask;
import org.redisson.client.codec.Codec;
import org.redisson.client.protocol.RedisCommand;
import org.redisson.command.CommandAsyncExecutor;
import org.redisson.command.NoSyncedSlavesException;
import org.redisson.connection.MasterSlaveEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 
 * @author Nikita Koksharov
 *
 */
abstract class RenewalTask implements TimerTask {

    private final Logger log = LoggerFactory.getLogger(getClass());
    
    final CommandAsyncExecutor executor;

    private final AtomicBoolean scheduled = new AtomicBoolean();

    final Map<Integer, Set<String>> slot2names = new ConcurrentHashMap<>();
    final Map<String, LockEntry> name2entry = new ConcurrentHashMap<>();

    final long internalLockLeaseTime;
    final int chunkSize;

    final LongSupplier registrationIdGenerator;

    // Every acquire registers its hold under an id of its own. A renewal round records the ids it
    // is computed for, and its result removes exactly those (see cancelExpirationRenewal). The ids
    // come from the scheduler, and are compared with the ids of this task only.
    long nextRegistrationId() {
        return registrationIdGenerator.getAsLong();
    }

    public void schedule() {
        if (!scheduled.compareAndSet(false, true)) {
            return;
        }

        long internalLockLeaseTime = executor.getServiceManager().getCfg().getLockWatchdogTimeout();
        executor.getServiceManager().newTimeout(this, internalLockLeaseTime / 3, TimeUnit.MILLISECONDS);
    }

    RenewalTask(long internalLockLeaseTime,
                    CommandAsyncExecutor executor, int chunkSize, LongSupplier registrationIdGenerator) {
        this.executor = executor;
        this.internalLockLeaseTime = internalLockLeaseTime;
        this.chunkSize = chunkSize;
        this.registrationIdGenerator = registrationIdGenerator;
    }

    final CompletionStage<Void> execute() {
        if (name2entry.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        AtomicBoolean replicasLag = new AtomicBoolean();
        if (!executor.getServiceManager().isClusterSetup()) {
            Iterator<String> names = name2entry.keySet().iterator();
            return logFailure(repeat(() -> renewChunk(names, chunkSize, replicasLag)), name2entry::keySet);
        }

        Map<MasterSlaveEntry, List<Set<String>>> master2slots = new HashMap<>();
        for (Map.Entry<Integer, Set<String>> e : slot2names.entrySet()) {
            MasterSlaveEntry master = executor.getConnectionManager().getWriteEntry(e.getKey());
            master2slots.computeIfAbsent(master, k -> new ArrayList<>()).add(e.getValue());
        }

        List<CompletableFuture<Void>> chains = new ArrayList<>(master2slots.size());
        for (List<Set<String>> masterSlots : master2slots.values()) {
            Iterator<Set<String>> slots = masterSlots.iterator();
            CompletionStage<Void> chain = repeat(() -> {
                if (!slots.hasNext()) {
                    return null;
                }

                Iterator<String> names = slots.next().iterator();
                return repeat(() -> renewChunk(names, chunkSize, replicasLag));
            });
            chains.add(logFailure(chain, () -> {
                List<String> names = new ArrayList<>();
                masterSlots.forEach(names::addAll);
                return names;
            }).toCompletableFuture());
        }
        return CompletableFuture.allOf(chains.toArray(new CompletableFuture[0]));
    }

    private CompletionStage<Void> logFailure(CompletionStage<Void> chain, Supplier<Collection<String>> names) {
        chain.whenComplete((r, e) -> {
            if (e != null) {
                log.error("Can't update locks {} expiration", names.get(), e);
            }
        });
        return chain;
    }

    /**
     * Renews the next names of the iterator, at most <code>chunkSize</code> of them, with one script.
     * Names that have nothing to renew are skipped. The script is sent with
     * {@link #eval(AtomicBoolean, String, Codec, RedisCommand, String, List, Object...)}.
     *
     */
    abstract CompletionStage<Void> renewChunk(Iterator<String> iter, int chunkSize, AtomicBoolean replicasLag);

    <T> CompletionStage<T> eval(AtomicBoolean replicasLag, String key, Codec codec, RedisCommand<T> command,
                                String script, List<Object> keys, Object... params) {
        if (replicasLag.get() || !executor.getServiceManager().getCfg().isCheckLockSyncedSlaves()) {
            return executor.evalWriteAsync(key, codec, command, script, keys, params);
        }

        CompletionStage<T> synced = executor.syncedEval(key, codec, command, script, keys, params);
        CompletionStage<CompletionStage<T>> handled = synced.handle((reply, e) -> {
            if (e == null) {
                return CompletableFuture.completedFuture(reply);
            }

            Throwable cause = e;
            if (e instanceof CompletionException && e.getCause() != null) {
                cause = e.getCause();
            }
            if (!(cause instanceof NoSyncedSlavesException)) {
                throw new CompletionException(cause);
            }

            replicasLag.set(true);
            log.warn("Renewal of {} ran on the master, but no replica confirmed it within slavesSyncTimeout ({} ms). "
                    + "The rest of this renewal round doesn't wait for replicas",
                    keys, executor.getServiceManager().getCfg().getSlavesSyncTimeout());

            // the reply is lost with the exception, so the script is sent again without the wait.
            return executor.evalWriteAsync(key, codec, command, script, keys, params);
        });
        return handled.thenCompose(stage -> stage);
    }

    /**
     * Calls the step again and again until it returns <code>null</code>.
     * Each call waits for the stage of the previous one. The first failure ends the calls.
     *
     */
    static CompletionStage<Void> repeat(Supplier<CompletionStage<Void>> step) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        repeat(step, result);
        return result;
    }

    private static void repeat(Supplier<CompletionStage<Void>> step, CompletableFuture<Void> result) {
        try {
            while (true) {
                CompletionStage<Void> next = step.get();
                if (next == null) {
                    result.complete(null);
                    return;
                }

                CompletableFuture<Void> stage = next.toCompletableFuture();
                if (stage.isDone() && !stage.isCompletedExceptionally()) {
                    continue;
                }

                // the stage is pending or has failed. A failed one runs this callback at once
                stage.whenComplete((r, e) -> {
                    if (e != null) {
                        Throwable cause = e;
                        if (e instanceof CompletionException && e.getCause() != null) {
                            cause = e.getCause();
                        }
                        result.completeExceptionally(cause);
                        return;
                    }

                    repeat(step, result);
                });
                return;
            }
        } catch (Exception e) {
            // the step itself has thrown. Handled like a failed stage
            result.completeExceptionally(e);
        }
    }

    /**
     * Takes the hold the thread took last out of the renewal, or the whole entry when no thread is
     * named (forceUnlock). An unlock calls this when it starts, so the holds of a thread are equal
     * for it and it needs no id. Only a renewal result, which arrives later, names ids.
     */
    void cancelExpirationRenewal(String name, Long threadId) {
        name2entry.compute(name, (unused, task) -> {
            if (task == null) {
                return null;
            }

            if (threadId != null) {
                Long newestId = task.getNewestRegistrationId(threadId);
                if (newestId != null) {
                    task.removeRegistrations(threadId, Collections.singletonList(newestId));
                }
            }

            if (threadId == null || task.hasNoThreads()) {
                removeSlotName(name);
                return null;
            }
            return task;
        });
    }

    /**
     * Cancels exactly the registrations the renewal was computed for. A result that arrives after
     * the thread released and took the lock again removes nothing, so it cannot cancel the new hold.
     */
    void cancelExpirationRenewal(String name, Long threadId, Collection<Long> registrationIds) {
        name2entry.compute(name, (unused, task) -> {
            if (task == null) {
                return null;
            }

            task.removeRegistrations(threadId, registrationIds);

            if (task.hasNoThreads()) {
                removeSlotName(name);
                return null;
            }
            return task;
        });
    }

    void removeSlotName(String name) {
        if (executor.getServiceManager().isClusterSetup()) {
            int slot = executor.getConnectionManager().calcSlot(name);
            slot2names.computeIfPresent(slot, (k, v) -> {
                v.remove(name);
                if (v.isEmpty()) {
                    return null;
                }
                return v;
            });
        }
    }

    final void add(String rawName, String lockName, long threadId, LockEntry entry) {
        LockEntry current = name2entry.compute(rawName, (k, oldEntry) -> {
            addSlotName(rawName);

            LockEntry returnEntry = entry;
            if (oldEntry != null) {
                oldEntry.addThreadId(threadId, lockName, nextRegistrationId());
                returnEntry = oldEntry;
            }
            return returnEntry;
        });

        // only the add() that inserted the entry arms a timeout: an entry that was already there is
        // covered by the add() that inserted it. It's armed after compute() returns, not inside it,
        // so the entry is visible first. From inside, schedule() can lose the CAS to a pending
        // timeout that then fires before the entry is visible, finds nothing to renew and ends
        // the chain
        if (current == entry) {
            schedule();
        }
    }

    void addSlotName(String rawName) {
        if (!executor.getServiceManager().isClusterSetup()) {
            return;
        }

        int slot = executor.getConnectionManager().calcSlot(rawName);
        slot2names.compute(slot, (k, v) -> {
            if (v == null) {
                v = Collections.newSetFromMap(new ConcurrentHashMap<>());
            }
            v.add(rawName);
            return v;
        });
    }
    
    @Override
    public void run(Timeout timeout) {
        scheduled.set(false);
        if (executor.getServiceManager().isShuttingDown()) {
            return;
        }

        if (name2entry.isEmpty()) {
            return;
        }

        schedule();
        execute();
    }

}
