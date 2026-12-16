package org.redisson.pubsub;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.redisson.RedissonSemaphoreEntry;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A message of a semaphore carries a number of permits. It gives as many wake-ups as it has permits, and
 * no more than there are waiters: to the waiters that are parked, async and blocked ones in the order they
 * parked, and the rest into the latch for the waiters whose attempt is on its way. Needs no Redis.
 */
public class SemaphorePubSubTest {

    private final SemaphorePubSub pubSub = new SemaphorePubSub(null);
    // the numbers of the async waiters whose listener ran, in the order they ran
    private final List<Integer> woken = new ArrayList<>();

    // The entry as PublishSubscribe.subscribe() leaves it for this many waiters, one subscription each.
    // The async ones are parked on a listener, the attempts of the others are on their way
    private RedissonSemaphoreEntry subscribe(int waiters, int asyncWaiters) {
        RedissonSemaphoreEntry entry = new RedissonSemaphoreEntry(new CompletableFuture<>());
        for (int i = 0; i < waiters; i++) {
            entry.acquire();
        }
        for (int i = 0; i < asyncWaiters; i++) {
            int waiter = i;
            entry.addListener(new RedissonSemaphoreEntry.PermitsListener(1, () -> woken.add(waiter)));
        }
        return entry;
    }

    @Test
    public void testMessageWithOnePermitWakesOneAsyncWaiter() {
        RedissonSemaphoreEntry entry = subscribe(3, 3);

        pubSub.onMessage(entry, 1L);

        assertThat(woken).containsExactly(0);
        // the wake-up went to a waiter: none is kept
        assertThat(entry.getLatch().availablePermits()).isZero();
    }

    @Test
    public void testMessageWithTwoPermitsWakesTwoAsyncWaiters() {
        RedissonSemaphoreEntry entry = subscribe(3, 3);

        pubSub.onMessage(entry, 2L);

        assertThat(woken).containsExactly(0, 1);
        assertThat(entry.getLatch().availablePermits()).isZero();
    }

    @Test
    public void testMessageWakesNoMoreWaitersThanThereAre() {
        RedissonSemaphoreEntry entry = subscribe(2, 2);

        pubSub.onMessage(entry, 5L);

        assertThat(woken).containsExactly(0, 1);
        assertThat(entry.getLatch().availablePermits()).isZero();
    }

    // a semaphore may have any number of free permits: the message is not counted down one by one
    @Test
    @Timeout(10)
    public void testMessageWithManyPermitsWakesTheWaitersOnly() {
        RedissonSemaphoreEntry entry = subscribe(2, 2);

        pubSub.onMessage(entry, (long) Integer.MAX_VALUE);

        assertThat(woken).containsExactly(0, 1);
        assertThat(entry.getLatch().availablePermits()).isZero();
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1, -3})
    public void testMessageWithoutFreePermitsWakesNobody(long permits) {
        RedissonSemaphoreEntry entry = subscribe(3, 2);

        pubSub.onMessage(entry, permits);

        assertThat(woken).isEmpty();
        assertThat(entry.getLatch().availablePermits()).isZero();
    }

    @Test
    public void testWaiterThatPassesTheMessageOnIsNotCounted() {
        RedissonSemaphoreEntry entry = new RedissonSemaphoreEntry(new CompletableFuture<>());
        for (int i = 0; i < 4; i++) {
            entry.acquire();
        }
        // the wait of waiter 0 is over: its listener only passes the wake-up on
        entry.addListener(new RedissonSemaphoreEntry.PermitsListener(1, () -> entry.wakeWaiters(1)));
        for (int i = 1; i < 4; i++) {
            int waiter = i;
            entry.addListener(new RedissonSemaphoreEntry.PermitsListener(1, () -> woken.add(waiter)));
        }

        pubSub.onMessage(entry, 2L);

        assertThat(woken).containsExactly(1, 2);
    }

    @Test
    public void testWakeUpThatFindsNobodyParkedIsKept() {
        // two async waiters that are parked and two waiters that are not parked yet
        RedissonSemaphoreEntry entry = subscribe(4, 2);

        pubSub.onMessage(entry, 3L);

        assertThat(woken).containsExactly(0, 1);
        assertThat(entry.getLatch().availablePermits()).isEqualTo(1);
    }

    @Test
    public void testParkedThreadsAreWokenAndTheOtherWakeUpsAreKept() throws InterruptedException {
        // three threads, two of them are parked
        RedissonSemaphoreEntry entry = subscribe(3, 0);
        CountDownLatch wokenThreads = new CountDownLatch(2);
        for (int i = 0; i < 2; i++) {
            Thread thread = new Thread(() -> {
                try {
                    entry.awaitWakeUp(1);
                    wokenThreads.countDown();
                } catch (InterruptedException e) {
                    // not interrupted here
                }
            });
            thread.setDaemon(true);
            thread.start();
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (thread.getState() != Thread.State.WAITING) {
                assertThat(System.nanoTime()).isLessThan(end);
                Thread.yield();
            }
        }

        pubSub.onMessage(entry, 3L);

        assertThat(wokenThreads.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(entry.getLatch().availablePermits()).isEqualTo(1);
    }
}
