package org.redisson.renewal;

import io.netty.util.Timeout;
import io.netty.util.TimerTask;
import mockit.Injectable;
import mockit.Mock;
import mockit.MockUp;
import nl.altindag.log.LogCaptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RFuture;
import org.redisson.client.RedisTimeoutException;
import org.redisson.client.codec.Codec;
import org.redisson.client.protocol.RedisCommand;
import org.redisson.command.CommandAsyncExecutor;
import org.redisson.command.NoSyncedSlavesException;
import org.redisson.config.Config;
import org.redisson.connection.ConnectionManager;
import org.redisson.connection.MasterSlaveEntry;
import org.redisson.connection.ServiceManager;
import org.redisson.misc.CompletableFutureWrapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

public class RenewalTaskReplicaLagTest {

    private static final long LEASE_TIME = 30_000;

    // The failure as syncedEval delivers it: the exception is thrown inside a stage, so it arrives
    // wrapped in a CompletionException.
    private static final CompletionException NO_REPLICA_CONFIRMED =
            new CompletionException(new NoSyncedSlavesException("None of slaves were synced"));

    // A script sent by a task: whether it waited for replicas (syncedEval) or not (evalWriteAsync),
    // its keys, and its reply, which the test completes.
    private record Script(boolean synced, List<Object> keys, CompletableFuture<Object> reply) {
    }

    @Injectable
    private MasterSlaveEntry master;

    private final List<Script> scripts = new ArrayList<>();
    private final Config config = new Config();
    private final Map<String, Integer> slots = new HashMap<>();
    private final AtomicLong ids = new AtomicLong();
    private boolean cluster;
    private CommandAsyncExecutor executor;

    @BeforeEach
    public void setUp() {
        ServiceManager serviceManager = new MockUp<ServiceManager>() {
            @Mock
            public boolean isClusterSetup() {
                return cluster;
            }

            @Mock
            public Config getCfg() {
                return config;
            }

            @Mock
            public Timeout newTimeout(TimerTask task, long delay, TimeUnit unit) {
                return null;
            }
        }.getMockInstance();
        ConnectionManager connectionManager = new MockUp<ConnectionManager>() {
            @Mock
            public int calcSlot(String key) {
                return slots.get(key);
            }

            @Mock
            public MasterSlaveEntry getWriteEntry(int slot) {
                return master;
            }
        }.getMockInstance();
        executor = new MockUp<CommandAsyncExecutor>() {
            @Mock
            public ServiceManager getServiceManager() {
                return serviceManager;
            }

            @Mock
            public ConnectionManager getConnectionManager() {
                return connectionManager;
            }

            @Mock
            @SuppressWarnings("unchecked")
            public <T> RFuture<T> syncedEval(String key, Codec codec, RedisCommand<T> returnType,
                                             String script, List<Object> keys, Object... params) {
                return (RFuture<T>) send(true, keys);
            }

            @Mock
            @SuppressWarnings("unchecked")
            public <T, R> RFuture<R> evalWriteAsync(String key, Codec codec, RedisCommand<T> returnType,
                                                    String script, List<Object> keys, Object... params) {
                return (RFuture<R>) send(false, keys);
            }
        }.getMockInstance();
    }

    private RFuture<Object> send(boolean synced, List<Object> keys) {
        Script script = new Script(synced, new ArrayList<>(keys), new CompletableFuture<>());
        scripts.add(script);
        return new CompletableFutureWrapper<>(script.reply());
    }

    private static String other(Object name) {
        if ("a".equals(name)) {
            return "b";
        }
        return "a";
    }

