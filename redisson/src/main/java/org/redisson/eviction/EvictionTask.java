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

import io.netty.util.Timeout;
import io.netty.util.TimerTask;
import org.redisson.command.CommandAsyncExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

/**
 * 
 * @author Nikita Koksharov
 *
 */
abstract class EvictionTask implements TimerTask {

    private final Logger log = LoggerFactory.getLogger(getClass());
    
    final Deque<Integer> sizeHistory = new ArrayDeque<>();
    final int minDelay;
    final int maxDelay;
    final int keysLimit;
    
    int delay = 5;

    final CommandAsyncExecutor executor;

    volatile Timeout timeout;
    volatile boolean cancelled;

    EvictionTask(CommandAsyncExecutor executor) {
        this(executor,
                executor.getServiceManager().getCfg().getMinCleanUpDelay(),
                executor.getServiceManager().getCfg().getMaxCleanUpDelay(),
                executor.getServiceManager().getCfg().getCleanUpKeysAmount());
    }

    EvictionTask(CommandAsyncExecutor executor, int minDelay, int maxDelay, int keysLimit) {
        super();
        this.executor = executor;
        this.minDelay = minDelay;
        this.maxDelay = maxDelay;
        this.keysLimit = keysLimit;
        this.delay = minDelay;
    }

    public void schedule() {
        timeout = executor.getServiceManager().newTimeout(this, delay, TimeUnit.SECONDS);
    }

    public void cancel() {
        timeout.cancel();
        cancelled = true;
    }

    abstract CompletionStage<Integer> execute();
    
    abstract String getName();
    
    @Override
    public void run(Timeout timeout) {
        if (cancelled || executor.getServiceManager().isShuttingDown()) {
            return;
        }

        CompletionStage<Integer> future = execute();
        future.whenComplete((size, e) -> {
            if (e != null) {
                log.error("Unable to evict elements for '{}'", getName(), e);
                schedule();
                return;
            }

            log.debug("{} elements evicted. Object name: {}", size, getName());

            updateDelay(size);
            schedule();
        });
    }

    void updateDelay(int size) {
        // -1 means another instance holds the eviction latch and this run
        // evicted nothing. Count it as an empty run so the delay still
        // backs off; otherwise every losing instance keeps retrying at
        // the minimum delay and multiplies the eviction script load.
        if (size == -1) {
            size = 0;
        }

        if (sizeHistory.size() == 2) {
            if (sizeHistory.peekFirst() > sizeHistory.peekLast()
                    && sizeHistory.peekLast() > size) {
                delay = Math.min(maxDelay, (int) (delay*1.5));
            }

//                    if (sizeHistory.peekFirst() < sizeHistory.peekLast()
//                            && sizeHistory.peekLast() < size) {
//                        prevDelay = Math.max(minDelay, prevDelay/2);
//                    }

            if (sizeHistory.peekFirst().intValue() == sizeHistory.peekLast()
                    && sizeHistory.peekLast().intValue() == size) {
                if (size >= keysLimit) {
                    delay = Math.max(minDelay, delay/4);
                }
                if (size == 0) {
                    delay = Math.min(maxDelay, (int) (delay*1.5));
                }
            }

            sizeHistory.pollFirst();
        }

        sizeHistory.add(size);
    }

}
