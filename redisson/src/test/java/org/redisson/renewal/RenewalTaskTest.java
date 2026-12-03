package org.redisson.renewal;

import io.netty.util.Timeout;
import io.netty.util.TimerTask;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RFuture;
import org.redisson.client.codec.Codec;
import org.redisson.client.protocol.RedisCommand;
import org.redisson.command.CommandAsyncExecutor;
import org.redisson.config.Config;
import org.redisson.connection.ServiceManager;
import org.redisson.misc.CompletableFutureWrapper;

import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

public class RenewalTaskTest {

    private static final String NAME = "lock";
    private static final String LOCK_NAME = "lock:1";
    private static final long THREAD_ID = 1;
    private static final long OTHER_THREAD_ID = 2;
    private static final long LEASE_TIME = 30_000;

    // The reply of the renewal script in flight.
    private CompletableFuture<Object> renewalReply;
    private CommandAsyncExecutor executor;

    private final AtomicLong ids = new AtomicLong();

    @BeforeEach
    public void setUp() {
        renewalReply = new CompletableFuture<>();
        ServiceManager serviceManager = new MockUp<ServiceManager>() {
            @Mock
            public boolean isClusterSetup() {
                return false;
            }

            @Mock
            public Config getCfg() {
                return new Config();
            }

            @Mock
            public Timeout newTimeout(TimerTask task, long delay, TimeUnit unit) {
                return null;
            }
        }.getMockInstance();
        executor = new MockUp<CommandAsyncExecutor>() {
            @Mock
            public ServiceManager getServiceManager() {
                return serviceManager;
            }

            @Mock
            @SuppressWarnings("unchecked")
            public <T> RFuture<T> syncedEval(String key, Codec codec, RedisCommand<T> returnType,
                                             String script, List<Object> keys, Object... params) {
                return (RFuture<T>) new CompletableFutureWrapper<>(renewalReply);
            }
        }.getMockInstance();
    }

    // What unlockAsync does: it reads the newest id of the thread before it sends the script
    // and cancels exactly that one when the reply arrives.
    private void unlock(LockTask task, long threadId) {
        Long registrationId = task.name2entry.get(NAME).getNewestRegistrationId(threadId);
        task.cancelExpirationRenewal(NAME, threadId, Collections.singletonList(registrationId));
    }

    @Test
    public void lockResultForEarlierHoldDoesNotCancelHoldRetaken() {
        LockTask task = new LockTask(LEASE_TIME, executor, 10, ids::incrementAndGet);
        task.add(NAME, LOCK_NAME, THREAD_ID);
        task.execute();

        unlock(task, THREAD_ID);
        task.add(NAME, LOCK_NAME, THREAD_ID);
        // The script ran after the unlock, so Redis found no holder.
        renewalReply.complete(Collections.emptyList());

        assertThat(task.name2entry.get(NAME).getFirstThreadId()).isEqualTo(THREAD_ID);
    }

    @Test
    public void lockResultCancelsHoldThatIsStillRegistered() {
        LockTask task = new LockTask(LEASE_TIME, executor, 10, ids::incrementAndGet);
        task.add(NAME, LOCK_NAME, THREAD_ID);
        task.execute();

        renewalReply.complete(Collections.emptyList());

        assertThat(task.name2entry).doesNotContainKey(NAME);
    }

    @Test
    public void lockResultForEarlierHoldDoesNotCancelReentrantHold() {
        LockTask task = new LockTask(LEASE_TIME, executor, 10, ids::incrementAndGet);
        task.add(NAME, LOCK_NAME, THREAD_ID);
        task.execute();

        // the thread acquires the lock again, reentrantly, after the renewal was computed
        task.add(NAME, LOCK_NAME, THREAD_ID);
        renewalReply.complete(Collections.emptyList());

        // the renewal result cancels the hold it was computed for, the new hold keeps the renewal
        assertThat(task.name2entry.get(NAME).getRegistrationIds(THREAD_ID)).hasSize(1);
        assertThat(task.name2entry.get(NAME).getFirstThreadId()).isEqualTo(THREAD_ID);
    }

