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

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;

/**
 *
 * @author Nikita Koksharov
 *
 */
public class LockEntry {

    final Queue<Long> threadsQueue = new ConcurrentLinkedQueue<>();
    // every acquire of a thread registers its hold under an id of its own, so the holds of a thread
    // are its ids and a cancel names the ids it removes, which makes it idempotent
    final Map<Long, Deque<Long>> threadId2registration = new ConcurrentHashMap<>();
    final Map<Long, String> threadId2lockName = new ConcurrentHashMap<>();
    private final Set<Long> claimedRegistrations = ConcurrentHashMap.newKeySet();

    LockEntry() {
        super();
    }

    public String getLockName(long threadId) {
        return threadId2lockName.get(threadId);
    }

    /**
     * Returns the ids of the holds of the thread, the oldest one first,
     * or an empty list if the thread is not registered.
     */
    public List<Long> getRegistrationIds(long threadId) {
        Deque<Long> ids = threadId2registration.get(threadId);
        if (ids == null) {
            return Collections.emptyList();
        }
        return new ArrayList<>(ids);
    }

    /**
     * Returns the id of the hold the thread took last, or {@code null} if it is not registered.
     */
    public Long getNewestRegistrationId(long threadId) {
        Deque<Long> ids = threadId2registration.get(threadId);
        if (ids == null) {
            return null;
        }
        return ids.peekLast();
    }

    /**
     * Claims the newest registration not already assigned to an unlock. The hold stays
     * registered until the reply arrives, so a pending unlock does not stop its renewal.
     */
    public Long claimNewestRegistrationId(long threadId) {
        AtomicReference<Long> claimed = new AtomicReference<>();
        threadId2registration.computeIfPresent(threadId, (t, ids) -> {
            Iterator<Long> iter = ids.descendingIterator();
            while (iter.hasNext()) {
                Long id = iter.next();
                if (claimedRegistrations.add(id)) {
                    claimed.set(id);
                    break;
                }
            }
            return ids;
        });
        return claimed.get();
    }

    public void addThreadId(long threadId, String lockName, long registrationId) {
        threadId2registration.compute(threadId, (t, ids) -> {
            if (ids == null) {
                ids = new ConcurrentLinkedDeque<>();
                threadsQueue.add(threadId);
            }
            ids.add(registrationId);
            return ids;
        });
        threadId2lockName.putIfAbsent(threadId, lockName);
    }

    /**
     * Removes exactly the given registrations. An id that the thread no longer holds removes
     * nothing, so a cancel that is repeated, or arrives after the thread released and took the
     * lock again, cannot remove another hold.
     */
    public void removeRegistrations(long threadId, Collection<Long> registrationIds) {
        threadId2registration.computeIfPresent(threadId, (t, ids) -> {
            ids.removeAll(registrationIds);
            claimedRegistrations.removeAll(registrationIds);
            if (ids.isEmpty()) {
                removeThread(threadId);
                return null;
            }
            return ids;
        });
    }

    private void removeThread(long threadId) {
        threadsQueue.removeIf(v -> v == threadId);
        threadId2lockName.remove(threadId);
        onThreadRemoved(threadId);
    }

    void onThreadRemoved(long threadId) {
    }

    public boolean hasNoThreads() {
        return threadsQueue.isEmpty();
    }

    public Long getFirstThreadId() {
        return threadsQueue.peek();
    }

}