    @Test
    public void lockRoundGoesOnAfterScriptNoReplicaConfirmed() {
        LockTask task = new LockTask(LEASE_TIME, executor, 1, ids::incrementAndGet);
        task.add("a", "id:1", 1);
        task.add("b", "id:1", 1);

        try (LogCaptor logs = LogCaptor.forClass(LockTask.class)) {
            CompletableFuture<Void> round = task.execute().toCompletableFuture();
            assertThat(scripts).hasSize(1);
            assertThat(scripts.get(0).synced()).isTrue();
            Object first = scripts.get(0).keys().get(0);
            scripts.get(0).reply().completeExceptionally(NO_REPLICA_CONFIRMED);

            // the script is sent again without the wait, because its reply is lost with the exception
            assertThat(scripts).hasSize(2);
            assertThat(scripts.get(1).synced()).isFalse();
            assertThat(scripts.get(1).keys()).containsExactly(first);
            scripts.get(1).reply().complete(Collections.singletonList(first));

            // the round goes on, and its next script doesn't wait for replicas
            assertThat(scripts).hasSize(3);
            assertThat(scripts.get(2).synced()).isFalse();
            assertThat(scripts.get(2).keys()).containsExactly(other(first));
            scripts.get(2).reply().complete(Collections.singletonList(other(first)));

            assertThat(round).isCompleted();
            assertThat(task.name2entry).containsOnlyKeys("a", "b");
            assertThat(logs.getWarnLogs()).hasSize(1);
            assertThat(logs.getWarnLogs().get(0)).contains("[" + first + "]", "slavesSyncTimeout (1000 ms)");
            assertThat(logs.getErrorLogs()).isEmpty();
        }
    }

    @Test
    public void replyOfScriptSentAgainCancelsHoldThatIsGone() {
        LockTask task = new LockTask(LEASE_TIME, executor, 1, ids::incrementAndGet);
        task.add("a", "id:1", 1);
        task.add("b", "id:1", 1);

        CompletableFuture<Void> round = task.execute().toCompletableFuture();
        Object first = scripts.get(0).keys().get(0);
        scripts.get(0).reply().completeExceptionally(NO_REPLICA_CONFIRMED);
        assertThat(scripts).hasSize(2);
        // the key was gone when the script ran
        scripts.get(1).reply().complete(Collections.emptyList());
        assertThat(scripts).hasSize(3);
        scripts.get(2).reply().complete(Collections.singletonList(other(first)));

        assertThat(round).isCompleted();
        assertThat(task.name2entry).containsOnlyKeys(other(first));
    }

    @Test
    public void nextRoundWaitsForReplicasAgain() {
        LockTask task = new LockTask(LEASE_TIME, executor, 1, ids::incrementAndGet);
        task.add("a", "id:1", 1);

        task.execute();
        scripts.get(0).reply().completeExceptionally(NO_REPLICA_CONFIRMED);
        assertThat(scripts).hasSize(2);
        scripts.get(1).reply().complete(Collections.singletonList("a"));

        task.execute();

        assertThat(scripts).hasSize(3);
        assertThat(scripts.get(2).synced()).isTrue();
    }

    @Test
    public void otherFailureFailsScript() {
        LockTask task = new LockTask(LEASE_TIME, executor, 1, ids::incrementAndGet);
        task.add("a", "id:1", 1);

        try (LogCaptor logs = LogCaptor.forClass(LockTask.class)) {
            CompletableFuture<Void> round = task.execute().toCompletableFuture();
            RedisTimeoutException timeout = new RedisTimeoutException("no reply");
            scripts.get(0).reply().completeExceptionally(timeout);

            // not sent again and not logged as unconfirmed: only NoSyncedSlavesException means the script ran
            assertThat(scripts).hasSize(1);
            assertThat(round.handle((r, e) -> e).join()).isSameAs(timeout);
            assertThat(logs.getWarnLogs()).isEmpty();
        }
    }

    @Test
    public void renewalDoesNotWaitForReplicasWithSyncCheckOff() {
        config.setCheckLockSyncedSlaves(false);
        LockTask task = new LockTask(LEASE_TIME, executor, 1, ids::incrementAndGet);
        task.add("a", "id:1", 1);
        task.add("b", "id:1", 1);

        CompletableFuture<Void> round = task.execute().toCompletableFuture();
        assertThat(scripts).hasSize(1);
        assertThat(scripts.get(0).synced()).isFalse();
        scripts.get(0).reply().complete(scripts.get(0).keys());
        assertThat(scripts).hasSize(2);
        assertThat(scripts.get(1).synced()).isFalse();
        scripts.get(1).reply().complete(scripts.get(1).keys());

        assertThat(round).isCompleted();
    }

