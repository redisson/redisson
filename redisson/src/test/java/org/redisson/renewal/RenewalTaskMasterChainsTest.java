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
import org.redisson.config.Config;
import org.redisson.connection.ConnectionManager;
import org.redisson.connection.MasterSlaveEntry;
import org.redisson.connection.ServiceManager;
import org.redisson.misc.CompletableFutureWrapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

public class RenewalTaskMasterChainsTest {

    private static final long LEASE_TIME = 30_000;

    // A script sent by a task: its keys, and its reply, which the test completes.
    private record Script(List<Object> keys, CompletableFuture<Object> reply) {
    }

    @Injectable
    private MasterSlaveEntry master1;

    @Injectable
    private MasterSlaveEntry master2;

    private final List<Script> scripts = new ArrayList<>();
    private final Config config = new Config();
    private final Map<String, Integer> slots = new HashMap<>();
    private final Map<Integer, MasterSlaveEntry> masters = new HashMap<>();
    private final AtomicInteger armed = new AtomicInteger();
    private final AtomicLong ids = new AtomicLong();
    private boolean cluster = true;
    private CommandAsyncExecutor executor;

    @BeforeEach
    public void setUp() {
        ServiceManager serviceManager = new MockUp<ServiceManager>() {
            @Mock
            public boolean isClusterSetup() {
                return cluster;
            }

            @Mock
            public boolean isShuttingDown() {
                return false;
            }

            @Mock
            public Config getCfg() {
                return config;
            }

            @Mock
            public Timeout newTimeout(TimerTask task, long delay, TimeUnit unit) {
                armed.incrementAndGet();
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
                return masters.get(slot);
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
                return (RFuture<T>) send(keys);
            }
        }.getMockInstance();
    }

    private RFuture<Object> send(List<Object> keys) {
        Script script = new Script(new ArrayList<>(keys), new CompletableFuture<>());
        scripts.add(script);
        return new CompletableFutureWrapper<>(script.reply());
    }

    // a name in a slot of its own on the given master (null: a slot whose master isn't known)
    private void place(String name, int slot, MasterSlaveEntry master) {
        slots.put(name, slot);
        masters.put(slot, master);
    }

    private Script scriptFor(String name) {
        for (Script script : scripts) {
            if (script.keys().contains(name)) {
                return script;
            }
        }
        throw new AssertionError("no script for " + name + " in " + scripts);
    }

    private LockTask lockTask(String... names) {
        LockTask task = new LockTask(LEASE_TIME, executor, 100, ids::incrementAndGet);
        for (String name : names) {
            task.add(name, "id:1", 1);
        }
        return task;
    }

    @Test
    public void failureOnOneMasterDoesNotStopTheOthers() {
        place("a", 1, master1);
        place("b", 2, master2);
        LockTask task = lockTask("a", "b");

        try (LogCaptor logs = LogCaptor.forClass(LockTask.class)) {
            CompletableFuture<Void> round = task.execute().toCompletableFuture();
            // both masters get their first script at once
            assertThat(scripts).hasSize(2);
            RedisTimeoutException timeout = new RedisTimeoutException("no reply");
            scriptFor("a").reply().completeExceptionally(timeout);

            assertThat(round).isNotDone();
            scriptFor("b").reply().complete(Collections.singletonList("b"));

            assertThat(round).isCompletedExceptionally();
            assertThat(round.handle((r, e) -> e.getCause()).join()).isSameAs(timeout);
            assertThat(task.name2entry).containsOnlyKeys("a", "b");
            // the error names the locks of the master that failed, not those that were renewed
            assertThat(logs.getErrorLogs()).containsExactly("Can't update locks [a] expiration");
        }
    }

