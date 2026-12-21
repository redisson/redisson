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

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 *
 * @author Nikita Koksharov
 *
 */
public class RedissonSemaphoreEntry implements PubSubEntry<RedissonSemaphoreEntry> {

    /**
     * Listener of a parked waiter. It says how many permits the waiter wants,
     * so that a waiter which wants fewer than are free can be found.
     */
    public static final class PermitsListener implements Runnable {

        private final int permits;
        private final Runnable listener;

        public PermitsListener(int permits, Runnable listener) {
            this.permits = permits;
            this.listener = Objects.requireNonNull(listener, "listener");
        }

        @Override
        public void run() {
            listener.run();
        }
    }

    private volatile int counter;

    private final Semaphore latch = new Semaphore(0);
    private final CompletableFuture<RedissonSemaphoreEntry> promise;
    private final ConcurrentLinkedQueue<PermitsListener> listeners;
    private final AtomicInteger wakeUps = new AtomicInteger();

    public RedissonSemaphoreEntry(CompletableFuture<RedissonSemaphoreEntry> promise) {
        this(promise, new ConcurrentLinkedQueue<>());
    }

    RedissonSemaphoreEntry(CompletableFuture<RedissonSemaphoreEntry> promise,
                           ConcurrentLinkedQueue<PermitsListener> listeners) {
        this.promise = Objects.requireNonNull(promise, "promise");
        this.listeners = Objects.requireNonNull(listeners, "listeners");
    }

    public int acquired() {
        return counter;
    }

    @Override
    public void acquire() {
        counter++;
    }

    @Override
    public void acquire(int permits) {
        counter += permits;
    }

    @Override
    public int release() {
        return --counter;
    }

    @Override
    public CompletableFuture<RedissonSemaphoreEntry> getPromise() {
        return promise;
    }

    public Semaphore getLatch() {
        return latch;
    }

    public void addListener(PermitsListener listener) {
        listeners.add(listener);

        if (latch.tryAcquire()) {
            wakeWaiters(1);
        }
    }

    public boolean removeListener(PermitsListener listener) {
        return listeners.remove(listener);
    }

    public void awaitWakeUp(int permits) throws InterruptedException {
        // the thread parks as a waiter whose listener gives the signal it waits for
        Semaphore signal = new Semaphore(0);
        PermitsListener waiter = new PermitsListener(permits, signal::release);
        addListener(waiter);
        try {
            signal.acquire();
        } catch (InterruptedException e) {
            // taken out of the queue as it was interrupted, by a wake-up or a hand-over: the wake-up
            // goes to the next waiter
            if (!removeListener(waiter)) {
                wakeWaiters(1);
            }
            throw e;
        }
    }

    public boolean awaitWakeUp(int permits, long time, TimeUnit unit) throws InterruptedException {
        // the thread parks as a waiter whose listener gives the signal it waits for
        Semaphore signal = new Semaphore(0);
        PermitsListener waiter = new PermitsListener(permits, signal::release);
        addListener(waiter);
        boolean woken;
        try {
            woken = signal.tryAcquire(time, unit);
        } catch (InterruptedException e) {
            // taken out of the queue as it was interrupted, by a wake-up or a hand-over: the wake-up
            // goes to the next waiter
            if (!removeListener(waiter)) {
                wakeWaiters(1);
            }
            throw e;
        }

        // not woken and still parked: the time is over. Taken out by a wake-up as the time ended: it is woken
        return woken || !removeListener(waiter);
    }

    public void wakeWaiters(int amount) {
        if (amount <= 0) {
            return;
        }

        // One wake-up runs one listener
        if (wakeUps.getAndAdd(amount) > 0) {
            return;
        }
        try {
            do {
                PermitsListener waiter = listeners.poll();
                if (waiter != null) {
                    waiter.run();
                } else {
                    latch.release();
                    // A waiter that parked since the look for it may have looked into the latch before
                    // the wake-up was there
                    if (!listeners.isEmpty() && latch.tryAcquire()) {
                        wakeUps.incrementAndGet();
                    }
                }
            } while (wakeUps.decrementAndGet() > 0);
        } catch (Exception | Error e) {
            wakeUps.set(0);
            throw e;
        }
    }

    public void wakeWaiterWantingLessThan(int permits) {
        // nobody waits for less than one permit, and this is the common case: the queue is not searched
        if (permits <= 1) {
            return;
        }

        PermitsListener waiter;
        do {
            waiter = null;
            for (PermitsListener candidate : listeners) {
                // of those that want the same, the one that parked first
                if (candidate.permits < permits && (waiter == null || candidate.permits < waiter.permits)) {
                    waiter = candidate;
                }
            }
            // taken out by a wake-up or by its own timeout since it was found: the search starts again
        } while (waiter != null && !listeners.remove(waiter));
        if (waiter != null) {
            waiter.run();
        }
    }
}