    @Test
    public void clusterRoundGoesOnToOtherSlots() {
        cluster = true;
        slots.put("a", 1);
        slots.put("b", 2);
        LockTask task = new LockTask(LEASE_TIME, executor, 10, ids::incrementAndGet);
        task.add("a", "id:1", 1);
        task.add("b", "id:1", 1);

        CompletableFuture<Void> round = task.execute().toCompletableFuture();
        Object first = scripts.get(0).keys().get(0);
        scripts.get(0).reply().completeExceptionally(NO_REPLICA_CONFIRMED);
        assertThat(scripts).hasSize(2);
        scripts.get(1).reply().complete(Collections.singletonList(first));

        // the script of the other slot is sent, without the wait
        assertThat(scripts).hasSize(3);
        assertThat(scripts.get(2).synced()).isFalse();
        assertThat(scripts.get(2).keys()).containsExactly(other(first));
        scripts.get(2).reply().complete(Collections.singletonList(other(first)));

        assertThat(round).isCompleted();
        assertThat(task.name2entry).containsOnlyKeys("a", "b");
    }

    @Test
    public void readLockRoundGoesOnAfterScriptNoReplicaConfirmed() {
        ReadLockTask task = new ReadLockTask(LEASE_TIME, executor, 1, ids::incrementAndGet);
        task.add("a", "id:1", 1, "a:{");
        task.add("b", "id:1", 1, "b:{");

        CompletableFuture<Void> round = task.execute().toCompletableFuture();
        Object first = scripts.get(0).keys().get(0);
        scripts.get(0).reply().completeExceptionally(NO_REPLICA_CONFIRMED);

        assertThat(scripts).hasSize(2);
        assertThat(scripts.get(1).synced()).isFalse();
        assertThat(scripts.get(1).keys()).isEqualTo(scripts.get(0).keys());
        scripts.get(1).reply().complete(Collections.singletonList(first));
        assertThat(scripts).hasSize(3);
        assertThat(scripts.get(2).synced()).isFalse();
        scripts.get(2).reply().complete(Collections.singletonList(other(first)));

        assertThat(round).isCompleted();
        assertThat(scripts).hasSize(3);
        assertThat(task.name2entry).containsOnlyKeys("a", "b");
    }

    @Test
    public void fastMultilockRoundGoesOnAfterScriptNoReplicaConfirmed() {
        FastMultilockTask task = new FastMultilockTask(LEASE_TIME, executor, 1, ids::incrementAndGet);
        task.add("a", "id:1", 1, Arrays.asList("field1"));
        task.add("b", "id:1", 1, Arrays.asList("field2"));

        CompletableFuture<Void> round = task.execute().toCompletableFuture();
        scripts.get(0).reply().completeExceptionally(NO_REPLICA_CONFIRMED);

        assertThat(scripts).hasSize(2);
        assertThat(scripts.get(1).synced()).isFalse();
        assertThat(scripts.get(1).keys()).isEqualTo(scripts.get(0).keys());
        scripts.get(1).reply().complete(Collections.singletonList(1L));
        assertThat(scripts).hasSize(3);
        assertThat(scripts.get(2).synced()).isFalse();
        scripts.get(2).reply().complete(Collections.singletonList(1L));

        assertThat(round).isCompleted();
        assertThat(scripts).hasSize(3);
        assertThat(task.name2entry).containsOnlyKeys("a", "b");
    }

    @Test
    public void fairLockWaiterRoundGoesOnAfterScriptNoReplicaConfirmed() {
        FairLockWaiterTask task = new FairLockWaiterTask(LEASE_TIME, executor, 1, ids::incrementAndGet);
        task.add("a", "a:alive", "a:timeout", "id:1", 1);
        task.add("b", "b:alive", "b:timeout", "id:1", 1);

        CompletableFuture<Void> round = task.execute().toCompletableFuture();
        scripts.get(0).reply().completeExceptionally(NO_REPLICA_CONFIRMED);

        assertThat(scripts).hasSize(2);
        assertThat(scripts.get(1).synced()).isFalse();
        assertThat(scripts.get(1).keys()).isEqualTo(scripts.get(0).keys());
        scripts.get(1).reply().complete(null);
        assertThat(scripts).hasSize(3);
        assertThat(scripts.get(2).synced()).isFalse();
        scripts.get(2).reply().complete(null);

        assertThat(round).isCompleted();
        assertThat(scripts).hasSize(3);
        assertThat(task.name2entry).containsOnlyKeys("a", "b");
    }

}
