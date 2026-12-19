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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

public class RenewalTaskTest {

    private static final String NAME = "lock";
    private static final String LOCK_NAME = "lock:1";
    private static final String OTHER_LOCK_NAME = "lock:2";
    private static final long THREAD_ID = 1;
    private static final long OTHER_THREAD_ID = 2;
    private static final long LEASE_TIME = 30_000;

    // The reply of the renewal script in flight.
    private CompletableFuture<Object> renewalReply;
    // The arguments of every renewal script sent.
    private final List<Object[]> renewalScripts = new ArrayList<>();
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
                renewalScripts.add(params);
                return (RFuture<T>) new CompletableFutureWrapper<>(renewalReply);
            }
        }.getMockInstance();
    }

    // What unlockAsync does: it takes the newest hold of the thread out of the renewal when it is
    // called, before it sends the script. Its reply changes nothing here, so what a late or a
    // repeated reply must not do is asserted on real locks, in UnlockAsyncRegistrationTest.
    private void unlock(LockTask task, long threadId) {
        task.cancelExpirationRenewal(NAME, threadId);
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
        FastMultilockTask task = new FastMultilockTask(LEASE_TIME, executor, 10, ids::incrementAndGet);
        List<String> fields = Arrays.asList("lock:1:field");
        task.add(NAME, LOCK_NAME, THREAD_ID, fields);
        task.execute();

        task.cancelFieldsRenewal(NAME, THREAD_ID, fields);
        task.add(NAME, LOCK_NAME, THREAD_ID, fields);
        renewalReply.complete(Collections.singletonList(0L));

        assertThat(task.name2entry.get(NAME).getFirstThreadId()).isEqualTo(THREAD_ID);
    }

    @Test
    public void fastMultilockResultCancelsHoldThatIsStillRegistered() {
        FastMultilockTask task = new FastMultilockTask(LEASE_TIME, executor, 10, ids::incrementAndGet);
        task.add(NAME, LOCK_NAME, THREAD_ID, Arrays.asList("lock:1:field"));
        task.execute();

        renewalReply.complete(Collections.singletonList(0L));

        assertThat(task.name2entry).doesNotContainKey(NAME);
    }

    @Test
    public void fastMultilockRenewsEveryHolderOfGroup() {
        FastMultilockTask task = new FastMultilockTask(LEASE_TIME, executor, 10, ids::incrementAndGet);
        // two threads hold different members of the group, and the first one holds two locks of it
        task.add(NAME, LOCK_NAME, THREAD_ID, Arrays.asList("field1", "field2"));
        task.add(NAME, OTHER_LOCK_NAME, OTHER_THREAD_ID, Arrays.asList("field3"));
        task.add(NAME, LOCK_NAME, THREAD_ID, Arrays.asList("field4"));
        task.execute();

        // after the lease time and the current time: the thread, the number of members, the members
        assertThat(renewalScripts).hasSize(1);
        assertThat(holds(renewalScripts.get(0))).containsExactly(
                LOCK_NAME, 2, "field1", "field2",
                LOCK_NAME, 1, "field4",
                OTHER_LOCK_NAME, 1, "field3");
    }

    private List<Object> holds(Object[] scriptParams) {
        return Arrays.asList(scriptParams).subList(2, scriptParams.length);
    }

    @Test
    public void fastMultilockRenewsGroupInScriptsOfChunkSize() {
        FastMultilockTask task = new FastMultilockTask(LEASE_TIME, executor, 2, ids::incrementAndGet);
        task.add(NAME, LOCK_NAME, THREAD_ID, Arrays.asList("field1"));
        task.add(NAME, LOCK_NAME, THREAD_ID, Arrays.asList("field2"));
        task.add(NAME, OTHER_LOCK_NAME, OTHER_THREAD_ID, Arrays.asList("field3"));
        task.execute();

        // the second script waits for the reply of the first
        assertThat(renewalScripts).hasSize(1);
        assertThat(holds(renewalScripts.get(0))).containsExactly(LOCK_NAME, 1, "field1", LOCK_NAME, 1, "field2");

        // Both scripts get this reply. The second hold of the first one is gone, and the
        // only hold of the second one is renewed.
        renewalReply.complete(Arrays.asList(1L, 0L));

        assertThat(renewalScripts).hasSize(2);
        assertThat(holds(renewalScripts.get(1))).containsExactly(OTHER_LOCK_NAME, 1, "field3");
        FastMultilockEntry entry = (FastMultilockEntry) task.name2entry.get(NAME);
        assertThat(entry.getRegistrationIdsByFields(THREAD_ID)).containsOnlyKeys(Arrays.asList("field1"));
        assertThat(entry.getRegistrationIdsByFields(OTHER_THREAD_ID)).containsOnlyKeys(Arrays.asList("field3"));
    }

    @Test
    public void fastMultilockRenewsOneHoldPerScriptWithoutChunkSize() {
        FastMultilockTask task = new FastMultilockTask(LEASE_TIME, executor, 0, ids::incrementAndGet);
        task.add(NAME, LOCK_NAME, THREAD_ID, Arrays.asList("field1"));
        task.add(NAME, LOCK_NAME, THREAD_ID, Arrays.asList("field2"));
        task.execute();

        // a script without a hold would be followed by the same script, without an end
        assertThat(renewalScripts).hasSize(1);
        assertThat(holds(renewalScripts.get(0))).containsExactly(LOCK_NAME, 1, "field1");
    }

    @Test
    public void fastMultilockResultCancelsOnlyHoldThatIsGone() {
        FastMultilockTask task = new FastMultilockTask(LEASE_TIME, executor, 10, ids::incrementAndGet);
        task.add(NAME, LOCK_NAME, THREAD_ID, Arrays.asList("field1"));
        task.add(NAME, OTHER_LOCK_NAME, OTHER_THREAD_ID, Arrays.asList("field2"));
        task.add(NAME, LOCK_NAME, THREAD_ID, Arrays.asList("field3"));
        task.execute();

        // the first lock of the first thread is gone, the two other holds are renewed
        renewalReply.complete(Arrays.asList(0L, 1L, 1L));

        FastMultilockEntry entry = (FastMultilockEntry) task.name2entry.get(NAME);
        assertThat(entry.getRegistrationIdsByFields(THREAD_ID)).containsOnlyKeys(Arrays.asList("field3"));
        assertThat(entry.getRegistrationIdsByFields(OTHER_THREAD_ID)).containsOnlyKeys(Arrays.asList("field2"));
    }

    @Test
    public void fastMultilockUnlockCancelsHoldOfItsMembers() {
        FastMultilockTask task = new FastMultilockTask(LEASE_TIME, executor, 10, ids::incrementAndGet);
        List<String> fields = Arrays.asList("field1");
        List<String> otherFields = Arrays.asList("field2");
        task.add(NAME, LOCK_NAME, THREAD_ID, fields);
        task.add(NAME, LOCK_NAME, THREAD_ID, fields);
        task.add(NAME, LOCK_NAME, THREAD_ID, otherFields);

        // The lock taken first is unlocked once. The hold taken last is the one of the other
        // lock of the thread, which stays.
        task.cancelFieldsRenewal(NAME, THREAD_ID, fields);

        FastMultilockEntry entry = (FastMultilockEntry) task.name2entry.get(NAME);
        assertThat(entry.getRegistrationIdsByFields(THREAD_ID).get(fields)).hasSize(1);
        assertThat(entry.getRegistrationIdsByFields(THREAD_ID).get(otherFields)).hasSize(1);

        // the unlock of a lock that was taken with a lease: it has no hold here, and takes none out
        task.cancelFieldsRenewal(NAME, THREAD_ID, Arrays.asList("field3"));
        assertThat(entry.getRegistrationIds(THREAD_ID)).hasSize(2);

        task.cancelFieldsRenewal(NAME, THREAD_ID, fields);
        task.cancelFieldsRenewal(NAME, THREAD_ID, otherFields);
        assertThat(task.name2entry).doesNotContainKey(NAME);
    }

    @Test
    public void fastMultilockForceUnlockCancelsHoldsOfItsMembersOnly() {
        FastMultilockTask task = new FastMultilockTask(LEASE_TIME, executor, 10, ids::incrementAndGet);
        List<String> fields = Arrays.asList("field1");
        task.add(NAME, LOCK_NAME, THREAD_ID, fields);
        task.add(NAME, LOCK_NAME, THREAD_ID, fields);
        task.add(NAME, OTHER_LOCK_NAME, OTHER_THREAD_ID, Arrays.asList("field2"));

        // no thread is named: every hold of these members goes, the other lock of the group stays
        task.cancelFieldsRenewal(NAME, null, fields);

        FastMultilockEntry entry = (FastMultilockEntry) task.name2entry.get(NAME);
        assertThat(entry.getRegistrationIds(THREAD_ID)).isEmpty();
        assertThat(entry.getRegistrationIds(OTHER_THREAD_ID)).hasSize(1);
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

    @Test
    public void readLockAddedWhileTheLastHoldLeavesIsTracked() throws InterruptedException {
        ReadLockTask task = new ReadLockTask(LEASE_TIME, executor, 10, ids::incrementAndGet);
        // The other thread is alone in the entry again and again, so its cancel removes the entry
        // from the map while this thread adds itself. An add that updated the entry it found
        // outside the map call would land in an entry that is no longer in the map, and the read
        // lock would be held and never renewed. Two threads are needed to hit it, so on one CPU
        // this passes either way; it cannot fail without the defect.
        AtomicBoolean stop = new AtomicBoolean();
        Thread other = new Thread(() -> {
            while (!stop.get()) {
                task.add(NAME, "lock:2", OTHER_THREAD_ID, NAME + ":{");
                task.cancelExpirationRenewal(NAME, OTHER_THREAD_ID);
            }
        });
        other.start();
        try {
            for (int i = 0; i < 50_000; i++) {
                task.add(NAME, LOCK_NAME, THREAD_ID, NAME + ":{");

                LockEntry entry = task.name2entry.get(NAME);
                assertThat(entry).isNotNull();
                assertThat(entry.getRegistrationIds(THREAD_ID)).hasSize(1);

                task.cancelExpirationRenewal(NAME, THREAD_ID);
            }
        } finally {
            stop.set(true);
            other.join();
        }
    }


}
