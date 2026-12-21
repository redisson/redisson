package org.redisson;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The waiters of a semaphore park in the entry, blocked threads and async ones in one queue. A wake-up
 * goes to the waiter that parked first, and one that finds nobody parked is kept for the next waiter.
 * A waiter that didn't need its wake-up passes it on, and a waiter that wants fewer permits than a
 * woken one can be woken in its place. The entry takes no lock: where the order of two threads matters,
 * a test holds one of them between two steps of the queue. Needs no Redis.
 */
public class RedissonSemaphoreEntryTest {

    private enum Step { POLLED_A_WAITER, POLLED_NOBODY, BEFORE_REMOVE }

    // The queue of an entry, which holds the thread a test names at the step the test names, once, until
    // the test lets it go on
    private static final class HoldingQueue extends ConcurrentLinkedQueue<RedissonSemaphoreEntry.PermitsListener> {

        private static final long serialVersionUID = 1L;

        private volatile Thread thread;
        private volatile Step step;
        private final CountDownLatch held = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        // starts the thread, which runs into the step, and returns when it is held there
        void startAndHold(Thread thread, Step step) throws InterruptedException {
            this.step = step;
            this.thread = thread;
            thread.setDaemon(true);
            thread.start();
            assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
        }

        void release() {
            released.countDown();
        }

