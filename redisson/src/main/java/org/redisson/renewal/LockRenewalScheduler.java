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

import org.redisson.command.CommandAsyncExecutor;

import java.util.Collection;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 *
 * @author Nikita Koksharov
 *
 */
public final class LockRenewalScheduler {

    private final AtomicReference<LockTask> reference = new AtomicReference<>();
    private final AtomicReference<FastMultilockTask> multilockReference = new AtomicReference<>();
    private final AtomicReference<ReadLockTask> readLockReference = new AtomicReference<>();
    private final AtomicReference<FairLockWaiterTask> fairLockWaiterReference = new AtomicReference<>();
    private final CommandAsyncExecutor executor;

    private final int batchSize;
    private final long internalLockLeaseTime;

    // one counter for every registration id: a read lock cancels in the lock and in the read lock
    // renewal task, so an id must not name a hold of the other task
    private final AtomicLong registrationCounter = new AtomicLong();

    long nextRegistrationId() {
        return registrationCounter.incrementAndGet();
    }

    public LockRenewalScheduler(CommandAsyncExecutor executor) {
        this.executor = executor;
        this.internalLockLeaseTime = executor.getServiceManager().getCfg().getLockWatchdogTimeout();
        this.batchSize = executor.getServiceManager().getCfg().getLockWatchdogBatchSize();
    }

    public void renewReadLock(String name, Long threadId, String lockName, String keyPrefix) {
        readLockReference.compareAndSet(null, new ReadLockTask(internalLockLeaseTime, executor, batchSize, this::nextRegistrationId));
        ReadLockTask task = readLockReference.get();
        task.add(name, lockName, threadId, keyPrefix);
    }

    public void renewFastMultiLock(String name, Long threadId, String lockName, Collection<String> fields) {
        multilockReference.compareAndSet(null, new FastMultilockTask(internalLockLeaseTime, executor, this::nextRegistrationId));
        FastMultilockTask task = multilockReference.get();
        task.add(name, lockName, threadId, fields);
    }

    public void renewLock(String name, Long threadId, String lockName) {
        reference.compareAndSet(null, new LockTask(internalLockLeaseTime, executor, batchSize, this::nextRegistrationId));
        LockTask task = reference.get();
        task.add(name, lockName, threadId);
    }

    public void renewFairLockWaiter(String name, String aliveSetName, String timeoutSetName, Long threadId, String lockName) {
        fairLockWaiterReference.compareAndSet(null, new FairLockWaiterTask(internalLockLeaseTime, executor, batchSize, this::nextRegistrationId));
        FairLockWaiterTask task = fairLockWaiterReference.get();
        task.add(name, aliveSetName, timeoutSetName, lockName, threadId);
    }

    public void cancelFairLockWaiterRenewal(String name, Long threadId) {
        FairLockWaiterTask task = fairLockWaiterReference.get();
        if (task != null) {
            task.cancelExpirationRenewal(name, threadId);
        }
    }

    public void cancelReadLockRenewal(String name, Long threadId, Long registrationId) {
        ReadLockTask rtask = readLockReference.get();
        if (rtask != null) {
            cancel(rtask, name, threadId, registrationId);
        }
    }

    public void cancelFastMultilockRenewl(String name, Long threadId, Long registrationId) {
        FastMultilockTask mtask = multilockReference.get();
        if (mtask != null) {
            cancel(mtask, name, threadId, registrationId);
        }
    }

    public void cancelLockRenewal(String name, Long threadId, Long registrationId) {
        LockTask task = reference.get();
        if (task != null) {
            cancel(task, name, threadId, registrationId);
        }
    }

    /**
     * Cancels exactly the registration the operation read when it was started. A {@code null}
     * registration removes nothing when the thread is named — it holds no registration, and the
     * cancel must not touch the registration of another hold of the thread — and the whole
     * entry when the thread is not named either (forceUnlock).
     */
    private static void cancel(RenewalTask task, String name, Long threadId, Long registrationId) {
        if (registrationId != null) {
            task.cancelExpirationRenewal(name, threadId, Collections.singletonList(registrationId));
        } else if (threadId == null) {
            task.cancelExpirationRenewal(name, null);
        }
    }

    public Long getLockRegistrationId(String name, long threadId) {
        return getRegistrationId(reference.get(), name, threadId);
    }

    public Long getReadLockRegistrationId(String name, long threadId) {
        return getRegistrationId(readLockReference.get(), name, threadId);
    }

    public Long getFastMultilockRegistrationId(String name, long threadId) {
        return getRegistrationId(multilockReference.get(), name, threadId);
    }

    public Long claimLockRegistrationId(String name, long threadId) {
        return claimRegistrationId(reference.get(), name, threadId);
    }

    public Long claimReadLockRegistrationId(String name, long threadId) {
        return claimRegistrationId(readLockReference.get(), name, threadId);
    }

    public Long claimFastMultilockRegistrationId(String name, long threadId) {
        return claimRegistrationId(multilockReference.get(), name, threadId);
    }

    private Long claimRegistrationId(RenewalTask task, String name, long threadId) {
        if (task == null) {
            return null;
        }
        LockEntry entry = task.name2entry.get(name);
        if (entry == null) {
            return null;
        }
        return entry.claimNewestRegistrationId(threadId);
    }

    private Long getRegistrationId(RenewalTask task, String name, long threadId) {
        if (task == null) {
            return null;
        }
        LockEntry entry = task.name2entry.get(name);
        if (entry == null) {
            return null;
        }
        return entry.getNewestRegistrationId(threadId);
    }

    public boolean isLockRenewed(String name, long threadId) {
        return isRenewed(reference.get(), name, threadId);
    }

    private boolean isRenewed(RenewalTask task, String name, long threadId) {
        if (task == null) {
            return false;
        }
        LockEntry entry = task.name2entry.get(name);
        return entry != null && entry.getLockName(threadId) != null;
    }

}
