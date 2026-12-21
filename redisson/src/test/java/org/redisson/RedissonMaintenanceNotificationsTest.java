package org.redisson;

import nl.altindag.log.LogCaptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.NodeType;
import org.redisson.api.RBucket;
import org.redisson.api.RFuture;
import org.redisson.api.RedissonClient;
import org.redisson.api.options.PlainOptions;
import org.redisson.api.redisnode.RedisNode;
import org.redisson.api.redisnode.RedisNodes;
import org.redisson.client.RedisClient;
import org.redisson.client.RedisResponseTimeoutException;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.handler.CommandDecoder;
import org.redisson.client.handler.CommandPubSubDecoder;
import org.redisson.config.Config;
import org.redisson.config.MaintenanceEndpointType;
import org.redisson.config.MaintenanceNotificationsMode;
import org.redisson.config.Protocol;
import org.redisson.connection.ConnectionManager;
import org.redisson.connection.MasterSlaveEntry;
import org.redisson.misc.RedisURI;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class RedissonMaintenanceNotificationsTest {

    private static final List<String> MAINT_NOTIFICATIONS_ON =
            Arrays.asList("CLIENT", "MAINT_NOTIFICATIONS", "ON", "moving-endpoint-type", "internal-ip");

    private final List<AutoCloseable> resources = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (int i = resources.size() - 1; i >= 0; i--) {
            resources.get(i).close();
        }
    }

    private RedissonClient redisson(Config config) {
        RedissonClient redisson = Redisson.create(config);
        resources.add(redisson::shutdown);
        return redisson;
    }

    private static Config config(FakeRedis server, int poolSize) {
        Config config = new Config();
        config.setProtocol(Protocol.RESP3);
        config.setMaintenanceRelaxedTimeout(2000);
        config.useSingleServer()
                .setAddress(server.address())
                .setTimeout(300)
                .setRetryAttempts(0)
                .setConnectionMinimumIdleSize(2)
                .setConnectionPoolSize(poolSize)
                .setSubscriptionConnectionMinimumIdleSize(1)
                .setSubscriptionConnectionPoolSize(1);
        return config;
    }

    private static Config dockerConfig() {
        Config config = RedisDockerTest.createConfig();
        config.setProtocol(Protocol.RESP3);
        config.useSingleServer()
                .setConnectionMinimumIdleSize(2)
                .setConnectionPoolSize(2)
                .setSubscriptionConnectionMinimumIdleSize(1)
                .setSubscriptionConnectionPoolSize(1);
        return config;
    }

    // error replies of the Redis of the other tests so far: it sends one for each request it refuses
    private static long errorReplies() {
        Map<String, String> stats = RedisDockerTest.redisson.getRedisNodes(RedisNodes.SINGLE)
                .getInstance().info(RedisNode.InfoSection.STATS);
        return Long.parseLong(stats.get("total_error_replies"));
    }

    private static RedisClient master(RedissonClient redisson) {
        MasterSlaveEntry entry = ((Redisson) redisson).getCommandExecutor().getConnectionManager()
                .getEntrySet().iterator().next();
        return entry.getClient();
    }

    @Test
    void testCommandConnectionsRequestNotifications() {
        LogCaptor decoderLog = LogCaptor.forClass(CommandDecoder.class);
        resources.add(decoderLog);
        LogCaptor pubSubDecoderLog = LogCaptor.forClass(CommandPubSubDecoder.class);
        resources.add(pubSubDecoderLog);
        long errors = errorReplies();
        RedissonClient redisson = redisson(dockerConfig());

        // the second subscription is sent once the pub/sub decoder has decoded the reply to the first
        List<String> messages = new CopyOnWriteArrayList<>();
        redisson.getTopic("news", StringCodec.INSTANCE).addListener(String.class, (channel, msg) -> messages.add(msg));
        redisson.getTopic("sport", StringCodec.INSTANCE).addListener(String.class, (channel, msg) -> messages.add(msg));
        redisson.getTopic("sport", StringCodec.INSTANCE).publish("goal");
        redisson.getBucket("key", StringCodec.INSTANCE).set("value");
        await().atMost(Duration.ofSeconds(5)).until(() -> messages.contains("goal"));
        assertThat(decoderLog.getErrorLogs()).isEmpty();
        assertThat(pubSubDecoderLog.getErrorLogs()).isEmpty();

        // the two connections of the pool have asked and were refused; the pub/sub connection doesn't ask
        assertThat(errorReplies() - errors).isEqualTo(2);
    }

    @Test
    void testNoRequestWithResp2() {
        long errors = errorReplies();
        Config config = dockerConfig();
        config.setProtocol(Protocol.RESP2);
        RedissonClient redisson = redisson(config);

        redisson.getBucket("key", StringCodec.INSTANCE).set("value");

        assertThat(errorReplies() - errors).isZero();
    }

    @Test
    void testNoRequestWhenOff() {
        long errors = errorReplies();
        Config config = dockerConfig();
        config.setMaintenanceNotifications(MaintenanceNotificationsMode.OFF);
        RedissonClient redisson = redisson(config);

        redisson.getBucket("key", StringCodec.INSTANCE).set("value");

        assertThat(errorReplies() - errors).isZero();
    }

    @Test
    void testAutoWithoutServerSupport() {
        long errors = errorReplies();
        RedissonClient redisson = redisson(dockerConfig());

        RBucket<String> bucket = redisson.getBucket("key", StringCodec.INSTANCE);
        bucket.set("value");

        assertThat(bucket.get()).isEqualTo("value");
        assertThat(errorReplies() - errors).isPositive();
    }

    @Test
    void testOnWithoutServerSupport() {
        Config config = dockerConfig();
        config.setMaintenanceNotifications(MaintenanceNotificationsMode.ON);
        config.setMaintenanceEndpointType(MaintenanceEndpointType.EXTERNAL_FQDN);
        // the start isn't tried again
        config.useSingleServer().setRetryAttempts(0);

        // the server's reply has the subcommand in quotes, the exception has the parameters as they were sent
        assertThatThrownBy(() -> redisson(config))
                .hasStackTraceContaining("'MAINT_NOTIFICATIONS'")
                .hasStackTraceContaining("[ON, moving-endpoint-type, external-fqdn]");
    }

    @Test
    void testOnRequiresResp3() {
        // refused before any connection is made
        Config config = new Config();
        config.setProtocol(Protocol.RESP2);
        config.setMaintenanceNotifications(MaintenanceNotificationsMode.ON);
        config.useSingleServer().setAddress("redis://127.0.0.1:6379");

        assertThatThrownBy(() -> redisson(config))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("RESP3");
    }

    @Test
    void testNoRequestOverSentinelConnections() {
        RedissonClient redisson = redisson(dockerConfig());
        ConnectionManager manager = ((Redisson) redisson).getCommandExecutor().getConnectionManager();
        RedisURI address = new RedisURI(dockerConfig().useSingleServer().getAddress());

        RedisClient node = manager.createClient(NodeType.MASTER, address, null);
        resources.add(node::shutdown);
        // a sentinel doesn't know the request: with ON it would refuse every connection
        RedisClient sentinel = manager.createClient(NodeType.SENTINEL, address, null);
        resources.add(sentinel::shutdown);

        assertThat(node.getConfig().getMaintenanceNotifications()).isEqualTo(MaintenanceNotificationsMode.AUTO);
        assertThat(sentinel.getConfig().getMaintenanceNotifications()).isEqualTo(MaintenanceNotificationsMode.OFF);
    }

    @Test
    void testRelaxedTimeout() throws Exception {
        FakeRedis server = new FakeRedis(new ConcurrentHashMap<>());
        resources.add(server);
        server.store.put("slow", "value");
        server.getDelay = 1000;
        Config config = config(server, 4);
        // ON fails a connection whose request is refused; this server accepts it
        config.setMaintenanceNotifications(MaintenanceNotificationsMode.ON);
        RedissonClient redisson = redisson(config);
        RBucket<String> bucket = redisson.getBucket("slow", StringCodec.INSTANCE);
        assertThat(server.commands).filteredOn(cmd -> cmd.contains("MAINT_NOTIFICATIONS"))
                .isNotEmpty()
                .allMatch(MAINT_NOTIFICATIONS_ON::equals);

        // timeout 300 ms, the reply comes after 1000 ms
        assertThatThrownBy(bucket::get).isInstanceOf(RedisResponseTimeoutException.class);
        // let the server send the late reply, a command queued behind it would wait longer
        Thread.sleep(1000);

        // a maintenance announced while the command waits relaxes its timeout to 2000 ms
        RFuture<String> waiting = bucket.getAsync();
        Thread.sleep(100);
        server.push("MIGRATING", 1L, 5L, "[\"1\"]");
        assertThat(waiting.get(5, TimeUnit.SECONDS)).isEqualTo("value");

        // during the maintenance a command sent afterwards gets 2000 ms too
        assertThat(bucket.get()).isEqualTo("value");

        // the timeout is strict again one relaxed timeout after the closing notification
        server.push("MIGRATED", 2L, "[\"1\"]");
        Thread.sleep(500);
        assertThat(master(redisson).isMaintenanceInProgress()).isTrue();
        await().atMost(Duration.ofSeconds(5)).until(() -> !master(redisson).isMaintenanceInProgress());
        assertThatThrownBy(bucket::get).isInstanceOf(RedisResponseTimeoutException.class);

        // the relaxed timeout is a bound as well, counted from the send: a command with a 1000 ms timeout
        // waits 2000 ms in all, not 1000 ms more
        server.push("FAILING_OVER", 3L, 5L, "[\"1\"]");
        await().atMost(Duration.ofSeconds(5)).until(() -> master(redisson).isMaintenanceInProgress());
        server.getDelay = 3000;
        RBucket<String> slower = redisson.getBucket(PlainOptions.name("slow")
                                                                .codec(StringCodec.INSTANCE)
                                                                .timeout(Duration.ofMillis(1000)));
        long start = System.nanoTime();
        assertThatThrownBy(slower::get)
                .isInstanceOf(RedisResponseTimeoutException.class)
                .hasMessageContaining("(2000 ms)");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(Duration.ofMillis(1900), Duration.ofMillis(2700));

        // A blocking command keeps its timeout, 2300 ms here: the second it blocks for, the second Redisson
        // adds to that, and the 300 ms. Relaxed it would be 4000 ms.
        start = System.nanoTime();
        assertThatThrownBy(() -> redisson.getBlockingQueue("queue", StringCodec.INSTANCE).poll(1, TimeUnit.SECONDS))
                .isInstanceOf(RedisResponseTimeoutException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(Duration.ofMillis(2200), Duration.ofMillis(3300));
    }

    /**
     * Minimal RESP3 server: what Redisson sends while connecting, a few data commands, pub/sub,
     * and push messages written between replies.
     */
    static final class FakeRedis implements AutoCloseable {

        final ServerSocket serverSocket;
        final Map<String, String> store;
        final List<Conn> connections = new CopyOnWriteArrayList<>();
        final List<List<String>> commands = new CopyOnWriteArrayList<>();
        // delay in milliseconds of GET replies for keys starting with "slow"
        volatile long getDelay;

        FakeRedis(Map<String, String> store) throws IOException {
            this.store = store;
            this.serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread acceptor = new Thread(this::accept, "fake-redis-" + port());
            acceptor.setDaemon(true);
            acceptor.start();
        }

        int port() {
            return serverSocket.getLocalPort();
        }

        String address() {
            return "redis://127.0.0.1:" + port();
        }

        /**
         * Writes a push message to every open connection that enabled maintenance notifications.
         */
        void push(Object... parts) {
            byte[] message = encode('>', Arrays.asList(parts));
            for (Conn conn : connections) {
                if (conn.maintenance && !conn.closed) {
                    conn.write(message);
                }
            }
        }

        private void accept() {
            while (true) {
                Socket socket;
                try {
                    socket = serverSocket.accept();
                } catch (IOException e) {
                    return;
                }
                Conn conn = new Conn(socket);
                connections.add(conn);
                Thread thread = new Thread(conn::serve, "fake-redis-" + port() + "-" + socket.getPort());
                thread.setDaemon(true);
                thread.start();
            }
        }

        @Override
        public void close() throws IOException {
            serverSocket.close();
            for (Conn conn : connections) {
                conn.close();
            }
        }

        static byte[] encode(char type, List<?> parts) {
            StringBuilder result = new StringBuilder().append(type).append(parts.size()).append("\r\n");
            for (Object part : parts) {
                append(result, part);
            }
            return result.toString().getBytes(StandardCharsets.UTF_8);
        }

        private static void append(StringBuilder result, Object part) {
            if (part == null) {
                result.append("_\r\n");
            } else if (part instanceof Long) {
                result.append(':').append(part).append("\r\n");
            } else if (part instanceof List) {
                List<?> list = (List<?>) part;
                result.append('*').append(list.size()).append("\r\n");
                for (Object item : list) {
                    append(result, item);
                }
            } else {
                String value = part.toString();
                result.append('$').append(value.getBytes(StandardCharsets.UTF_8).length).append("\r\n")
                        .append(value).append("\r\n");
            }
        }

        final class Conn {

            final Socket socket;
            volatile boolean maintenance;
            volatile boolean closed;

            Conn(Socket socket) {
                this.socket = socket;
            }

            void serve() {
                try {
                    DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
                    while (true) {
                        List<String> command = readCommand(in);
                        if (command == null) {
                            return;
                        }
                        commands.add(command);
                        handle(command);
                    }
                } catch (IOException | InterruptedException e) {
                    // connection closed
                } finally {
                    close();
                }
            }

            private void handle(List<String> command) throws InterruptedException {
                String name = command.get(0).toUpperCase(Locale.ENGLISH);
                switch (name) {
                    case "HELLO":
                        write("%3\r\n$6\r\nserver\r\n$5\r\nredis\r\n$7\r\nversion\r\n$5\r\n7.4.0\r\n$5\r\nproto\r\n:3\r\n");
                        break;
                    case "PING":
                        write("+PONG\r\n");
                        break;
                    case "CLIENT":
                        if ("MAINT_NOTIFICATIONS".equalsIgnoreCase(command.get(1))) {
                            maintenance = true;
                            write("+OK\r\n");
                        } else {
                            write("+OK\r\n");
                        }
                        break;
                    case "SET":
                        store.put(command.get(1), command.get(2));
                        write("+OK\r\n");
                        break;
                    case "GET":
                        if (command.get(1).startsWith("slow")) {
                            Thread.sleep(getDelay);
                        }
                        String value = store.get(command.get(1));
                        if (value == null) {
                            write("_\r\n");
                        } else {
                            write(bulk(value));
                        }
                        break;
                    case "BLPOP":
                        // never answered
                        break;
                    default:
                        write("+OK\r\n");
                }
            }

            private byte[] bulk(String value) {
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                return ("$" + bytes.length + "\r\n" + value + "\r\n").getBytes(StandardCharsets.UTF_8);
            }

            private List<String> readCommand(DataInputStream in) throws IOException {
                String header = readLine(in);
                if (header == null) {
                    return null;
                }
                int size = Integer.parseInt(header.substring(1));
                List<String> command = new ArrayList<>(size);
                for (int i = 0; i < size; i++) {
                    String length = readLine(in);
                    if (length == null) {
                        return null;
                    }
                    byte[] data = new byte[Integer.parseInt(length.substring(1))];
                    in.readFully(data);
                    in.readFully(new byte[2]);
                    command.add(new String(data, StandardCharsets.UTF_8));
                }
                return command;
            }

            private String readLine(DataInputStream in) throws IOException {
                StringBuilder line = new StringBuilder();
                while (true) {
                    int b = in.read();
                    if (b == -1) {
                        return null;
                    }
                    if (b == '\r') {
                        in.read();
                        return line.toString();
                    }
                    line.append((char) b);
                }
            }

            void write(String data) {
                write(data.getBytes(StandardCharsets.UTF_8));
            }

            // one frame at a time, so a push written by the test thread falls between two replies
            synchronized void write(byte[] data) {
                try {
                    OutputStream out = socket.getOutputStream();
                    out.write(data);
                    out.flush();
                } catch (IOException e) {
                    close();
                }
            }

            void close() {
                closed = true;
                try {
                    socket.close();
                } catch (IOException e) {
                    // ignored
                }
            }
        }
    }

}
