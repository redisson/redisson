package org.redisson.renewal;

import java.util.Collections;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class ReadLockEntryTest {

    @Test
    void shouldHaveNoThreadsAfterNonReentrantAcquireAndRelease() {
        ReadLockEntry entry = new ReadLockEntry();
        long threadId = 1L;

        entry.addThreadId(threadId, "lock", "prefix", 1);
        entry.removeRegistrations(threadId, Collections.singletonList(1L));

        assertThat(entry.hasNoThreads()).isTrue();
        assertThat(entry.getFirstThreadId()).isNull();
    }

    @Test
    void shouldHaveNoThreadsAfterReentrantAcquireAndRelease() {
        ReadLockEntry entry = new ReadLockEntry();
        long threadId = 1L;

        // read lock acquired reentrantly by the same thread
        entry.addThreadId(threadId, "lock", "prefix", 1);
        entry.addThreadId(threadId, "lock", "prefix", 2);

        // each unlock cancels exactly the registration of the hold it releases, so a full
        // release leaves no id behind - otherwise the renewal entry leaks and the watchdog
        // keeps renewing a lock that is no longer held
        entry.removeRegistrations(threadId, Collections.singletonList(2L));
        assertThat(entry.getRegistrationIds(threadId)).containsExactly(1L);

        entry.removeRegistrations(threadId, Collections.singletonList(1L));

        assertThat(entry.hasNoThreads()).isTrue();
        assertThat(entry.getFirstThreadId()).isNull();
    }

    @Test
    void shouldRemoveNothingForAnIdTheThreadNoLongerHolds() {
        ReadLockEntry entry = new ReadLockEntry();
        long threadId = 1L;

        // the thread released the hold under id 1 and took the lock again under id 2
        entry.addThreadId(threadId, "lock", "prefix", 1);
        entry.removeRegistrations(threadId, Collections.singletonList(1L));
        entry.addThreadId(threadId, "lock", "prefix", 2);

        // a cancel that still names the released id removes nothing
        entry.removeRegistrations(threadId, Collections.singletonList(1L));

        assertThat(entry.getRegistrationIds(threadId)).containsExactly(2L);
        assertThat(entry.getFirstThreadId()).isEqualTo(threadId);
    }
}
