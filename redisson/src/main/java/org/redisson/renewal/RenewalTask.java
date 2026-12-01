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
import org.redisson.command.CommandAsyncExecutor;
import org.redisson.misc.AsyncIteratorUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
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
abstract class RenewalTask implements TimerTask {

    private final Logger log = LoggerFactory.getLogger(getClass());
    
    final CommandAsyncExecutor executor;

    private final AtomicBoolean scheduled = new AtomicBoolean();

    final Map<Integer, Set<String>> slot2names = new ConcurrentHashMap<>();
    final Map<String, LockEntry> name2entry = new ConcurrentHashMap<>();

    final long internalLockLeaseTime;
    final int chunkSize;

    private final AtomicLong registrationCounter = new AtomicLong();

    // Every acquire registers its hold under a new id, so a renewal result computed for an earlier hold
    // cannot cancel a later one (see cancelExpirationRenewal).
    long nextRegistrationId() {
        return registrationCounter.incrementAndGet();
    }

    public void schedule() {
        if (!scheduled.compareAndSet(false, true)) {
            return;
        }

        long internalLockLeaseTime = executor.getServiceManager().getCfg().getLockWatchdogTimeout();
        executor.getServiceManager().newTimeout(this, internalLockLeaseTime / 3, TimeUnit.MILLISECONDS);
    }

    RenewalTask(long internalLockLeaseTime,
                    CommandAsyncExecutor executor, int chunkSize) {
        this.executor = executor;
        this.internalLockLeaseTime = internalLockLeaseTime;
        this.chunkSize = chunkSize;
    }

    final CompletionStage<Void> execute() {
        if (name2entry.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        if (!executor.getServiceManager().isClusterSetup()) {
            return renew(name2entry.keySet().iterator(), chunkSize);
        }

        return renewSlots(slot2names.values().iterator(), chunkSize);
    }

    private CompletionStage<Void> renewSlots(Iterator<Set<String>> iter, int chunkSize) {
        return AsyncIteratorUtils.forEachAsync(iter,
                names -> renew(names.iterator(), chunkSize));
    }

    abstract CompletionStage<Void> renew(Iterator<String> iter, int chunkSize);

    void cancelExpirationRenewal(String name, Long threadId) {
        cancelExpirationRenewal(name, threadId, null);
    }

    /**
     * Cancels the renewal of the holds of the thread.
     *
     * @param registrationId the registration a renewal result was computed for. The thread can release
     *          and retake the lock before the result arrives, so the cancel applies only if that
     *          registration is still the latest one. {@code null} cancels the latest registration.
     */
    void cancelExpirationRenewal(String name, Long threadId, Long registrationId) {
        name2entry.compute(name, (unused, task) -> {
            if (task == null) {
                return null;
            }

            if (registrationId != null && !task.hasRegistration(threadId, registrationId)) {
                return task;
            }

            if (threadId != null) {
                task.removeThreadId(threadId);
            }

            if (threadId == null || task.hasNoThreads()) {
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
                return null;
            }
            return task;
        });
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
        // cleared before the renewal round, not after it completes: a lock added during a slow
        // round then arms its own timeout instead of waiting for the round plus a period, and the
        // round's own schedule() loses the CAS. The cost: rounds overlap while one outlasts a
        // period. They still can't start more often than once per period, because only one
        // timeout is ever pending
        scheduled.set(false);
        if (executor.getServiceManager().isShuttingDown()) {
            return;
        }

        CompletionStage<Void> future = execute();
        future.whenComplete((result, e) -> {
            if (e != null) {
                log.error("Can't update locks {} expiration", name2entry.keySet(), e);
            }

            if (!name2entry.isEmpty()) {
                schedule();
            }
        });
    }

}
