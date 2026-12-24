package org.redisson;

import org.junit.jupiter.api.Test;
import org.redisson.api.RBoundedBlockingQueue;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

public class RedissonBoundedBlockingQueueTest extends RedisDockerTest {

    @Test
    public void testRemoveAllDuplicates() {
        RBoundedBlockingQueue<Integer> queue = redisson.getBoundedBlockingQueue("bounded-queue");
        assertThat(queue.trySetCapacity(5)).isTrue();
        assertThat(queue.addAll(Arrays.asList(1, 1, 2, 3, 3))).isTrue();
        assertThat(queue.remainingCapacity()).isZero();

        assertThat(queue.removeAll(Arrays.asList(1, 2))).isTrue();
        assertThat(queue).containsExactly(3, 3);
        assertThat(queue.remainingCapacity()).isEqualTo(3);

        assertThat(queue.remove(3)).isTrue();
        assertThat(queue).isEmpty();
        assertThat(queue.remainingCapacity()).isEqualTo(5);
    }

}
