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

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

public class RenewalTaskTest {

    private static final String NAME = "lock";
    private static final String LOCK_NAME = "lock:1";
    private static final long THREAD_ID = 1;
    private static final long OTHER_THREAD_ID = 2;
    private static final long LEASE_TIME = 30_000;

    // The reply of the renewal script in flight.
    private CompletableFuture<Object> renewalReply;
    private CommandAsyncExecutor executor;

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

    @Test
    public void lockResultForEarlierHoldDoesNotCancelHoldRetaken() {
        LockTask task = new LockTask(LEASE_TIME, executor, 10);
        task.add(NAME, LOCK_NAME, THREAD_ID);
        task.execute();

        task.cancelExpirationRenewal(NAME, THREAD_ID);
        task.add(NAME, LOCK_NAME, THREAD_ID);
        // The script ran after the unlock, so Redis found no holder.
        renewalReply.complete(Collections.emptyList());

        assertThat(task.name2entry.get(NAME).getFirstThreadId()).isEqualTo(THREAD_ID);
    }

    @Test
    public void lockResultCancelsHoldThatIsStillRegistered() {
        LockTask task = new LockTask(LEASE_TIME, executor, 10);
        task.add(NAME, LOCK_NAME, THREAD_ID);
        task.execute();

        renewalReply.complete(Collections.emptyList());

        assertThat(task.name2entry).doesNotContainKey(NAME);
    }

    @Test
    public void lockResultForEarlierHoldDoesNotCancelReentrantHold() {
        LockTask task = new LockTask(LEASE_TIME, executor, 10);
        task.add(NAME, LOCK_NAME, THREAD_ID);
        task.execute();

        task.add(NAME, LOCK_NAME, THREAD_ID);
        renewalReply.complete(Collections.emptyList());

        assertThat(task.name2entry.get(NAME).threadId2counter.get(THREAD_ID)).isEqualTo(2);
    }

    @Test
    public void lockResultForEarlierHoldDoesNotCancelHoldRetakenInSharedEntry() {
        LockTask task = new LockTask(LEASE_TIME, executor, 10);
        task.add(NAME, LOCK_NAME, THREAD_ID);
        task.add(NAME, "lock:2", OTHER_THREAD_ID);
        task.execute();

        task.cancelExpirationRenewal(NAME, THREAD_ID);
        task.add(NAME, LOCK_NAME, THREAD_ID);
        renewalReply.complete(Collections.emptyList());

        assertThat(task.name2entry.get(NAME).threadId2counter).containsOnlyKeys(THREAD_ID, OTHER_THREAD_ID);
    }

    @Test
    public void readLockResultForEarlierHoldDoesNotCancelHoldRetaken() {
        ReadLockTask task = new ReadLockTask(LEASE_TIME, executor, 10);
        task.add(NAME, LOCK_NAME, THREAD_ID, NAME + ":{");
        task.execute();

        task.cancelExpirationRenewal(NAME, THREAD_ID);
        task.add(NAME, LOCK_NAME, THREAD_ID, NAME + ":{");
        renewalReply.complete(Collections.emptyList());

        assertThat(task.name2entry.get(NAME).getFirstThreadId()).isEqualTo(THREAD_ID);
    }

    @Test
    public void readLockResultCancelsHoldsThatAreStillRegistered() {
        ReadLockTask task = new ReadLockTask(LEASE_TIME, executor, 10);
        task.add(NAME, LOCK_NAME, THREAD_ID, NAME + ":{");
        task.add(NAME, "lock:2", OTHER_THREAD_ID, NAME + ":{");
        task.execute();

        renewalReply.complete(Collections.emptyList());

        assertThat(task.name2entry).doesNotContainKey(NAME);
    }

    @Test
    public void fastMultilockResultForEarlierHoldDoesNotCancelHoldRetaken() {
        FastMultilockTask task = new FastMultilockTask(LEASE_TIME, executor);
        List<String> fields = Arrays.asList("lock:1:field");
        task.add(NAME, LOCK_NAME, THREAD_ID, fields);
        task.execute();

        task.cancelExpirationRenewal(NAME, THREAD_ID);
        task.add(NAME, LOCK_NAME, THREAD_ID, fields);
        renewalReply.complete(false);

        assertThat(task.name2entry.get(NAME).getFirstThreadId()).isEqualTo(THREAD_ID);
    }

}
