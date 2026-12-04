package org.redisson;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A wake-up of a pub/sub message runs one listener of the entry. A listener that didn't need the
 * wake-up passes it on to the next one. Needs no Redis.
 */
public class RedissonLockEntryTest {

    @Test
    public void testOneWakeUpRunsOneListener() {
        RedissonLockEntry entry = new RedissonLockEntry(new CompletableFuture<>());
        AtomicBoolean first = new AtomicBoolean();
        AtomicBoolean second = new AtomicBoolean();
        entry.addListener(() -> first.set(true));
        entry.addListener(() -> second.set(true));

        entry.tryRunListener();

        assertThat(first).isTrue();
        assertThat(second).isFalse();
    }

    @Test
    public void testListenerPassesTheWakeUpOn() {
        RedissonLockEntry entry = new RedissonLockEntry(new CompletableFuture<>());
        AtomicBoolean first = new AtomicBoolean();
        AtomicBoolean second = new AtomicBoolean();
        AtomicBoolean third = new AtomicBoolean();
        entry.addListener(() -> {
            first.set(true);
            entry.tryRunListener();
        });
        entry.addListener(() -> second.set(true));
        entry.addListener(() -> third.set(true));

        entry.tryRunListener();

        assertThat(first).isTrue();
        assertThat(second).isTrue();
        assertThat(third).isFalse();
    }

    @Test
    public void testRunAllListenersRunsAListenerThatPassesOnOnce() {
        RedissonLockEntry entry = new RedissonLockEntry(new CompletableFuture<>());
        AtomicInteger first = new AtomicInteger();
        AtomicInteger second = new AtomicInteger();
        AtomicInteger third = new AtomicInteger();
        entry.addListener(() -> {
            first.incrementAndGet();
            entry.tryRunListener();
        });
        entry.addListener(second::incrementAndGet);
        entry.addListener(third::incrementAndGet);

        entry.tryRunAllListeners();

        assertThat(first).hasValue(1);
        assertThat(second).hasValue(1);
        assertThat(third).hasValue(1);
    }

    @Test
    public void testListenersThatPassOnDontGrowTheStack() {
        RedissonLockEntry entry = new RedissonLockEntry(new CompletableFuture<>());
        for (int i = 0; i < 200_000; i++) {
            entry.addListener(entry::tryRunListener);
        }
        AtomicBoolean last = new AtomicBoolean();
        entry.addListener(() -> last.set(true));

        entry.tryRunListener();

        assertThat(last).isTrue();
    }

    @Test
    public void testWakeUpsRunAfterAListenerFailed() {
        RedissonLockEntry entry = new RedissonLockEntry(new CompletableFuture<>());
        AtomicBoolean second = new AtomicBoolean();
        entry.addListener(() -> {
            throw new IllegalStateException("listener failed");
        });
        entry.addListener(() -> second.set(true));

        assertThatThrownBy(entry::tryRunListener)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("listener failed");
        assertThat(second).isFalse();

        entry.tryRunListener();

        assertThat(second).isTrue();
    }

    @Test
    public void testEveryConcurrentWakeUpRunsOneListener() throws InterruptedException {
        RedissonLockEntry entry = new RedissonLockEntry(new CompletableFuture<>());
        AtomicInteger ran = new AtomicInteger();
        for (int i = 0; i < 40_000; i++) {
            entry.addListener(ran::incrementAndGet);
        }
        CountDownLatch start = new CountDownLatch(1);
        Thread[] threads = new Thread[4];
        for (int i = 0; i < threads.length; i++) {
            threads[i] = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                for (int j = 0; j < 10_000; j++) {
                    entry.tryRunListener();
                }
            });
            threads[i].start();
        }

        start.countDown();
        for (Thread thread : threads) {
            thread.join();
        }

        // a call that arrives while another one is running is counted and still runs one listener
        assertThat(ran).hasValue(40_000);
        entry.tryRunListener();
        assertThat(ran).hasValue(40_000);
    }
}
