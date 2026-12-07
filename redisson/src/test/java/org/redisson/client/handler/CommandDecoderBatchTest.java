package org.redisson.client.handler;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.CharsetUtil;
import nl.altindag.log.LogCaptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.redisson.client.RedisException;
import org.redisson.client.RedisMovedException;
import org.redisson.client.RedisWaitException;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.protocol.CommandData;
import org.redisson.client.protocol.CommandsData;
import org.redisson.client.protocol.RedisCommand;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.client.protocol.QueueCommand;
import org.redisson.config.CommandMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CommandDecoderBatchTest {

    private enum SyncMode {
        NONE, WAIT, WAITAOF
    }

    private enum Prefix {
        NONE, ASKING, REFUSED_REPLY_OFF, ASKING_AND_REFUSED_REPLY_OFF
    }

    private enum Retry {
        ASK, MOVED, SYNC
    }

    private EmbeddedChannel channel;

    @BeforeEach
    void setUp() {
        channel = new EmbeddedChannel(new CommandEncoder(CommandMapper.direct()),
                CommandBatchEncoder.INSTANCE, new CommandsQueue(), new CommandDecoder("redis"));
    }

    @AfterEach
    void tearDown() {
        channel.finishAndReleaseAll();
    }

    @ParameterizedTest
    @CsvSource({
            "false, NONE, 0", "true, NONE, 0",
            "false, NONE, 1", "true, NONE, 1",
            "false, WAIT, 0", "true, WAIT, 0",
            "false, WAIT, 1", "true, WAIT, 1",
            "false, WAITAOF, 0", "true, WAITAOF, 0",
            "false, WAITAOF, 1", "true, WAITAOF, 1"
    })
    void testSkipResultBatchPreservesFollowingReplies(boolean atomic, SyncMode syncMode, int fragmentSize) {
        try (LogCaptor logs = LogCaptor.forClass(CommandDecoder.class)) {
            assertFollowingReplies(skipResultBatch(atomic, syncMode), syncMode, fragmentSize, "+OK\r\n");
            assertThat(logs.getWarnLogs()).isEmpty();
        }
    }

    @ParameterizedTest
    @CsvSource({"NONE, 0", "NONE, 1", "WAIT, 0", "WAIT, 1", "WAITAOF, 0", "WAITAOF, 1"})
    void testQueuedSkipResultBatchPreservesFollowingReplies(SyncMode syncMode, int fragmentSize) {
        CommandsData batch = queuedSkipResultBatch(syncMode);
        // CLIENT REPLY OFF is queued inside MULTI. EXEC returns the earlier SET result and
        // its CLIENT REPLY OFF result, whose suppressed reply is replaced by CLIENT REPLY ON's OK.
        assertFollowingReplies(batch, syncMode, fragmentSize, "+QUEUED\r\n*2\r\n+OK\r\n+OK\r\n");
        assertThat(batch.getCommands().get(1).getPromise()).isCompleted();
    }

    private void assertFollowingReplies(CommandsData skippedBatch, SyncMode syncMode,
                                        int fragmentSize, String batchReply) {
        CommandData<String, String> ping = command(RedisCommands.PING);
        CommandData<Integer, Integer> cardinality = command(RedisCommands.SCARD_INT, "set");
        CommandData<Void, Void> set = command(RedisCommands.SET, "after", "value");
        CommandsData followingBatch = new CommandsData(new CompletableFuture<>(),
                List.of(cardinality, set), false, false, false, false);
        channel.writeOutbound(skippedBatch, ping, followingBatch);

        // TCP may deliver batch replies together with replies to subsequent queued commands.
        String replies = batchReply;
        if (syncMode == SyncMode.WAIT) {
            replies += ":1\r\n";
        } else if (syncMode == SyncMode.WAITAOF) {
            replies += "*2\r\n:1\r\n:1\r\n";
        }
        replies += "+PONG\r\n:5\r\n+OK\r\n";
        receive(replies, fragmentSize);

        assertThat(skippedBatch.getPromise()).isCompletedWithValue(null);
        assertThat(ping.getPromise()).isCompletedWithValue("PONG");
        assertThat(cardinality.getPromise()).isCompletedWithValue(5);
        assertThat(set.getPromise()).isCompletedWithValue(null);
        assertThat(followingBatch.getPromise()).isCompletedWithValue(null);
        if (syncMode != SyncMode.NONE) {
            Object syncResult = skippedBatch.getCommands().get(skippedBatch.getCommands().size() - 1)
                    .getPromise().getNow(null);
            assertThat(syncResult).isEqualTo(syncMode == SyncMode.WAIT ? 1 : List.of(1, 1));
        }
        assertThat(channel.attr(CommandsQueue.COMMANDS_QUEUE).get()).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(value = SyncMode.class, names = {"WAIT", "WAITAOF"})
    void testSkipResultBatchWaitsForSyncReplyAndPropagatesFailure(SyncMode syncMode) {
        CommandsData batch = skipResultBatch(false, syncMode);
        CommandData<String, String> ping = command(RedisCommands.PING);
        channel.writeOutbound(batch, ping);

        receive("+OK\r\n", 0);
        assertThat(batch.getPromise()).isNotDone();
        assertThat(ping.getPromise()).isNotDone();

        receive("-ERR synchronization failed\r\n+PONG\r\n", 0);
        assertThatThrownBy(batch.getPromise()::join)
                .hasCauseInstanceOf(RedisException.class)
                .hasMessageContaining("synchronization failed");
        assertThat(ping.getPromise()).isCompletedWithValue("PONG");
        assertThat(channel.attr(CommandsQueue.COMMANDS_QUEUE).get()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"false, 0", "true, 0", "false, 1", "true, 1"})
    void testRejectedReplyOffPreservesFollowingReplies(boolean atomic, int fragmentSize) {
        CommandsData batch = skipResultBatch(atomic, SyncMode.NONE);
        try (LogCaptor logs = LogCaptor.forClass(channel.pipeline().get(CommandDecoder.class).getClass())) {
            assertRejectedBatch(batch, "-NOPERM User limited has no permissions to run the 'client|reply' command\r\n"
                    + (atomic ? "+OK\r\n+QUEUED\r\n*1\r\n+OK\r\n" : "+OK\r\n")
                    + "-NOPERM User limited has no permissions to run the 'client|reply' command\r\n", fragmentSize, false);
            assertThat(logs.getWarnLogs()).satisfiesExactly(message -> assertThat(message)
                    .contains("CLIENT REPLY OFF", "suppression is disabled", "NOPERM", "client|reply"));
        }
    }

    @ParameterizedTest
    @CsvSource({"false, 0", "true, 0", "false, 1", "true, 1"})
    void testRejectedQueuedReplyOffPreservesFollowingReplies(boolean replica, int fragmentSize) {
        CommandsData batch = queuedSkipResultBatch(SyncMode.NONE);
        String replies = replica
                ? "+QUEUED\r\n-EXECABORT Transaction discarded because of: READONLY You can't write against a read only replica.\r\n+OK\r\n"
                : "-NOPERM User limited has no permissions to run the 'client|reply' command\r\n"
                    + "-EXECABORT Transaction discarded because of previous errors.\r\n"
                    + "-NOPERM User limited has no permissions to run the 'client|reply' command\r\n";
        try (LogCaptor logs = LogCaptor.forClass(channel.pipeline().get(CommandDecoder.class).getClass())) {
            assertRejectedBatch(batch, replies, fragmentSize, true);
            assertThatThrownBy(batch.getCommands().get(1).getPromise()::join)
                    .hasCauseInstanceOf(RedisException.class).hasMessageContaining("EXECABORT");
            if (replica) {
                assertThat(logs.getWarnLogs()).isEmpty();
                assertThatThrownBy(batch.getCommands().get(1).getPromise()::join)
                        .hasMessageContaining("READONLY").cause().hasNoCause();
            } else {
                assertThat(logs.getWarnLogs()).satisfiesExactly(message ->
                        assertThat(message).contains("NOPERM", "client|reply"));
                assertThatThrownBy(batch.getCommands().get(1).getPromise()::join)
                        .rootCause().hasMessage("NOPERM User limited has no permissions to run the 'client|reply' command");
                assertThatThrownBy(batch.getPromise()::join)
                        .hasMessageContaining("EXECABORT").rootCause().hasMessageContaining("NOPERM");
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false, 0", "true, 0", "false, 1", "true, 1"})
    void testRefusalWarningSanitizesUntrustedLineBreaks(boolean queued, int fragmentSize) {
        CommandsData batch = queued ? queuedSkipResultBatch(SyncMode.NONE) : skipResultBatch(false, SyncMode.NONE);
        // Adversarial server bytes: a bare LF must not become a second log line.
        String reason = "NOPERM client|reply denied\nFORGED log entry";
        String replies = "-" + reason + "\r\n"
                + (queued ? "-EXECABORT Transaction discarded because of previous errors.\r\n" : "+OK\r\n")
                + "-" + reason + "\r\n";
        try (LogCaptor logs = LogCaptor.forClass(CommandDecoder.class)) {
            assertRejectedBatch(batch, replies, fragmentSize, queued);
            assertThat(logs.getWarnLogs()).satisfiesExactly(message -> assertThat(message)
                    .contains("NOPERM client|reply denied_FORGED log entry")
                    .doesNotContain("\r", "\n"));
            if (queued) {
                assertThatThrownBy(batch.getCommands().get(1).getPromise()::join)
                        .hasMessageContaining("EXECABORT").rootCause().hasMessage(reason);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false"})
    void testRefusalWarnsOncePerConnection(boolean queued, boolean atomic) {
        String refusal = "-NOPERM User limited has no permissions to run the 'client|reply' command\r\n";
        String replies = refusal
                + (queued ? "-EXECABORT Transaction discarded because of previous errors.\r\n"
                    : atomic ? "+OK\r\n+QUEUED\r\n*1\r\n+OK\r\n" : "+OK\r\n")
                + refusal;
        try (LogCaptor logs = LogCaptor.forClass(CommandDecoder.class)) {
            assertFollowingReplies(skipResultBatch(false, SyncMode.NONE), SyncMode.NONE, 0, "+OK\r\n");
            for (int i = 0; i < 2; i++) {
                CommandsData batch = queued ? queuedSkipResultBatch(SyncMode.NONE) : skipResultBatch(atomic, SyncMode.NONE);
                assertRejectedBatch(batch, replies, 1, queued);
                if (queued) {
                    assertThatThrownBy(batch.getCommands().get(1).getPromise()::join)
                            .rootCause().hasMessageContaining("NOPERM");
                }
            }
            assertThat(logs.getWarnLogs()).hasSize(1);

            channel.finishAndReleaseAll();
            setUp();
            CommandsData batch = queued ? queuedSkipResultBatch(SyncMode.NONE) : skipResultBatch(atomic, SyncMode.NONE);
            assertRejectedBatch(batch, replies, 1, queued);
            assertThat(logs.getWarnLogs()).hasSize(2);
        }
    }

    @ParameterizedTest
    @CsvSource({"NONE, 0", "NONE, 1", "ASKING, 0", "ASKING, 1", "REFUSED_REPLY_OFF, 0", "REFUSED_REPLY_OFF, 1",
            "ASKING_AND_REFUSED_REPLY_OFF, 0", "ASKING_AND_REFUSED_REPLY_OFF, 1"})
    void testExecResultsReachTheirCommands(Prefix prefix, int fragmentSize) {
        CommandData<Long, Long> increment = command(RedisCommands.INCR, "counter");
        CommandData<Object, Object> value = command(RedisCommands.GET, "key");
        String refusal = "-NOPERM User limited has no permissions to run the 'client|reply' command\r\n";
        boolean asking = prefix == Prefix.ASKING || prefix == Prefix.ASKING_AND_REFUSED_REPLY_OFF;
        boolean refused = prefix == Prefix.REFUSED_REPLY_OFF || prefix == Prefix.ASKING_AND_REFUSED_REPLY_OFF;
        List<CommandData<?, ?>> commands = new ArrayList<>();
        String replies = "";
        if (asking) {
            commands.add(command(RedisCommands.ASKING));
            replies += "+OK\r\n";
        }
        if (refused) {
            commands.add(command(RedisCommands.CLIENT_REPLY, "OFF"));
            replies += refusal;
        }
        commands.add(command(RedisCommands.MULTI));
        commands.add(increment);
        commands.add(value);
        commands.add(command(RedisCommands.EXEC));
        // Redis 8.10.3: one element in the EXEC reply for each command after MULTI.
        replies += "+OK\r\n+QUEUED\r\n+QUEUED\r\n*2\r\n:5\r\n$1\r\na\r\n";
        if (refused) {
            commands.add(command(RedisCommands.CLIENT_REPLY, "ON"));
            replies += refusal;
        }
        CommandsData batch = new CommandsData(new CompletableFuture<>(), commands, refused, true, false, false);
        CommandData<String, String> ping = command(RedisCommands.PING);
        channel.writeOutbound(batch, ping);

        receive(replies + "+PONG\r\n", fragmentSize);

        assertThat(batch.getPromise()).isCompleted();
        assertThat(increment.getPromise()).isCompletedWithValue(5L);
        assertThat(value.getPromise()).isCompletedWithValue("a");
        assertThat(ping.getPromise()).isCompletedWithValue("PONG");
        assertThat(channel.attr(CommandsQueue.COMMANDS_QUEUE).get()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"ASK, 0", "ASK, 1", "MOVED, 0", "MOVED, 1", "SYNC, 0", "SYNC, 1"})
    void testRetriedSkipResultBatchReadsEveryReply(Retry retry, int fragmentSize) {
        // A batch that is sent again leaves out the commands that are done: CLIENT REPLY OFF and ON
        // after a rejected CLIENT REPLY OFF, CLIENT REPLY OFF only after an accepted one.
        // Nothing turns the replies off then, and Redis answers every command.
        CommandData<Void, Void> first = command(RedisCommands.SET, "key1", "value");
        CommandData<Void, Void> second = command(RedisCommands.SET, "key2", "value");
        CommandData<Long, Long> increment = command(RedisCommands.INCR, "counter");
        List<CommandData<?, ?>> commands = new ArrayList<>();
        String replies;
        Class<? extends Throwable> failure = null;
        if (retry == Retry.ASK) {
            commands.add(command(RedisCommands.ASKING));
            commands.add(first);
            commands.add(second);
            // Redis 8.10.3, importing node: ASKING is valid for one command only.
            replies = "+OK\r\n+OK\r\n-MOVED 15891 127.0.0.1:7002\r\n";
            failure = RedisMovedException.class;
        } else if (retry == Retry.MOVED) {
            commands.add(first);
            commands.add(second);
            replies = "+OK\r\n+OK\r\n";
        } else {
            commands.add(increment);
            commands.add(command(RedisCommands.CLIENT_REPLY, "ON"));
            commands.add(command(RedisCommands.WAITAOF, 1, 1, 50));
            replies = ":5\r\n+OK\r\n-ERR WAITAOF cannot be used when numlocal is set but appendonly is disabled.\r\n";
            failure = RedisWaitException.class;
        }
        CommandsData batch = new CommandsData(new CompletableFuture<>(), commands, true, false, false, retry == Retry.SYNC);
        CommandData<String, String> ping = command(RedisCommands.PING);
        CommandData<Integer, Integer> cardinality = command(RedisCommands.SCARD_INT, "set");
        channel.writeOutbound(batch, ping, cardinality);

        try (LogCaptor logs = LogCaptor.forClass(CommandDecoder.class)) {
            receive(replies + "+PONG\r\n:5\r\n", fragmentSize);
            assertThat(logs.getWarnLogs()).isEmpty();
        }

        if (failure == null) {
            assertThat(batch.getPromise()).isCompletedWithValue(null);
        } else {
            // The executor sends the batch again only if it sees this error.
            assertThat(batch.getPromise()).isCompletedExceptionally();
            assertThatThrownBy(() -> batch.getPromise().getNow(null)).hasCauseInstanceOf(failure);
        }
        if (retry == Retry.SYNC) {
            assertThat(increment.getPromise()).isCompletedWithValue(5L);
        } else {
            assertThat(first.getPromise()).isCompletedWithValue(null);
        }
        if (retry == Retry.MOVED) {
            assertThat(second.getPromise()).isCompletedWithValue(null);
        }
        assertThat(ping.getPromise()).isCompletedWithValue("PONG");
        assertThat(cardinality.getPromise()).isCompletedWithValue(5);
        assertThat(channel.attr(CommandsQueue.COMMANDS_QUEUE).get()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"false, 0", "false, 1", "true, 0", "true, 1"})
    void testAskingBeforeReplyOffPreservesFollowingReplies(boolean refused, int fragmentSize) {
        List<CommandData<?, ?>> commands = new ArrayList<>();
        commands.add(command(RedisCommands.ASKING));
        commands.add(command(RedisCommands.CLIENT_REPLY, "OFF"));
        commands.add(command(RedisCommands.SET, "key", "value"));
        commands.add(command(RedisCommands.CLIENT_REPLY, "ON"));
        CommandsData batch = new CommandsData(new CompletableFuture<>(), commands, true, false, false, false);
        // ASKING is sent before CLIENT REPLY OFF, so Redis always answers it.
        String replies = "+OK\r\n+OK\r\n";
        if (refused) {
            String refusal = "-NOPERM User limited has no permissions to run the 'client|reply' command\r\n";
            replies = "+OK\r\n" + refusal + "+OK\r\n" + refusal;
        }
        try (LogCaptor logs = LogCaptor.forClass(CommandDecoder.class)) {
            assertRejectedBatch(batch, replies, fragmentSize, false);
            if (refused) {
                assertThat(logs.getWarnLogs()).satisfiesExactly(message -> assertThat(message)
                        .contains("CLIENT REPLY OFF", "NOPERM", "client|reply"));
            } else {
                assertThat(logs.getWarnLogs()).isEmpty();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "TRYAGAIN Multiple keys request during rehashing of slot",
            "LOADING Redis is loading the dataset in memory",
            "OOM command not allowed when used memory > 'maxmemory'.",
            "ERR -OOM command not allowed",
            "NOAUTH Authentication required.",
            "WRONGPASS invalid username-password pair or user is disabled.",
            "CLUSTERDOWN Hash slot not served",
            "MASTERDOWN Link with MASTER is down and replica-serve-stale-data is set to 'no'.",
            "BUSY Redis is busy running a script.",
            "WAIT cannot be used with replica instances.",
            "READONLY You can't write against a read only replica.",
            "NOSCRIPT No matching script.",
            "NOREPLICAS Not enough good replicas to write."
    })
    void testErrorReplyWithoutCommandIsReported(String error) {
        try (LogCaptor logs = LogCaptor.forClass(CommandDecoder.class)) {
            // No command waits for a reply.
            receive("-" + error + "\r\n", 0);
            assertThat(logs.getErrorLogs()).satisfiesExactly(message -> assertThat(message).contains(error));
        }

        CommandData<String, String> ping = command(RedisCommands.PING);
        channel.writeOutbound(ping);
        receive("+PONG\r\n", 0);
        assertThat(ping.getPromise()).isCompletedWithValue("PONG");
    }

    @ParameterizedTest
    @CsvSource({"0", "1"})
    void testErrorOfCommandQueuedInTransactionIsReported(int fragmentSize) {
        CommandsData batch = new CommandsData(new CompletableFuture<>(),
                List.of(command(RedisCommands.MULTI), command(RedisCommands.SET, "key", "value"), command(RedisCommands.EXEC)),
                false, true, false, false);
        CommandData<String, String> ping = command(RedisCommands.PING);
        channel.writeOutbound(batch, ping);

        try (LogCaptor logs = LogCaptor.forClass(CommandDecoder.class)) {
            // Redis 8.10.3 with maxmemory reached. The reply to a queued command has no command of its own.
            receive("+OK\r\n-OOM command not allowed when used memory > 'maxmemory'.\r\n"
                    + "-EXECABORT Transaction discarded because of previous errors.\r\n+PONG\r\n", fragmentSize);
            assertThat(logs.getErrorLogs()).satisfiesExactly(message -> assertThat(message)
                    .contains("OOM command not allowed"));
        }

        assertThat(batch.getPromise()).isCompletedExceptionally();
        assertThatThrownBy(() -> batch.getPromise().getNow(null)).hasMessageContaining("EXECABORT");
        assertThat(ping.getPromise()).isCompletedWithValue("PONG");
        assertThat(channel.attr(CommandsQueue.COMMANDS_QUEUE).get()).isEmpty();
    }

    private void assertRejectedBatch(CommandsData batch, String replies, int fragmentSize, boolean failed) {
        CommandData<String, String> ping = command(RedisCommands.PING);
        CommandData<Integer, Integer> cardinality = command(RedisCommands.SCARD_INT, "set");
        channel.writeOutbound(batch, ping, cardinality);

        receive(replies + "+PONG\r\n:5\r\n", fragmentSize);

        if (failed) {
            assertThatThrownBy(batch.getPromise()::join).hasCauseInstanceOf(RedisException.class);
        } else {
            assertThat(batch.getPromise()).isCompletedWithValue(null);
        }
        assertThat(ping.getPromise()).isCompletedWithValue("PONG");
        assertThat(cardinality.getPromise()).isCompletedWithValue(5);
        assertThat(channel.attr(CommandsQueue.COMMANDS_QUEUE).get()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"false, NONE", "true, NONE", "false, WAIT", "true, WAIT", "false, WAITAOF", "true, WAITAOF"})
    void testCompletedSkipResultBatchSkipsAllItsReplies(boolean queued, SyncMode syncMode) {
        CommandsData batch = queued ? queuedSkipResultBatch(syncMode) : skipResultBatch(false, syncMode);
        batch.getPromise().completeExceptionally(new java.util.concurrent.TimeoutException());
        CommandData<String, String> ping = command(RedisCommands.PING);
        CommandData<Integer, Integer> cardinality = command(RedisCommands.SCARD_INT, "set");
        channel.writeOutbound(batch, ping, cardinality);

        String replies = queued ? "+QUEUED\r\n*2\r\n+OK\r\n+OK\r\n" : "+OK\r\n";
        if (syncMode == SyncMode.WAIT) {
            replies += ":1\r\n";
        } else if (syncMode == SyncMode.WAITAOF) {
            replies += "*2\r\n:1\r\n:1\r\n";
        }
        receive(replies + "+PONG\r\n:5\r\n", 1);

        assertThat(ping.getPromise()).isCompletedWithValue("PONG");
        assertThat(cardinality.getPromise()).isCompletedWithValue(5);
        assertThat(channel.attr(CommandsQueue.COMMANDS_QUEUE).get()).isEmpty();
    }

    private static class ResumingDecoder extends CommandDecoder {

        private boolean split;
        private final boolean completeAfterFirstReply;

        ResumingDecoder() {
            this(false);
        }

        ResumingDecoder(boolean completeAfterFirstReply) {
            super("redis");
            this.completeAfterFirstReply = completeAfterFirstReply;
        }

        @Override
        protected void decodeCommand(Channel channel, ByteBuf in, QueueCommand data, int endIndex, State state)
                throws Exception {
            if (data instanceof CommandsData && !split) {
                split = true;
                int size = skipCommand(in) - in.readerIndex();
                // Return after one complete frame through the protected decoding entry point.
                // The next invocation resumes the same batch with its real checkpointed state.
                ByteBuf firstReply = in.readSlice(size);
                super.decodeCommand(channel, firstReply, data, size, state);
                if (completeAfterFirstReply) {
                    ((CommandsData) data).getPromise().completeExceptionally(new java.util.concurrent.TimeoutException());
                }
                return;
            }
            super.decodeCommand(channel, in, data, endIndex, state);
        }
    }

    @ParameterizedTest
    @CsvSource({"NONE, 0", "NONE, 1", "WAIT, 0", "WAIT, 1", "WAITAOF, 0", "WAITAOF, 1"})
    void testQueuedBatchResumesAfterQueuedReply(SyncMode syncMode, int fragmentSize) {
        channel.pipeline().replace(CommandDecoder.class, "resuming-decoder", new ResumingDecoder());
        assertFollowingReplies(queuedSkipResultBatch(syncMode), syncMode, fragmentSize,
                "+QUEUED\r\n*2\r\n+OK\r\n+OK\r\n");
    }

    @ParameterizedTest
    @CsvSource({"false, 0", "true, 0", "false, 1", "true, 1"})
    void testRejectedReplyOffResumesWithRepliesEnabled(boolean atomic, int fragmentSize) {
        channel.pipeline().replace(CommandDecoder.class, "resuming-decoder", new ResumingDecoder());
        testRejectedReplyOffPreservesFollowingReplies(atomic, fragmentSize);
    }

    @ParameterizedTest
    @CsvSource({"false, 0", "true, 0", "false, 1", "true, 1"})
    void testQueuedRejectionRetainsReasonAfterResume(boolean replica, int fragmentSize) {
        channel.pipeline().replace(CommandDecoder.class, "resuming-decoder", new ResumingDecoder());
        testRejectedQueuedReplyOffPreservesFollowingReplies(replica, fragmentSize);
    }

    @ParameterizedTest
    @CsvSource({"WAIT, 0", "WAIT, 1", "WAITAOF, 0", "WAITAOF, 1"})
    void testSkippedBatchResumesAtSyncReply(SyncMode syncMode, int fragmentSize) {
        channel.pipeline().replace(CommandDecoder.class, "resuming-decoder", new ResumingDecoder());
        assertFollowingReplies(skipResultBatch(false, syncMode), syncMode, fragmentSize, "+OK\r\n");
    }

    @ParameterizedTest
    @CsvSource({"0", "1"})
    void testBatchFailureSurvivesResumedDecoding(int fragmentSize) {
        channel.pipeline().replace(CommandDecoder.class, "resuming-decoder", new ResumingDecoder());
        CommandData<Integer, Integer> wrongType = command(RedisCommands.SCARD_INT, "string-key");
        CommandData<Integer, Integer> cardinality = command(RedisCommands.SCARD_INT, "set");
        CommandsData batch = new CommandsData(new CompletableFuture<>(), List.of(wrongType, cardinality),
                false, false, false, false);
        CommandData<String, String> ping = command(RedisCommands.PING);
        channel.writeOutbound(batch, ping);
        receive("-WRONGTYPE Operation against a key holding the wrong kind of value\r\n:5\r\n+PONG\r\n", fragmentSize);

        assertThatThrownBy(batch.getPromise()::join).hasCauseInstanceOf(RedisException.class);
        assertThat(cardinality.getPromise()).isCompletedWithValue(5);
        assertThat(ping.getPromise()).isCompletedWithValue("PONG");
        assertThat(channel.attr(CommandsQueue.COMMANDS_QUEUE).get()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"true, NONE", "false, WAIT", "true, WAIT", "false, WAITAOF", "true, WAITAOF"})
    void testCompletedBatchSkipsOnlyRemainingRepliesAfterResume(boolean queued, SyncMode syncMode) {
        channel.pipeline().replace(CommandDecoder.class, "resuming-decoder", new ResumingDecoder(true));
        CommandsData batch = queued ? queuedSkipResultBatch(syncMode) : skipResultBatch(false, syncMode);
        CommandData<String, String> ping = command(RedisCommands.PING);
        CommandData<Integer, Integer> cardinality = command(RedisCommands.SCARD_INT, "set");
        channel.writeOutbound(batch, ping, cardinality);
        String replies = queued ? "+QUEUED\r\n*2\r\n+OK\r\n+OK\r\n" : "+OK\r\n";
        if (syncMode == SyncMode.WAIT) {
            replies += ":1\r\n";
        } else if (syncMode == SyncMode.WAITAOF) {
            replies += "*2\r\n:1\r\n:1\r\n";
        }
        receive(replies + "+PONG\r\n:5\r\n", 1);

        assertThatThrownBy(batch.getPromise()::join).hasCauseInstanceOf(java.util.concurrent.TimeoutException.class);
        assertThat(ping.getPromise()).isCompletedWithValue("PONG");
        assertThat(cardinality.getPromise()).isCompletedWithValue(5);
        assertThat(channel.attr(CommandsQueue.COMMANDS_QUEUE).get()).isEmpty();
    }

    private CommandsData queuedSkipResultBatch(SyncMode syncMode) {
        List<CommandData<?, ?>> commands = new ArrayList<>();
        commands.add(command(RedisCommands.CLIENT_REPLY, "OFF"));
        commands.add(command(RedisCommands.EXEC));
        commands.add(command(RedisCommands.CLIENT_REPLY, "ON"));
        if (syncMode == SyncMode.WAIT) {
            commands.add(command(RedisCommands.WAIT, 1, 1000));
        } else if (syncMode == SyncMode.WAITAOF) {
            commands.add(command(RedisCommands.WAITAOF, 1, 1, 1000));
        }
        List<CommandData<?, ?>> attached = List.of(command(RedisCommands.SET, "key", "value"),
                command(RedisCommands.EXEC));
        return new CommandsData(new CompletableFuture<>(), commands, attached,
                true, false, true, syncMode != SyncMode.NONE);
    }

    private CommandsData skipResultBatch(boolean atomic, SyncMode syncMode) {
        List<CommandData<?, ?>> commands = new ArrayList<>();
        commands.add(command(RedisCommands.CLIENT_REPLY, "OFF"));
        if (atomic) {
            commands.add(command(RedisCommands.MULTI));
        }
        commands.add(command(RedisCommands.SET, "key", "value"));
        if (atomic) {
            commands.add(command(RedisCommands.EXEC));
        }
        commands.add(command(RedisCommands.CLIENT_REPLY, "ON"));
        if (syncMode == SyncMode.WAIT) {
            commands.add(command(RedisCommands.WAIT, 1, 1000));
        } else if (syncMode == SyncMode.WAITAOF) {
            commands.add(command(RedisCommands.WAITAOF, 1, 1, 1000));
        }
        return new CommandsData(new CompletableFuture<>(), commands,
                true, atomic, false, syncMode != SyncMode.NONE);
    }

    private <T> CommandData<T, T> command(RedisCommand<T> command, Object... params) {
        return new CommandData<>(new CompletableFuture<>(), StringCodec.INSTANCE, command, params);
    }

    private void receive(String replies, int fragmentSize) {
        int size = fragmentSize == 0 ? replies.length() : fragmentSize;
        for (int start = 0; start < replies.length(); start += size) {
            channel.writeInbound(Unpooled.copiedBuffer(
                    replies.substring(start, Math.min(start + size, replies.length())), CharsetUtil.UTF_8));
        }
    }
}
