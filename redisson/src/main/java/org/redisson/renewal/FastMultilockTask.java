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

import org.redisson.client.codec.LongCodec;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.command.CommandAsyncExecutor;

import java.util.*;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 *
 * @author Nikita Koksharov
 *
 */
public class FastMultilockTask extends LockTask {

    public FastMultilockTask(long internalLockLeaseTime, CommandAsyncExecutor executor, int chunkSize, LongSupplier registrationIdGenerator) {
        super(internalLockLeaseTime, executor, chunkSize, registrationIdGenerator);
    }

    @Override
    CompletionStage<Void> renewChunk(Iterator<String> iter, int chunkSize, AtomicBoolean replicasLag) {
        while (iter.hasNext()) {
            String name = iter.next();

            FastMultilockEntry entry = (FastMultilockEntry) name2entry.get(name);
            if (entry == null) {
                continue;
            }

            List<Long> threadIds = new ArrayList<>();
            List<String> lockNames = new ArrayList<>();
            List<Collection<String>> fields = new ArrayList<>();
            List<List<Long>> registrationIds = new ArrayList<>();
            for (Long threadId : entry.threadsQueue) {
                String lockName = entry.getLockName(threadId);
                if (lockName == null) {
                    continue;
                }
                for (Map.Entry<Collection<String>, List<Long>> hold : entry.getRegistrationIdsByFields(threadId).entrySet()) {
                    threadIds.add(threadId);
                    lockNames.add(lockName);
                    fields.add(hold.getKey());
                    registrationIds.add(hold.getValue());
                }
            }
            if (threadIds.isEmpty()) {
                continue;
            }

            int holdsPerScript = Math.max(chunkSize, 1);
            AtomicInteger sent = new AtomicInteger();
            return repeat(() -> {
                int from = sent.getAndAdd(holdsPerScript);
                if (from >= threadIds.size()) {
                    return null;
                }
                int to = Math.min(from + holdsPerScript, threadIds.size());
                return renewHolds(name, threadIds.subList(from, to), lockNames.subList(from, to),
                                    fields.subList(from, to), registrationIds.subList(from, to), replicasLag);
            });
        }

        return null;
    }

    private CompletionStage<Void> renewHolds(String name, List<Long> threadIds, List<String> lockNames,
                                             List<Collection<String>> fields, List<List<Long>> registrationIds,
                                             AtomicBoolean replicasLag) {
        List<Object> args = new ArrayList<>();
        args.add(internalLockLeaseTime);
        args.add(System.currentTimeMillis());
        for (int i = 0; i < threadIds.size(); i++) {
            args.add(lockNames.get(i));
            args.add(fields.get(i).size());
            args.addAll(fields.get(i));
        }

        CompletionStage<List<Long>> f = eval(replicasLag, name, LongCodec.INSTANCE, RedisCommands.EVAL_LONG_LIST,
                    "local leaseTime = tonumber(ARGV[1]);" +
                    "local currentTime = tonumber(ARGV[2]);" +
                    "local newExpireTime = leaseTime + currentTime;" +
                    "local exists = redis.call('exists',KEYS[1]);" +
                    "local result = {};" +
                    "local renewed = 0;" +
                    "local idx = 3;" +
                    "while idx <= #ARGV do " +
                    "   local lockThread = ARGV[idx];" +
                    "   local last = idx + 1 + tonumber(ARGV[idx + 1]);" +
                    "   local held = exists;" +
                    "   for i=idx + 2, last, 1 do " +
                    "       if(held == 1 and redis.call('hget', KEYS[1], ARGV[i]) ~= lockThread) then " +
                    "           held = 0;" +
                    "       end;" +
                    "   end; " +
                    "   if(held == 1) then " +
                    "       for i=idx + 2, last, 1 do " +
                    "           local expireFieldName = ARGV[i]..':'..lockThread..':expire_time';" +
                    "           local expireTime = redis.call('hget', KEYS[1], expireFieldName);" +
                    "           if(expireTime == false or tonumber(expireTime) < newExpireTime) then " +
                    "               redis.call('hset', KEYS[1], expireFieldName, newExpireTime);" +
                    "           end;" +
                    "       end; " +
                    "       renewed = 1;" +
                    "   end;" +
                    "   table.insert(result, held);" +
                    "   idx = last + 1;" +
                    "end;" +
                    "if(renewed == 1 and redis.call('pttl',KEYS[1]) < leaseTime) then " +
                    "   redis.call('pexpire',KEYS[1], leaseTime);" +
                    "end;" +
                    "return result;",
            Collections.singletonList(name),
            args.toArray());

        return f.thenAccept(held -> {
            for (int i = 0; i < threadIds.size(); i++) {
                if (held.get(i) == 0) {
                    cancelExpirationRenewal(name, threadIds.get(i), registrationIds.get(i));
                }
            }
        });
    }

    public void add(String rawName, String lockName, long threadId, Collection<String> fields) {
        FastMultilockEntry entry = new FastMultilockEntry();
        entry.addThreadId(threadId, lockName, fields, nextRegistrationId());

        LockEntry current = name2entry.compute(rawName, (k, oldEntry) -> {
            addSlotName(rawName);

            if (oldEntry == null) {
                return entry;
            }
            ((FastMultilockEntry) oldEntry).addThreadId(threadId, lockName, fields, nextRegistrationId());
            return oldEntry;
        });

        if (current == entry) {
            schedule();
        }
    }

    void cancelFieldsRenewal(String name, Long threadId, Collection<String> fields) {
        name2entry.compute(name, (unused, task) -> {
            if (task == null) {
                return null;
            }

            FastMultilockEntry entry = (FastMultilockEntry) task;
            if (threadId != null) {
                List<Long> ids = entry.getRegistrationIdsByFields(threadId).get(fields);
                if (ids != null) {
                    entry.removeRegistrations(threadId, Collections.singletonList(ids.get(ids.size() - 1)));
                }
            } else {
                for (Long id : new ArrayList<>(entry.threadsQueue)) {
                    List<Long> ids = entry.getRegistrationIdsByFields(id).get(fields);
                    if (ids != null) {
                        entry.removeRegistrations(id, ids);
                    }
                }
            }

            if (entry.hasNoThreads()) {
                removeSlotName(name);
                return null;
            }
            return entry;
        });
    }

}
