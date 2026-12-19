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

    // one counter for the registration ids of every task. Ids are compared inside one task only
    // (a renewal result removes the ids its round recorded), so a counter per task would do as well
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
        multilockReference.compareAndSet(null, new FastMultilockTask(internalLockLeaseTime, executor, batchSize, this::nextRegistrationId));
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

    public void cancelReadLockRenewal(String name, Long threadId) {
        ReadLockTask rtask = readLockReference.get();
        if (rtask != null) {
            rtask.cancelExpirationRenewal(name, threadId);
        }
    }

    public void cancelFastMultilockRenewl(String name, Long threadId, Collection<String> fields) {
        FastMultilockTask mtask = multilockReference.get();
        if (mtask != null) {
            mtask.cancelFieldsRenewal(name, threadId, fields);
        }
    }

    public void cancelLockRenewal(String name, Long threadId) {
        LockTask task = reference.get();
        if (task != null) {
            task.cancelExpirationRenewal(name, threadId);
        }
    }

    // the three getters below are read by tests only

    public Long getLockRegistrationId(String name, long threadId) {
        return getRegistrationId(reference.get(), name, threadId);
    }

    public Long getReadLockRegistrationId(String name, long threadId) {
        return getRegistrationId(readLockReference.get(), name, threadId);
    }

    public Long getFastMultilockRegistrationId(String name, long threadId) {
        return getRegistrationId(multilockReference.get(), name, threadId);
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

    public boolean isReadLockRenewed(String name, long threadId) {
        return isRenewed(readLockReference.get(), name, threadId);
    }

    public boolean isFastMultilockRenewed(String name, long threadId, Collection<String> fields) {
        FastMultilockTask task = multilockReference.get();
        if (task == null) {
            return false;
        }
        FastMultilockEntry entry = (FastMultilockEntry) task.name2entry.get(name);
        return entry != null && entry.getRegistrationIdsByFields(threadId).containsKey(fields);
    }

    private boolean isRenewed(RenewalTask task, String name, long threadId) {
        if (task == null) {
            return false;
        }
        LockEntry entry = task.name2entry.get(name);
        return entry != null && entry.getLockName(threadId) != null;
    }

}
