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
package org.redisson.client;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 *
 * @author Nikita Koksharov
 *
 */
final class MaintenanceWindow {

    /**
     * Upper bound of a window opened by MIGRATING, FAILING_OVER or SMIGRATING. It applies if
     * the closing notification is lost, for example with the connection that would have carried it.
     * Jedis uses the same default. A longer maintenance is still covered by every copy of a notification
     * received later, because each copy opens the window again.
     */
    static final long MAX_NOTIFIED_WINDOW = TimeUnit.SECONDS.toNanos(60);

    private final LongSupplier clock;

    // deadlines in clock time; a window is open while the clock is before its deadline
    private final AtomicLong notifiedUntil;
    private final AtomicLong movingUntil;

    MaintenanceWindow(LongSupplier clock) {
        this.clock = clock;
        long now = clock.getAsLong();
        this.notifiedUntil = new AtomicLong(now);
        this.movingUntil = new AtomicLong(now);
    }

    /**
     * Opens the window of a MIGRATING, FAILING_OVER or SMIGRATING notification.
     */
    void open() {
        extend(notifiedUntil, MAX_NOTIFIED_WINDOW);
    }

    /**
     * Closes the window of a MIGRATING, FAILING_OVER or SMIGRATING notification after a tail.
     * Commands sent just before the closing notification may still wait behind the maintenance,
     * so they get one more relaxed timeout. Also if no window is open: a client that has connected
     * during a maintenance learns of it by the closing notification only.
     *
     * @param tail time in nanoseconds the window stays open
     */
    void close(long tail) {
        notifiedUntil.set(clock.getAsLong() + tail);
    }

    /**
     * Opens the window of a MOVING notification.
     *
     * @param duration grace period of the move in nanoseconds
     */
    void openMoving(long duration) {
        extend(movingUntil, duration);
    }

    boolean isOpen() {
        long now = clock.getAsLong();
        return notifiedUntil.get() - now > 0 || movingUntil.get() - now > 0;
    }

    private void extend(AtomicLong deadline, long duration) {
        long candidate = clock.getAsLong() + duration;
        deadline.accumulateAndGet(candidate, (current, value) -> {
            if (value - current > 0) {
                return value;
            }
            return current;
        });
    }

}
