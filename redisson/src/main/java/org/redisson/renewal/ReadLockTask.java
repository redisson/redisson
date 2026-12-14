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
import org.redisson.client.protocol.RedisCommand;
import org.redisson.client.protocol.decoder.ContainsDecoder;
import org.redisson.command.CommandAsyncExecutor;

import java.util.*;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 *
 * @author Nikita Koksharov
 *
 */
public class ReadLockTask extends LockTask {

    public ReadLockTask(long internalLockLeaseTime, CommandAsyncExecutor executor, int chunkSize, LongSupplier registrationIdGenerator) {
        super(internalLockLeaseTime, executor, chunkSize, registrationIdGenerator);
    }

    @Override
    CompletionStage<Void> renewChunk(Iterator<String> iter, int chunkSize, AtomicBoolean replicasLag) {
        Map<String, Map<Long, List<Long>>> name2threadIds = new HashMap<>();
        List<Object> args = new ArrayList<>();
        args.add(internalLockLeaseTime);

        List<Object> keys = new ArrayList<>(chunkSize);
        List<Object> keysArgs = new ArrayList<>(chunkSize);

        // Build chunk, skipping invalid entries
        while (iter.hasNext() && keys.size() < chunkSize) {
            String key = iter.next();

            ReadLockEntry entry = (ReadLockEntry) name2entry.get(key);
            if (entry == null) {
                continue;
            }

            Long threadId = entry.getFirstThreadId();
            if (threadId == null) {
                continue;
            }

            String keyPrefix = entry.getKeyPrefix(threadId);
            if (keyPrefix == null) {
                continue;
            }

            keys.add(key);
            keysArgs.add(key);
            keysArgs.add(keyPrefix);

            Map<Long, String> snapshot = new LinkedHashMap<>(entry.threadId2lockName);
            List<String> lockNames = new ArrayList<>(snapshot.values());
            args.add(lockNames.size());
            args.addAll(lockNames);

            Map<Long, List<Long>> threadIds = new LinkedHashMap<>();
            for (Long id : snapshot.keySet()) {
                // the ids of the holds the renewal is computed for, so a "gone" result removes
                // exactly those and a hold taken after it stays
                threadIds.put(id, entry.getRegistrationIds(id));
            }
            name2threadIds.put(key, threadIds);
        }

        // No valid entries found - signal completion
        if (keys.isEmpty()) {
            return null;
        }

        String firstName = keys.get(0).toString();

        CompletionStage<List<Object>> f = eval(replicasLag, firstName, LongCodec.INSTANCE,
                new RedisCommand<>("EVAL", new ContainsDecoder<>(keys)),
          "local result = {} " +
                "local argIdx = 2 " +
                "for i = 1, #KEYS, 2 do " +
                    "local anyAlive = false; " +
                    "local lockNamesCount = tonumber(ARGV[argIdx]); " +
                    "argIdx = argIdx + 1; " +
                    "for k = 1, lockNamesCount do " +
                        "local counter = redis.call('hget', KEYS[i], ARGV[argIdx]); " +
                        "if (counter ~= false) then " +
                            "anyAlive = true; " +
                            "for c=counter, 1, -1 do " +
                                "local timeoutKey = KEYS[i+1] .. ':' .. ARGV[argIdx] .. ':rwlock_timeout:' .. c; " +
                                "if (redis.call('pttl', timeoutKey) < tonumber(ARGV[1])) then " +
                                    "redis.call('pexpire', timeoutKey, ARGV[1]); " +
                                "end; " +
                            "end; " +
                        "end; " +
                        "argIdx = argIdx + 1; " +
                    "end; " +
                    "if (anyAlive) then " +
                        "if (redis.call('pttl', KEYS[i]) < tonumber(ARGV[1])) then " +
                            "redis.call('pexpire', KEYS[i], ARGV[1]); " +
                        "end; " +
                        "table.insert(result, 1); " +
                    "else " +
                        "table.insert(result, 0); " +
                    "end; " +
                "end; " +
                "return result;",
                keysArgs,
                args.toArray());

        return f.thenAccept(existingNames -> {
            keys.removeAll(existingNames);
            for (Object k : keys) {
                String key = k.toString();
                Map<Long, List<Long>> threadIds = name2threadIds.get(key);
                if (threadIds != null) {
                    threadIds.forEach((threadId, registrationIds) ->
                            cancelExpirationRenewal(key, threadId, registrationIds));
                }
            }
        });
    }

    public void add(String rawName, String lockName, long threadId, String keyPrefix) {
        ReadLockEntry entry = new ReadLockEntry();
        entry.addThreadId(threadId, lockName, keyPrefix, nextRegistrationId());

        // The insert and the update of an entry that is already there are one compute(), as in
        // RenewalTask.add, which cannot be used here because it does not pass the key prefix. A
        // cancel removes an entry in a compute() too, when its last thread leaves. An update made
        // after the map call would add this thread to an entry that another reader's unlock has
        // just removed from the map: the read lock would be held and never renewed
        LockEntry current = name2entry.compute(rawName, (k, oldEntry) -> {
            addSlotName(rawName);

            if (oldEntry == null) {
                return entry;
            }
            ((ReadLockEntry) oldEntry).addThreadId(threadId, lockName, keyPrefix, nextRegistrationId());
            return oldEntry;
        });

        // only the add() that inserted the entry arms a timeout, after compute() returns: see
        // RenewalTask.add
        if (current == entry) {
            schedule();
        }
    }

}
