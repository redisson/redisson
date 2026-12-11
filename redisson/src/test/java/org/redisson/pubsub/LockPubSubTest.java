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
package org.redisson.pubsub;

import org.junit.jupiter.api.Test;
import org.redisson.RedissonLockEntry;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A READ_UNLOCK message must not be lost when no reader is queued on the latch
 * yet: a reader that subscribed and retried, but has not started waiting, still
 * has to be woken. Needs no Redis.
 */
public class LockPubSubTest {

    private final LockPubSub pubSub = new LockPubSub(null);

    @Test
    public void testReadUnlockWithNoQueuedWaiterReleasesOnePermit() throws InterruptedException {
        RedissonLockEntry entry = new RedissonLockEntry(new CompletableFuture<>());

        pubSub.onMessage(entry, LockPubSub.READ_UNLOCK_MESSAGE);

        // the late waiter consumes the permit instead of waiting for the old TTL
        assertThat(entry.getLatch().tryAcquire(1, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    public void testReadUnlockRunsAllListeners() {
        RedissonLockEntry entry = new RedissonLockEntry(new CompletableFuture<>());
        boolean[] ran = new boolean[2];
        entry.addListener(() -> ran[0] = true);
        entry.addListener(() -> ran[1] = true);

        pubSub.onMessage(entry, LockPubSub.READ_UNLOCK_MESSAGE);

        assertThat(ran).containsExactly(true, true);
    }
}
