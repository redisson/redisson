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

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A run that loses the eviction latch (size -1) evicted nothing, so it must
 * count toward the empty-run backoff like a run that evicted 0 elements.
 * Needs no Redis.
 */
public class EvictionTaskTest {

    private EvictionTask task() {
        return new EvictionTask(null, 5, 1800, 1000) {
            @Override
            CompletionStage<Integer> execute() {
                return CompletableFuture.completedFuture(-1);
            }

            @Override
            String getName() {
                return "test";
            }
        };
    }

    @Test
    public void testLatchLossBacksOffLikeEmptyRun() {
        EvictionTask task = task();

        task.updateDelay(-1);
        task.updateDelay(-1);
        assertThat(task.delay).isEqualTo(5);

        task.updateDelay(-1);
        assertThat(task.delay).isEqualTo(7);
    }

    @Test
    public void testEmptyRunStillBacksOff() {
        EvictionTask task = task();

        task.updateDelay(0);
        task.updateDelay(0);
        task.updateDelay(0);

        assertThat(task.delay).isEqualTo(7);
    }
}