    @Test
    public void lockResultForEarlierHoldDoesNotCancelHoldRetakenInSharedEntry() {
        LockTask task = new LockTask(LEASE_TIME, executor, 10, ids::incrementAndGet);
        task.add(NAME, LOCK_NAME, THREAD_ID);
        task.add(NAME, "lock:2", OTHER_THREAD_ID);
        task.execute();

        unlock(task, THREAD_ID);
        task.add(NAME, LOCK_NAME, THREAD_ID);
        renewalReply.complete(Collections.emptyList());

        assertThat(task.name2entry.get(NAME).getRegistrationIds(THREAD_ID)).hasSize(1);
        assertThat(task.name2entry.get(NAME).getRegistrationIds(OTHER_THREAD_ID)).hasSize(1);
    }

    @Test
    public void readLockResultForEarlierHoldDoesNotCancelHoldRetaken() {
        ReadLockTask task = new ReadLockTask(LEASE_TIME, executor, 10, ids::incrementAndGet);
        task.add(NAME, LOCK_NAME, THREAD_ID, NAME + ":{");
        task.execute();

        unlock(task, THREAD_ID);
        task.add(NAME, LOCK_NAME, THREAD_ID, NAME + ":{");
        renewalReply.complete(Collections.emptyList());

        assertThat(task.name2entry.get(NAME).getFirstThreadId()).isEqualTo(THREAD_ID);
    }

    @Test
    public void readLockResultCancelsHoldsThatAreStillRegistered() {
        ReadLockTask task = new ReadLockTask(LEASE_TIME, executor, 10, ids::incrementAndGet);
        task.add(NAME, LOCK_NAME, THREAD_ID, NAME + ":{");
        task.add(NAME, "lock:2", OTHER_THREAD_ID, NAME + ":{");
        task.execute();

        renewalReply.complete(Collections.emptyList());

        assertThat(task.name2entry).doesNotContainKey(NAME);
    }

    @Test
    public void fastMultilockResultForEarlierHoldDoesNotCancelHoldRetaken() {
        FastMultilockTask task = new FastMultilockTask(LEASE_TIME, executor, ids::incrementAndGet);
        List<String> fields = Arrays.asList("lock:1:field");
        task.add(NAME, LOCK_NAME, THREAD_ID, fields);
        task.execute();

        unlock(task, THREAD_ID);
        task.add(NAME, LOCK_NAME, THREAD_ID, fields);
        renewalReply.complete(false);

        assertThat(task.name2entry.get(NAME).getFirstThreadId()).isEqualTo(THREAD_ID);
    }

    @Test
    public void fastMultilockResultCancelsHoldThatIsStillRegistered() {
        FastMultilockTask task = new FastMultilockTask(LEASE_TIME, executor, ids::incrementAndGet);
        task.add(NAME, LOCK_NAME, THREAD_ID, Arrays.asList("lock:1:field"));
        task.execute();

        renewalReply.complete(false);

        assertThat(task.name2entry).doesNotContainKey(NAME);
    }

    @Test
    public void readLockIdNamesNoHoldOfTheLockTask() {
        LockRenewalScheduler scheduler = new LockRenewalScheduler(executor);
        scheduler.renewLock(NAME, THREAD_ID, "lock:1:write");
        scheduler.renewReadLock(NAME, THREAD_ID, LOCK_NAME, NAME + ":{");

        // what the unlock of a read lock does: its id is cancelled in both tasks
        Long readId = scheduler.getReadLockRegistrationId(NAME, THREAD_ID);
        scheduler.cancelLockRenewal(NAME, THREAD_ID, readId);
        scheduler.cancelReadLockRenewal(NAME, THREAD_ID, readId);

        // the write hold of the thread in the lock task keeps its renewal
        assertThat(scheduler.isLockRenewed(NAME, THREAD_ID)).isTrue();
    }

