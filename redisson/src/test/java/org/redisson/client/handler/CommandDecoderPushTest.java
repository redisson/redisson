package org.redisson.client.handler;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.redisson.client.MaintenanceEvent;
import org.redisson.client.RedisClient;
import org.redisson.client.RedisClientConfig;
import org.redisson.client.RedisConnection;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.protocol.CommandData;
import org.redisson.client.protocol.CommandsData;
import org.redisson.client.protocol.RedisCommand;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.config.MaintenanceNotificationsMode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class CommandDecoderPushTest {

    // What Redis sends to a RESP3 connection with client tracking: if a key it has read is changed,
    // and if the connection the invalidation is redirected to has gone.
    private static final String INVALIDATE = ">2\r\n$10\r\ninvalidate\r\n*1\r\n$3\r\nfoo\r\n";
    private static final String REDIRECT_BROKEN = ">2\r\n$21\r\ntracking-redir-broken\r\n:13\r\n";
    // maintenance notifications of Redis Software and Redis Cloud
    private static final String MOVING = ">4\r\n$6\r\nMOVING\r\n:1\r\n:15\r\n$14\r\n10.0.0.2:12000\r\n";
    private static final String MIGRATING = ">4\r\n$9\r\nMIGRATING\r\n:2\r\n:10\r\n$5\r\n[\"1\"]\r\n";

    private final List<MaintenanceEvent> events = new CopyOnWriteArrayList<>();
    private RedisClient client;
    private EmbeddedChannel channel;

    @BeforeEach
    void setUp() {
        client = RedisClient.create(new RedisClientConfig()
                .setAddress("redis://127.0.0.1:6379")
                .setMaintenanceNotifications(MaintenanceNotificationsMode.AUTO)
                .setMaintenanceListener((c, event) -> events.add(event)));
        channel = new EmbeddedChannel(new CommandsQueue(), new CommandDecoder("redis"));
        // binds itself to the channel, the decoder finds the client through it
        new RedisConnection(client, channel, new CompletableFuture<>());
    }

    @AfterEach
    void tearDown() {
        channel.finishAndReleaseAll();
        client.shutdown();
    }

    private CompletableFuture<Object> send(RedisCommand<?> command, Object... params) {
        CompletableFuture<Object> promise = new CompletableFuture<>();
        channel.writeOutbound(new CommandData<>(promise, StringCodec.INSTANCE, command, params));
        return promise;
    }

    private void receive(String data) {
        channel.writeInbound(Unpooled.copiedBuffer(data, StandardCharsets.UTF_8));
    }

    private void receiveByteByByte(String data) {
        for (byte b : data.getBytes(StandardCharsets.UTF_8)) {
            channel.writeInbound(Unpooled.wrappedBuffer(new byte[] {b}));
        }
    }

    private void awaitEvents(MaintenanceEvent.Type... types) {
        // The listener runs in the client's executor, whose threads may take two events in either order.
        // Waiting a while longer shows that no event is handled twice.
        await().atMost(Duration.ofSeconds(5))
                .during(Duration.ofMillis(300))
                .until(() -> events.size() == types.length);
        assertThat(events).extracting(MaintenanceEvent::getType).containsExactlyInAnyOrder(types);
    }

    @Test
    void testPushBeforeReply() {
        CompletableFuture<Object> get = send(RedisCommands.GET, "foo");

        receive(MOVING + "$3\r\nbar\r\n");

        assertThat(get).isCompletedWithValue("bar");
        awaitEvents(MaintenanceEvent.Type.MOVING);
        assertThat(events.get(0).getEndpoint()).isEqualTo("10.0.0.2:12000");
        assertThat(client.isMaintenanceInProgress()).isTrue();
    }

    @Test
    void testPushOnIdleConnection() {
        receive(MIGRATING);
        assertThat(client.isMaintenanceInProgress()).isTrue();

        CompletableFuture<Object> ping = send(RedisCommands.PING);
        receive("+PONG\r\n");

        assertThat(ping).isCompletedWithValue("PONG");
        awaitEvents(MaintenanceEvent.Type.MIGRATING);
    }

    @Test
    void testPushSplitAcrossReads() {
        CompletableFuture<Object> get = send(RedisCommands.GET, "foo");
        CompletableFuture<Object> ping = send(RedisCommands.PING);

        // every byte is a read of its own, so the decoder replays from its checkpoints many times
        receiveByteByByte(MOVING + "$3\r\nbar\r\n" + MIGRATING + "+PONG\r\n");

        assertThat(get).isCompletedWithValue("bar");
        assertThat(ping).isCompletedWithValue("PONG");
        awaitEvents(MaintenanceEvent.Type.MOVING, MaintenanceEvent.Type.MIGRATING);
    }

    @Test
    void testPushBetweenBatchReplies() {
        CompletableFuture<Object> ping = new CompletableFuture<>();
        CompletableFuture<Object> get = new CompletableFuture<>();
        CompletableFuture<Object> incr = new CompletableFuture<>();
        CompletableFuture<Void> batch = new CompletableFuture<>();
        channel.writeOutbound(new CommandsData(batch, Arrays.asList(
                new CommandData<>(ping, StringCodec.INSTANCE, RedisCommands.PING, new Object[0]),
                new CommandData<>(get, StringCodec.INSTANCE, RedisCommands.GET, new Object[] {"a"}),
                new CommandData<>(incr, StringCodec.INSTANCE, RedisCommands.INCR, new Object[] {"b"})),
                false, false));
        CompletableFuture<Object> next = send(RedisCommands.PING);

        receive("+PONG\r\n" + MIGRATING + "$1\r\n1\r\n" + MOVING + ":2\r\n+PONG\r\n");

        assertThat(ping).isCompletedWithValue("PONG");
        assertThat(get).isCompletedWithValue("1");
        assertThat(incr).isCompletedWithValue(2L);
        assertThat(batch).isCompleted();
        assertThat(next).isCompletedWithValue("PONG");
        awaitEvents(MaintenanceEvent.Type.MIGRATING, MaintenanceEvent.Type.MOVING);
    }

    @Test
    void testPushBetweenBatchRepliesSplitAcrossReads() {
        CompletableFuture<Object> ping = new CompletableFuture<>();
        CompletableFuture<Object> get = new CompletableFuture<>();
        CompletableFuture<Object> incr = new CompletableFuture<>();
        CompletableFuture<Void> batch = new CompletableFuture<>();
        channel.writeOutbound(new CommandsData(batch, Arrays.asList(
                new CommandData<>(ping, StringCodec.INSTANCE, RedisCommands.PING, new Object[0]),
                new CommandData<>(get, StringCodec.INSTANCE, RedisCommands.GET, new Object[] {"a"}),
                new CommandData<>(incr, StringCodec.INSTANCE, RedisCommands.INCR, new Object[] {"b"})),
                false, false));
        CompletableFuture<Object> next = send(RedisCommands.GET, "c");

        // the batch is decoded once all its replies are there: a push counted as one of them would start it early
        receiveByteByByte("+PONG\r\n" + MIGRATING + "$1\r\n1\r\n" + MOVING + ":2\r\n$4\r\nnext\r\n");

        assertThat(ping).isCompletedWithValue("PONG");
        assertThat(get).isCompletedWithValue("1");
        assertThat(incr).isCompletedWithValue(2L);
        assertThat(batch).isCompleted();
        assertThat(next).isCompletedWithValue("next");
        awaitEvents(MaintenanceEvent.Type.MIGRATING, MaintenanceEvent.Type.MOVING);
    }

    @Test
    void testPushBetweenSkippedBatchReplies() {
        CompletableFuture<Void> batch = new CompletableFuture<>();
        channel.writeOutbound(new CommandsData(batch, Arrays.asList(
                new CommandData<>(new CompletableFuture<>(), StringCodec.INSTANCE, RedisCommands.GET, new Object[] {"a"}),
                new CommandData<>(new CompletableFuture<>(), StringCodec.INSTANCE, RedisCommands.GET, new Object[] {"b"})),
                false, false));
        CompletableFuture<Object> next = send(RedisCommands.GET, "c");
        // nobody waits for the batch any more, its replies are skipped when they come
        batch.completeExceptionally(new CancellationException());

        receive("$1\r\na\r\n" + MIGRATING + "$1\r\nb\r\n$4\r\nnext\r\n");

        assertThat(next).isCompletedWithValue("next");
        awaitEvents(MaintenanceEvent.Type.MIGRATING);
    }

    @Test
    void testPushAfterSkipResultBatchReply() {
        CompletableFuture<Void> batch = new CompletableFuture<>();
        channel.writeOutbound(new CommandsData(batch, Arrays.asList(
                new CommandData<>(new CompletableFuture<>(), StringCodec.INSTANCE, RedisCommands.CLIENT_REPLY, new Object[] {"OFF"}),
                new CommandData<>(new CompletableFuture<>(), StringCodec.INSTANCE, RedisCommands.SET, new Object[] {"a", "1"}),
                new CommandData<>(new CompletableFuture<>(), StringCodec.INSTANCE, RedisCommands.CLIENT_REPLY, new Object[] {"ON"})),
                true, false, false, false));

        // with skipped results only CLIENT REPLY ON answers; an incomplete push after it must not keep
        // the batch from completing
        int half = MOVING.length() / 2;
        receive("+OK\r\n" + MIGRATING + MOVING.substring(0, half));
        assertThat(batch).isCompleted();
        receive(MOVING.substring(half));

        CompletableFuture<Object> ping = send(RedisCommands.PING);
        receive("+PONG\r\n");
        assertThat(ping).isCompletedWithValue("PONG");
        awaitEvents(MaintenanceEvent.Type.MIGRATING, MaintenanceEvent.Type.MOVING);
    }

    /**
     * The batches with skipped results that the executors send, with the replies Redis gives them, also when
     * it refuses CLIENT REPLY OFF. The decoder looks ahead at these replies to find out whether replies are off:
     * a push message taken for one of them would leave every later reply to the wrong command.
     */
    static Stream<Arguments> skipResultBatches() {
        String refusal = "-NOPERM User limited has no permissions to run the 'client|reply' command\r\n";
        return Stream.of(
                // only CLIENT REPLY ON answers, and WAIT or WAITAOF after it
                Arguments.of("OFF SET ON", false, false, List.of("+OK\r\n"), false),
                Arguments.of("OFF SET ON WAIT", false, false, List.of("+OK\r\n", ":1\r\n"), false),
                Arguments.of("OFF MULTI SET EXEC ON WAITAOF", true, false, List.of("+OK\r\n", "*2\r\n:1\r\n:1\r\n"), false),
                // MULTI and SET went out in an earlier request: EXEC returns the results of SET and CLIENT REPLY OFF
                Arguments.of("OFF EXEC ON", false, true, List.of("+QUEUED\r\n", "*2\r\n+OK\r\n+OK\r\n"), false),
                Arguments.of("OFF EXEC ON WAIT", false, true, List.of("+QUEUED\r\n", "*2\r\n+OK\r\n+OK\r\n", ":1\r\n"), false),
                // ASKING is answered before CLIENT REPLY OFF
                Arguments.of("ASKING OFF SET ON", false, false, List.of("+OK\r\n", "+OK\r\n"), false),
                // CLIENT REPLY OFF refused: every command is answered
                Arguments.of("OFF SET ON", false, false, List.of(refusal, "+OK\r\n", refusal), false),
                Arguments.of("OFF MULTI SET EXEC ON", true, false,
                        List.of(refusal, "+OK\r\n", "+QUEUED\r\n", "*1\r\n+OK\r\n", refusal), false),
                Arguments.of("ASKING OFF SET ON", false, false, List.of("+OK\r\n", refusal, "+OK\r\n", refusal), false),
                Arguments.of("OFF EXEC ON", false, true,
                        List.of(refusal, "-EXECABORT Transaction discarded because of previous errors.\r\n", refusal), true),
                // the node has become a replica before EXEC
                Arguments.of("OFF EXEC ON", false, true, List.of("+QUEUED\r\n",
                        "-EXECABORT Transaction discarded because of: READONLY You can't write against a read only replica.\r\n",
                        "+OK\r\n"), true),
                // sent again after a redirect, without CLIENT REPLY OFF, which is done
                Arguments.of("SET SET", false, false, List.of("+OK\r\n", "+OK\r\n"), false));
    }

    @ParameterizedTest
    @MethodSource("skipResultBatches")
    void testPushBetweenRepliesOfSkipResultBatch(String commands, boolean atomic, boolean queued,
                                                 List<String> replies, boolean fails) {
        int pushes = 0;
        for (int position = 0; position <= replies.size(); position++) {
            for (boolean byteByByte : new boolean[] {false, true}) {
                // a batch that nobody waits for any more has its replies skipped
                for (boolean cancelled : new boolean[] {false, true}) {
                    channel.finishAndReleaseAll();
                    channel = new EmbeddedChannel(new CommandsQueue(), new CommandDecoder("redis"));
                    new RedisConnection(client, channel, new CompletableFuture<>());

                    List<CommandData<?, ?>> list = new ArrayList<>();
                    for (String name : commands.split(" ")) {
                        if (name.equals("OFF") || name.equals("ON")) {
                            list.add(command(RedisCommands.CLIENT_REPLY, name));
                        } else if (name.equals("ASKING")) {
                            list.add(command(RedisCommands.ASKING));
                        } else if (name.equals("MULTI")) {
                            list.add(command(RedisCommands.MULTI));
                        } else if (name.equals("EXEC")) {
                            list.add(command(RedisCommands.EXEC));
                        } else if (name.equals("WAIT")) {
                            list.add(command(RedisCommands.WAIT, 1, 1000));
                        } else if (name.equals("WAITAOF")) {
                            list.add(command(RedisCommands.WAITAOF, 1, 1, 1000));
                        } else {
                            list.add(command(RedisCommands.SET, "key", "value"));
                        }
                    }
                    boolean syncSlaves = commands.contains("WAIT");
                    CommandsData batch;
                    if (queued) {
                        // a transaction queued in Redis keeps its commands in the attached list
                        List<CommandData<?, ?>> attached = List.of(command(RedisCommands.SET, "key", "value"),
                                command(RedisCommands.EXEC));
                        batch = new CommandsData(new CompletableFuture<>(), list, attached, true, atomic, true, syncSlaves);
                    } else {
                        batch = new CommandsData(new CompletableFuture<>(), list, true, atomic, false, syncSlaves);
                    }
                    channel.writeOutbound(batch);
                    CompletableFuture<Object> ping = send(RedisCommands.PING);
                    CompletableFuture<Object> cardinality = send(RedisCommands.SCARD_INT, "set");
                    if (cancelled) {
                        batch.getPromise().completeExceptionally(new CancellationException());
                    }

                    List<String> stream = new ArrayList<>(replies);
                    stream.add(position, MOVING);
                    String data = String.join("", stream) + "+PONG\r\n:5\r\n";
                    if (byteByByte) {
                        receiveByteByByte(data);
                    } else {
                        receive(data);
                    }
                    pushes++;

                    String run = "push at " + position + ", byte by byte: " + byteByByte + ", cancelled: " + cancelled;
                    assertThat(batch.getPromise()).as(run).isDone();
                    if (!cancelled) {
                        assertThat(batch.getPromise().isCompletedExceptionally()).as(run).isEqualTo(fails);
                    }
                    assertThat(ping).as(run).isCompletedWithValue("PONG");
                    assertThat(cardinality).as(run).isCompletedWithValue(5);
                    assertThat(channel.attr(CommandsQueue.COMMANDS_QUEUE).get()).as(run).isEmpty();
                }
            }
        }

        int expected = pushes;
        await().atMost(Duration.ofSeconds(5))
                .during(Duration.ofMillis(300))
                .until(() -> events.size() == expected);
    }

    private static <T> CommandData<T, T> command(RedisCommand<T> command, Object... params) {
        return new CommandData<>(new CompletableFuture<>(), StringCodec.INSTANCE, command, params);
    }

    @Test
    void testStrayReplyFollowedByPush() {
        receive("+OK\r\n" + MIGRATING);

        awaitEvents(MaintenanceEvent.Type.MIGRATING);
        CompletableFuture<Object> ping = send(RedisCommands.PING);
        receive("+PONG\r\n");
        assertThat(ping).isCompletedWithValue("PONG");
    }

    @Test
    void testOtherPushIsIgnored() {
        CompletableFuture<Object> get = send(RedisCommands.GET, "foo");

        receive(INVALIDATE + REDIRECT_BROKEN + "$3\r\nbar\r\n");

        assertThat(get).isCompletedWithValue("bar");
        awaitEvents();
        assertThat(client.isMaintenanceInProgress()).isFalse();
    }

    @Test
    void testNestedPush() {
        receive(">3\r\n$9\r\nSMIGRATED\r\n:9\r\n*1\r\n*3\r\n"
                + "$14\r\n127.0.0.1:7000\r\n$14\r\n127.0.0.1:7001\r\n$5\r\n1-100\r\n");

        awaitEvents(MaintenanceEvent.Type.SMIGRATED);
        assertThat(events.get(0).getParts()).containsExactly("SMIGRATED", 9L,
                Collections.singletonList(Arrays.asList("127.0.0.1:7000", "127.0.0.1:7001", "1-100")));
    }

    @Test
    void testNullEndpoint() {
        receive(">4\r\n$6\r\nMOVING\r\n:3\r\n:15\r\n_\r\n" + ">4\r\n$6\r\nMOVING\r\n:4\r\n:15\r\n$-1\r\n");

        awaitEvents(MaintenanceEvent.Type.MOVING, MaintenanceEvent.Type.MOVING);
        assertThat(events).extracting(MaintenanceEvent::getSequence).containsExactlyInAnyOrder(3L, 4L);
        assertThat(events).allMatch(e -> e.getEndpoint() == null);
    }

    @Test
    void testPushThatFailsToDecodeIsSkippedAsAWhole() {
        // a double that isn't one stops the decoding in the middle of the message
        String broken = ">4\r\n$6\r\nMOVING\r\n,abc\r\n:15\r\n$14\r\n10.0.0.2:12000\r\n";
        CompletableFuture<Object> incr = send(RedisCommands.INCR, "a");
        CompletableFuture<Object> ping = new CompletableFuture<>();
        CompletableFuture<Object> get = new CompletableFuture<>();
        CompletableFuture<Void> batch = new CompletableFuture<>();
        channel.writeOutbound(new CommandsData(batch, Arrays.asList(
                new CommandData<>(ping, StringCodec.INSTANCE, RedisCommands.PING, new Object[0]),
                new CommandData<>(get, StringCodec.INSTANCE, RedisCommands.GET, new Object[] {"b"})),
                false, false));

        // without the skip the rest of the message, :15 and the endpoint, is taken for replies
        receive(broken + ":1\r\n" + "+PONG\r\n" + broken + "$1\r\n2\r\n" + MIGRATING);

        assertThat(incr).isCompletedWithValue(1L);
        assertThat(ping).isCompletedWithValue("PONG");
        assertThat(get).isCompletedWithValue("2");
        assertThat(batch).isCompleted();
        awaitEvents(MaintenanceEvent.Type.MIGRATING);
    }

}
