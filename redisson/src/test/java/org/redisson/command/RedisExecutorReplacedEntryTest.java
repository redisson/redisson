package org.redisson.command;

import org.junit.jupiter.api.Test;
import org.redisson.client.RedisConnection;
import org.redisson.client.protocol.RedisCommand;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.config.MasterSlaveServersConfig;
import org.redisson.connection.MasterSlaveEntry;
import org.redisson.connection.NodeSource;

import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class RedisExecutorReplacedEntryTest {

    @Test
    public void testFollowsReplacement() {
        RecordingEntry original = new RecordingEntry();
        RecordingEntry replacement = new RecordingEntry();
        original.setReplacedBy(replacement);

        RedisExecutor<String, Void> executor = createExecutor(original, false);
        executor.connectionWriteOp(RedisCommands.PING, new CompletableFuture<>());

        assertEquals(0, original.connectionRequests);
        assertEquals(1, replacement.connectionRequests);
    }

    @Test
    public void testFollowsReplacementChain() {
        RecordingEntry first = new RecordingEntry();
        RecordingEntry second = new RecordingEntry();
        RecordingEntry last = new RecordingEntry();
        first.setReplacedBy(second);
        second.setReplacedBy(last);

        RedisExecutor<String, Void> executor = createExecutor(first, false);
        executor.connectionWriteOp(RedisCommands.PING, new CompletableFuture<>());

        assertEquals(0, first.connectionRequests);
        assertEquals(0, second.connectionRequests);
        assertEquals(1, last.connectionRequests);
    }

    @Test
    public void testKeepsPinnedEntryForBroadcastCommand() {
        RecordingEntry original = new RecordingEntry();
        RecordingEntry replacement = new RecordingEntry();
        original.setReplacedBy(replacement);

        RedisExecutor<String, Void> executor = createExecutor(original, true);
        executor.connectionWriteOp(RedisCommands.PING, new CompletableFuture<>());

        assertEquals(1, original.connectionRequests);
        assertEquals(0, replacement.connectionRequests);
    }

    private static RedisExecutor<String, Void> createExecutor(MasterSlaveEntry entry, boolean ignoreRedirect) {
        NodeSource source = new NodeSource(entry);
        return new RedisExecutor<>(false, source, null, RedisCommands.PING, new Object[0],
                new CompletableFuture<>(), ignoreRedirect, null, null, null,
                false, 0, null, 0, false, null);
    }

    private static class RecordingEntry extends MasterSlaveEntry {

        int connectionRequests;

        RecordingEntry() {
            super(null, new MasterSlaveServersConfig());
        }

        @Override
        public CompletableFuture<RedisConnection> connectionWriteOp(RedisCommand<?> command) {
            connectionRequests++;
            return CompletableFuture.completedFuture(null);
        }
    }
}
