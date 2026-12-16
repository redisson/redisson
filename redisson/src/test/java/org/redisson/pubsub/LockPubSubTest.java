package org.redisson.pubsub;

import org.junit.jupiter.api.Test;
import org.redisson.RedissonLockEntry;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

public class LockPubSubTest {

    private final LockPubSub pubSub = new LockPubSub(null);

    @Test
    public void testUnlockMessageWakesOneAsyncWaiterAndFillsTheLatch() {
        RedissonLockEntry entry = new RedissonLockEntry(new CompletableFuture<>());
        AtomicInteger woken = new AtomicInteger();
        entry.addListener(woken::incrementAndGet);
        entry.addListener(woken::incrementAndGet);

        pubSub.onMessage(entry, LockPubSub.UNLOCK_MESSAGE);

        assertThat(woken).hasValue(1);
        assertThat(entry.getLatch().availablePermits()).isEqualTo(1);
    }

    @Test
    public void testWaiterThatParksWhileTheUnlockMessageIsHandledIsWoken() {
        AtomicBoolean parked = new AtomicBoolean();
        AtomicBoolean woken = new AtomicBoolean();
        RedissonLockEntry entry = new RedissonLockEntry(new CompletableFuture<>()) {
            @Override
            public void tryRunListener() {
                super.tryRunListener();

                if (parked.compareAndSet(false, true)) {
                    addListener(() -> woken.set(true));
                }
            }
        };

        pubSub.onMessage(entry, LockPubSub.UNLOCK_MESSAGE);

        assertThat(woken).isTrue();
    }
}