    @Test
    public void cancelWithoutARegistrationCancelsNothing() {
        LockRenewalScheduler scheduler = new LockRenewalScheduler(executor);
        scheduler.renewLock(NAME, THREAD_ID, LOCK_NAME);
        scheduler.renewReadLock(NAME, THREAD_ID, LOCK_NAME, NAME + ":{");

        // the unlock of a lock that is not registered — like a read lock taken with a lease
        // inside a write-locked section — has no id to name; it must cancel nothing, not the
        // registration of another hold of the thread
        scheduler.cancelLockRenewal(NAME, THREAD_ID, null);
        scheduler.cancelReadLockRenewal(NAME, THREAD_ID, null);

        assertThat(scheduler.isLockRenewed(NAME, THREAD_ID)).isTrue();
        assertThat(scheduler.getReadLockRegistrationId(NAME, THREAD_ID)).isNotNull();
    }

    @Test
    public void unlockCallbackDoesNotCancelHoldRetakenAfterTheRelease() {
        LockTask task = new LockTask(LEASE_TIME, executor, 10, ids::incrementAndGet);
        task.add(NAME, LOCK_NAME, THREAD_ID);
        task.execute();

        // unlockAsync reads the newest id before it sends the script
        Long releasedId = task.name2entry.get(NAME).getNewestRegistrationId(THREAD_ID);

        // the renewal result arrives after the release and removes exactly the released hold,
        // then the thread takes the lock again before the unlock callback arrives
        renewalReply.complete(Collections.emptyList());
        task.add(NAME, LOCK_NAME, THREAD_ID);

        // the unlock callback cancels the registration its unlock was computed for, which is
        // gone already, so it removes nothing
        task.cancelExpirationRenewal(NAME, THREAD_ID, Collections.singletonList(releasedId));

        assertThat(task.name2entry.get(NAME).getFirstThreadId()).isEqualTo(THREAD_ID);
    }

    @Test
    public void retriedUnlockDoesNotCancelTheOuterHold() {
        LockTask task = new LockTask(LEASE_TIME, executor, 10, ids::incrementAndGet);
        task.add(NAME, LOCK_NAME, THREAD_ID);
        task.add(NAME, LOCK_NAME, THREAD_ID);

        // unlockAsync reads the newest id before it sends the script. NoSyncedSlavesException
        // runs the operation again with the same id, so the retry must remove nothing
        Long unlockedId = task.name2entry.get(NAME).getNewestRegistrationId(THREAD_ID);
        task.cancelExpirationRenewal(NAME, THREAD_ID, Collections.singletonList(unlockedId));
        task.cancelExpirationRenewal(NAME, THREAD_ID, Collections.singletonList(unlockedId));

        // the outer hold keeps its renewal
        assertThat(task.name2entry.get(NAME).getRegistrationIds(THREAD_ID)).hasSize(1);
    }

    @Test
    public void roundEndsWhenChunkTakesNoName() {
        // with a batch size of 0 a chunk takes no name, so the names are never used up.
        // The round must end all the same, and not ask for the next chunk forever
        LockTask lockTask = new LockTask(LEASE_TIME, executor, 0, ids::incrementAndGet);
        lockTask.add(NAME, LOCK_NAME, THREAD_ID);
        ReadLockTask readLockTask = new ReadLockTask(LEASE_TIME, executor, 0, ids::incrementAndGet);
        readLockTask.add(NAME, LOCK_NAME, THREAD_ID, NAME + ":{");
        FairLockWaiterTask waiterTask = new FairLockWaiterTask(LEASE_TIME, executor, 0, ids::incrementAndGet);
        waiterTask.add(NAME, NAME + ":alive", NAME + ":timeout", LOCK_NAME, THREAD_ID);

        for (RenewalTask task : Arrays.asList(lockTask, readLockTask, waiterTask)) {
            CompletableFuture<Void> round = assertTimeoutPreemptively(Duration.ofSeconds(10),
                    () -> task.execute().toCompletableFuture());

            assertThat(round).isCompleted();
        }
    }

}