        private void holdAt(Step reached) {
            if (Thread.currentThread() != thread || reached != step || held.getCount() == 0) {
                return;
            }
            held.countDown();
            try {
                released.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                // no test interrupts the thread it holds
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public RedissonSemaphoreEntry.PermitsListener poll() {
            RedissonSemaphoreEntry.PermitsListener polled = super.poll();
            if (polled == null) {
                holdAt(Step.POLLED_NOBODY);
            } else {
                holdAt(Step.POLLED_A_WAITER);
            }
            return polled;
        }

        @Override
        public boolean remove(Object waiter) {
            holdAt(Step.BEFORE_REMOVE);
            return super.remove(waiter);
        }
    }

    // a thread that waits for a wake-up for the given number of permits and is parked when this returns
    private static Thread park(RedissonSemaphoreEntry entry, int permits, AtomicBoolean woken) {
        Thread thread = new Thread(() -> {
            try {
                entry.awaitWakeUp(permits);
                woken.set(true);
            } catch (InterruptedException e) {
                // the test ends the wait
            }
        });
        thread.setDaemon(true);
        thread.start();
        awaitState(thread, Thread.State.WAITING);
        return thread;
    }

    // the same for a waiter with a wait time, which is far from its end when a test is over
    private static Thread parkWithWaitTime(RedissonSemaphoreEntry entry, AtomicBoolean woken) {
        Thread thread = new Thread(() -> {
            try {
                woken.set(entry.awaitWakeUp(1, 30, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                // the test ends the wait
            }
        });
        thread.setDaemon(true);
        thread.start();
        awaitState(thread, Thread.State.TIMED_WAITING);
        return thread;
    }

    // an async waiter for the given number of permits, which is parked when this returns unless a wake-up waited
    private static void parkAsync(RedissonSemaphoreEntry entry, int permits, AtomicBoolean woken) {
        entry.addListener(new RedissonSemaphoreEntry.PermitsListener(permits, () -> woken.set(true)));
    }

    private static void awaitState(Thread thread, Thread.State state) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != state) {
            assertThat(System.nanoTime()).isLessThan(end);
            Thread.yield();
        }
    }

    // the subscribe service counts the waiters that hold the subscription, and a message reads the count
    @Test
    public void testWaitersThatHoldTheSubscriptionAreCounted() {
        CompletableFuture<RedissonSemaphoreEntry> promise = new CompletableFuture<>();
        RedissonSemaphoreEntry entry = new RedissonSemaphoreEntry(promise);
        assertThat(entry.acquired()).isZero();

        entry.acquire();
        entry.acquire(3);

        assertThat(entry.acquired()).isEqualTo(4);
        assertThat(entry.release()).isEqualTo(3);
        assertThat(entry.acquired()).isEqualTo(3);
        assertThat(entry.getPromise()).isSameAs(promise);
    }

    @Test
    public void testEntryIsNotCreatedWithoutItsPromise() {
        assertThatThrownBy(() -> new RedissonSemaphoreEntry(null))
                .isInstanceOf(NullPointerException.class).hasMessage("promise");
    }

    @Test
    public void testEntryIsNotCreatedWithoutItsQueue() {
        assertThatThrownBy(() -> new RedissonSemaphoreEntry(new CompletableFuture<>(), null))
                .isInstanceOf(NullPointerException.class).hasMessage("listeners");
    }

    @Test
    public void testListenerIsNotCreatedWithoutWhatItRuns() {
        assertThatThrownBy(() -> new RedissonSemaphoreEntry.PermitsListener(1, null))
                .isInstanceOf(NullPointerException.class).hasMessage("listener");
    }

    @Test
    public void testWaitersAreWokenInTheOrderTheyParked() throws InterruptedException {
        RedissonSemaphoreEntry entry = new RedissonSemaphoreEntry(new CompletableFuture<>());
        AtomicBoolean first = new AtomicBoolean();
        AtomicBoolean second = new AtomicBoolean();
        AtomicBoolean third = new AtomicBoolean();
        AtomicBoolean fourth = new AtomicBoolean();
        Thread firstThread = park(entry, 1, first);
        parkAsync(entry, 1, second);
        Thread thirdThread = park(entry, 1, third);
        parkAsync(entry, 1, fourth);

        entry.wakeWaiters(3);

        firstThread.join(5_000);
        thirdThread.join(5_000);
        assertThat(first).isTrue();
        assertThat(second).isTrue();
        assertThat(third).isTrue();
        assertThat(fourth).isFalse();
        // every wake-up went to a waiter, none is left
        assertThat(entry.getLatch().availablePermits()).isZero();
    }

    @Test
    public void testWakeUpThatFindsNobodyParkedIsKeptForTheNextWaiter() throws InterruptedException {
        RedissonSemaphoreEntry entry = new RedissonSemaphoreEntry(new CompletableFuture<>());
        AtomicBoolean parked = new AtomicBoolean();
        Thread parkedThread = park(entry, 1, parked);

        entry.wakeWaiters(3);

        parkedThread.join(5_000);
        assertThat(parked).isTrue();
        assertThat(entry.getLatch().availablePermits()).isEqualTo(2);

        // the waiters that come now find a kept wake-up and are woken at once
        AtomicBoolean async = new AtomicBoolean();
        parkAsync(entry, 1, async);
        assertThat(async).isTrue();
        assertThat(entry.awaitWakeUp(1, 5, TimeUnit.SECONDS)).isTrue();
        assertThat(entry.getLatch().availablePermits()).isZero();

        // neither of them is in the queue: the next wake-up finds nobody
        entry.wakeWaiters(1);
        assertThat(entry.getLatch().availablePermits()).isEqualTo(1);
    }

    @Test
    public void testNoWakeUpIsGivenForAnAmountThatIsNotPositive() {
        RedissonSemaphoreEntry entry = new RedissonSemaphoreEntry(new CompletableFuture<>());
        AtomicBoolean woken = new AtomicBoolean();
        parkAsync(entry, 1, woken);

        entry.wakeWaiters(0);
        entry.wakeWaiters(-1);

        assertThat(woken).isFalse();
        assertThat(entry.getLatch().availablePermits()).isZero();

        // and the wake-ups after it are given
        entry.wakeWaiters(2);
        assertThat(woken).isTrue();
        assertThat(entry.getLatch().availablePermits()).isEqualTo(1);
    }

    @Test
    public void testWaitersThatPassOnDontGrowTheStack() {
        RedissonSemaphoreEntry entry = new RedissonSemaphoreEntry(new CompletableFuture<>());
        AtomicInteger woken = new AtomicInteger();
        for (int i = 0; i < 100_000; i++) {
            entry.addListener(new RedissonSemaphoreEntry.PermitsListener(1, () -> {
                woken.incrementAndGet();
                entry.wakeWaiters(1);
            }));
        }

        entry.wakeWaiters(1);

        assertThat(woken).hasValue(100_000);
        // the last one passed its wake-up on to nobody: it is kept
        assertThat(entry.getLatch().availablePermits()).isEqualTo(1);
    }

    @Test
    public void testWakeUpsAreGivenAfterAListenerFailed() {
        RedissonSemaphoreEntry entry = new RedissonSemaphoreEntry(new CompletableFuture<>());
        AtomicBoolean second = new AtomicBoolean();
        entry.addListener(new RedissonSemaphoreEntry.PermitsListener(1, () -> {
            throw new IllegalStateException("failed");
        }));
        parkAsync(entry, 1, second);

        assertThatThrownBy(() -> entry.wakeWaiters(1)).isInstanceOf(IllegalStateException.class);
        entry.wakeWaiters(1);

        assertThat(second).isTrue();
    }

    @Test
    public void testTimedWaitEndsWithoutAWakeUpAndLeavesTheQueue() throws InterruptedException {
        RedissonSemaphoreEntry entry = new RedissonSemaphoreEntry(new CompletableFuture<>());

        assertThat(entry.awaitWakeUp(1, 20, TimeUnit.MILLISECONDS)).isFalse();
        assertThat(entry.awaitWakeUp(1, 0, TimeUnit.MILLISECONDS)).isFalse();

        // nobody is parked: a wake-up is kept
        entry.wakeWaiters(1);
        assertThat(entry.getLatch().availablePermits()).isEqualTo(1);
    }

    @Test
    public void testTimedWaitIsEndedByAWakeUp() throws InterruptedException {
        RedissonSemaphoreEntry entry = new RedissonSemaphoreEntry(new CompletableFuture<>());
        AtomicBoolean woken = new AtomicBoolean();
        Thread thread = parkWithWaitTime(entry, woken);

        entry.wakeWaiters(1);

        thread.join(5_000);
        assertThat(woken).isTrue();
        assertThat(entry.getLatch().availablePermits()).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void testInterruptedWaiterLeavesTheQueue(boolean withWaitTime) throws InterruptedException {
        RedissonSemaphoreEntry entry = new RedissonSemaphoreEntry(new CompletableFuture<>());
        AtomicBoolean interrupted = new AtomicBoolean();
        Thread thread;
        if (withWaitTime) {
            thread = parkWithWaitTime(entry, interrupted);
        } else {
            thread = park(entry, 1, interrupted);
        }

        thread.interrupt();
        thread.join(5_000);
        assertThat(interrupted).isFalse();

        // nobody is parked: a wake-up is kept, the interrupted waiter took none
        entry.wakeWaiters(1);
        assertThat(entry.getLatch().availablePermits()).isEqualTo(1);
    }

    // it takes the wake-up out of the latch when it parks, and passes it on when it finds itself interrupted
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void testInterruptedThreadLeavesTheKeptWakeUp(boolean withWaitTime) {
        RedissonSemaphoreEntry entry = new RedissonSemaphoreEntry(new CompletableFuture<>());
        entry.wakeWaiters(1);

        Thread.currentThread().interrupt();
        if (withWaitTime) {
            assertThatThrownBy(() -> entry.awaitWakeUp(1, 5, TimeUnit.SECONDS))
                    .isInstanceOf(InterruptedException.class);
        } else {
            assertThatThrownBy(() -> entry.awaitWakeUp(1)).isInstanceOf(InterruptedException.class);
        }

        assertThat(Thread.currentThread().isInterrupted()).isFalse();
        assertThat(entry.getLatch().availablePermits()).isEqualTo(1);
    }

    // A wake-up has taken the waiter out of the queue and has not woken it yet, and the waiter is
    // interrupted: it finds itself taken out and passes the wake-up on. The test holds the thread that
    // gives the wake-up between the two
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void testWakeUpOfAnInterruptedWaiterThatWasTakenOutIsPassedOn(boolean withWaitTime) throws Exception {
        HoldingQueue queue = new HoldingQueue();
        RedissonSemaphoreEntry entry = new RedissonSemaphoreEntry(new CompletableFuture<>(), queue);
        AtomicBoolean first = new AtomicBoolean();
        AtomicBoolean second = new AtomicBoolean();
        Thread thread;
        if (withWaitTime) {
            thread = parkWithWaitTime(entry, first);
        } else {
            thread = park(entry, 1, first);
        }
        parkAsync(entry, 1, second);
        Thread waker = new Thread(() -> entry.wakeWaiters(1));
        queue.startAndHold(waker, Step.POLLED_A_WAITER);

        thread.interrupt();
        thread.join(5_000);

        // what it passes on is counted by the loop of the held call, which gives it when it goes on
        assertThat(thread.isAlive()).isFalse();
        assertThat(first).isFalse();
        assertThat(second).isFalse();
        queue.release();
        waker.join(5_000);
        assertThat(second).isTrue();
        assertThat(entry.getLatch().availablePermits()).isZero();
    }

    // A wake-up has taken the waiter out of the queue and has not woken it yet, and the wait time of the
    // waiter ends: it finds itself taken out, so it is woken. The test holds the thread that gives the
    // wake-up between the two
    @Test
    public void testWaiterTakenOutByAWakeUpAsItsWaitTimeEndsIsWoken() throws Exception {
        HoldingQueue queue = new HoldingQueue();
        RedissonSemaphoreEntry entry = new RedissonSemaphoreEntry(new CompletableFuture<>(), queue);
        AtomicReference<Boolean> woken = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                woken.set(entry.awaitWakeUp(1, 500, TimeUnit.MILLISECONDS));
            } catch (InterruptedException e) {
                // not interrupted
            }
        });
        thread.setDaemon(true);
        thread.start();
        awaitState(thread, Thread.State.TIMED_WAITING);
        Thread waker = new Thread(() -> entry.wakeWaiters(1));
        queue.startAndHold(waker, Step.POLLED_A_WAITER);

