package org.redisson.command;

import io.netty.buffer.ByteBuf;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.redisson.RedisDockerTest;
import org.redisson.Redisson;
import org.redisson.api.RBucket;
import org.redisson.api.RFuture;
import org.redisson.api.RList;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.api.SortOrder;
import org.redisson.api.redisnode.RedisNode;
import org.redisson.api.redisnode.RedisNodes;
import org.redisson.client.RedisException;
import org.redisson.client.codec.BaseCodec;
import org.redisson.client.codec.IntegerCodec;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.handler.State;
import org.redisson.client.protocol.Decoder;
import org.redisson.client.protocol.Encoder;
import org.redisson.config.Config;
import org.redisson.config.NameMapper;
import org.redisson.config.ReadMode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;

import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class CommandAsyncServiceTest extends RedisDockerTest {

    private static final String GET_SCRIPT = "return redis.call('get', KEYS[1])";

    @Test
    public void testSortROFallbackIsRemembered() throws Exception {
        try (Network network = Network.newNetwork();
             GenericContainer<?> master = createContainer("--rename-command", "SORT_RO", "SORT_RO_DISABLED")
                     .withNetwork(network).withNetworkAliases("master");
             GenericContainer<?> slave = createContainer("--replicaof", "master", "6379",
                     "--rename-command", "SORT_RO", "SORT_RO_DISABLED").withNetwork(network)) {
            master.start();
            slave.start();

            RedissonClient client = Redisson.create(createConfig(master, slave));
            try {
                RList<Integer> list = client.getList("list", IntegerCodec.INSTANCE);
                list.addAll(Arrays.asList(2, 3, 1));

                // SORT is a write command for the server, so without SORT_RO the master sorts
                long slaveErrors = errorReplies(slave);
                for (int i = 0; i < 5; i++) {
                    assertThat(list.readSort(SortOrder.ASC)).containsExactly(1, 2, 3);
                }

                assertThat(errorReplies(slave) - slaveErrors).isEqualTo(1);
                assertThat(master.execInContainer("redis-cli", "INFO", "commandstats").getStdout())
                        .contains("cmdstat_sort:calls=5,");
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testSortROFallbackWithoutPermission() throws Exception {
        try (GenericContainer<?> node = createContainer()) {
            node.start();
            node.execInContainer("redis-cli", "ACL", "SETUSER", "nosortro", "on", ">secret", "~*",
                    "+@all", "-sort_ro");

            Config config = createConfig(node);
            config.setUsername("nosortro").setPassword("secret");
            RedissonClient client = Redisson.create(config);
            try {
                RList<Integer> list = client.getList("list", IntegerCodec.INSTANCE);
                list.addAll(Arrays.asList(2, 3, 1));

                long errors = errorReplies(node);
                for (int i = 0; i < 5; i++) {
                    assertThat(list.readSort(SortOrder.ASC)).containsExactly(1, 2, 3);
                }

                assertThat(errorReplies(node) - errors).isEqualTo(1);
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testSortROIsKeptAfterKeyWithoutPermission() throws Exception {
        try (GenericContainer<?> node = createContainer()) {
            node.start();
            // the user has SORT_RO, and only the keys with the prefix
            node.execInContainer("redis-cli", "ACL", "SETUSER", "prefixonly", "on", ">secret", "~allowed:*",
                    "+@all");

            Config config = createConfig(node);
            config.setUsername("prefixonly").setPassword("secret");
            RedissonClient client = Redisson.create(config);
            try {
                RList<Integer> list = client.getList("allowed:list", IntegerCodec.INSTANCE);
                list.addAll(Arrays.asList(2, 3, 1));

                // the reply is NOPERM as well, but it denies the key and not the command
                long errors = errorReplies(node);
                RList<Integer> deniedList = client.getList("list", IntegerCodec.INSTANCE);
                assertThatThrownBy(() -> deniedList.readSort(SortOrder.ASC))
                        .isInstanceOf(RedisException.class)
                        .hasMessageContaining("NOPERM");
                assertThat(errorReplies(node) - errors).isEqualTo(1);

                assertThat(list.readSort(SortOrder.ASC)).containsExactly(1, 2, 3);
                String stats = node.execInContainer("redis-cli", "INFO", "commandstats").getStdout();
                assertThat(stats).contains("cmdstat_sort_ro:calls=1,");
                assertThat(stats).doesNotContain("cmdstat_sort:");
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testEvalShaROFallbackIsRemembered() throws Exception {
        try (Network network = Network.newNetwork();
             GenericContainer<?> master = createContainer("--rename-command", "EVALSHA_RO", "EVALSHA_RO_DISABLED")
                     .withNetwork(network).withNetworkAliases("master");
             GenericContainer<?> slave = createContainer("--replicaof", "master", "6379",
                     "--rename-command", "EVALSHA_RO", "EVALSHA_RO_DISABLED").withNetwork(network)) {
            master.start();
            slave.start();

            RedissonClient client = Redisson.create(createConfig(master, slave));
            try {
                RBucket<String> bucket = client.getBucket("value", StringCodec.INSTANCE);
                bucket.set("a");
                Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                        assertThat(bucket.get()).isEqualTo("a"));

                long slaveErrors = errorReplies(slave);
                RScript script = client.getScript(StringCodec.INSTANCE);
                for (int i = 0; i < 5; i++) {
                    String value = script.eval(RScript.Mode.READ_ONLY, GET_SCRIPT, RScript.ReturnType.VALUE,
                            Collections.singletonList("value"));
                    assertThat(value).isEqualTo("a");
                }

                // the replica rejects EVALSHA_RO once. It runs EVALSHA then, and asks for the script once
                assertThat(errorReplies(slave) - slaveErrors).isEqualTo(2);
                assertThat(slave.execInContainer("redis-cli", "INFO", "commandstats").getStdout())
                        .contains("cmdstat_evalsha:calls=6,");
                assertThat(master.execInContainer("redis-cli", "INFO", "commandstats").getStdout())
                        .doesNotContain("cmdstat_evalsha:");
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    @Timeout(30)
    public void testReadScriptFailsWithoutEvalSha() {
        // without EVALSHA_RO the script is sent as EVALSHA once, and not again when the server lacks EVALSHA too
        testWithParams(client -> {
            RScript script = client.getScript(StringCodec.INSTANCE);
            assertThatThrownBy(() -> script.eval(RScript.Mode.READ_ONLY, "return 'a'", RScript.ReturnType.VALUE))
                    .isInstanceOf(RedisException.class)
                    .hasMessageContaining("unknown command");
        }, "--rename-command", "EVALSHA_RO", "EVALSHA_RO_DISABLED", "--rename-command", "EVALSHA", "EVALSHA_DISABLED");
    }

    @Test
    public void testEvalShaFallbackAfterScriptFlush() throws Exception {
        try (GenericContainer<?> node = createContainer()) {
            node.start();

            Config config = createConfig(node);
            RedissonClient client = Redisson.create(config);
            try {
                RBucket<String> bucket = client.getBucket("value", StringCodec.INSTANCE);
                RScript script = client.getScript(StringCodec.INSTANCE);

                bucket.set("a");
                assertThat(bucket.getAndDelete()).isEqualTo("a");

                // Remove the script from Redis and Redisson's local cache.
                script.scriptFlush();

                bucket.set("b");

                RedisNode redisNode = client.getRedisNodes(RedisNodes.SINGLE).getInstance();
                Map<String, String> before = redisNode.info(RedisNode.InfoSection.COMMANDSTATS);

                assertThat(bucket.getAndDelete()).isEqualTo("b");

                Map<String, String> after = redisNode.info(RedisNode.InfoSection.COMMANDSTATS);

                assertThat(calls(after, "evalsha") - calls(before, "evalsha")).isEqualTo(2);
                assertThat(calls(after, "script|load") - calls(before, "script|load")).isEqualTo(1);
                assertThat(calls(after, "eval") - calls(before, "eval")).isZero();
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testEvalFallbackAfterScriptFlush() throws Exception {
        try (GenericContainer<?> node = createContainer()) {
            node.start();

            Config config = createConfig(node);
            config.setUseEvalOnNoScript(true);

            RedissonClient client = Redisson.create(config);
            try {
                RBucket<String> bucket = client.getBucket("value", StringCodec.INSTANCE);
                RScript script = client.getScript(StringCodec.INSTANCE);

                bucket.set("a");
                assertThat(bucket.getAndDelete()).isEqualTo("a");

                script.scriptFlush();

                bucket.set("b");

                RedisNode redisNode = client.getRedisNodes(RedisNodes.SINGLE).getInstance();
                Map<String, String> before = redisNode.info(RedisNode.InfoSection.COMMANDSTATS);

                assertThat(bucket.getAndDelete()).isEqualTo("b");

                Map<String, String> after = redisNode.info(RedisNode.InfoSection.COMMANDSTATS);

                assertThat(calls(after, "evalsha") - calls(before, "evalsha")).isEqualTo(1);
                assertThat(calls(after, "script|load") - calls(before, "script|load")).isZero();
                assertThat(calls(after, "eval") - calls(before, "eval")).isEqualTo(1);
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testScriptEvalShaIsSentAsEvalShaRO() {
        RedisNode node = redisson.getRedisNodes(RedisNodes.SINGLE).getInstance();
        RScript script = redisson.getScript(StringCodec.INSTANCE);
        String sha = script.scriptLoad("return ARGV[1]");
        Map<String, String> before = node.info(RedisNode.InfoSection.COMMANDSTATS);

        String result = script.evalSha(RScript.Mode.READ_ONLY, sha, RScript.ReturnType.VALUE,
                Collections.emptyList(), "a");
        assertThat(result).isEqualTo("a");
        String resultOfAllNodes = script.evalSha(RScript.Mode.READ_ONLY, sha, RScript.ReturnType.VALUE,
                values -> String.join(",", values), "b");
        assertThat(resultOfAllNodes).isEqualTo("b");

        Map<String, String> after = node.info(RedisNode.InfoSection.COMMANDSTATS);
        assertThat(calls(after, "evalsha_ro") - calls(before, "evalsha_ro")).isEqualTo(2);
        assertThat(calls(after, "evalsha")).isEqualTo(calls(before, "evalsha"));
    }

    @Test
    public void testScriptEvalShaWithoutEvalShaRO() throws Exception {
        try (Network network = Network.newNetwork();
             GenericContainer<?> master = createContainer("--rename-command", "EVALSHA_RO", "EVALSHA_RO_DISABLED")
                     .withNetwork(network).withNetworkAliases("master");
             GenericContainer<?> slave = createContainer("--replicaof", "master", "6379",
                     "--rename-command", "EVALSHA_RO", "EVALSHA_RO_DISABLED").withNetwork(network)) {
            master.start();
            slave.start();

            Config config = createConfig(master, slave);
            config.setNameMapper(new NameMapper() {
                @Override
                public String map(String name) {
                    return "mapped:" + name;
                }

                @Override
                public String unmap(String name) {
                    return name.substring("mapped:".length());
                }
            });
            RedissonClient client = Redisson.create(config);
            try {
                RBucket<String> bucket = client.getBucket("value", StringCodec.INSTANCE);
                bucket.set("a");
                Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                        assertThat(bucket.get()).isEqualTo("a"));

                RScript script = client.getScript(StringCodec.INSTANCE);
                String sha = script.scriptLoad("return {KEYS[1], redis.call('get', KEYS[1]), ARGV[1]}");

                long slaveErrors = errorReplies(slave);
                for (int i = 0; i < 5; i++) {
                    List<String> result = script.evalSha(RScript.Mode.READ_ONLY, sha, RScript.ReturnType.LIST,
                            Collections.singletonList("value"), "b");
                    // the name of the key is mapped once, and the argument reaches the script sent as EVALSHA
                    assertThat(result).containsExactly("mapped:value", "a", "b");
                }

                // the read stays on the replica
                assertThat(errorReplies(slave) - slaveErrors).isEqualTo(1);
                assertThat(slave.execInContainer("redis-cli", "INFO", "commandstats").getStdout())
                        .contains("cmdstat_evalsha:calls=5,");
                assertThat(master.execInContainer("redis-cli", "INFO", "commandstats").getStdout())
                        .doesNotContain("cmdstat_evalsha:");
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testScriptEvalShaOnAllNodesWithoutEvalShaRO() {
        testWithParams(client -> {
            RScript script = client.getScript(StringCodec.INSTANCE);
            String sha = script.scriptLoad("return ARGV[1]");

            for (int i = 0; i < 2; i++) {
                String result = script.evalSha(RScript.Mode.READ_ONLY, sha, RScript.ReturnType.VALUE,
                        values -> String.join(",", values), "a");
                assertThat(result).isEqualTo("a");
            }
        }, "--rename-command", "EVALSHA_RO", "EVALSHA_RO_DISABLED");
    }

    @Test
    public void testEvalShaROFallbackWithoutPermission() throws Exception {
        try (GenericContainer<?> node = createContainer()) {
            node.start();
            node.execInContainer("redis-cli", "ACL", "SETUSER", "noevalsharo", "on", ">secret", "~*",
                    "+@all", "-evalsha_ro");

            Config config = createConfig(node);
            config.setUsername("noevalsharo").setPassword("secret");
            RedissonClient client = Redisson.create(config);
            try {
                client.getBucket("value", StringCodec.INSTANCE).set("a");
                RScript script = client.getScript(StringCodec.INSTANCE);
                String sha = script.scriptLoad("return ARGV[1]");

                long errors = errorReplies(node);
                for (int i = 0; i < 5; i++) {
                    String value = script.eval(RScript.Mode.READ_ONLY, GET_SCRIPT, RScript.ReturnType.VALUE,
                            Collections.singletonList("value"));
                    assertThat(value).isEqualTo("a");
                    String argument = script.evalSha(RScript.Mode.READ_ONLY, sha, RScript.ReturnType.VALUE,
                            Collections.emptyList(), "b");
                    assertThat(argument).isEqualTo("b");
                }

                // EVALSHA_RO is denied once. The node runs EVALSHA then, and asks for the script of eval() once
                assertThat(errorReplies(node) - errors).isEqualTo(2);
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testReadOnlyVariantsAreRememberedPerClient() {
        testWithParams(client -> {
            RList<Integer> list = client.getList("list", IntegerCodec.INSTANCE);
            list.add(1);
            assertThat(list.readSort(SortOrder.ASC)).containsExactly(1);
            String value = client.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_ONLY, "return 'a'",
                    RScript.ReturnType.VALUE);
            assertThat(value).isEqualTo("a");
        }, "--rename-command", "SORT_RO", "SORT_RO_DISABLED", "--rename-command", "EVALSHA_RO", "EVALSHA_RO_DISABLED");

        // the server of that client doesn't change what this client sends to its own server
        RedisNode node = redisson.getRedisNodes(RedisNodes.SINGLE).getInstance();
        Map<String, String> before = node.info(RedisNode.InfoSection.COMMANDSTATS);

        RList<Integer> list = redisson.getList("list", IntegerCodec.INSTANCE);
        list.add(1);
        assertThat(list.readSort(SortOrder.ASC)).containsExactly(1);
        String value = redisson.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_ONLY, "return 'a'",
                RScript.ReturnType.VALUE);
        assertThat(value).isEqualTo("a");

        Map<String, String> after = node.info(RedisNode.InfoSection.COMMANDSTATS);
        assertThat(calls(after, "sort_ro") - calls(before, "sort_ro")).isEqualTo(1);
        assertThat(calls(after, "evalsha_ro")).isGreaterThan(calls(before, "evalsha_ro"));
        assertThat(calls(after, "sort")).isEqualTo(calls(before, "sort"));
        assertThat(calls(after, "evalsha")).isEqualTo(calls(before, "evalsha"));
    }

    public static class NoMessageCodec extends BaseCodec {

        @Override
        public Decoder<Object> getValueDecoder() {
            return new Decoder<Object>() {
                @Override
                public Object decode(ByteBuf buf, State state) {
                    throw new IllegalStateException();
                }
            };
        }

        @Override
        public Encoder getValueEncoder() {
            return StringCodec.INSTANCE.getValueEncoder();
        }

    }

    @Test
    public void testReadFailsWithExceptionWithoutMessage() {
        redisson.getList("list", StringCodec.INSTANCE).add("1");
        redisson.getBucket("value", StringCodec.INSTANCE).set("a");
        String sha = redisson.getScript().scriptLoad(GET_SCRIPT);

        // the reply can't be decoded, and the exception of the codec has no message
        RFuture<List<Object>> sorted = redisson.getList("list", new NoMessageCodec()).readSortAsync(SortOrder.ASC);
        assertFailsWithIllegalState(sorted);

        RScript script = redisson.getScript(new NoMessageCodec());
        assertFailsWithIllegalState(script.evalShaAsync(RScript.Mode.READ_ONLY, sha, RScript.ReturnType.VALUE,
                Collections.singletonList("value")));

        // the node has the script, so the first reply to eval() is the value
        assertFailsWithIllegalState(script.evalAsync(RScript.Mode.READ_ONLY, GET_SCRIPT, RScript.ReturnType.VALUE,
                Collections.singletonList("value")));
    }

    private static void assertFailsWithIllegalState(RFuture<?> future) {
        assertThat(future.toCompletableFuture())
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(IllegalStateException.class);
    }

    @Test
    public void testCancelSortWaitingForConnection() throws Exception {
        // the read waits for the only connection to the master, which the blocking command holds
        Config config = new Config();
        config.useReplicatedServers()
                .addNodeAddress(redisson.getConfig().useSingleServer().getAddress())
                .setReadMode(ReadMode.SLAVE)
                .setMasterConnectionMinimumIdleSize(1)
                .setMasterConnectionPoolSize(1);
        RedissonClient client = Redisson.create(config);
        try {
            RedisNode node = client.getRedisNodes(RedisNodes.MASTER_SLAVE).getMaster();
            String before = node.info(RedisNode.InfoSection.COMMANDSTATS).get("cmdstat_sort_ro");
            RFuture<String> blocking = client.<String>getBlockingQueue("holdConnection").takeAsync();

            RFuture<List<Integer>> read = client.<Integer>getList("list", IntegerCodec.INSTANCE).readSortAsync(SortOrder.ASC);
            assertThat(read.cancel(false)).isTrue();
            redisson.getBlockingQueue("holdConnection").add("release");
            blocking.toCompletableFuture().get(5, TimeUnit.SECONDS);

            assertThat(node.info(RedisNode.InfoSection.COMMANDSTATS).get("cmdstat_sort_ro"))
                    .isEqualTo(before);
        } finally {
            client.shutdown();
        }
    }

    // number of the calls of a command in the command statistics of a node
    private static long calls(Map<String, String> commandStats, String command) {
        String stats = commandStats.get("cmdstat_" + command);
        if (stats == null) {
            return 0;
        }
        return Long.parseLong(stats.substring("calls=".length(), stats.indexOf(',')));
    }

    private static Config createConfig(GenericContainer<?> master, GenericContainer<?> slave) {
        Config config = new Config();
        config.useMasterSlaveServers()
                .setMasterAddress("redis://" + master.getHost() + ":" + master.getFirstMappedPort())
                .addSlaveAddress("redis://" + slave.getHost() + ":" + slave.getFirstMappedPort())
                .setReadMode(ReadMode.SLAVE)
                .setRetryAttempts(0);
        return config;
    }

}
