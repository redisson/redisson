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
package org.redisson.transaction.operation.set;

import org.redisson.client.codec.Codec;
import org.redisson.command.CommandAsyncExecutor;
import org.redisson.transaction.RedissonTransactionalLock;

/**
 * Releases the lock of a value which wasn't changed by the transaction.
 *
 */
public class UnlockOperation extends SetOperation {

    private final String lockName;
    private final String transactionId;

    public UnlockOperation(String name, Codec codec, String lockName, String transactionId, long threadId) {
        super(name, codec, transactionId, threadId);
        this.lockName = lockName;
        this.transactionId = transactionId;
    }

    @Override
    public void commit(CommandAsyncExecutor commandExecutor) {
        unlock(commandExecutor);
    }

    @Override
    public void rollback(CommandAsyncExecutor commandExecutor) {
        unlock(commandExecutor);
    }

    private void unlock(CommandAsyncExecutor commandExecutor) {
        new RedissonTransactionalLock(commandExecutor, lockName, transactionId).unlockAsync(threadId);
    }

}
