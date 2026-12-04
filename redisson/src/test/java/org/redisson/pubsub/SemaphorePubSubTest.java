package org.redisson.pubsub;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.redisson.RedissonLockEntry;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A message of a semaphore carries a number of permits. It wakes as many waiters of the entry as it has
 * permits, async and blocked ones alike, and no more than there are waiters. Needs no Redis.
 */
public class SemaphorePubSubTest {

    private final SemaphorePubSub pubSub = new SemaphorePubSub(null);
    // the numbers of the async waiters whose listener ran, in the order they ran
    private final List<Integer> woken = new ArrayList<>();

    // The entry as PublishSubscribe.subscribe() leaves it for this many waiters, one subscription each.
    // The async ones are parked on a listener, the others are threads blocked on the latch
    private RedissonLockEntry subscribe(int waiters, int asyncWaiters) {
        RedissonLockEntry entry = new RedissonLockEntry(new CompletableFuture<>());
        for (int i = 0; i < waiters; i++) {
            entry.acquire();
        }
        for (int i = 0; i < asyncWaiters; i++) {
            int waiter = i;
            entry.addListener(() -> woken.add(waiter));
        }
        return entry;
    }

    @Test
    public void testMessageWithOnePermitWakesOneAsyncWaiter() {
        RedissonLockEntry entry = subscribe(3, 3);

        pubSub.onMessage(entry, 1L);

        assertThat(woken).containsExactly(0);
        assertThat(entry.getLatch().availablePermits()).isEqualTo(1);
    }

    @Test
    public void testMessageWithTwoPermitsWakesTwoAsyncWaiters() {
        RedissonLockEntry entry = subscribe(3, 3);

        pubSub.onMessage(entry, 2L);

        assertThat(woken).containsExactly(0, 1);
        assertThat(entry.getLatch().availablePermits()).isEqualTo(2);
    }

    @Test
    public void testMessageWakesNoMoreWaitersThanThereAre() {
        RedissonLockEntry entry = subscribe(2, 2);

        pubSub.onMessage(entry, 5L);

        assertThat(woken).containsExactly(0, 1);
        assertThat(entry.getLatch().availablePermits()).isEqualTo(2);
    }

    // a semaphore may have any number of free permits: the message is not counted down one by one
    @Test
    @Timeout(10)
    public void testMessageWithManyPermitsWakesTheWaitersOnly() {
        RedissonLockEntry entry = subscribe(2, 2);

        pubSub.onMessage(entry, (long) Integer.MAX_VALUE);

        assertThat(woken).containsExactly(0, 1);
        assertThat(entry.getLatch().availablePermits()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1, -3})
    public void testMessageWithoutFreePermitsWakesNobody(long permits) {
        RedissonLockEntry entry = subscribe(3, 2);

        pubSub.onMessage(entry, permits);

        assertThat(woken).isEmpty();
        assertThat(entry.getLatch().availablePermits()).isZero();
    }

    @Test
    public void testWaiterThatPassesTheMessageOnIsNotCounted() {
        RedissonLockEntry entry = new RedissonLockEntry(new CompletableFuture<>());
        for (int i = 0; i < 4; i++) {
            entry.acquire();
        }
        // the wait of waiter 0 is over: its listener only passes the wake-up on
        entry.addListener(entry::tryRunListener);
        for (int i = 1; i < 4; i++) {
            int waiter = i;
            entry.addListener(() -> woken.add(waiter));
        }

        pubSub.onMessage(entry, 2L);

        assertThat(woken).containsExactly(1, 2);
    }

    @Test
    public void testBlockedWaitersGetOneWakeUpPerPermit() {
        // two async waiters and two threads blocked on the latch
        RedissonLockEntry entry = subscribe(4, 2);

        pubSub.onMessage(entry, 3L);

        assertThat(woken).containsExactly(0, 1);
        assertThat(entry.getLatch().availablePermits()).isEqualTo(3);
    }
}
