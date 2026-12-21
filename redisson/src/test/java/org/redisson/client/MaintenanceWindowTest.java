package org.redisson.client;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class MaintenanceWindowTest {

    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

    // System.nanoTime() may start anywhere: a negative start makes a zero deadline lie in the future,
    // a start near Long.MAX_VALUE makes the deadlines overflow
    @ParameterizedTest
    @ValueSource(longs = {0, -1_000_000_000_000L, Long.MAX_VALUE - 5 * 1_000_000_000L})
    void testNotifiedWindow(long start) {
        AtomicLong clock = new AtomicLong(start);
        MaintenanceWindow window = new MaintenanceWindow(clock::get);
        assertThat(window.isOpen()).isFalse();

        window.open();
        window.open();
        assertThat(window.isOpen()).isTrue();

        clock.addAndGet(30 * SECOND);
        assertThat(window.isOpen()).isTrue();

        // the closing notification leaves the window open for the tail
        window.close(2 * SECOND);
        clock.addAndGet(SECOND);
        assertThat(window.isOpen()).isTrue();
        clock.addAndGet(SECOND);
        assertThat(window.isOpen()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1_000_000_000_000L, Long.MAX_VALUE - 5 * 1_000_000_000L})
    void testLostClosingNotification(long start) {
        AtomicLong clock = new AtomicLong(start);
        MaintenanceWindow window = new MaintenanceWindow(clock::get);

        window.open();
        clock.addAndGet(MaintenanceWindow.MAX_NOTIFIED_WINDOW - 1);
        assertThat(window.isOpen()).isTrue();
        clock.addAndGet(1);
        assertThat(window.isOpen()).isFalse();

        // a later copy of the notification opens it again
        window.open();
        assertThat(window.isOpen()).isTrue();
        clock.addAndGet(MaintenanceWindow.MAX_NOTIFIED_WINDOW / 2);
        window.open();
        clock.addAndGet(MaintenanceWindow.MAX_NOTIFIED_WINDOW / 2 + 1);
        assertThat(window.isOpen()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1_000_000_000_000L, Long.MAX_VALUE - 5 * 1_000_000_000L})
    void testMovingWindow(long start) {
        AtomicLong clock = new AtomicLong(start);
        MaintenanceWindow window = new MaintenanceWindow(clock::get);

        window.openMoving(15 * SECOND);
        window.openMoving(5 * SECOND);

        // a closing notification doesn't end a MOVING window, and a shorter MOVING doesn't shorten it
        window.close(0);
        clock.addAndGet(14 * SECOND);
        assertThat(window.isOpen()).isTrue();
        clock.addAndGet(SECOND);
        assertThat(window.isOpen()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1_000_000_000_000L, Long.MAX_VALUE - 5 * 1_000_000_000L})
    void testClosingNotificationWithoutWindow(long start) {
        AtomicLong clock = new AtomicLong(start);
        MaintenanceWindow window = new MaintenanceWindow(clock::get);

        // the opening notification was sent before the client connected
        window.close(2 * SECOND);
        assertThat(window.isOpen()).isTrue();

        clock.addAndGet(2 * SECOND);
        assertThat(window.isOpen()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1_000_000_000_000L, Long.MAX_VALUE - 5 * 1_000_000_000L})
    void testLongestMovingTime(long start) {
        AtomicLong clock = new AtomicLong(start);
        MaintenanceWindow window = new MaintenanceWindow(clock::get);

        // the longest time MaintenanceEvent accepts
        window.openMoving(Integer.MAX_VALUE * SECOND);
        assertThat(window.isOpen()).isTrue();

        clock.addAndGet((Integer.MAX_VALUE - 1L) * SECOND);
        assertThat(window.isOpen()).isTrue();
        clock.addAndGet(SECOND);
        assertThat(window.isOpen()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1_000_000_000_000L, Long.MAX_VALUE - 5 * 1_000_000_000L})
    void testWindowsOverlap(long start) {
        AtomicLong clock = new AtomicLong(start);
        MaintenanceWindow window = new MaintenanceWindow(clock::get);

        window.openMoving(SECOND);
        window.open();

        clock.addAndGet(2 * SECOND);
        assertThat(window.isOpen()).isTrue();
        window.close(SECOND);
        clock.addAndGet(SECOND);
        assertThat(window.isOpen()).isFalse();
    }

}
