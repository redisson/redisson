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
package org.redisson;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/**
 *
 * @author Nikita Koksharov
 *
 */
public class RedissonLockEntry implements PubSubEntry<RedissonLockEntry> {

    private volatile int counter;

    private final Semaphore latch;
    private final CompletableFuture<RedissonLockEntry> promise;
    private final ConcurrentLinkedQueue<Runnable> listeners = new ConcurrentLinkedQueue<Runnable>();
    private final AtomicInteger wakeUps = new AtomicInteger();

    public RedissonLockEntry(CompletableFuture<RedissonLockEntry> promise) {
        super();
        this.latch = new Semaphore(0);
        this.promise = promise;
    }

    public int acquired() {
        return counter;
    }

    public void acquire() {
        counter++;
    }
    public void acquire(int permits) {
        counter+=permits;
    }

    public int release() {
        return --counter;
    }

    public CompletableFuture<RedissonLockEntry> getPromise() {
        return promise;
    }

    public void addListener(Runnable listener) {
        listeners.add(listener);

        if (latch.tryAcquire()) {
            tryRunListener();
        }
    }

    public void tryRunListener() {
        // One call runs one listener. A call that arrives while another one is running, from a
        // listener that passes its wake-up on or from another thread, is only counted here and
        // is run by the loop of the running call. So a row of listeners that pass on doesn't
        // grow the stack
        if (wakeUps.getAndIncrement() > 0) {
            return;
        }
        try {
            do {
                Runnable runnableToExecute = listeners.poll();
                if (runnableToExecute != null) {
                    runnableToExecute.run();
                }
            } while (wakeUps.decrementAndGet() > 0);
        } catch (Exception | Error e) {
            // a listener that failed doesn't stop later calls; the calls counted meanwhile are dropped
            wakeUps.set(0);
            throw e;
        }
    }

    public void tryRunAllListeners() {
        while (true) {
            Runnable runnableToExecute = listeners.poll();
            if (runnableToExecute == null) {
                break;
            }
            runnableToExecute.run();
        }
    }

    public boolean removeListener(Runnable listener) {
        return listeners.remove(listener);
    }

    public Semaphore getLatch() {
        return latch;
    }

    @Override
    public String toString() {
        return "RedissonLockEntry{" +
                "counter=" + counter +
                '}';
    }
}
