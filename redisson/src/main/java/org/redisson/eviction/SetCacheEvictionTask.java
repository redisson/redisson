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
package org.redisson.eviction;

import org.redisson.api.RFuture;
import org.redisson.client.codec.LongCodec;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.command.CommandAsyncExecutor;

import java.util.Arrays;
import java.util.concurrent.CompletionStage;

/**
 * Eviction task for {@link org.redisson.RedissonSetCache}. Unlike
 * {@link ScoredSetEvictionTask} it publishes each expired value to the
 * expired channel after removing it, so that {@code SetExpiredListener}
 * instances can be notified. Removing first means a read-only replica fails
 * before anything is published.
 *
 * @author Nikita Koksharov
 *
 */
public class SetCacheEvictionTask extends EvictionTask {

    private final String name;
    private final String expiredChannelName;
    private final String publishCommand;

    public SetCacheEvictionTask(String name, String expiredChannelName,
                                CommandAsyncExecutor executor, String publishCommand) {
        super(executor);
        this.name = name;
        this.expiredChannelName = expiredChannelName;
        this.publishCommand = publishCommand;
    }

    @Override
    String getName() {
        return name;
    }

    @Override
    CompletionStage<Integer> execute() {
        RFuture<Integer> expiredFuture = executor.evalWriteNoRetryAsync(name, LongCodec.INSTANCE, RedisCommands.EVAL_INTEGER,
                "local expiredValues = redis.call('zrangebyscore', KEYS[1], 0, ARGV[1], 'limit', 0, ARGV[2]); "
              + "for i=1, #expiredValues, 5000 do "
                  + "redis.call('zrem', KEYS[1], unpack(expiredValues, i, math.min(i+4999, table.getn(expiredValues)))); "
              + "end; "
              + "for i, v in ipairs(expiredValues) do "
                  + "local msg = struct.pack('Lc0', string.len(v), v); "
                  + "local listeners = redis.call(ARGV[3], KEYS[2], msg); "
                  + "if (listeners == 0) then "
                      + "break;"
                  + "end; "
              + "end;"
              + "return #expiredValues;",
              Arrays.asList(name, expiredChannelName),
              System.currentTimeMillis(), keysLimit, publishCommand);

        return expiredFuture;
    }

}
