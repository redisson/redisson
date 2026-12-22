package org.redisson;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.redisson.api.*;
import org.redisson.api.bitset.BitFieldArgs;
import org.redisson.api.bitset.BitFieldOverflow;
import org.redisson.api.bitset.BitOffset;
import org.redisson.api.bitset.BitRangeArgs;
import org.redisson.api.redisnode.RedisNode;
import org.redisson.api.redisnode.RedisNodes;
import org.redisson.client.RedisException;
import org.redisson.client.codec.LongCodec;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.command.CommandAsyncExecutor;
import org.redisson.command.CommandBatchService;
import org.redisson.config.Config;
import org.redisson.config.ReadMode;
import org.redisson.connection.ConnectionListener;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class RedissonBitSetTest extends RedisDockerTest {

    @ParameterizedTest
    @ValueSource(strings = {"redis:5.0.14", IMAGE})
    public void testNumericReadsWithSlaveReadMode(String image) throws Exception {
        try (Network network = Network.newNetwork();
             GenericContainer<?> master = createContainerByImage(image).withNetwork(network).withNetworkAliases("master");
             GenericContainer<?> slave = createContainerByImage(image, "--replicaof", "master", "6379").withNetwork(network)) {
            master.start();
            slave.start();

            Config config = new Config();
            config.useMasterSlaveServers()
                    .setMasterAddress("redis://" + master.getHost() + ":" + master.getFirstMappedPort())
                    .addSlaveAddress("redis://" + slave.getHost() + ":" + slave.getFirstMappedPort())
                    .setReadMode(ReadMode.SLAVE)
                    .setRetryAttempts(0);
            RedissonClient client = Redisson.create(config);
            try {
                RBitSet bitSet = client.getBitSet("numericReads");
                bitSet.setLong(0, -1L);
                Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                        assertThat(bitSet.get(0L)).isTrue());

                assertThat(bitSet.getSigned(8, 0)).isEqualTo(-1L);
                assertThat(bitSet.getUnsigned(8, 0)).isEqualTo(255L);
                assertThat(bitSet.getByte(0)).isEqualTo((byte) -1);
                assertThat(bitSet.getShort(0)).isEqualTo((short) -1);
                assertThat(bitSet.getInteger(0)).isEqualTo(-1);
                assertThat(bitSet.getLong(0)).isEqualTo(-1L);
                assertThat(bitSet.get(0L, 63L, 64L)).containsExactly(true, true, false);
                assertThatThrownBy(() -> bitSet.getSigned(0, 0))
                        .isInstanceOf(RedisException.class)
                        .hasMessageContaining("Invalid bitfield type");

                String masterStats = master.execInContainer("redis-cli", "INFO", "commandstats").getStdout();
                String slaveStats = slave.execInContainer("redis-cli", "INFO", "commandstats").getStdout();
                if (image.equals(IMAGE)) {
                    assertThat(masterStats).contains("cmdstat_bitfield:calls=1,");
                    assertThat(slaveStats).contains("cmdstat_bitfield_ro:calls=8,");
                } else {
                    assertThat(masterStats).contains("cmdstat_bitfield:calls=9,");
                }
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testNumericReadsWithMasterReadMode() {
        // single server mode reads with the master read mode
        RedisNode node = redisson.getRedisNodes(RedisNodes.SINGLE).getInstance();
        String before = node.info(RedisNode.InfoSection.COMMANDSTATS).get("cmdstat_bitfield_ro");

        RBitSet bitSet = redisson.getBitSet("masterReads");
        bitSet.setLong(0, -1L);
        assertThat(bitSet.getLong(0)).isEqualTo(-1L);
        assertThat(bitSet.get(0L, 63L, 64L)).containsExactly(true, true, false);
        assertThat(bitSet.bitField(BitFieldArgs.create().getUnsigned(8, BitOffset.bit(0))))
                .containsExactly(255L);

        assertThat(node.info(RedisNode.InfoSection.COMMANDSTATS).get("cmdstat_bitfield_ro"))
                .isEqualTo(before);
    }

    @Test
    public void testBitFieldWritesOnReadPath() {
        // slave read mode enables BITFIELD_RO for reads, without replicas they are served by the master
        Config config = new Config();
        config.useReplicatedServers()
                .addNodeAddress(redisson.getConfig().useSingleServer().getAddress())
                .setReadMode(ReadMode.SLAVE);
        RedissonClient client = Redisson.create(config);
        try {
            // older Spring Data modules send BITFIELD with write subcommands as a read command
            CommandAsyncExecutor executor = ((Redisson) client).getCommandExecutor();
            RFuture<List<Long>> written = executor.readAsync("readPathWrites", LongCodec.INSTANCE,
                    RedisCommands.BITFIELD_LONG_LIST, "readPathWrites",
                    "GET", "u8", 0, "SET", "u8", 0, 100, "SET", "u8", 8, 200, "INCRBY", "u8", 16, 1);
            assertThat(executor.get(written)).containsExactly(0L, 0L, 0L, 1L);

            assertThat(client.getBitSet("readPathWrites").getUnsigned(8, 8)).isEqualTo(200L);
        } finally {
            client.shutdown();
        }
    }

    @Test
    public void testBitFieldWithMasterSlaveReadMode() throws Exception {
        try (GenericContainer<?> node = createContainer()) {
            node.start();

            // master slave read mode enables BITFIELD_RO for reads, without replicas they are served by the master
            Config config = new Config();
            config.useReplicatedServers()
                    .addNodeAddress("redis://" + node.getHost() + ":" + node.getFirstMappedPort())
                    .setReadMode(ReadMode.MASTER_SLAVE);
            RedissonClient client = Redisson.create(config);
            try {
                RBitSet bitSet = client.getBitSet("masterSlaveReads");
                bitSet.setLong(0, -1L);

                assertThat(bitSet.bitField(BitFieldArgs.create().getUnsigned(8, BitOffset.bit(0))))
                        .containsExactly(255L);
                assertThat(node.execInContainer("redis-cli", "INFO", "commandstats").getStdout())
                        .contains("cmdstat_bitfield_ro:calls=1,");
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testBitFieldROFallbackIsRemembered() throws Exception {
        try (Network network = Network.newNetwork();
             GenericContainer<?> master = createContainer("--rename-command", "BITFIELD_RO", "BITFIELD_RO_DISABLED")
                     .withNetwork(network).withNetworkAliases("master");
             GenericContainer<?> slave = createContainer("--replicaof", "master", "6379",
                     "--rename-command", "BITFIELD_RO", "BITFIELD_RO_DISABLED").withNetwork(network)) {
            master.start();
            slave.start();

            Config config = new Config();
            config.useMasterSlaveServers()
                    .setMasterAddress("redis://" + master.getHost() + ":" + master.getFirstMappedPort())
                    .addSlaveAddress("redis://" + slave.getHost() + ":" + slave.getFirstMappedPort())
                    .setReadMode(ReadMode.SLAVE)
                    .setRetryAttempts(0);
            RedissonClient client = Redisson.create(config);
            try {
                RBitSet bitSet = client.getBitSet("fallbackReads");
                bitSet.setLong(0, -1L);
                Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                        assertThat(bitSet.get(0L)).isTrue());

                long slaveErrors = errorReplies(slave);
                for (int i = 0; i < 5; i++) {
                    assertThat(bitSet.getLong(0)).isEqualTo(-1L);
                }

                assertThat(errorReplies(slave) - slaveErrors).isEqualTo(1);
                assertThat(master.execInContainer("redis-cli", "INFO", "commandstats").getStdout())
                        .contains("cmdstat_bitfield:calls=6,");
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testBitFieldROFallbackWithoutPermission() throws Exception {
        try (GenericContainer<?> node = createContainer()) {
            node.start();
            node.execInContainer("redis-cli", "ACL", "SETUSER", "nobitfieldro", "on", ">secret", "~*",
                    "+@all", "-bitfield_ro");

            // slave read mode enables BITFIELD_RO for reads, without replicas they are served by the master
            Config config = new Config();
            config.setUsername("nobitfieldro").setPassword("secret");
            config.useReplicatedServers()
                    .addNodeAddress("redis://" + node.getHost() + ":" + node.getFirstMappedPort())
                    .setReadMode(ReadMode.SLAVE);
            RedissonClient client = Redisson.create(config);
            try {
                RBitSet bitSet = client.getBitSet("deniedReads");
                bitSet.setLong(0, -1L);

                long errors = errorReplies(node);
                for (int i = 0; i < 5; i++) {
                    assertThat(bitSet.getLong(0)).isEqualTo(-1L);
                }
                assertThat(bitSet.bitField(BitFieldArgs.create().getUnsigned(8, BitOffset.bit(0))))
                        .containsExactly(255L);

                assertThat(errorReplies(node) - errors).isEqualTo(1);
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testBitFieldROIsNotCheckedInBatchAfterRead() throws Exception {
        try (GenericContainer<?> node = createContainer()) {
            node.start();

            // slave read mode enables BITFIELD_RO for reads, without replicas they are served by the master
            Config config = new Config();
            config.useReplicatedServers()
                    .addNodeAddress("redis://" + node.getHost() + ":" + node.getFirstMappedPort())
                    .setReadMode(ReadMode.SLAVE)
                    .setRetryAttempts(0);
            RedissonClient client = Redisson.create(config);
            try {
                RBitSet bitSet = client.getBitSet("readBeforeBatch");
                bitSet.setLong(0, -1L);
                assertThat(bitSet.getLong(0)).isEqualTo(-1L);

                // the read has shown that BITFIELD_RO is available, so the batches don't check it
                BatchOptions.ExecutionMode[] modes = {
                        BatchOptions.ExecutionMode.IN_MEMORY, BatchOptions.ExecutionMode.REDIS_READ_ATOMIC};
                for (BatchOptions.ExecutionMode mode : modes) {
                    RBatch batch = client.createBatch(BatchOptions.defaults().executionMode(mode));
                    RFuture<Long> number = batch.getBitSet("readBeforeBatch").getLongAsync(0);
                    batch.execute();
                    assertThat(number.toCompletableFuture().join()).isEqualTo(-1L);
                }

                assertThat(node.execInContainer("redis-cli", "INFO", "commandstats").getStdout())
                        .contains("cmdstat_bitfield_ro:calls=3,");
            } finally {
                client.shutdown();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"redis:5.0.14", IMAGE})
    public void testBatchReadsWithSlaveReadMode(String image) throws Exception {
        try (Network network = Network.newNetwork();
             GenericContainer<?> master = createContainerByImage(image).withNetwork(network).withNetworkAliases("master");
             GenericContainer<?> slave = createContainerByImage(image, "--replicaof", "master", "6379").withNetwork(network)) {
            master.start();
            slave.start();

            Config config = new Config();
            config.useMasterSlaveServers()
                    .setMasterAddress("redis://" + master.getHost() + ":" + master.getFirstMappedPort())
                    .addSlaveAddress("redis://" + slave.getHost() + ":" + slave.getFirstMappedPort())
                    .setReadMode(ReadMode.SLAVE)
                    .setRetryAttempts(0);
            RedissonClient client = Redisson.create(config);
            try {
                RBitSet bitSet = client.getBitSet("batchReads");
                bitSet.setLong(0, -1L);
                Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                        assertThat(bitSet.get(0L)).isTrue());

                BatchOptions.ExecutionMode[] modes = {
                        BatchOptions.ExecutionMode.IN_MEMORY, BatchOptions.ExecutionMode.IN_MEMORY_ATOMIC};
                for (BatchOptions.ExecutionMode mode : modes) {
                    RBatch batch = client.createBatch(BatchOptions.defaults().executionMode(mode));
                    RFuture<Long> number = batch.getBitSet("batchReads").getLongAsync(0);
                    RFuture<boolean[]> bits = batch.getBitSet("batchReads").getAsync(0L, 63L, 64L);
                    RFuture<List<Long>> fields = batch.getBitSet("batchReads")
                            .bitFieldAsync(BitFieldArgs.create().getUnsigned(8, BitOffset.bit(0)));
                    batch.execute();

                    assertThat(number.toCompletableFuture().join()).isEqualTo(-1L);
                    assertThat(bits.toCompletableFuture().join()).containsExactly(true, true, false);
                    assertThat(fields.toCompletableFuture().join()).containsExactly(255L);
                }

                String masterStats = master.execInContainer("redis-cli", "INFO", "commandstats").getStdout();
                String slaveStats = slave.execInContainer("redis-cli", "INFO", "commandstats").getStdout();
                if (image.equals(IMAGE)) {
                    // the master gets only the write
                    assertThat(masterStats).contains("cmdstat_bitfield:calls=1,");
                    // BITFIELD_RO is checked once before the first batch, then each of two batches sends three reads
                    assertThat(slaveStats).contains("cmdstat_bitfield_ro:calls=7,");

                    // queued commands use BITFIELD_RO once it's known to be available
                    RBatch batch = client.createBatch(BatchOptions.defaults()
                            .executionMode(BatchOptions.ExecutionMode.REDIS_READ_ATOMIC));
                    RFuture<Long> number = batch.getBitSet("batchReads").getLongAsync(0);
                    batch.execute();
                    assertThat(number.toCompletableFuture().join()).isEqualTo(-1L);
                } else {
                    // the write, then each of two batches sends three reads
                    assertThat(masterStats).contains("cmdstat_bitfield:calls=7,");
                }
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testBitFieldROFallbackInBatch() throws Exception {
        try (Network network = Network.newNetwork();
             GenericContainer<?> master = createContainer("--rename-command", "BITFIELD_RO", "BITFIELD_RO_DISABLED")
                     .withNetwork(network).withNetworkAliases("master");
             GenericContainer<?> slave = createContainer("--replicaof", "master", "6379",
                     "--rename-command", "BITFIELD_RO", "BITFIELD_RO_DISABLED").withNetwork(network)) {
            master.start();
            slave.start();

            Config config = new Config();
            config.useMasterSlaveServers()
                    .setMasterAddress("redis://" + master.getHost() + ":" + master.getFirstMappedPort())
                    .addSlaveAddress("redis://" + slave.getHost() + ":" + slave.getFirstMappedPort())
                    .setReadMode(ReadMode.SLAVE)
                    .setRetryAttempts(0);
            RedissonClient client = Redisson.create(config);
            try {
                RBitSet bitSet = client.getBitSet("batchFallback");
                bitSet.setLong(0, -1L);
                Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                        assertThat(bitSet.get(0L)).isTrue());

                long masterErrors = errorReplies(master);
                long slaveErrors = errorReplies(slave);

                // BITFIELD_RO is checked before the first batch. A batch with a write is sent to the master
                RBatch writeBatch = client.createBatch();
                writeBatch.getBucket("batchWrite").setAsync("value");
                RFuture<List<Long>> written = writeBatch.getBitSet("batchFallback")
                        .bitFieldAsync(BitFieldArgs.create().getUnsigned(8, BitOffset.bit(0)));
                writeBatch.execute();
                assertThat(written.toCompletableFuture().join()).containsExactly(255L);
                assertThat(errorReplies(slave) - slaveErrors).isEqualTo(1);

                for (int i = 0; i < 3; i++) {
                    RBatch batch = client.createBatch();
                    RFuture<Long> number = batch.getBitSet("batchFallback").getLongAsync(0);
                    RFuture<List<Long>> fields = batch.getBitSet("batchFallback")
                            .bitFieldAsync(BitFieldArgs.create().getUnsigned(8, BitOffset.bit(0)));
                    batch.execute();

                    assertThat(number.toCompletableFuture().join()).isEqualTo(-1L);
                    assertThat(fields.toCompletableFuture().join()).containsExactly(255L);
                }

                // queued commands use BITFIELD once BITFIELD_RO is known to be unavailable
                RBatch queuedBatch = client.createBatch(BatchOptions.defaults()
                        .executionMode(BatchOptions.ExecutionMode.REDIS_WRITE_ATOMIC));
                RFuture<List<Long>> queued = queuedBatch.getBitSet("batchFallback")
                        .bitFieldAsync(BitFieldArgs.create().getUnsigned(8, BitOffset.bit(0)));
                queuedBatch.execute();
                assertThat(queued.toCompletableFuture().join()).containsExactly(255L);

                assertThat(errorReplies(slave) - slaveErrors).isEqualTo(1);
                assertThat(errorReplies(master) - masterErrors).isZero();
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testQueuedBatchReadsWithSlaveReadMode() throws Exception {
        try (Network network = Network.newNetwork();
             GenericContainer<?> master = createContainer().withNetwork(network).withNetworkAliases("master");
             GenericContainer<?> slave = createContainer("--replicaof", "master", "6379").withNetwork(network)) {
            master.start();
            slave.start();

            Config config = new Config();
            config.useMasterSlaveServers()
                    .setMasterAddress("redis://" + master.getHost() + ":" + master.getFirstMappedPort())
                    .addSlaveAddress("redis://" + slave.getHost() + ":" + slave.getFirstMappedPort())
                    .setReadMode(ReadMode.SLAVE)
                    .setRetryAttempts(0);
            RedissonClient client = Redisson.create(config);
            try {
                RBitSet bitSet = client.getBitSet("queuedReads");
                bitSet.setLong(0, -1L);
                Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                        assertThat(bitSet.get(0L)).isTrue());

                // BITFIELD_RO is checked before the first bit field read of a queued batch.
                // Commands added during the check are sent after that read
                RBatch batch = client.createBatch(BatchOptions.defaults()
                        .executionMode(BatchOptions.ExecutionMode.REDIS_READ_ATOMIC));
                batch.getBitSet("queuedReads").getAsync(0L);
                batch.getBitSet("queuedReads").getLongAsync(0);
                batch.getBitSet("queuedReads").cardinalityAsync();
                batch.getBitSet("queuedReads").bitFieldAsync(BitFieldArgs.create().getUnsigned(8, BitOffset.bit(0)));
                List<Object> responses = new ArrayList<>(batch.execute().getResponses());
                assertThat(responses).containsExactly(true, -1L, 64L, Arrays.asList(255L));

                // the master gets only the write
                assertThat(master.execInContainer("redis-cli", "INFO", "commandstats").getStdout())
                        .contains("cmdstat_bitfield:calls=1,");
                // the check and two reads
                assertThat(slave.execInContainer("redis-cli", "INFO", "commandstats").getStdout())
                        .contains("cmdstat_bitfield_ro:calls=3,");
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testQueuedBatchCommandsDuringBitFieldROCheck() {
        // slave read mode enables BITFIELD_RO for reads, without replicas they wait for the only master connection
        Config config = new Config();
        config.useReplicatedServers()
                .addNodeAddress(redisson.getConfig().useSingleServer().getAddress())
                .setReadMode(ReadMode.SLAVE)
                .setRetryAttempts(0)
                .setMasterConnectionMinimumIdleSize(1)
                .setMasterConnectionPoolSize(1);
        RedissonClient client = Redisson.create(config);
        try {
            redisson.getBitSet("orderedReads").setLong(0, -1L);

            // another batch holds the only connection, so the BITFIELD_RO check can't be sent yet
            RBatch holder = client.createBatch(BatchOptions.defaults()
                    .executionMode(BatchOptions.ExecutionMode.REDIS_READ_ATOMIC));
            holder.getBucket("orderedReadsHolder").getAsync();

            // commands added during the check are sent after the getter that waits for it
            RBatch batch = client.createBatch(BatchOptions.defaults()
                    .executionMode(BatchOptions.ExecutionMode.REDIS_READ_ATOMIC));
            batch.getBitSet("orderedReads").getLongAsync(0);
            batch.getBitSet("orderedReads").getAsync(0L);
            batch.getBitSet("orderedReads").cardinalityAsync();
            RFuture<BatchResult<?>> result = batch.executeAsync();

            holder.discard();
            List<Object> responses = new ArrayList<>(result.toCompletableFuture().join().getResponses());
            assertThat(responses).containsExactly(-1L, true, 64L);
        } finally {
            client.shutdown();
        }
    }

    @Test
    public void testLongQueuedBatchDuringBitFieldROCheck() throws Exception {
        // slave read mode enables BITFIELD_RO for reads, without replicas they wait for the only master connection
        Config config = new Config();
        config.useReplicatedServers()
                .addNodeAddress(redisson.getConfig().useSingleServer().getAddress())
                .setReadMode(ReadMode.SLAVE)
                .setRetryAttempts(0)
                .setMasterConnectionMinimumIdleSize(1)
                .setMasterConnectionPoolSize(1);
        RedissonClient client = Redisson.create(config);
        try {
            redisson.getBitSet("longBatchReads").setLong(0, -1L);

            // another batch holds the only connection, so the BITFIELD_RO check can't be sent yet
            RBatch holder = client.createBatch(BatchOptions.defaults()
                    .executionMode(BatchOptions.ExecutionMode.REDIS_READ_ATOMIC));
            holder.getBucket("longBatchReadsHolder").getAsync();

            // all the getters wait for the check. Sending them afterwards doesn't overflow the stack
            int getters = 10000;
            RBatch batch = client.createBatch(BatchOptions.defaults()
                    .executionMode(BatchOptions.ExecutionMode.REDIS_READ_ATOMIC));
            for (int i = 0; i < getters; i++) {
                batch.getBitSet("longBatchReads").getLongAsync(0);
            }
            RFuture<BatchResult<?>> result = batch.executeAsync();

            holder.discard();
            List<Object> responses = new ArrayList<>(result.toCompletableFuture().get(30, TimeUnit.SECONDS).getResponses());
            assertThat(responses).hasSize(getters).containsOnly(-1L);
        } finally {
            client.shutdown();
        }
    }

    @Test
    public void testDiscardQueuedBatchDuringBitFieldROCheck() {
        // slave read mode enables BITFIELD_RO for reads, without replicas they wait for the only master connection
        Config config = new Config();
        config.useReplicatedServers()
                .addNodeAddress(redisson.getConfig().useSingleServer().getAddress())
                .setReadMode(ReadMode.SLAVE)
                .setRetryAttempts(0)
                .setMasterConnectionMinimumIdleSize(1)
                .setMasterConnectionPoolSize(1);
        RedissonClient client = Redisson.create(config);
        try {
            // another batch holds the only connection, so the BITFIELD_RO check can't be sent yet
            RBatch holder = client.createBatch(BatchOptions.defaults()
                    .executionMode(BatchOptions.ExecutionMode.REDIS_READ_ATOMIC));
            holder.getBucket("discardedReadsHolder").getAsync();

            // the getter waits for the check, so discard() has to wait for the getter
            RBatch batch = client.createBatch(BatchOptions.defaults()
                    .executionMode(BatchOptions.ExecutionMode.REDIS_READ_ATOMIC));
            batch.getBitSet("discardedReads").getLongAsync(0);
            RFuture<Void> discarded = batch.discardAsync();
            assertThat(discarded.toCompletableFuture()).isNotDone();

            holder.discard();
            assertThat(discarded.toCompletableFuture()).succeedsWithin(Duration.ofSeconds(10));

            // the discarded batch has released its connection
            assertThat(client.getBitSet("discardedReads").getLong(0)).isZero();
        } finally {
            client.shutdown();
        }
    }

    @Test
    public void testBitFieldROCheckInQueuedBatchHoldingConnection() throws Exception {
        try (GenericContainer<?> node = createContainer()) {
            node.start();

            // slave read mode enables BITFIELD_RO for reads, without replicas they are served by the master
            AtomicInteger disconnects = new AtomicInteger();
            Config config = new Config();
            config.setConnectionListener(new ConnectionListener() {
                @Override
                public void onConnect(InetSocketAddress addr) {
                }

                @Override
                public void onDisconnect(InetSocketAddress addr) {
                    disconnects.incrementAndGet();
                }
            });
            config.useReplicatedServers()
                    .addNodeAddress("redis://" + node.getHost() + ":" + node.getFirstMappedPort())
                    .setReadMode(ReadMode.SLAVE)
                    .setRetryAttempts(0)
                    .setMasterConnectionMinimumIdleSize(1)
                    .setMasterConnectionPoolSize(1);
            RedissonClient client = Redisson.create(config);
            try {
                // the batch holds the only connection of the pool when the getter is added,
                // so BITFIELD_RO is checked over a connection of its own
                RBatch batch = client.createBatch(BatchOptions.defaults()
                        .executionMode(BatchOptions.ExecutionMode.REDIS_WRITE_ATOMIC));
                batch.getBitSet("heldReads").setLongAsync(0, -1L);
                RFuture<Long> number = batch.getBitSet("heldReads").getLongAsync(0);
                batch.execute();
                assertThat(number.toCompletableFuture().join()).isEqualTo(-1L);

                // the check and the getter
                assertThat(node.execInContainer("redis-cli", "INFO", "commandstats").getStdout())
                        .contains("cmdstat_bitfield_ro:calls=2,");
                // the connection of the check is closed
                Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                        assertThat(node.execInContainer("redis-cli", "CLIENT", "LIST").getStdout())
                                .doesNotContain("cmd=bitfield_ro"));
                // closing it isn't reported to connection listeners as a disconnect of the node
                assertThat(disconnects).hasValue(0);
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testQueuedBatchesShareBitFieldROCheck() throws Exception {
        try (GenericContainer<?> node = createContainer()) {
            node.start();

            // slave read mode enables BITFIELD_RO for reads, without replicas they are served by the master
            Config config = new Config();
            config.useReplicatedServers()
                    .addNodeAddress("redis://" + node.getHost() + ":" + node.getFirstMappedPort())
                    .setReadMode(ReadMode.SLAVE);
            RedissonClient client = Redisson.create(config);
            try {
                // the server doesn't answer for a while, so the check of the first batch is still running
                // when the second batch needs it
                node.execInContainer("redis-cli", "CLIENT", "PAUSE", "1000");
                RBatch first = client.createBatch(BatchOptions.defaults()
                        .executionMode(BatchOptions.ExecutionMode.REDIS_WRITE_ATOMIC));
                first.getBitSet("sharedCheck").setLongAsync(0, -1L);
                first.getBitSet("sharedCheck").getLongAsync(0);
                RBatch second = client.createBatch(BatchOptions.defaults()
                        .executionMode(BatchOptions.ExecutionMode.REDIS_WRITE_ATOMIC));
                second.getBitSet("sharedCheck").setLongAsync(0, -1L);
                second.getBitSet("sharedCheck").getLongAsync(0);
                first.execute();
                second.execute();

                // one check and two getters
                assertThat(node.execInContainer("redis-cli", "INFO", "commandstats").getStdout())
                        .contains("cmdstat_bitfield_ro:calls=3,");
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testQueuedBatchChecksBitFieldROOnce() throws Exception {
        try (GenericContainer<?> node = createContainer()) {
            node.start();
            node.execInContainer("redis-cli", "RPUSH", "notBits", "a");

            // slave read mode enables BITFIELD_RO for reads, without replicas they are served by the master
            Config config = new Config();
            config.useReplicatedServers()
                    .addNodeAddress("redis://" + node.getHost() + ":" + node.getFirstMappedPort())
                    .setReadMode(ReadMode.SLAVE)
                    .setRetryAttempts(0);
            RedissonClient client = Redisson.create(config);
            try {
                // BITFIELD_RO fails for a list, so its availability stays unknown.
                // The second getter doesn't check it again
                RBatch batch = client.createBatch(BatchOptions.defaults()
                        .executionMode(BatchOptions.ExecutionMode.REDIS_READ_ATOMIC));
                batch.getBitSet("notBits").getLongAsync(0);
                batch.getBitSet("notBits").getLongAsync(0);
                assertThatThrownBy(batch::execute).isInstanceOf(RedisException.class);

                assertThat(node.execInContainer("redis-cli", "INFO", "commandstats").getStdout())
                        .contains("cmdstat_bitfield_ro:calls=1,");
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testQueuedBatchChecksBitFieldROAgainAfterFailedCheck() throws Exception {
        try (GenericContainer<?> node = createContainer()) {
            node.start();
            node.execInContainer("redis-cli", "RPUSH", "notBits", "a");

            // slave read mode enables BITFIELD_RO for reads, without replicas they are served by the master
            Config config = new Config();
            config.useReplicatedServers()
                    .addNodeAddress("redis://" + node.getHost() + ":" + node.getFirstMappedPort())
                    .setReadMode(ReadMode.SLAVE)
                    .setRetryAttempts(0);
            RedissonClient client = Redisson.create(config);
            try {
                // the batch holds a connection, so BITFIELD_RO is checked over a connection of its own.
                // The check fails for a list and the availability stays unknown
                RBatch failed = client.createBatch(BatchOptions.defaults()
                        .executionMode(BatchOptions.ExecutionMode.REDIS_WRITE_ATOMIC));
                failed.getBucket("checkedAgainBucket").setAsync(1);
                failed.getBitSet("notBits").getLongAsync(0);
                assertThatThrownBy(failed::execute).isInstanceOf(RedisException.class);

                // the next batch checks it again
                RBatch batch = client.createBatch(BatchOptions.defaults()
                        .executionMode(BatchOptions.ExecutionMode.REDIS_WRITE_ATOMIC));
                batch.getBitSet("checkedAgain").setLongAsync(0, -1L);
                RFuture<Long> number = batch.getBitSet("checkedAgain").getLongAsync(0);
                batch.execute();
                assertThat(number.toCompletableFuture().join()).isEqualTo(-1L);

                // two checks and the getter
                assertThat(node.execInContainer("redis-cli", "INFO", "commandstats").getStdout())
                        .contains("cmdstat_bitfield_ro:calls=3,");
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testBitFieldROFallbackInQueuedBatch() throws Exception {
        try (GenericContainer<?> node = createContainer("--rename-command", "BITFIELD_RO", "BITFIELD_RO_DISABLED")) {
            node.start();

            // slave read mode enables BITFIELD_RO for reads, without replicas they are served by the master
            Config config = new Config();
            config.useReplicatedServers()
                    .addNodeAddress("redis://" + node.getHost() + ":" + node.getFirstMappedPort())
                    .setReadMode(ReadMode.SLAVE)
                    .setRetryAttempts(0);
            RedissonClient client = Redisson.create(config);
            try {
                client.getBitSet("queuedFallback").setLong(0, -1L);
                long errors = errorReplies(node);

                // BITFIELD_RO is checked before the first bit field read of a queued batch.
                // bitField() is sent as BITFIELD once BITFIELD_RO is known to be unavailable
                BatchOptions.ExecutionMode[] modes = {
                        BatchOptions.ExecutionMode.REDIS_READ_ATOMIC, BatchOptions.ExecutionMode.REDIS_WRITE_ATOMIC};
                for (BatchOptions.ExecutionMode mode : modes) {
                    RBatch batch = client.createBatch(BatchOptions.defaults().executionMode(mode));
                    RFuture<List<Long>> fields = batch.getBitSet("queuedFallback")
                            .bitFieldAsync(BitFieldArgs.create().getUnsigned(8, BitOffset.bit(0)));
                    RFuture<Long> number = batch.getBitSet("queuedFallback").getLongAsync(0);
                    batch.execute();

                    assertThat(fields.toCompletableFuture().join()).containsExactly(255L);
                    assertThat(number.toCompletableFuture().join()).isEqualTo(-1L);
                    assertThat(errorReplies(node) - errors).isEqualTo(1);
                }
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testBitFieldROFallbackInQueuedBatchHoldingConnection() throws Exception {
        try (GenericContainer<?> node = createContainer("--rename-command", "BITFIELD_RO", "BITFIELD_RO_DISABLED")) {
            node.start();

            // slave read mode enables BITFIELD_RO for reads, without replicas they are served by the master
            Config config = new Config();
            config.useReplicatedServers()
                    .addNodeAddress("redis://" + node.getHost() + ":" + node.getFirstMappedPort())
                    .setReadMode(ReadMode.SLAVE)
                    .setRetryAttempts(0)
                    .setMasterConnectionMinimumIdleSize(1)
                    .setMasterConnectionPoolSize(1);
            RedissonClient client = Redisson.create(config);
            try {
                long errors = errorReplies(node);

                // the batch holds the only connection of the pool, so BITFIELD_RO is checked over a connection of its own.
                // bitField() is sent as BITFIELD once BITFIELD_RO is known to be unavailable
                RBatch batch = client.createBatch(BatchOptions.defaults()
                        .executionMode(BatchOptions.ExecutionMode.REDIS_WRITE_ATOMIC));
                batch.getBitSet("heldFallback").setLongAsync(0, -1L);
                RFuture<List<Long>> fields = batch.getBitSet("heldFallback")
                        .bitFieldAsync(BitFieldArgs.create().getUnsigned(8, BitOffset.bit(0)));
                batch.execute();

                assertThat(fields.toCompletableFuture().join()).containsExactly(255L);
                assertThat(errorReplies(node) - errors).isEqualTo(1);
            } finally {
                client.shutdown();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = ReadMode.class, names = {"SLAVE", "MASTER_SLAVE"})
    public void testQueuedBitFieldReadsWithoutWritePermission(ReadMode readMode) throws Exception {
        try (GenericContainer<?> node = createContainer()) {
            node.start();
            node.execInContainer("redis-cli", "BITFIELD", "readerReads", "SET", "i64", "0", "-1");
            node.execInContainer("redis-cli", "ACL", "SETUSER", "reader", "on", ">secret", "~*",
                    "+@all", "-@write");

            // these read modes enable BITFIELD_RO for reads, without replicas they are served by the master
            Config config = new Config();
            config.setUsername("reader").setPassword("secret");
            config.useReplicatedServers()
                    .addNodeAddress("redis://" + node.getHost() + ":" + node.getFirstMappedPort())
                    .setReadMode(readMode)
                    .setRetryAttempts(0);
            RedissonClient client = Redisson.create(config);
            try {
                // BITFIELD is denied to the user, so bit field reads have to be sent as BITFIELD_RO to the master too.
                // BITFIELD_RO is checked before the first getter of a queued batch
                BatchOptions.ExecutionMode[] modes = {
                        BatchOptions.ExecutionMode.REDIS_WRITE_ATOMIC, BatchOptions.ExecutionMode.REDIS_READ_ATOMIC};
                for (BatchOptions.ExecutionMode mode : modes) {
                    RBatch batch = client.createBatch(BatchOptions.defaults().executionMode(mode));
                    RFuture<Long> number = batch.getBitSet("readerReads").getLongAsync(0);
                    RFuture<List<Long>> fields = batch.getBitSet("readerReads")
                            .bitFieldAsync(BitFieldArgs.create().getUnsigned(8, BitOffset.bit(0)));
                    batch.execute();

                    assertThat(number.toCompletableFuture().join()).isEqualTo(-1L);
                    assertThat(fields.toCompletableFuture().join()).containsExactly(255L);
                }
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testBatchBitFieldReadsWithoutWritePermission() throws Exception {
        try (GenericContainer<?> node = createContainer()) {
            node.start();
            node.execInContainer("redis-cli", "BITFIELD", "readerBatch", "SET", "i64", "0", "-1");
            node.execInContainer("redis-cli", "ACL", "SETUSER", "reader", "on", ">secret", "~*", "&*",
                    "+@all", "-@write");

            // slave read mode enables BITFIELD_RO for reads, without replicas they are served by the master
            Config config = new Config();
            config.setUsername("reader").setPassword("secret");
            config.useReplicatedServers()
                    .addNodeAddress("redis://" + node.getHost() + ":" + node.getFirstMappedPort())
                    .setReadMode(ReadMode.SLAVE)
                    .setRetryAttempts(0);
            RedissonClient client = Redisson.create(config);
            try {
                BatchOptions.ExecutionMode[] modes = {
                        BatchOptions.ExecutionMode.IN_MEMORY, BatchOptions.ExecutionMode.IN_MEMORY_ATOMIC};
                for (BatchOptions.ExecutionMode mode : modes) {
                    // PUBLISH isn't a read command, so the batch is sent to the master.
                    // BITFIELD is denied to the user, so bit field reads have to be sent as BITFIELD_RO there too
                    RBatch batch = client.createBatch(BatchOptions.defaults().executionMode(mode));
                    batch.getTopic("readerTopic").publishAsync("message");
                    RFuture<Long> number = batch.getBitSet("readerBatch").getLongAsync(0);
                    RFuture<List<Long>> fields = batch.getBitSet("readerBatch")
                            .bitFieldAsync(BitFieldArgs.create().getUnsigned(8, BitOffset.bit(0)));
                    batch.execute();

                    assertThat(number.toCompletableFuture().join()).isEqualTo(-1L);
                    assertThat(fields.toCompletableFuture().join()).containsExactly(255L);
                }
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testBitFieldReadsOnWritePathInBatch() throws Exception {
        try (GenericContainer<?> node = createContainer()) {
            node.start();

            // slave read mode enables BITFIELD_RO for reads, without replicas they are served by the master
            Config config = new Config();
            config.useReplicatedServers()
                    .addNodeAddress("redis://" + node.getHost() + ":" + node.getFirstMappedPort())
                    .setReadMode(ReadMode.SLAVE)
                    .setRetryAttempts(0);
            RedissonClient client = Redisson.create(config);
            try {
                RBitSet bitSet = client.getBitSet("writePathReads");
                bitSet.setLong(0, -1L);
                // a read outside of a batch makes BITFIELD_RO known to be available.
                // From now on a batch sends BITFIELD reads as BITFIELD_RO
                assertThat(bitSet.getLong(0)).isEqualTo(-1L);

                // newer Spring Data modules send BITFIELD with GET subcommands as a write command.
                // A batch has to send it unchanged
                CommandAsyncExecutor executor = ((Redisson) client).getCommandExecutor();
                BatchOptions.ExecutionMode[] modes = {
                        BatchOptions.ExecutionMode.IN_MEMORY, BatchOptions.ExecutionMode.IN_MEMORY_ATOMIC,
                        BatchOptions.ExecutionMode.REDIS_WRITE_ATOMIC};
                for (BatchOptions.ExecutionMode mode : modes) {
                    CommandBatchService batch = executor.createCommandBatchService(
                            BatchOptions.defaults().executionMode(mode));
                    RFuture<List<Long>> fields = batch.writeAsync("writePathReads", LongCodec.INSTANCE,
                            RedisCommands.BITFIELD_LONG_LIST, "writePathReads", "GET", "u8", 0);
                    batch.execute();
                    assertThat(fields.toCompletableFuture().join()).containsExactly(255L);
                }

                String stats = node.execInContainer("redis-cli", "INFO", "commandstats").getStdout();
                // the write and three batches
                assertThat(stats).contains("cmdstat_bitfield:calls=4,");
                // the read outside of a batch
                assertThat(stats).contains("cmdstat_bitfield_ro:calls=1,");
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testCancelBitFieldReadWaitingForConnection() throws Exception {
        // slave read mode enables BITFIELD_RO for reads, without replicas they wait for the only master connection
        Config config = new Config();
        config.useReplicatedServers()
                .addNodeAddress(redisson.getConfig().useSingleServer().getAddress())
                .setReadMode(ReadMode.SLAVE)
                .setMasterConnectionMinimumIdleSize(1)
                .setMasterConnectionPoolSize(1);
        RedissonClient client = Redisson.create(config);
        try {
            RedisNode node = client.getRedisNodes(RedisNodes.MASTER_SLAVE).getMaster();
            String before = node.info(RedisNode.InfoSection.COMMANDSTATS).get("cmdstat_bitfield_ro");
            RFuture<String> blocking = client.<String>getBlockingQueue("holdConnection").takeAsync();

            RFuture<Byte> read = client.getBitSet("bits").getByteAsync(0);
            assertThat(read.cancel(false)).isTrue();
            redisson.getBlockingQueue("holdConnection").add("release");
            blocking.toCompletableFuture().get(5, TimeUnit.SECONDS);

            assertThat(node.info(RedisNode.InfoSection.COMMANDSTATS).get("cmdstat_bitfield_ro"))
                    .isEqualTo(before);
        } finally {
            client.shutdown();
        }
    }

    @Test
    public void testUnsigned() {
        RBitSet bs = redisson.getBitSet("testUnsigned");
        assertThat(bs.setUnsigned(8, 1, 120)).isZero();
        assertThat(bs.incrementAndGetUnsigned(8, 1, 1)).isEqualTo(121);
        assertThat(bs.getUnsigned(8, 1)).isEqualTo(121);
    }

    @Test
    public void testSigned() {
        RBitSet bs = redisson.getBitSet("testSigned");
        assertThat(bs.setSigned(8, 1, -120)).isZero();
        assertThat(bs.incrementAndGetSigned(8, 1, 1)).isEqualTo(-119);
        assertThat(bs.getSigned(8, 1)).isEqualTo(-119);
    }

    @Test
    public void testBitFieldMultipleOperations() {
        RBitSet bs = redisson.getBitSet("testBitFieldMultipleOperations");

        List<Long> result = bs.bitField(BitFieldArgs.create()
                .incrementUnsignedBy(32, BitOffset.bit(32), 1)
                .incrementUnsignedBy(32, BitOffset.bit(64), 1)
                .getUnsigned(32, BitOffset.bit(32)));
        assertThat(result).containsExactly(1L, 1L, 1L);

        result = bs.bitField(BitFieldArgs.create()
                .incrementSignedBy(8, BitOffset.bit(0), -1)
                .incrementUnsignedBy(8, BitOffset.bit(8), 2));
        assertThat(result).containsExactly(-1L, 2L);
    }

    @Test
    public void testBitFieldIndexedOffsets() {
        RBitSet bs = redisson.getBitSet("testBitFieldIndexedOffsets");

        List<Long> result = bs.bitField(BitFieldArgs.create()
                .setSigned(8, BitOffset.index(0), 100)
                .setSigned(8, BitOffset.index(1), 200)
                .getUnsigned(8, BitOffset.bit(0))
                .getUnsigned(8, BitOffset.bit(8)));
        assertThat(result).containsExactly(0L, 0L, 100L, 200L);
    }

    @Test
    public void testBitFieldOverflowFail() {
        RBitSet bs = redisson.getBitSet("testBitFieldOverflowFail");

        List<Long> result = bs.bitField(BitFieldArgs.create()
                .setUnsigned(2, BitOffset.bit(102), 3)
                                                    .overflow(BitFieldOverflow.FAIL)
                .incrementUnsignedBy(2, BitOffset.bit(102), 1));
        assertThat(result).containsExactly(0L, null);
    }

    @Test
    public void testBitFieldReadOnly() {
        testInCluster(rc -> {
            Config c = rc.getConfig();
            c.useClusterServers().setReadMode(ReadMode.SLAVE);
            RedissonClient redissonClient = Redisson.create(c);

            RBitSet bs = redissonClient.getBitSet("testBitFieldReadOnly");
            List<Long> set = bs.bitField(BitFieldArgs.create()
                    .setSigned(8, BitOffset.index(0), 100)
                    .setSigned(8, BitOffset.index(1), 200));
            assertThat(set).containsExactly(0L, 0L);

            Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                List<Long> result = bs.bitField(BitFieldArgs.create()
                        .getUnsigned(8, BitOffset.bit(0))
                        .getUnsigned(8, BitOffset.bit(8)));
                assertThat(result).containsExactly(100L, 200L);
            });

            redissonClient.shutdown();
        });
    }

    @Test
    public void testIncrement() {
        RBitSet bs2 = redisson.getBitSet("testbitset1");
        assertThat(bs2.setByte(2, (byte)12)).isZero();
        assertThat(bs2.getByte(2)).isEqualTo((byte)12);

        assertThat(bs2.incrementAndGetByte(2, (byte)12)).isEqualTo((byte) 24);
        assertThat(bs2.getByte(2)).isEqualTo((byte)24);
    }

    @Test
    public void testSetGetNumber() {
        RBitSet bs = redisson.getBitSet("testbitset");
        assertThat(bs.setLong(2, 12L)).isZero();
        assertThat(bs.getLong(2)).isEqualTo(12);

        RBitSet bs2 = redisson.getBitSet("testbitset1");
        assertThat(bs2.setByte(2, (byte)12)).isZero();
        assertThat(bs2.getByte(2)).isEqualTo((byte)12);

        RBitSet bs3 = redisson.getBitSet("testbitset2");
        assertThat(bs3.setShort(2, (short)2312)).isZero();
        assertThat(bs3.getShort(2)).isEqualTo((short)2312);

        RBitSet bs4 = redisson.getBitSet("testbitset3");
        assertThat(bs4.setInteger(2, 323241)).isZero();
        assertThat(bs4.getInteger(2)).isEqualTo(323241);
    }

    @Test
    public void testIndexRange() {
        RBitSet bs = redisson.getBitSet("testbitset");
        long topIndex = Integer.MAX_VALUE*2L;
        assertThat(bs.get(topIndex)).isFalse();
        bs.set(topIndex);
        assertThat(bs.get(topIndex)).isTrue();
    }

    @Test
    public void testLength() {
        RBitSet bs = redisson.getBitSet("testbitset");
        bs.set(0, 5);
        bs.clear(0, 1);
        assertThat(bs.length()).isEqualTo(5);

        bs.clear();
        bs.set(28);
        bs.set(31);
        assertThat(bs.length()).isEqualTo(32);

        bs.clear();
        bs.set(3);
        bs.set(7);
        assertThat(bs.length()).isEqualTo(8);

        bs.clear();
        bs.set(3);
        bs.set(120);
        bs.set(121);
        assertThat(bs.length()).isEqualTo(122);

        bs.clear();
        bs.set(0);
        assertThat(bs.length()).isEqualTo(1);
        
        // no exception happened, but return is unexpected.
        bs.clear();
        bs.set(0, 2);
        bs.set(9);
        bs.clear(9, 10);
        assertThat(bs.length()).isEqualTo(2);
        
        // cause exception
        bs.clear();
        bs.set(7);
        bs.set(9);
        bs.clear(9, 10);
        assertThat(bs.length()).isEqualTo(8);
    }

    @Test
    public void testClear() {
        RBitSet bs = redisson.getBitSet("testbitset");
        bs.set(0, 8);
        bs.clear(0, 3);
        assertThat(bs.toString()).isEqualTo("{3, 4, 5, 6, 7}");
    }

    @Test
    public void testNot() {
        RBitSet bs = redisson.getBitSet("testbitset");
        bs.set(3);
        bs.set(5);
        assertThat(bs.not()).isEqualTo(1);
        assertThat(bs.toString()).isEqualTo("{0, 1, 2, 4, 6, 7}");
    }

    @Test
    public void testSet() {
        RBitSet bs = redisson.getBitSet("testbitset");
        assertThat(bs.set(3)).isFalse();
        assertThat(bs.set(5)).isFalse();
        assertThat(bs.set(5)).isTrue();
        assertThat(bs.toString()).isEqualTo("{3, 5}");

        BitSet bs1 = new BitSet();
        bs1.set(1);
        bs1.set(10);
        bs.set(bs1);

        bs = redisson.getBitSet("testbitset");
        assertThat(bs.toString()).isEqualTo("{1, 10}");

        RBitSet bs2 = redisson.getBitSet("testbitset2");
        bs2.set(new long[]{1L,3L,5L,7L}, true);
        bs2 = redisson.getBitSet("testbitset2");
        assertThat(bs2.toString()).isEqualTo("{1, 3, 5, 7}");

        bs2.set(new long[]{3L,5L}, false);
        bs2 = redisson.getBitSet("testbitset2");
        assertThat(bs2.toString()).isEqualTo("{1, 7}");
    }

    @Test
    public void testSetGet() {
        RBitSet bitset = redisson.getBitSet("testbitset");
        assertThat(bitset.cardinality()).isZero();
        assertThat(bitset.size()).isZero();

        assertThat(bitset.set(10, true)).isFalse();
        assertThat(bitset.set(31, true)).isFalse();
        assertThat(bitset.get(0)).isFalse();
        assertThat(bitset.get(31)).isTrue();
        assertThat(bitset.get(10)).isTrue();
        assertThat(bitset.cardinality()).isEqualTo(2);
        assertThat(bitset.size()).isEqualTo(32);
    }

    @Test
    public void testSetRange() {
        RBitSet bs = redisson.getBitSet("testbitset");
        bs.set(3, 10);
        assertThat(bs.cardinality()).isEqualTo(7);
        assertThat(bs.size()).isEqualTo(16);
    }

    @Test
    public void testAsBitSet() {
        RBitSet bs = redisson.getBitSet("testbitset");
        bs.set(3, true);
        bs.set(41, true);
        assertThat(bs.size()).isEqualTo(48);

        BitSet bitset = bs.asBitSet();
        assertThat(bitset.get(3)).isTrue();
        assertThat(bitset.get(41)).isTrue();
        assertThat(bs.cardinality()).isEqualTo(2);
        
        RBitSet emptyBitSet = redisson.getBitSet("emptybitset");
        BitSet s = emptyBitSet.asBitSet();
        assertThat(s.cardinality()).isZero();
    }

    @Test
    public void testAnd() {
        RBitSet bs1 = redisson.getBitSet("testbitset1");
        bs1.set(3, 5);
        assertThat(bs1.cardinality()).isEqualTo(2);
        assertThat(bs1.size()).isEqualTo(8);

        RBitSet bs2 = redisson.getBitSet("testbitset2");
        bs2.set(4);
        bs2.set(10);
        assertThat(bs1.and(bs2.getName())).isEqualTo(2);
        assertThat(bs1.get(3)).isFalse();
        assertThat(bs1.get(4)).isTrue();
        assertThat(bs1.get(5)).isFalse();
        assertThat(bs2.get(10)).isTrue();

        assertThat(bs1.cardinality()).isEqualTo(1);
        assertThat(bs1.size()).isEqualTo(16);
    }

    @Test
    public void testGetWithIndexes() {
        RBitSet bitset = redisson.getBitSet("testbitset");
        
        bitset.set(4, 10);
        boolean[] result = bitset.get(2, 4, 7, 8);
        assertThat(result[0]).isFalse();
        assertThat(result[1]).isTrue();
        assertThat(result[2]).isTrue();
        assertThat(result[3]).isTrue();
    }

    @Test
    public void testAndOr() {
        RBitSet bs1 = redisson.getBitSet("testbitset1");
        bs1.set(3, 5);
        assertThat(bs1.cardinality()).isEqualTo(2);
        assertThat(bs1.size()).isEqualTo(8);

        RBitSet bs2 = redisson.getBitSet("testbitset2");
        bs2.set(4);
        bs2.set(10);
        assertThat(bs1.andOr(bs2.getName())).isEqualTo(2);
        assertThat(bs1.get(3)).isFalse();
        assertThat(bs1.get(4)).isTrue();
        assertThat(bs1.get(5)).isFalse();
        assertThat(bs2.get(10)).isTrue();

        assertThat(bs1.cardinality()).isEqualTo(1);
        assertThat(bs1.size()).isEqualTo(16);
    }

    @Test
    public void testDiff() {
        RBitSet bs1 = redisson.getBitSet("testbitset1");
        bs1.set(3, 5);
        assertThat(bs1.cardinality()).isEqualTo(2);
        assertThat(bs1.size()).isEqualTo(8);

        RBitSet bs2 = redisson.getBitSet("testbitset2");
        bs2.set(4);
        bs2.set(10);
        assertThat(bs1.diff(bs2.getName())).isEqualTo(2);
        assertThat(bs1.get(3)).isTrue();
        assertThat(bs1.get(4)).isFalse();
        assertThat(bs1.get(5)).isFalse();
        assertThat(bs2.get(10)).isTrue();

        assertThat(bs1.cardinality()).isEqualTo(1);
        assertThat(bs1.size()).isEqualTo(16);
    }

    @Test
    public void testGetIndexesByBytes() {
        RBitSet bs = redisson.getBitSet("testGetIndexesByBytes");
        bs.set(new long[] {3, 10, 17}, true);

        assertThat(bs.getIndexes(BitRangeArgs.bytes(0, -1))).containsExactly(3, 10, 17);
        assertThat(bs.getIndexes(BitRangeArgs.bytes(1, 1))).containsExactly(10);
        assertThat(bs.getIndexes(BitRangeArgs.bytes(-1, -1))).containsExactly(17);

        assertThat(bs.getIndexes(BitRangeArgs.bytes(2, 100))).containsExactly(17);
        assertThat(bs.getIndexes(BitRangeArgs.bytes(1, 0))).isEmpty();
        assertThat(bs.getIndexes(BitRangeArgs.bytes(3, 5))).isEmpty();

        RBitSet missing = redisson.getBitSet("testGetIndexesMissing");
        assertThat(missing.getIndexes(BitRangeArgs.bytes(0, -1))).isEmpty();
    }

    @Test
    public void testGetIndexesByBits() {
        RBitSet bs = redisson.getBitSet("testGetIndexesByBits");
        bs.set(new long[] {3, 10, 17}, true);

        assertThat(bs.getIndexes(BitRangeArgs.bits(4, 17))).containsExactly(10, 17);
        assertThat(bs.getIndexes(BitRangeArgs.bits(3, 3))).containsExactly(3);
        assertThat(bs.getIndexes(BitRangeArgs.bits(11, 16))).isEmpty();

        assertThat(bs.getIndexes(BitRangeArgs.bits(-8, -1))).containsExactly(17);

        assertThat(bs.getIndexes(BitRangeArgs.bits(1, 1))).isEmpty();
        assertThat(bs.getIndexes(BitRangeArgs.bytes(1, 1))).containsExactly(10);
    }

    @Test
    public void testGetIndexesZeros() {
        RBitSet bs = redisson.getBitSet("testGetIndexesZeros");
        bs.set(new long[] {3, 10, 17}, true);

        assertThat(bs.getIndexes(BitRangeArgs.bits(0, 7).zeros())).containsExactly(0, 1, 2, 4, 5, 6, 7);
        assertThat(bs.getIndexes(BitRangeArgs.bytes(2, 2).zeros())).containsExactly(16, 18, 19, 20, 21, 22, 23);


        long[] zeros = bs.getIndexes(BitRangeArgs.bytes(0, -1).zeros());
        assertThat(zeros).hasSize(21).doesNotContain(3, 10, 17);
        assertThat(zeros[zeros.length - 1]).isEqualTo(23);
        assertThat(bs.getIndexes(BitRangeArgs.bits(0, 1000).zeros())).hasSize(21);

        RBitSet missing = redisson.getBitSet("testGetIndexesZerosMissing");
        assertThat(missing.getIndexes(BitRangeArgs.bytes(0, -1).zeros())).isEmpty();
    }

    @Test
    public void testGetIndexesLimitByBits() {
        RBitSet bs = redisson.getBitSet("testGetIndexesLimitByBits");
        bs.set(new long[] {0, 1, 2, 9, 30}, true);

        assertThat(bs.getIndexes(BitRangeArgs.bits(0, -1).limit(2))).containsExactly(0, 1);
        assertThat(bs.getIndexes(BitRangeArgs.bits(0, -1).limit(0))).isEmpty();
        assertThat(bs.getIndexes(BitRangeArgs.bits(0, -1).limit(1).limit(3))).containsExactly(0, 1, 2);

        List<Long> all = new ArrayList<>();
        long start = 0;
        while (true) {
            long[] page = bs.getIndexes(BitRangeArgs.bits(start, -1).limit(2));
            assertThat(page.length).isLessThanOrEqualTo(2);
            for (long index : page) {
                all.add(index);
            }
            if (page.length < 2) {
                break;
            }
            start = page[page.length - 1] + 1;
        }
        assertThat(all).containsExactly(0L, 1L, 2L, 9L, 30L);
    }

    @Test
    public void testGetIndexesLimitByBytes() {
        RBitSet bs = redisson.getBitSet("testGetIndexesLimitByBytes");
        bs.set(new long[] {0, 1, 2, 9, 30}, true);

        assertThat(bs.getIndexes(BitRangeArgs.bytes(0, -1).limit(1))).containsExactly(0, 1, 2);
        assertThat(bs.getIndexes(BitRangeArgs.bytes(0, -1).limit(4))).containsExactly(0, 1, 2, 9);

        List<Long> all = new ArrayList<>();
        long startByte = 0;
        while (true) {
            long[] page = bs.getIndexes(BitRangeArgs.bytes(startByte, -1).limit(1));
            if (page.length == 0) {
                break;
            }
            for (long index : page) {
                all.add(index);
            }
            startByte = (page[page.length - 1] >> 3) + 1;
        }
        assertThat(all).containsExactly(0L, 1L, 2L, 9L, 30L);
    }

    @Test
    public void testGetIndexesFeedsSet() {
        RBitSet bs = redisson.getBitSet("testGetIndexesFeedsSet");
        bs.set(new long[] {5, 64, 100, 1000}, true);

        long[] indexes = bs.getIndexes(BitRangeArgs.bytes(0, -1));
        assertThat(bs.get(indexes)).containsOnly(true);
        bs.set(indexes, false);
        assertThat(bs.cardinality()).isZero();
        assertThat(bs.getIndexes(BitRangeArgs.bytes(0, -1))).isEmpty();
    }


}