    @Test
    public void stalledMasterDoesNotDelayTheOthers() {
        place("a", 1, master1);
        place("b1", 2, master2);
        place("b2", 3, master2);
        LockTask task = lockTask("a", "b1", "b2");

        CompletableFuture<Void> round = task.execute().toCompletableFuture();
        assertThat(scripts).hasSize(2);
        Object firstOfMaster2 = scripts.get(0).keys().get(0);
        if ("a".equals(firstOfMaster2)) {
            firstOfMaster2 = scripts.get(1).keys().get(0);
        }
        Object secondOfMaster2 = "b1";
        if ("b1".equals(firstOfMaster2)) {
            secondOfMaster2 = "b2";
        }

        // master1 doesn't answer; master2 goes through both of its slots meanwhile
        scriptFor(firstOfMaster2.toString()).reply().complete(Collections.singletonList(firstOfMaster2));
        assertThat(scripts).hasSize(3);
        assertThat(scripts.get(2).keys()).containsExactly(secondOfMaster2);
        scripts.get(2).reply().complete(Collections.singletonList(secondOfMaster2));
        assertThat(round).isNotDone();

        scriptFor("a").reply().complete(Collections.singletonList("a"));
        assertThat(round).isCompleted();
        assertThat(task.name2entry).containsOnlyKeys("a", "b1", "b2");
    }

    @Test
    public void chainEndsAtTheFirstFailureOfItsMaster() {
        place("a1", 1, master1);
        place("a2", 2, master1);
        place("b", 3, master2);
        LockTask task = lockTask("a1", "a2", "b");

        CompletableFuture<Void> round = task.execute().toCompletableFuture();
        assertThat(scripts).hasSize(2);
        Script firstOfMaster1 = scripts.get(0);
        if (firstOfMaster1.keys().contains("b")) {
            firstOfMaster1 = scripts.get(1);
        }
        firstOfMaster1.reply().completeExceptionally(new RedisTimeoutException("no reply"));
        scriptFor("b").reply().complete(Collections.singletonList("b"));

        // the other slot of master1 would wait out the same timeouts: it isn't sent in this round
        assertThat(scripts).hasSize(2);
        assertThat(round).isCompletedExceptionally();
    }

    @Test
    public void slotsWithoutKnownMasterFormAChainOfTheirOwn() {
        place("a", 1, master1);
        place("x", 2, null);
        LockTask task = lockTask("a", "x");

        CompletableFuture<Void> round = task.execute().toCompletableFuture();
        assertThat(scripts).hasSize(2);
        scriptFor("x").reply().completeExceptionally(new RedisTimeoutException("no reply"));
        scriptFor("a").reply().complete(Collections.singletonList("a"));

        assertThat(round).isCompletedExceptionally();
        assertThat(task.name2entry).containsOnlyKeys("a", "x");
    }

    @Test
    public void singleMasterRoundStillEndsAtTheFirstFailure() {
        cluster = false;
        LockTask task = new LockTask(LEASE_TIME, executor, 1, ids::incrementAndGet);
        task.add("a", "id:1", 1);
        task.add("b", "id:1", 1);

        try (LogCaptor logs = LogCaptor.forClass(LockTask.class)) {
            CompletableFuture<Void> round = task.execute().toCompletableFuture();
            RedisTimeoutException timeout = new RedisTimeoutException("no reply");
            scripts.get(0).reply().completeExceptionally(timeout);

            // one master: the next script would wait out the same timeouts
            assertThat(scripts).hasSize(1);
            assertThat(round.handle((r, e) -> e).join()).isSameAs(timeout);
            assertThat(logs.getErrorLogs()).hasSize(1);
            assertThat(logs.getErrorLogs().get(0)).startsWith("Can't update locks [").contains("a", "b");
        }
    }

    @Test
    public void runArmsTheNextRoundBeforeTheRoundCompletes() {
        place("a", 1, master1);
        LockTask task = lockTask("a");
        // armed by the add() that inserted the entry
        assertThat(armed).hasValue(1);

        task.run(null);
        assertThat(scripts).hasSize(1);
        assertThat(armed).hasValue(2);

        // the round completing doesn't arm another one: one timeout is pending
        scripts.get(0).reply().complete(Collections.singletonList("a"));
        assertThat(armed).hasValue(2);
    }

    @Test
    public void runArmsOnceWhenTheRoundFails() {
        place("a", 1, master1);
        LockTask task = lockTask("a");

        task.run(null);
        scripts.get(0).reply().completeExceptionally(new RedisTimeoutException("no reply"));

        assertThat(armed).hasValue(2);
    }

    @Test
    public void runDoesNotArmWhenNothingIsRenewed() {
        place("a", 1, master1);
        LockTask task = lockTask("a");
        task.cancelExpirationRenewal("a", 1L);

        task.run(null);

        assertThat(scripts).isEmpty();
        assertThat(armed).hasValue(1);
    }

}
