package org.redisson;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBlockingDeque;
import org.redisson.api.RDelayedQueue;
import org.redisson.api.RDeque;
import org.redisson.api.RPriorityBlockingQueue;
import org.redisson.api.RPriorityDeque;
import org.redisson.api.RPriorityQueue;
import org.redisson.api.RQueue;
import org.redisson.api.RSet;
import org.redisson.api.RedissonClient;
import org.redisson.api.queue.DequeMoveArgs;
import org.redisson.config.Config;
import org.redisson.config.PrefixNameMapper;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Methods moving an element to another object, defined by its name,
 * should apply the name mapper to the name of the destination.
 */
public class RedissonNameMapperDestinationTest extends RedisDockerTest {

    private RedissonClient client;

    @BeforeEach
    public void createClient() {
        Config config = createConfig();
        PrefixNameMapper mapper = new PrefixNameMapper();
        mapper.setPrefix("mapped:");
        config.useSingleServer().setNameMapper(mapper);
        client = Redisson.create(config);
    }

    @AfterEach
    public void shutdownClient() {
        client.shutdown();
    }

    private void assertMovedToMappedList() {
        assertThat(client.getQueue("dest").readAll()).containsExactly("x");
        assertThat(redisson.getQueue("mapped:dest").readAll()).containsExactly("x");
        assertThat(redisson.getKeys().countExists("dest")).isZero();
    }

    @Test
    public void testQueuePollLastAndOfferFirstTo() {
        RQueue<String> queue = client.getQueue("source");
        queue.add("x");

        assertThat(queue.pollLastAndOfferFirstTo("dest")).isEqualTo("x");
        assertMovedToMappedList();
    }

    @Test
    public void testDequePollLastAndOfferFirstTo() {
        RDeque<String> deque = client.getDeque("source");
        deque.add("x");

        assertThat(deque.pollLastAndOfferFirstTo("dest")).isEqualTo("x");
        assertMovedToMappedList();
    }

    @Test
    public void testPriorityQueuePollLastAndOfferFirstTo() {
        RPriorityQueue<String> queue = client.getPriorityQueue("source");
        queue.add("x");

        assertThat(queue.pollLastAndOfferFirstTo("dest")).isEqualTo("x");
        assertMovedToMappedList();
    }

    @Test
    public void testPriorityDequePollLastAndOfferFirstTo() {
        RPriorityDeque<String> deque = client.getPriorityDeque("source");
        deque.add("x");

        assertThat(deque.pollLastAndOfferFirstTo("dest")).isEqualTo("x");
        assertMovedToMappedList();
    }

    @Test
    public void testPriorityBlockingQueuePollLastAndOfferFirstTo() throws InterruptedException {
        RPriorityBlockingQueue<String> queue = client.getPriorityBlockingQueue("source");
        queue.add("x");

        assertThat(queue.pollLastAndOfferFirstTo("dest", 1, TimeUnit.SECONDS)).isEqualTo("x");
        assertMovedToMappedList();
    }

    @Test
    public void testDelayedQueuePollLastAndOfferFirstTo() {
        RQueue<String> queue = client.getQueue("source");
        RDelayedQueue<String> delayedQueue = client.getDelayedQueue(queue);
        try {
            delayedQueue.offer("x", 1, TimeUnit.HOURS);

            assertThat(delayedQueue.pollLastAndOfferFirstTo("dest")).isEqualTo("x");
            assertMovedToMappedList();
        } finally {
            delayedQueue.destroy();
        }
    }

    @Test
    public void testDequeMove() {
        RDeque<String> deque = client.getDeque("source");
        deque.add("x");

        assertThat(deque.move(DequeMoveArgs.pollLast().addFirstTo("dest"))).isEqualTo("x");
        assertMovedToMappedList();
    }

    @Test
    public void testBlockingDequeMove() {
        RBlockingDeque<String> deque = client.getBlockingDeque("source");
        deque.add("x");

        assertThat(deque.move(Duration.ofSeconds(1), DequeMoveArgs.pollLast().addFirstTo("dest"))).isEqualTo("x");
        assertMovedToMappedList();
    }

    @Test
    public void testSetMove() {
        RSet<String> set = client.getSet("source");
        set.add("x");

        assertThat(set.move("dest", "x")).isTrue();
        assertThat(client.getSet("dest").readAll()).containsExactly("x");
        assertThat(redisson.getSet("mapped:dest").readAll()).containsExactly("x");
        assertThat(redisson.getKeys().countExists("dest")).isZero();
    }

}
