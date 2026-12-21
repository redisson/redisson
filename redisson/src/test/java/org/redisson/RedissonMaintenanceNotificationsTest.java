package org.redisson;

import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.SocketChannel;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.resolver.InetSocketAddressResolver;
import io.netty.resolver.SimpleNameResolver;
import io.netty.resolver.dns.DnsServerAddressStreamProvider;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;
import nl.altindag.log.LogCaptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.redisson.api.NodeType;
import org.redisson.api.RBucket;
import org.redisson.api.RFuture;
import org.redisson.api.RTopic;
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
import org.redisson.connection.AddressResolverGroupFactory;
import org.redisson.connection.ConnectionListener;
import org.redisson.connection.ConnectionManager;
import org.redisson.connection.MasterSlaveEntry;
import org.redisson.misc.RedisURI;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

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

    private FakeRedis server(Map<String, String> store) throws IOException {
        FakeRedis server = new FakeRedis(store);
        resources.add(server);
        return server;
    }

    private FakeRedis server(Map<String, String> store, String bindAddress, int port) throws IOException {
        FakeRedis server = new FakeRedis(store, InetAddress.getByName(bindAddress), port);
        resources.add(server);
        return server;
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
        FakeRedis server = server(new ConcurrentHashMap<>());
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

    // a pool smaller than 10 releases a connection right after sending, a larger one after the reply
    @ParameterizedTest
    @ValueSource(ints = {4, 12})
    void testMovingHandoff(int poolSize) throws Exception {
        Map<String, String> store = new ConcurrentHashMap<>();
        FakeRedis oldNode = server(store);
        FakeRedis newNode = server(store);
        List<String> connectionEvents = new CopyOnWriteArrayList<>();
        Config config = config(oldNode, poolSize);
        config.useSingleServer().setTimeout(1000);
        config.setConnectionListener(new ConnectionListener() {
            @Override
            public void onConnect(InetSocketAddress addr) {
                connectionEvents.add("connect " + addr.getPort());
            }

            @Override
            public void onDisconnect(InetSocketAddress addr) {
                connectionEvents.add("disconnect " + addr.getPort());
            }
        });
        RedissonClient redisson = redisson(config);
        RedisClient oldMaster = master(redisson);
        int eventsBefore = connectionEvents.size();

        RBucket<String> slow = redisson.getBucket("slow", StringCodec.INSTANCE);
        slow.set("slow value");
        List<String> messages = new CopyOnWriteArrayList<>();
        RTopic topic = redisson.getTopic("news", StringCodec.INSTANCE);
        topic.addListener(String.class, (channel, msg) -> messages.add(msg));
        RTopic otherTopic = redisson.getTopic("sport", StringCodec.INSTANCE);
        otherTopic.addListener(String.class, (channel, msg) -> messages.add(msg));

        oldNode.getDelay = 1500;
        RFuture<String> inFlight = slow.getAsync();
        Thread.sleep(200);
        long movedAt = System.nanoTime();
        oldNode.push("MOVING", 1L, 5L, "127.0.0.1:" + newNode.port());

        // answered by the old node: neither failed nor timed out, the MOVING window relaxed its timeout
        assertThat(inFlight.get(5, TimeUnit.SECONDS)).isEqualTo("slow value");

        await().atMost(Duration.ofSeconds(5)).until(() -> master(redisson).getAddr().getPort() == newNode.port());
        // the new endpoint takes over during the grace period, its timeouts are relaxed too
        await().atMost(Duration.ofMillis(500)).until(() -> master(redisson).isMaintenanceInProgress());
        // every connection received a copy of the notification, the master moved once:
        // one pool of connectionMinimumIdleSize connections
        Thread.sleep(500);
        assertThat(newNode.connections.stream().filter(c -> c.received.contains(MAINT_NOTIFICATIONS_ON)).count())
                .isEqualTo(2);

        redisson.getBucket("key", StringCodec.INSTANCE).set("value");
        assertThat(newNode.commands).contains(Arrays.asList("SET", "key", "value"));

        topic.publish("hello");
        otherTopic.publish("score");
        await().atMost(Duration.ofSeconds(5)).until(() -> messages.contains("hello") && messages.contains("score"));

        // the old node serves its connections for the grace period of 5 s, then they are closed
        assertThat(oldNode.connections).filteredOn(c -> c.maintenance).allMatch(c -> !c.closed);
        await().atMost(Duration.ofSeconds(6)).until(() -> oldNode.openConnections().isEmpty());
        assertThat(Duration.ofNanos(System.nanoTime() - movedAt)).isGreaterThanOrEqualTo(Duration.ofMillis(4900));
        await().atMost(Duration.ofSeconds(2)).until(oldMaster::isShutdown);

        assertThat(newNode.connections).allMatch(c -> !c.closed);
        assertThat(oldNode.connections.stream().filter(c -> c.maintenance).count()).isGreaterThan(1);
        // reported like any other change of the master
        await().atMost(Duration.ofSeconds(5))
                .until(() -> connectionEvents.contains("disconnect " + oldNode.port()));
        assertThat(connectionEvents.subList(eventsBefore, connectionEvents.size())).contains("connect " + newNode.port());
    }

    @Test
    void testMovingWithoutGracePeriod() throws Exception {
        Map<String, String> store = new ConcurrentHashMap<>();
        FakeRedis oldNode = server(store);
        FakeRedis newNode = server(store);
        newNode.blpopValue = "item";
        RedissonClient redisson = redisson(config(oldNode, 4));
        RFuture<String> take = redisson.<String>getBlockingQueue("queue", StringCodec.INSTANCE).takeAsync();
        await().atMost(Duration.ofSeconds(5)).until(() -> oldNode.count("BLPOP") == 1);

        // the old node is taken down at once, as a master that is removed
        oldNode.push("MOVING", 1L, 0L, "127.0.0.1:" + newNode.port());

        assertThat(take.get(5, TimeUnit.SECONDS)).isEqualTo("item");
        await().atMost(Duration.ofSeconds(5)).until(() -> oldNode.openConnections().isEmpty());
        redisson.getBucket("key", StringCodec.INSTANCE).set("value");
        assertThat(newNode.commands).contains(Arrays.asList("SET", "key", "value"));
    }

    @Test
    void testSlotMigrationChecksClusterState() throws Exception {
        FakeRedis server = server(new ConcurrentHashMap<>());
        String node = "127.0.0.1:" + server.port();
        server.clusterNodes = "0000000000000000000000000000000000000001 " + node + "@" + (server.port() + 10000)
                + " myself,master - 0 0 1 connected 0-16383\n";
        Config config = new Config();
        config.setProtocol(Protocol.RESP3);
        config.useClusterServers()
                .addNodeAddress(server.address())
                .setScanInterval(60000)
                .setMasterConnectionMinimumIdleSize(2)
                .setSubscriptionConnectionMinimumIdleSize(1)
                .setSubscriptionConnectionPoolSize(1);
        RedissonClient redisson = redisson(config);
        long checks = server.count("CLUSTER", "NODES");

        // each connection gets a copy, one check follows instead of waiting for the scan interval
        server.push("SMIGRATED", 1L, Collections.singletonList(Arrays.asList(node, node, "0-100")));
        await().atMost(Duration.ofSeconds(5)).until(() -> server.count("CLUSTER", "NODES") == checks + 1);
        // a copy that comes after the check, like one from a slow connection
        server.push("SMIGRATED", 1L, Collections.singletonList(Arrays.asList(node, node, "0-100")));
        Thread.sleep(500);
        assertThat(server.count("CLUSTER", "NODES")).isEqualTo(checks + 1);

        // another migration, another check
        server.push("SMIGRATED", 2L, Collections.singletonList(Arrays.asList(node, node, "101-200")));
        await().atMost(Duration.ofSeconds(5)).until(() -> server.count("CLUSTER", "NODES") == checks + 2);

        // MOVING only relaxes the timeouts in cluster mode: the topology discovery follows the node
        RedisClient client = master(redisson);
        server.push("MOVING", 3L, 1L, "127.0.0.1:1");
        await().atMost(Duration.ofSeconds(5)).until(client::isMaintenanceInProgress);
        Thread.sleep(700);
        assertThat(master(redisson)).isSameAs(client);

        RBucket<String> bucket = redisson.getBucket("key", StringCodec.INSTANCE);
        bucket.set("value");
        assertThat(bucket.get()).isEqualTo("value");
    }

    @Test
    void testDnsChangeAfterMoving() throws Exception {
        Map<String, String> store = new ConcurrentHashMap<>();
        FakeRedis oldNode = server(store, "127.0.0.1", 0);
        // the same port on another loopback address, as a DNS change keeps the port
        FakeRedis newNode = server(store, "127.0.0.2", oldNode.port());
        FakeDns dns = new FakeDns();
        dns.records.put("redis.test", InetAddress.getByAddress("redis.test", new byte[] {127, 0, 0, 1}));
        Config config = config(oldNode, 4);
        config.setAddressResolverGroupFactory(dns);
        config.useSingleServer()
                .setAddress("redis://redis.test:" + oldNode.port())
                .setDnsMonitoringInterval(100);
        RedissonClient redisson = redisson(config);

        oldNode.push("MOVING", 1L, 5L, "127.0.0.2:" + newNode.port());
        await().atMost(Duration.ofSeconds(5))
                .until(() -> master(redisson).getAddr().getAddress().getHostAddress().equals("127.0.0.2"));
        RedisClient moved = master(redisson);
        List<FakeRedis.Conn> movedConnections = new ArrayList<>(newNode.openConnections());

        // the DNS record follows the move: the master is there already, its connections stay
        dns.records.put("redis.test", InetAddress.getByAddress("redis.test", new byte[] {127, 0, 0, 2}));
        Thread.sleep(1000);

        assertThat(master(redisson)).isSameAs(moved);
        assertThat(movedConnections).isNotEmpty().allMatch(c -> !c.closed);
        RBucket<String> bucket = redisson.getBucket("key", StringCodec.INSTANCE);
        bucket.set("value");
        assertThat(bucket.get()).isEqualTo("value");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void testDnsChangeAndMovingAtOnce(boolean movingFirst) throws Exception {
        Map<String, String> store = new ConcurrentHashMap<>();
        FakeRedis oldNode = server(store, "127.0.0.1", 0);
        FakeRedis newNode = server(store, "127.0.0.2", oldNode.port());
        // long enough for the second change of the master to come while the first one connects
        newNode.helloDelay = 600;
        FakeDns dns = new FakeDns();
        dns.records.put("redis.test", InetAddress.getByAddress("redis.test", new byte[] {127, 0, 0, 1}));
        Config config = config(oldNode, 4);
        config.setAddressResolverGroupFactory(dns);
        config.useSingleServer()
                .setAddress("redis://redis.test:" + oldNode.port())
                .setTimeout(2000)
                .setDnsMonitoringInterval(100);
        RedissonClient redisson = redisson(config);

        if (movingFirst) {
            oldNode.push("MOVING", 1L, 5L, "127.0.0.2:" + newNode.port());
            await().atMost(Duration.ofSeconds(5)).until(() -> !newNode.connections.isEmpty());
            dns.records.put("redis.test", InetAddress.getByAddress("redis.test", new byte[] {127, 0, 0, 2}));
        } else {
            dns.records.put("redis.test", InetAddress.getByAddress("redis.test", new byte[] {127, 0, 0, 2}));
            await().atMost(Duration.ofSeconds(5)).until(() -> !newNode.connections.isEmpty());
            oldNode.push("MOVING", 1L, 5L, "127.0.0.2:" + newNode.port());
        }

        await().atMost(Duration.ofSeconds(5))
                .until(() -> master(redisson).getAddr().getAddress().getHostAddress().equals("127.0.0.2"));
        // the DNS monitor checks a few times more
        Thread.sleep(1000);
        // one new master, with two connections and the pub/sub one: no second one is left behind
        assertThat(newNode.connections).hasSize(3).allMatch(c -> !c.closed);
        RBucket<String> bucket = redisson.getBucket("key", StringCodec.INSTANCE);
        bucket.set("value");
        assertThat(bucket.get()).isEqualTo("value");
    }

    @Test
    void testDnsChangeWhileHandoffFails() throws Exception {
        Map<String, String> store = new ConcurrentHashMap<>();
        FakeRedis oldNode = server(store, "127.0.0.1", 0);
        FakeRedis newNode = server(store, "127.0.0.2", oldNode.port());
        // the announced endpoint takes the connections and drops them later, after the DNS record has changed
        FakeRedis failingNode = server(store, "127.0.0.3", oldNode.port());
        failingNode.helloDelay = 600;
        failingNode.helloFails = true;
        FakeDns dns = new FakeDns();
        dns.records.put("redis.test", InetAddress.getByAddress("redis.test", new byte[] {127, 0, 0, 1}));
        Config config = config(oldNode, 4);
        config.setAddressResolverGroupFactory(dns);
        config.useSingleServer()
                .setAddress("redis://redis.test:" + oldNode.port())
                .setTimeout(2000)
                .setDnsMonitoringInterval(100);
        RedissonClient redisson = redisson(config);

        oldNode.push("MOVING", 1L, 5L, "127.0.0.3:" + failingNode.port());
        await().atMost(Duration.ofSeconds(5)).until(() -> !failingNode.connections.isEmpty());
        dns.records.put("redis.test", InetAddress.getByAddress("redis.test", new byte[] {127, 0, 0, 2}));

        await().atMost(Duration.ofSeconds(5))
                .until(() -> master(redisson).getAddr().getAddress().getHostAddress().equals("127.0.0.2"));
        // longer than the handoff takes to fail: it must not put the old master back
        Thread.sleep(1000);
        RedisClient master = master(redisson);
        assertThat(master.getAddr().getAddress().getHostAddress()).isEqualTo("127.0.0.2");
        assertThat(master.isShutdown()).isFalse();
        assertThat(newNode.connections).hasSize(3).allMatch(c -> !c.closed);
        RBucket<String> bucket = redisson.getBucket("key", StringCodec.INSTANCE);
        bucket.set("value");
        assertThat(bucket.get()).isEqualTo("value");
    }

    @Test
    void testMovingWithoutEndpoint() throws Exception {
        Map<String, String> store = new ConcurrentHashMap<>();
        FakeRedis oldNode = server(store, "127.0.0.1", 0);
        FakeRedis newNode = server(store, "127.0.0.2", oldNode.port());
        FakeDns dns = new FakeDns();
        dns.records.put("redis.test", InetAddress.getByAddress("redis.test", new byte[] {127, 0, 0, 1}));
        Config config = config(oldNode, 4);
        config.setAddressResolverGroupFactory(dns);
        config.useSingleServer()
                .setAddress("redis://redis.test:" + oldNode.port())
                // so that only the handoff follows the DNS change
                .setDnsMonitoringInterval(-1);
        RedissonClient redisson = redisson(config);
        List<FakeRedis.Conn> oldConnections = new ArrayList<>(oldNode.openConnections());

        // none endpoint type: the configured address is resolved again after half of the grace period
        long movedAt = System.nanoTime();
        oldNode.push("MOVING", 1L, 2L, null);
        dns.records.put("redis.test", InetAddress.getByAddress("redis.test", new byte[] {127, 0, 0, 2}));

        await().atMost(Duration.ofSeconds(5))
                .until(() -> master(redisson).getAddr().getAddress().getHostAddress().equals("127.0.0.2"));
        assertThat(Duration.ofNanos(System.nanoTime() - movedAt)).isGreaterThanOrEqualTo(Duration.ofMillis(900));
        await().atMost(Duration.ofSeconds(5)).until(() -> oldConnections.stream().allMatch(c -> c.closed));

        redisson.getBucket("key", StringCodec.INSTANCE).set("value");
        assertThat(newNode.commands).contains(Arrays.asList("SET", "key", "value"));
    }

    @Test
    void testMovingWithoutEndpointToSameAddress() throws Exception {
        FakeRedis server = server(new ConcurrentHashMap<>());
        List<String> connectionEvents = new CopyOnWriteArrayList<>();
        Config config = config(server, 4);
        config.setConnectionListener(new ConnectionListener() {
            @Override
            public void onConnect(InetSocketAddress addr) {
                connectionEvents.add("connect");
            }

            @Override
            public void onDisconnect(InetSocketAddress addr) {
                connectionEvents.add("disconnect");
            }
        });
        RedissonClient redisson = redisson(config);
        RedisClient master = master(redisson);
        List<FakeRedis.Conn> connections = new ArrayList<>(server.openConnections());
        int eventsBefore = connectionEvents.size();

        // None endpoint type with an address that stays, like the one of a load balancer: after half of the grace
        // period the connections are made again, and reach the node which the address leads to by then
        long movedAt = System.nanoTime();
        server.push("MOVING", 1L, 2L, null);
        await().atMost(Duration.ofSeconds(5)).until(() -> master(redisson) != master);
        assertThat(Duration.ofNanos(System.nanoTime() - movedAt)).isGreaterThanOrEqualTo(Duration.ofMillis(900));
        RedisClient moved = master(redisson);
        assertThat(moved.getAddr()).isEqualTo(master.getAddr());
        // the new connections haven't received the notification: the rest of the grace period is theirs too
        await().atMost(Duration.ofMillis(500)).until(moved::isMaintenanceInProgress);

        await().atMost(Duration.ofSeconds(5)).until(() -> connections.stream().allMatch(c -> c.closed));
        RBucket<String> bucket = redisson.getBucket("key", StringCodec.INSTANCE);
        bucket.set("value");
        assertThat(bucket.get()).isEqualTo("value");

        // a node that is still moving may send the notification to the new connections as well, with the time
        // that is left: it's the move followed already, not another one
        server.push("MOVING", 1L, 1L, null);
        Thread.sleep(1300);
        assertThat(master(redisson)).isSameAs(moved);
        assertThat(moved.isMaintenanceInProgress()).isFalse();
        assertThat(server.openConnections()).isNotEmpty().allMatch(c -> !connections.contains(c));

        // the address never was without connections: closing the old ones isn't a disconnect of it
        assertThat(connectionEvents.subList(eventsBefore, connectionEvents.size())).isEmpty();

        // another sequence number is another move, also to the same endpoint
        server.push("MOVING", 2L, 2L, null);
        await().atMost(Duration.ofSeconds(5)).until(() -> master(redisson) != moved);

        // the same sequence number with another endpoint is another move
        FakeRedis other = server(new ConcurrentHashMap<>());
        server.push("MOVING", 2L, 2L, "127.0.0.1:" + other.port());
        await().atMost(Duration.ofSeconds(5)).until(() -> master(redisson).getAddr().getPort() == other.port());
    }

    @Test
    void testMovingBackBeforeOldNodeHasRetired() throws Exception {
        Map<String, String> store = new ConcurrentHashMap<>();
        FakeRedis first = server(store);
        FakeRedis second = server(store);
        List<String> connectionEvents = new CopyOnWriteArrayList<>();
        Config config = config(first, 4);
        config.setConnectionListener(new ConnectionListener() {
            @Override
            public void onConnect(InetSocketAddress addr) {
                connectionEvents.add("connect " + addr.getPort());
            }

            @Override
            public void onDisconnect(InetSocketAddress addr) {
                connectionEvents.add("disconnect " + addr.getPort());
            }
        });
        RedissonClient redisson = redisson(config);
        // keeps a connection to the first node until the grace period of the first move ends
        RFuture<String> take = redisson.<String>getBlockingQueue("queue", StringCodec.INSTANCE).takeAsync();
        await().atMost(Duration.ofSeconds(5)).until(() -> first.count("BLPOP", "queue") == 1);
        List<FakeRedis.Conn> connections = new ArrayList<>(first.openConnections());

        first.push("MOVING", 1L, 3L, "127.0.0.1:" + second.port());
        await().atMost(Duration.ofSeconds(5)).until(() -> master(redisson).getAddr().getPort() == second.port());
        second.push("MOVING", 2L, 1L, "127.0.0.1:" + first.port());
        await().atMost(Duration.ofSeconds(5)).until(() -> master(redisson).getAddr().getPort() == first.port());
        first.blpopValue = "item";

        // the blocking command moves to the master, which is at the address of the node it leaves
        assertThat(take.get(6, TimeUnit.SECONDS)).isEqualTo("item");
        await().atMost(Duration.ofSeconds(5)).until(() -> connections.stream().allMatch(c -> c.closed));
        Thread.sleep(300);
        // that connection has closed while the master is connected to the address: it's no disconnect of it
        List<String> ofFirst = connectionEvents.stream()
                .filter(e -> e.endsWith(" " + first.port()))
                .collect(Collectors.toList());
        assertThat(ofFirst.get(ofFirst.size() - 1)).isEqualTo("connect " + first.port());
        assertThat(connectionEvents).contains("disconnect " + second.port());
    }

    @Test
    void testBlockingCommandIsAnsweredByOldNode() throws Exception {
        Map<String, String> store = new ConcurrentHashMap<>();
        FakeRedis oldNode = server(store);
        FakeRedis newNode = server(store);
        oldNode.blpopValue = "item";
        oldNode.blpopDelay = 1500;
        RedissonClient redisson = redisson(config(oldNode, 4));
        RFuture<String> take = redisson.<String>getBlockingQueue("queue", StringCodec.INSTANCE).takeAsync();
        await().atMost(Duration.ofSeconds(5)).until(() -> oldNode.count("BLPOP") == 1);

        oldNode.push("MOVING", 1L, 3L, "127.0.0.1:" + newNode.port());
        await().atMost(Duration.ofSeconds(5)).until(() -> master(redisson).getAddr().getPort() == newNode.port());

        // not sent again: the old node serves during the grace period and gives it the element
        assertThat(take.get(2500, TimeUnit.MILLISECONDS)).isEqualTo("item");
        await().atMost(Duration.ofSeconds(5)).until(() -> oldNode.openConnections().isEmpty());
        assertThat(newNode.count("BLPOP")).isZero();
    }

    @Test
    void testBlockingCommandStillWaitingMovesWhenGracePeriodEnds() throws Exception {
        Map<String, String> store = new ConcurrentHashMap<>();
        FakeRedis oldNode = server(store);
        FakeRedis newNode = server(store);
        newNode.blpopValue = "item";
        RedissonClient redisson = redisson(config(oldNode, 4));
        // the old node never answers it
        RFuture<String> take = redisson.<String>getBlockingQueue("queue", StringCodec.INSTANCE).takeAsync();
        await().atMost(Duration.ofSeconds(5)).until(() -> oldNode.count("BLPOP") == 1);

        long movedAt = System.nanoTime();
        oldNode.push("MOVING", 1L, 2L, "127.0.0.1:" + newNode.port());

        assertThat(take.get(5, TimeUnit.SECONDS)).isEqualTo("item");
        assertThat(Duration.ofNanos(System.nanoTime() - movedAt))
                .isBetween(Duration.ofMillis(1900), Duration.ofMillis(3500));
        assertThat(newNode.count("BLPOP", "queue")).isEqualTo(1);
        await().atMost(Duration.ofSeconds(5)).until(() -> oldNode.openConnections().isEmpty());
    }

    @Test
    void testMovingToEndpointThatComesLate() throws Exception {
        Map<String, String> store = new ConcurrentHashMap<>();
        FakeRedis oldNode = server(store);
        FakeRedis newNode = server(store);
        // takes the connections and closes them
        newNode.helloFails = true;
        RedissonClient redisson = redisson(config(oldNode, 4));
        RedisClient master = master(redisson);

        oldNode.push("MOVING", 1L, 6L, "127.0.0.1:" + newNode.port());
        // a first attempt and another one have failed by now
        Thread.sleep(1500);
        assertThat(master(redisson)).isSameAs(master);
        assertThat(newNode.connections).isNotEmpty();
        RBucket<String> bucket = redisson.getBucket("key", StringCodec.INSTANCE);
        bucket.set("value");

        newNode.helloFails = false;
        // the next attempt comes within a second
        await().atMost(Duration.ofSeconds(3)).until(() -> master(redisson).getAddr().getPort() == newNode.port());
        assertThat(bucket.get()).isEqualTo("value");
        // the new master keeps the relaxed timeout for what is left of the grace period
        await().atMost(Duration.ofMillis(500)).until(() -> master(redisson).isMaintenanceInProgress());
        // the old node retires at the end of the grace period the notification gave, not a later one
        await().atMost(Duration.ofSeconds(5)).until(() -> oldNode.openConnections().isEmpty());
    }

    @Test
    void testLaterMovingEndsAttemptsOfEarlierOne() throws Exception {
        Map<String, String> store = new ConcurrentHashMap<>();
        FakeRedis oldNode = server(store);
        FakeRedis firstTarget = server(store);
        FakeRedis secondTarget = server(store);
        firstTarget.helloFails = true;
        secondTarget.helloFails = true;
        RedissonClient redisson = redisson(config(oldNode, 4));
        RedisClient master = master(redisson);

        oldNode.push("MOVING", 1L, 10L, "127.0.0.1:" + firstTarget.port());
        await().atMost(Duration.ofSeconds(5)).until(() -> !firstTarget.connections.isEmpty());
        oldNode.push("MOVING", 2L, 10L, "127.0.0.1:" + secondTarget.port());
        await().atMost(Duration.ofSeconds(5)).until(() -> !secondTarget.connections.isEmpty());

        // the first endpoint would take the connections now, but the move to it is out of date
        firstTarget.helloFails = false;
        Thread.sleep(2500);
        assertThat(master(redisson)).isSameAs(master);

        secondTarget.helloFails = false;
        await().atMost(Duration.ofSeconds(3)).until(() -> master(redisson).getAddr().getPort() == secondTarget.port());
        RBucket<String> bucket = redisson.getBucket("key", StringCodec.INSTANCE);
        bucket.set("value");
        assertThat(bucket.get()).isEqualTo("value");
    }

    @Test
    void testMovingToUnreachableEndpoint() throws Exception {
        Map<String, String> store = new ConcurrentHashMap<>();
        FakeRedis server = server(store);
        FakeRedis target = server(store);
        // takes the connections and closes them
        target.helloFails = true;
        RedissonClient redisson = redisson(config(server, 4));
        RedisClient master = master(redisson);

        server.push("MOVING", 1L, 2L, "127.0.0.1:" + target.port());
        // the attempts end with the grace period
        Thread.sleep(3000);
        int attempts = target.connections.size();
        assertThat(attempts).isPositive();
        Thread.sleep(2500);
        assertThat(target.connections).hasSize(attempts);

        // the master stays, and so do its connections
        assertThat(master(redisson)).isSameAs(master);
        RBucket<String> bucket = redisson.getBucket("key", StringCodec.INSTANCE);
        bucket.set("value");
        assertThat(bucket.get()).isEqualTo("value");
        assertThat(server.connections).filteredOn(c -> c.maintenance).allMatch(c -> !c.closed);
    }

    /**
     * Resolves host names from a map that a test changes.
     */
    static final class FakeDns implements AddressResolverGroupFactory {

        final Map<String, InetAddress> records = new ConcurrentHashMap<>();

        @Override
        public AddressResolverGroup<InetSocketAddress> create(Class<? extends DatagramChannel> channelType,
                                                              Class<? extends SocketChannel> socketChannelType,
                                                              DnsServerAddressStreamProvider nameServerProvider) {
            return new AddressResolverGroup<InetSocketAddress>() {
                @Override
                protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
                    return new InetSocketAddressResolver(executor, new SimpleNameResolver<InetAddress>(executor) {
                        @Override
                        protected void doResolve(String host, Promise<InetAddress> promise) {
                            InetAddress address = records.get(host);
                            if (address == null) {
                                promise.setFailure(new UnknownHostException(host));
                            } else {
                                promise.setSuccess(address);
                            }
                        }

                        @Override
                        protected void doResolveAll(String host, Promise<List<InetAddress>> promise) {
                            InetAddress address = records.get(host);
                            if (address == null) {
                                promise.setFailure(new UnknownHostException(host));
                            } else {
                                promise.setSuccess(Collections.singletonList(address));
                            }
                        }
                    });
                }
            };
        }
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
        // BLPOP is answered with this value after the delay in milliseconds, or not at all while it's null
        volatile String blpopValue;
        volatile long blpopDelay;
        // HELLO is answered after the delay in milliseconds, or the connection is closed then
        volatile long helloDelay;
        volatile boolean helloFails;
        // reply to CLUSTER NODES
        volatile String clusterNodes;

        FakeRedis(Map<String, String> store) throws IOException {
            this(store, InetAddress.getLoopbackAddress(), 0);
        }

        FakeRedis(Map<String, String> store, InetAddress bindAddress, int port) throws IOException {
            this.store = store;
            this.serverSocket = new ServerSocket(port, 50, bindAddress);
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

        List<Conn> openConnections() {
            return connections.stream().filter(c -> !c.closed).collect(Collectors.toList());
        }

        long count(String... command) {
            return commands.stream()
                    .filter(c -> c.size() >= command.length && c.subList(0, command.length).equals(Arrays.asList(command)))
                    .count();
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
            final List<List<String>> received = new CopyOnWriteArrayList<>();
            final Set<String> channels = ConcurrentHashMap.newKeySet();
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
                        received.add(command);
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
                        Thread.sleep(helloDelay);
                        if (helloFails) {
                            close();
                            return;
                        }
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
                    case "SUBSCRIBE":
                        for (String channel : command.subList(1, command.size())) {
                            channels.add(channel);
                            write(encode('>', Arrays.asList("subscribe", channel, (long) channels.size())));
                        }
                        break;
                    case "PUBLISH":
                        long receivers = 0;
                        byte[] message = encode('>', Arrays.asList("message", command.get(1), command.get(2)));
                        for (Conn conn : connections) {
                            if (!conn.closed && conn.channels.contains(command.get(1))) {
                                conn.write(message);
                                receivers++;
                            }
                        }
                        write(":" + receivers + "\r\n");
                        break;
                    case "BLPOP":
                        String item = blpopValue;
                        if (item != null) {
                            Thread.sleep(blpopDelay);
                            write(encode('*', Arrays.asList(command.get(1), item)));
                        }
                        break;
                    case "EVAL":
                    case "EVALSHA":
                        write("_\r\n");
                        break;
                    case "CLUSTER":
                        write(bulk(clusterNodes));
                        break;
                    case "PUBSUB":
                        if ("NUMPAT".equalsIgnoreCase(command.get(1))) {
                            write(":0\r\n");
                        } else {
                            write("-ERR unknown subcommand\r\n");
                        }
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