        // its wait time ends while the wake-up is held
        thread.join(5_000);

        assertThat(woken.get()).isTrue();
        queue.release();
        waker.join(5_000);
        assertThat(entry.getLatch().availablePermits()).isZero();
    }

    // A wake-up has found nobody parked and is not in the latch yet, and a waiter parks: it looks into the
    // latch too early. The wake-up looks for a waiter once more when it is in the latch. The test holds
    // the thread that gives the wake-up between its look for a waiter and the latch
    @Test
    public void testWaiterThatParksBeforeAWakeUpIsKeptIsWoken() throws Exception {
        HoldingQueue queue = new HoldingQueue();
        RedissonSemaphoreEntry entry = new RedissonSemaphoreEntry(new CompletableFuture<>(), queue);
        Thread waker = new Thread(() -> entry.wakeWaiters(1));
        queue.startAndHold(waker, Step.POLLED_NOBODY);

        AtomicBoolean woken = new AtomicBoolean();
        parkAsync(entry, 1, woken);

        assertThat(woken).isFalse();
        queue.release();
        waker.join(5_000);
        assertThat(woken).isTrue();
        assertThat(entry.getLatch().availablePermits()).isZero();
    }

    // The two orders the test above doesn't hold a thread in, on two threads: a waiter parks and looks
    // into the latch then, and a wake-up that finds nobody parked is put into the latch and looks for a
    // waiter then. Otherwise the waiter could park with the wake-up in the latch
    @Test
    public void testWaiterThatParksWhileAWakeUpIsGivenIsWoken() throws InterruptedException {
        AtomicReference<RedissonSemaphoreEntry> handed = new AtomicReference<>();
        AtomicInteger given = new AtomicInteger();
        Thread waker = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                RedissonSemaphoreEntry entry = handed.getAndSet(null);
                if (entry == null) {
                    Thread.onSpinWait();
                } else {
                    entry.wakeWaiters(1);
                    given.incrementAndGet();
                }
            }
        });
        waker.setDaemon(true);
        waker.start();

        for (int round = 0; round < 200_000; round++) {
            RedissonSemaphoreEntry entry = new RedissonSemaphoreEntry(new CompletableFuture<>());
            AtomicBoolean woken = new AtomicBoolean();

            handed.set(entry);
            // the waiter parks a little earlier or later in each round
            for (int i = 0; i < round % 32; i++) {
                Thread.onSpinWait();
            }
            parkAsync(entry, 1, woken);
            while (given.get() <= round) {
                Thread.onSpinWait();
            }

            assertThat(woken).isTrue();
            assertThat(entry.getLatch().availablePermits()).isZero();
        }
        waker.interrupt();
    }

    @Test
    public void testWaiterThatWantsTheFewestPermitsIsWoken() throws InterruptedException {
        RedissonSemaphoreEntry entry = new RedissonSemaphoreEntry(new CompletableFuture<>());
        AtomicBoolean three = new AtomicBoolean();
        AtomicBoolean blockedTwo = new AtomicBoolean();
        AtomicBoolean firstOne = new AtomicBoolean();
        AtomicBoolean blockedOne = new AtomicBoolean();
        parkAsync(entry, 3, three);
        Thread twoThread = park(entry, 2, blockedTwo);
        parkAsync(entry, 1, firstOne);
        Thread oneThread = park(entry, 1, blockedOne);

        entry.wakeWaiterWantingLessThan(4);

        // of the two that want one permit, the one that parked first
        assertThat(firstOne).isTrue();
        oneThread.join(200);
        assertThat(blockedOne).isFalse();
        assertThat(blockedTwo).isFalse();
        assertThat(three).isFalse();

        // it has left the queue: the next hand-over goes to the other one
        entry.wakeWaiterWantingLessThan(4);
        oneThread.join(5_000);
        assertThat(blockedOne).isTrue();

        entry.wakeWaiterWantingLessThan(3);
        twoThread.join(5_000);
        assertThat(blockedTwo).isTrue();
        assertThat(three).isFalse();
    }

    @Test
    public void testNobodyIsWokenWhenNoWaiterWantsFewer() {
        RedissonSemaphoreEntry entry = new RedissonSemaphoreEntry(new CompletableFuture<>());
        AtomicBoolean two = new AtomicBoolean();
        AtomicBoolean three = new AtomicBoolean();
        parkAsync(entry, 2, two);
        parkAsync(entry, 3, three);

        entry.wakeWaiterWantingLessThan(2);
        entry.wakeWaiterWantingLessThan(1);

        assertThat(two).isFalse();
        assertThat(three).isFalse();
    }

    // a hand-over is for the waiters that are parked: one that parks later sleeps until a message comes
    @Test
    public void testHandOverThatFindsNobodyParkedIsNotKept() {
        RedissonSemaphoreEntry entry = new RedissonSemaphoreEntry(new CompletableFuture<>());

        entry.wakeWaiterWantingLessThan(3);

        assertThat(entry.getLatch().availablePermits()).isZero();
        AtomicBoolean late = new AtomicBoolean();
        parkAsync(entry, 1, late);
        assertThat(late).isFalse();
    }

    @Test
    public void testWaiterTakenOutByItsTimeoutIsNotWokenByAHandOver() {
        RedissonSemaphoreEntry entry = new RedissonSemaphoreEntry(new CompletableFuture<>());
        AtomicBoolean woken = new AtomicBoolean();
        RedissonSemaphoreEntry.PermitsListener listener = new RedissonSemaphoreEntry.PermitsListener(1, () -> woken.set(true));
        entry.addListener(listener);

        assertThat(entry.removeListener(listener)).isTrue();
        entry.wakeWaiterWantingLessThan(3);

        assertThat(woken).isFalse();
        assertThat(entry.removeListener(listener)).isFalse();
    }

    // A hand-over has found its waiter, and the timeout of that waiter takes it out first: only the timeout
    // goes on with it, and the hand-over looks for another waiter. The test holds the hand-over between
    // its search and taking the waiter out
    @Test
    public void testHandOverWhoseWaiterIsTakenOutMeanwhileSearchesAgain() throws Exception {
        HoldingQueue queue = new HoldingQueue();
        RedissonSemaphoreEntry entry = new RedissonSemaphoreEntry(new CompletableFuture<>(), queue);
        AtomicBoolean one = new AtomicBoolean();
        AtomicBoolean two = new AtomicBoolean();
        RedissonSemaphoreEntry.PermitsListener waiterOfOne = new RedissonSemaphoreEntry.PermitsListener(1, () -> one.set(true));
        entry.addListener(waiterOfOne);
        parkAsync(entry, 2, two);
        Thread handOver = new Thread(() -> entry.wakeWaiterWantingLessThan(3));
        queue.startAndHold(handOver, Step.BEFORE_REMOVE);

        assertThat(entry.removeListener(waiterOfOne)).isTrue();

        queue.release();
        handOver.join(5_000);
        assertThat(one).isFalse();
        assertThat(two).isTrue();
    }
}
