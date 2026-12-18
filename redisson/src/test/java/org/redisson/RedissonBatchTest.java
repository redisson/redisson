package org.redisson;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import net.bytebuddy.utility.RandomString;
import nl.altindag.log.LogCaptor;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.redisson.api.*;
import org.redisson.api.BatchOptions.ExecutionMode;
import org.redisson.api.geo.GeoPosition;
import org.redisson.api.geo.GeoSearchArgs;
import org.redisson.api.geo.GeoUnit;
import org.redisson.api.map.MapWriter;
import org.redisson.api.redisnode.RedisNodes;
import org.redisson.api.search.index.FieldIndex;
import org.redisson.api.search.index.IndexInfo;
import org.redisson.api.search.index.IndexOptions;
import org.redisson.api.search.index.IndexType;
import org.redisson.api.stream.AutoClaimResult;
import org.redisson.api.stream.PendingResult;
import org.redisson.api.stream.StreamAddArgs;
import org.redisson.api.stream.StreamCreateGroupArgs;
import org.redisson.api.stream.StreamMessageId;
import org.redisson.api.stream.StreamReadGroupArgs;
import org.redisson.client.*;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.handler.CommandDecoder;
import org.redisson.client.handler.CommandsQueue;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.client.protocol.RedisStrictCommand;
import org.redisson.client.protocol.Time;
import org.redisson.cluster.ClusterNodeInfo;
import org.redisson.codec.JsonJacksonCodec;
import org.redisson.command.BatchPromise;
import org.redisson.config.Config;
import org.redisson.config.Protocol;
import org.redisson.config.SubscriptionMode;
import org.redisson.connection.MasterSlaveEntry;
import org.testcontainers.containers.ContainerState;
import org.testcontainers.containers.GenericContainer;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;
import static org.awaitility.Awaitility.await;

public class RedissonBatchTest extends RedisDockerTest {

    @ParameterizedTest
    @EnumSource(ExecutionMode.class)
    public void testTime(ExecutionMode executionMode) {
        redisson.getAtomicLong("counter").set(42);
        redisson.getBucket("name").set("value");
        Time before = redisson.getRedisNodes(RedisNodes.SINGLE).getInstance().time();

        RBatch batch = redisson.createBatch(BatchOptions.defaults().executionMode(executionMode));
        RFuture<Long> counter = batch.getAtomicLong("counter").getAsync();
        RFuture<Time> time = batch.getKeys().timeAsync();
        RFuture<String> value = batch.<String>getBucket("name").getAsync();

        assertThat(time.toCompletableFuture()).isNotDone();
        BatchResult<?> result = batch.execute();
        Time actual = time.toCompletableFuture().join();
        Time after = redisson.getRedisNodes(RedisNodes.SINGLE).getInstance().time();

        assertThat(actual.getMicroseconds()).isBetween(0, 999999);
        assertThat(TimeUnit.SECONDS.toMicros(actual.getSeconds()) + actual.getMicroseconds())
                .isBetween(TimeUnit.SECONDS.toMicros(before.getSeconds()) + before.getMicroseconds(),
                        TimeUnit.SECONDS.toMicros(after.getSeconds()) + after.getMicroseconds());
        assertThat(counter.toCompletableFuture().join()).isEqualTo(42);
        assertThat(value.toCompletableFuture().join()).isEqualTo("value");
        assertThat(result.getResponses().toArray()).containsExactly(42L, actual, "value");
    }

    @ParameterizedTest
    @EnumSource(ExecutionMode.class)
    public void testTimeInCluster(ExecutionMode executionMode) {
        testInCluster(client -> {
            RBatch batch = client.createBatch(BatchOptions.defaults().executionMode(executionMode));
            RFuture<Time> first = batch.getKeys().timeAsync();
            RFuture<Time> second = batch.getKeys().timeAsync();

            assertThat(first.toCompletableFuture()).isNotDone();
            assertThat(second.toCompletableFuture()).isNotDone();
            BatchResult<?> result = batch.execute();

            Time firstTime = first.toCompletableFuture().join();
            Time secondTime = second.toCompletableFuture().join();
            assertThat(firstTime.getSeconds()).isPositive();
            assertThat(firstTime.getMicroseconds()).isBetween(0, 999999);
            assertThat(secondTime.getSeconds()).isPositive();
            assertThat(secondTime.getMicroseconds()).isBetween(0, 999999);
            assertThat(result.getResponses().toArray()).containsExactly(firstTime, secondTime);
        });
    }

    @ParameterizedTest
    @EnumSource(ExecutionMode.class)
    public void testNestedReplies(ExecutionMode executionMode) {
        RStream<String, String> stream = redisson.getStream("stream", StringCodec.INSTANCE);
        stream.add(StreamAddArgs.entry("field", "value1"));
        stream.add(StreamAddArgs.entry("field", "value2"));
        stream.createGroup(StreamCreateGroupArgs.name("group").id(StreamMessageId.ALL));
        RGeo<String> geo = redisson.getGeo("geo", StringCodec.INSTANCE);
        geo.add(13.361389, 38.115556, "Palermo");
        GeoSearchArgs search = GeoSearchArgs.from(13.36, 38.11).radius(10, GeoUnit.KILOMETERS);
        redisson.getSearch().createIndex("index", IndexOptions.defaults().on(IndexType.HASH).prefix("doc:"),
                FieldIndex.text("title"));

        RBatch batch = redisson.createBatch(BatchOptions.defaults().executionMode(executionMode));
        RStreamAsync<String, String> batchStream = batch.getStream("stream", StringCodec.INSTANCE);
        RGeoAsync<String> batchGeo = batch.getGeo("geo", StringCodec.INSTANCE);
        RFuture<Map<StreamMessageId, Map<String, String>>> range = batchStream.rangeAsync(StreamMessageId.MIN, StreamMessageId.MAX);
        RFuture<Map<StreamMessageId, Map<String, String>>> read = batchStream.readGroupAsync("group", "consumer",
                StreamReadGroupArgs.neverDelivered());
        RFuture<AutoClaimResult<String, String>> claim = batchStream.autoClaimAsync("group", "other", 0,
                TimeUnit.MILLISECONDS, StreamMessageId.MIN, 10);
        RFuture<PendingResult> pending = batchStream.getPendingInfoAsync("group");
        RFuture<Map<String, GeoPosition>> position = batchGeo.posAsync("Palermo");
        RFuture<Map<String, GeoPosition>> found = batchGeo.searchWithPositionAsync(search);
        RFuture<IndexInfo> info = batch.getSearch().infoAsync("index");
        batch.execute();

        Map<StreamMessageId, Map<String, String>> entries = stream.range(StreamMessageId.MIN, StreamMessageId.MAX);
        assertThat(entries).hasSize(2);
        assertThat(range.toCompletableFuture().join()).isEqualTo(entries);
        assertThat(read.toCompletableFuture().join()).isEqualTo(entries);
        assertThat(claim.toCompletableFuture().join().getMessages()).isEqualTo(entries);
        assertThat(pending.toCompletableFuture().join().getConsumerNames()).containsExactly(entry("other", 2L));
        assertThat(position.toCompletableFuture().join()).isEqualTo(geo.pos("Palermo"));
        assertThat(found.toCompletableFuture().join()).isEqualTo(geo.searchWithPosition(search));
        assertThat(info.toCompletableFuture().join().getName()).isEqualTo("index");
    }

    @ParameterizedTest
    @EnumSource(ExecutionMode.class)
    public void testAutoClaimTwice(ExecutionMode executionMode) {
        RStream<String, String> stream = redisson.getStream("stream", StringCodec.INSTANCE);
        StreamMessageId id = stream.add(StreamAddArgs.entry("field", "value"));
        stream.createGroup(StreamCreateGroupArgs.name("group").id(StreamMessageId.ALL));
        stream.readGroup("group", "consumer", StreamReadGroupArgs.neverDelivered());

        RBatch batch = redisson.createBatch(BatchOptions.defaults().executionMode(executionMode));
        RStreamAsync<String, String> batchStream = batch.getStream("stream", StringCodec.INSTANCE);
        RFuture<AutoClaimResult<String, String>> first = batchStream.autoClaimAsync("group", "first", 0,
                TimeUnit.MILLISECONDS, StreamMessageId.MIN, 10);
        RFuture<AutoClaimResult<String, String>> second = batchStream.autoClaimAsync("group", "second", 0,
                TimeUnit.MILLISECONDS, StreamMessageId.MIN, 10);
        batch.execute();

        assertThat(first.toCompletableFuture().join().getMessages()).containsOnlyKeys(id);
        assertThat(second.toCompletableFuture().join().getMessages()).containsOnlyKeys(id);
        assertThat(stream.getPendingInfo("group").getConsumerNames()).containsExactly(entry("second", 1L));
    }

    public static Iterable<Object[]> data() {
        return Arrays.asList(new Object[][] {
            {BatchOptions.defaults().executionMode(ExecutionMode.IN_MEMORY)},
            {BatchOptions.defaults().executionMode(ExecutionMode.REDIS_WRITE_ATOMIC)}
            });
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testOrder(BatchOptions batchOptions) throws InterruptedException {
        Assumptions.assumeTrue(batchOptions.getExecutionMode() == ExecutionMode.REDIS_WRITE_ATOMIC);

        Config config = createConfig();
        config.useSingleServer()
                .setConnectionMinimumIdleSize(1)
                .setConnectionPoolSize(1);
        RedissonClient redisson = Redisson.create(config);

        ExecutorService executor = Executors.newFixedThreadPool(2);

        AtomicReference<Throwable> exceptionRef = new AtomicReference<>();

        final AtomicInteger counter = new AtomicInteger();
        for(int j=0;j<2;j++){
            int finalJ = j;
            executor.submit(() -> {
                try{
                    RBatch batch = redisson.createBatch(batchOptions);

                    batch.getScoredSortedSet(finalJ+"").removeAsync("aaa");
                    batch.getBucket(finalJ +"name").getAsync();

                    BatchResult<?> s = batch.execute();
                    assertThat(s.getResponses().size()).isGreaterThan(2);

                }catch (Exception e){
                    exceptionRef.set(e);
                }finally {
                    counter.incrementAndGet();
                }

            });
        }

        executor.shutdown();
        assertThat(executor.awaitTermination(1, TimeUnit.SECONDS)).isTrue();
        assertThat(exceptionRef.get()).doesNotThrowAnyException();
        assertThat(counter.get()).isEqualTo(2);

        redisson.shutdown();
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testMemoryAtomicInCluster(BatchOptions batchOptions) {
        Assumptions.assumeTrue(batchOptions.getExecutionMode() == ExecutionMode.IN_MEMORY);

        testInCluster(client -> {
            Config config = client.getConfig();
            config.useClusterServers()
                    .setTimeout(123000);
            RedissonClient redisson = Redisson.create(config);

            batchOptions
                    .sync(1, Duration.ofSeconds(1))
                    .executionMode(ExecutionMode.IN_MEMORY_ATOMIC);

            RBatch batch = redisson.createBatch(batchOptions);
            batch.getBucket("{a}Test1").setAsync("test1");
            batch.getBucket("{a}Test2").setAsync("test2");
            batch.getBucket("{b}Test3").setAsync("test3");

            BatchResult<?> result = batch.execute();
            assertThat(result.getSyncedSlaves()).isEqualTo(2);
            assertThat(result.getResponses().size()).isEqualTo(3);

            batchOptions
                    .skipResult()
                    .sync(0, Duration.ofSeconds(1));

            batch = redisson.createBatch(batchOptions);
            batch.getBucket("{a}Test1").getAsync();
            batch.getBucket("{a}Test2").getAsync();
            batch.getBucket("{b}Test3").getAsync();
            result = batch.execute();
            assertThat(result.getResponses().size()).isEqualTo(0);

            redisson.shutdown();
        });
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testSlotMigrationInCluster(BatchOptions batchOptions) {
        withNewCluster((nodes, redissonClient) -> {
            Config config = redissonClient.getConfig();
            config.useClusterServers()
                    .setScanInterval(1000)
                    .setSubscriptionMode(SubscriptionMode.MASTER);
            RedissonClient redisson = Redisson.create(config);

            RedisClientConfig cfg = new RedisClientConfig();
            cfg.setAddress(config.useClusterServers().getNodeAddresses().get(0));
            RedisClient c = RedisClient.create(cfg);
            RedisConnection cc = c.connect();
            List<ClusterNodeInfo> mastersList = cc.sync(RedisCommands.REDIS_CLUSTER_NODES);
            mastersList = mastersList.stream().filter(i -> i.containsFlag(ClusterNodeInfo.Flag.MASTER)).collect(Collectors.toList());
            c.shutdown();

            ClusterNodeInfo destination = mastersList.stream().filter(i -> i.getSlotRanges().stream().noneMatch(s -> s.hasSlot(10922))).findAny().get();
            ClusterNodeInfo source = mastersList.stream().filter(i -> i.getSlotRanges().stream().anyMatch(s -> s.hasSlot(10922))).findAny().get();

            RedisClientConfig sourceCfg = new RedisClientConfig();
            sourceCfg.setAddress(config.useClusterServers().getNatMapper().map(source.getAddress()));
            RedisClient sourceClient = RedisClient.create(sourceCfg);
            RedisConnection sourceConnection = sourceClient.connect();

            RedisClientConfig destinationCfg = new RedisClientConfig();
            destinationCfg.setAddress(config.useClusterServers().getNatMapper().map(destination.getAddress()));
            RedisClient destinationClient = RedisClient.create(destinationCfg);
            RedisConnection destinationConnection = destinationClient.connect();

            String lockName = "test{kaO}";

            RBatch batch = redisson.createBatch(batchOptions);
            List<RFuture<Boolean>> futures = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                RFuture<Boolean> f = batch.getMap(lockName).fastPutAsync("" + i, i);
                futures.add(f);
            }

            destinationConnection.sync(RedisCommands.CLUSTER_SETSLOT, source.getSlotRanges().iterator().next().getStartSlot(), "IMPORTING", source.getNodeId());
            sourceConnection.sync(RedisCommands.CLUSTER_SETSLOT, source.getSlotRanges().iterator().next().getStartSlot(), "MIGRATING", destination.getNodeId());

            List<String> keys = sourceConnection.sync(RedisCommands.CLUSTER_GETKEYSINSLOT, source.getSlotRanges().iterator().next().getStartSlot(), 100);
            List<Object> params = new ArrayList<Object>();
            params.add(destination.getAddress().getHost());
            params.add(destination.getAddress().getPort());
            params.add("");
            params.add(0);
            params.add(2000);
            params.add("KEYS");
            params.addAll(keys);
            sourceConnection.async(RedisCommands.MIGRATE, params.toArray());

            for (ClusterNodeInfo node : mastersList) {
                RedisClientConfig cc1 = new RedisClientConfig();
                cc1.setAddress(config.useClusterServers().getNatMapper().map(node.getAddress()));
                RedisClient ccc = RedisClient.create(cc1);
                RedisConnection connection = ccc.connect();
                connection.sync(RedisCommands.CLUSTER_SETSLOT, source.getSlotRanges().iterator().next().getStartSlot(), "NODE", destination.getNodeId());
                ccc.shutdownAsync();
            }

            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }

            batch.execute();

            futures.forEach(f -> {
                try {
                    f.toCompletableFuture().get(1, TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    org.junit.jupiter.api.Assertions.fail(e);
                } catch (Exception e) {
                    // skip
                }
            });

            sourceClient.shutdown();
            destinationClient.shutdown();
            redisson.shutdown();
        });
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testConnectionLeak(BatchOptions batchOptions) {
        Assumptions.assumeTrue(batchOptions.getExecutionMode() == ExecutionMode.IN_MEMORY);

        testInCluster(client -> {
            Config config = client.getConfig();
            config.useClusterServers()
                    .setConnectTimeout(500).setPingConnectionInterval(2000)
                    .setMasterConnectionMinimumIdleSize(1)
                    .setMasterConnectionPoolSize(1)
                    .setSlaveConnectionMinimumIdleSize(1)
                    .setSlaveConnectionPoolSize(1)
                    .setTimeout(100)
                    .setRetryAttempts(0)
                    .setRetryInterval(20);
            RedissonClient redisson = Redisson.create(config);

            ExecutorService executorService = Executors.newFixedThreadPool(5);
            AtomicInteger counter = new AtomicInteger(5*15);
            AtomicBoolean hasErrors = new AtomicBoolean();
            for (int i = 0; i < 5; i++) {
                executorService.submit(() -> {
                    for (int j = 0 ; j < 15; j++) {
                        executeBatch(redisson, batchOptions).whenComplete((r, e) -> {
                            if (e != null) {
                                hasErrors.set(true);
                            }
                            counter.decrementAndGet();
                        });
                    }
                });
            }

            await().atMost(14, TimeUnit.SECONDS).until(() -> {
                return counter.get() == 0;
            });
            Assertions.assertThat(hasErrors).isTrue();

            executeBatch(redisson, batchOptions).toCompletableFuture().join();
            redisson.shutdown();
        });
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testFailover(BatchOptions batchOptions) {
        Assumptions.assumeTrue(batchOptions.getExecutionMode() == ExecutionMode.IN_MEMORY);

        withNewCluster(data -> {
            RedissonClient redisson = data.redisson();

            int keysAmount = 100000;
            AtomicReference<String> status = new AtomicReference<>();
            Thread t = new Thread(() -> {
                BatchOptions options = BatchOptions.defaults();
                options.executionMode(batchOptions.getExecutionMode());
                options.retryAttempts(20);

                RBatch batch = redisson.createBatch(options);
                for (int i = 0; i < keysAmount; i++) {
                    String key = "" + i;
                    batch.getBucket(key).setAsync(key);
                }
                try {
                    batch.execute();
                    status.set("OK");
                } catch (RedisException e) {
                    status.set(e.getMessage());
                }
            });
            t.start();

            List<ContainerState> masters = getMasterNodes(data.nodes());
            stop(masters.get(0));

            await().atMost(60, TimeUnit.SECONDS)
                    .untilAsserted(() -> assertThat(status.get()).isEqualTo("OK"));
            assertThat(redisson.getKeys().count()).isEqualTo(keysAmount);

        });
    }

    @Test
    public void testBatchReadRandom() throws Exception {
        redisson.getMap("key1").put("1", "2");
        String randomKey = redisson.getKeys().randomKeyAsync().get();
        RBatch batch = redisson.createBatch();
        RFuture<String> keys = batch.getKeys().randomKeyAsync();
        batch.execute();
        String randomKeyInBatch = keys.get();
        assertThat(randomKeyInBatch).isNotBlank();
        assertThat(randomKeyInBatch).isEqualTo(randomKey);
    }

    @ParameterizedTest
    @EnumSource(value = ExecutionMode.class, names = {"IN_MEMORY", "IN_MEMORY_ATOMIC"})
    public void testBatchReadRandomAfterWrite(ExecutionMode executionMode) {
        String value = RandomString.make(512 * 1024);
        for (int i = 0; i < 20; i++) {
            redisson.getKeys().flushall();

            RBatch batch = redisson.createBatch(BatchOptions.defaults().executionMode(executionMode));
            batch.getBucket("key").setAsync(value);
            RFuture<String> randomKey = batch.getKeys().randomKeyAsync();
            batch.execute();

            assertThat(randomKey.toCompletableFuture().join()).isEqualTo("key");
        }
    }

    @ParameterizedTest
    @EnumSource(ExecutionMode.class)
    public void testBatchRandomKeyInCluster(ExecutionMode executionMode) {
        testInCluster(client -> {
            client.getKeys().flushall();
            client.getBucket("key").set("value");
            for (int i = 0; i < 10; i++) {
                RBatch batch = client.createBatch(BatchOptions.defaults().executionMode(executionMode));
                RFuture<String> randomKey = batch.getKeys().randomKeyAsync();
                BatchResult<?> result = batch.execute();

                String key = randomKey.toCompletableFuture().orTimeout(5, TimeUnit.SECONDS).join();
                assertThat(key).isIn("key", null);
                assertThat((List<Object>) result.getResponses()).containsExactly(key);
            }
        });
    }

    @ParameterizedTest
    @EnumSource(ExecutionMode.class)
    public void testBatchReadEntries(ExecutionMode executionMode) {
        redisson.getKeys().flushall();
        redisson.getBucket("key").set("value");

        RBatch batch = redisson.createBatch(BatchOptions.defaults().executionMode(executionMode));
        batch.getBucket("key").getAsync();
        batch.getKeys().randomKeyAsync();
        batch.getKeys().countAsync();
        BatchResult<?> result = batch.execute();

        assertThat((List<Object>) result.getResponses()).containsExactly("value", "key", 1L);
    }

    @ParameterizedTest
    @EnumSource(value = ExecutionMode.class, names = {"IN_MEMORY", "IN_MEMORY_ATOMIC", "REDIS_WRITE_ATOMIC"})
    public void testBatchWriteEntries(ExecutionMode executionMode) {
        redisson.getKeys().flushall();
        redisson.getBucket("before").set("1");

        RBatch batch = redisson.createBatch(BatchOptions.defaults().executionMode(executionMode));
        batch.getKeys().flushdbAsync();
        batch.getBucket("after").setAsync("2");
        batch.execute();

        assertThat(redisson.getKeys().getKeys()).containsExactly("after");
    }

	public RFuture<BatchResult<?>> executeBatch(RedissonClient client, BatchOptions batchOptions) {
		RBatch batch = client.createBatch(batchOptions);
		for (int i = 0; i < 100000; i++) {
			String key = "" + i;
			batch.getBucket(key).getAsync();
		}
		return batch.executeAsync();
	}

    @ParameterizedTest
    @MethodSource("data")
    public void testConvertor(BatchOptions batchOptions) throws InterruptedException, ExecutionException {
        RBatch batch = redisson.createBatch(batchOptions);

        RFuture<Double> f1 = batch.getScoredSortedSet("myZKey").addScoreAsync("abc", 1d);
        RFuture<Void> f2 = batch.getBucket("test").setAsync("1");
        batch.execute();
        assertThat(f1.get()).isEqualTo(1d);
        assertThat(f2.get()).isNull();

        RScoredSortedSet<String> set = redisson.getScoredSortedSet("myZKey");
        assertThat(set.getScore("abc")).isEqualTo(1d);
        RBucket<String> bucket = redisson.getBucket("test");
        assertThat(bucket.get()).isEqualTo("1");

        RBatch batch2 = redisson.createBatch(batchOptions);
        RFuture<Double> b2f1 = batch2.getScoredSortedSet("myZKey2").addScoreAsync("abc", 1d);
        RFuture<Double> b2f2 = batch2.getScoredSortedSet("myZKey2").addScoreAsync("abc", 1d);
        batch2.execute();

        assertThat(b2f1.get()).isEqualTo(1d);
        assertThat(b2f2.get()).isEqualTo(2d);
    }

    @ParameterizedTest
    @MethodSource("data")
    @Timeout(40)
    public void testPerformance(BatchOptions batchOptions) {
        RMap<String, String> map = redisson.getMap("map");
        Map<String, String> m = new HashMap<String, String>();
        for (int j = 0; j < 1000; j++) {
            m.put("" + j, "" + j);
        }
        map.putAll(m);

        for (int i = 0; i < 10000; i++) {
            RBatch rBatch = redisson.createBatch(batchOptions);
            RMapAsync<String, String> m1 = rBatch.getMap("map");
            m1.getAllAsync(m.keySet());
            try {
                rBatch.execute();
            } catch (Exception e) {
                e.printStackTrace();
            }
        }
    }

    @Test
    public void testSkipResult() throws InterruptedException, ExecutionException, TimeoutException {
        ExecutorService e = Executors.newFixedThreadPool(8);
        Queue<RFuture<?>> futures = new ConcurrentLinkedQueue<>();
        for (int i = 0; i < 8; i++) {
            e.submit(() -> {
                for (int j = 0; j < 3000; j++) {
                    try {
                        if (ThreadLocalRandom.current().nextBoolean()) {
                            RBatch b = redisson.createBatch(BatchOptions.defaults());
                            RBucketAsync<Object> bucket = b.getBucket(RandomString.make(10), new JsonJacksonCodec());
                            bucket.trySetAsync("test");
                            RFuture<BatchResult<?>> f = b.executeAsync();
                            futures.add(f);
                        } else {
                            RMap<Integer, Integer> map = redisson.getMap("test", new JsonJacksonCodec());
                            RFuture<Integer> f = map.addAndGetAsync(1, 2);
                            futures.add(f);
                        }
                    } catch (Exception ex) {
                        ex.printStackTrace();
                    }
                }
            });
        }
        e.shutdown();
        assertThat(e.awaitTermination(10, TimeUnit.SECONDS)).isTrue();

        for (RFuture<?> future : futures) {
            future.toCompletableFuture().get(1, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testConnectionLeakAfterError(BatchOptions batchOptions) {
        Config config = createConfig();
        config.useSingleServer()
                .setConnectionMinimumIdleSize(1).setConnectionPoolSize(1);

        RedissonClient redisson = Redisson.create(config);
        redisson.getBucket("test").set("test");

        for (int i = 0; i < 5; i++) {
            try {
                RBatch batch = redisson.createBatch(batchOptions);
                batch.getAtomicLong("test").incrementAndGetAsync();
                batch.execute();
            } catch (RedisTimeoutException e) {
                org.junit.jupiter.api.Assertions.fail(e);
            } catch (RedisException e) {
                // skip
            }
        }
    }

    @Test
    public void testConnectionLeakAfterError() throws InterruptedException {
        Config config = createConfig();
        config.useSingleServer()
                .setRetryInterval(100)
                .setTimeout(200)
                .setConnectionMinimumIdleSize(1).setConnectionPoolSize(1);

        RedissonClient redisson = Redisson.create(config);

        BatchOptions batchOptions = BatchOptions.defaults().executionMode(ExecutionMode.REDIS_WRITE_ATOMIC);
        RBatch batch1 = redisson.createBatch(batchOptions);
        for (int i = 0; i < 150000; i++) {
            batch1.getBucket("test").setAsync(123);
        }

        Assertions.assertThatThrownBy(() -> {
            batch1.execute();
        });

        // time to reconnect broken connection
        Thread.sleep(700);

        redisson.getBucket("test3").set(4);
        assertThat(redisson.getBucket("test3").get()).isEqualTo(4);

        RBatch batch = redisson.createBatch(batchOptions);
        batch.getBucket("test1").setAsync(1);
        batch.getBucket("test2").setAsync(2);
        batch.execute();

        assertThat(redisson.getBucket("test1").get()).isEqualTo(1);
        assertThat(redisson.getBucket("test2").get()).isEqualTo(2);

        redisson.shutdown();
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testBigRequestAtomic(BatchOptions batchOptions) {
        batchOptions
                    .executionMode(ExecutionMode.IN_MEMORY_ATOMIC)
                    .responseTimeout(15, TimeUnit.SECONDS)
                    .retryInterval(1, TimeUnit.SECONDS)
                    .retryAttempts(5);

        RBatch batch = redisson.createBatch(batchOptions);
        for (int i = 0; i < 100; i++) {
            batch.getBucket("" + i).setAsync(i);
            batch.getBucket("" + i).getAsync();
        }

        BatchResult<?> s = batch.execute();
        assertThat(s.getResponses().size()).isEqualTo(200);
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testSyncSlavesWait(BatchOptions batchOptions) {
        Config config = createConfig();
        config.useSingleServer()
                .setConnectionMinimumIdleSize(1)
                .setConnectionPoolSize(1);

        RedissonClient redisson = Redisson.create(config);

        try {
                    batchOptions
                    .skipResult()
                    .sync(2, Duration.ofSeconds(1));
            RBatch batch = redisson.createBatch(batchOptions);
            RBucketAsync<Integer> bucket = batch.getBucket("1");
            bucket.setAsync(1);
            batch.execute();
            String[] t = redisson.getKeys().getKeysStreamByPattern("*").toArray(String[]::new);
        } catch (Exception ex) {
            ex.printStackTrace();
        } finally {
            redisson.shutdown();
        }
    }

    @ParameterizedTest
    @CsvSource({"IN_MEMORY, false", "IN_MEMORY, true", "IN_MEMORY_ATOMIC, false", "IN_MEMORY_ATOMIC, true"})
    public void testSyncAOFDisabledRunsCommandsOnce(ExecutionMode mode, boolean skipResult) {
        // The container runs without AOF: WAITAOF fails after Redis has run the commands of the batch.
        BatchOptions options = BatchOptions.defaults()
                .executionMode(mode)
                .syncAOF(1, 1, Duration.ofSeconds(1));
        if (skipResult) {
            options.skipResult();
        }

        RBatch batch = redisson.createBatch(options);
        batch.getAtomicLong("counter").incrementAndGetAsync();

        assertThatThrownBy(batch::execute)
                .isInstanceOf(RedisWaitException.class)
                .hasMessageContaining("appendonly is disabled");
        assertThat(redisson.getAtomicLong("counter").get()).isEqualTo(1);
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testSyncSlavesAOF(BatchOptions batchOptions) {
        testInCluster(r -> {
            Config c = r.getConfig();
            c.useClusterServers()
                    .setTimeout(30000);

            RedissonClient redisson = Redisson.create(c);
            batchOptions
                    .syncAOF(1, 1, Duration.ofSeconds(1));

            RBatch batch = redisson.createBatch(batchOptions);
            for (int i = 0; i < 20; i++) {
                RMapAsync<String, String> map = batch.getMap("test");
                map.putAsync("" + i, "" + i);
            }

            BatchResult<?> result = batch.execute();
            assertThat(result.getResponses()).hasSize(20);

            redisson.shutdown();
        });
    }

    @ParameterizedTest
    @MethodSource("data")
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    public void testSyncSlaves(BatchOptions batchOptions) {
        testInCluster(client -> {
            Config config = client.getConfig();
            config.useClusterServers()
                    .setTimeout(1000000)
                    .setRetryInterval(1000000);
            RedissonClient redisson = Redisson.create(config);

            batchOptions
                    .sync(1, Duration.ofSeconds(1));

            RBatch batch = redisson.createBatch(batchOptions);
            for (int i = 0; i < 100; i++) {
                RMapAsync<String, String> map = batch.getMap("test");
                map.putAsync("" + i, "" + i);
            }

            BatchResult<?> result = batch.execute();
            assertThat(result.getResponses()).hasSize(100);
            assertThat(result.getSyncedSlaves()).isEqualTo(1);

            redisson.shutdown();
        });
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testWriteTimeout(BatchOptions batchOptions) {
        Config config = createConfig();
        config.useSingleServer().setRetryInterval(700).setTimeout(1500);
        RedissonClient redisson = Redisson.create(config);

        RBatch batch = redisson.createBatch(batchOptions);
        RMapCacheAsync<String, String> map = batch.getMapCache("test");
        int total = 10000;
        for (int i = 0; i < total; i++) {
            RFuture<String> f = map.putAsync("" + i, "" + i, 5, TimeUnit.MINUTES);
            if (batchOptions.getExecutionMode() == ExecutionMode.REDIS_WRITE_ATOMIC) {
                ((BatchPromise)f.toCompletableFuture()).getSentPromise().join();
            }
        }

        long s = System.currentTimeMillis();
        batch.execute();
        long executionTime = System.currentTimeMillis() - s;
        if (batchOptions.getExecutionMode() == ExecutionMode.IN_MEMORY) {
            assertThat(executionTime).isLessThan(1200);
        } else {
            assertThat(executionTime).isLessThan(300);
        }
        assertThat(redisson.getMapCache("test").size()).isEqualTo(total);
        redisson.shutdown();
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testSkipResult(BatchOptions batchOptions) {
        batchOptions.skipResult();

        RBatch batch = redisson.createBatch(batchOptions);
        batch.getBucket("A1").setAsync("001");
        batch.getBucket("A2").setAsync("001");
        batch.getBucket("A3").setAsync("001");
        batch.getKeys().deleteAsync("A1");
        batch.getKeys().deleteAsync("A2");
        batch.execute();

        assertThat(redisson.getBucket("A1").isExists()).isFalse();
        assertThat(redisson.getBucket("A3").isExists()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"IN_MEMORY, false", "IN_MEMORY_ATOMIC, false", "REDIS_WRITE_ATOMIC, false",
            "IN_MEMORY, true", "IN_MEMORY_ATOMIC, true", "REDIS_WRITE_ATOMIC, true"})
    @Timeout(20)
    public void testSkipResultWhenClientReplyIsRejected(ExecutionMode executionMode, boolean renamed) throws Exception {
        String[] params = renamed ? new String[]{"--rename-command", "CLIENT", "HIDDENCLIENT"} : new String[0];
        try (GenericContainer<?> container = createContainer(params)) {
            container.start();
            Config config = createConfig(container);
            config.useSingleServer().setConnectionMinimumIdleSize(1).setConnectionPoolSize(1)
                    .setPingConnectionInterval(0).setTimeout(2000).setRetryAttempts(0);
            if (!renamed) {
                assertThat(container.execInContainer("redis-cli", "ACL", "SETUSER", "limited", "on", ">password",
                        "~*", "+@all", "-client|reply").getStdout()).contains("OK");
                config.useSingleServer().setUsername("limited").setPassword("password");
            }
            RedissonClient client = Redisson.create(config);
            try (LogCaptor logs = LogCaptor.forClass(CommandDecoder.class)) {
                client.getAtomicLong("rejected:counter").set(42);
                int batches = !renamed && executionMode == ExecutionMode.IN_MEMORY ? 2000 : 1;
                for (int i = 0; i < batches; i++) {
                    RBatch batch = client.createBatch(BatchOptions.defaults().executionMode(executionMode)
                            .skipResult().retryAttempts(0).responseTimeout(2, TimeUnit.SECONDS));
                    batch.getBucket("rejected:key", StringCodec.INSTANCE).setAsync("value");
                    batch.getAtomicLong("rejected:writes").incrementAndGetAsync();
                    if (executionMode == ExecutionMode.REDIS_WRITE_ATOMIC) {
                        assertThatThrownBy(() -> batch.executeAsync().toCompletableFuture().get(5, TimeUnit.SECONDS))
                                .hasCauseInstanceOf(RedisException.class).cause().hasMessageContaining("EXECABORT")
                                .rootCause().hasMessageContaining(renamed ? "unknown command" : "NOPERM")
                                .hasMessageContaining(renamed ? "CLIENT" : "client|reply");
                    } else {
                        BatchResult<?> result = batch.executeAsync().toCompletableFuture().get(5, TimeUnit.SECONDS);
                        assertThat(result.getResponses()).isEmpty();
                    }
                }

                // The single pooled connection must remain aligned for typed replies after the failure.
                assertThat(client.getAtomicLong("rejected:counter").get()).isEqualTo(42);
                assertThat(client.getBucket("rejected:key", StringCodec.INSTANCE).get())
                        .isEqualTo(executionMode == ExecutionMode.REDIS_WRITE_ATOMIC ? null : "value");
                assertThat(client.getAtomicLong("rejected:writes").get())
                        .isEqualTo(executionMode == ExecutionMode.REDIS_WRITE_ATOMIC ? 0 : batches);

                if (executionMode != ExecutionMode.REDIS_WRITE_ATOMIC) {
                    RBatch invalidBatch = client.createBatch(BatchOptions.defaults().executionMode(executionMode)
                            .skipResult().retryAttempts(0).responseTimeout(2, TimeUnit.SECONDS));
                    invalidBatch.getAtomicLong("rejected:key").incrementAndGetAsync();
                    invalidBatch.getAtomicLong("rejected:writes").incrementAndGetAsync();
                    assertThatThrownBy(() -> invalidBatch.executeAsync().toCompletableFuture().get(5, TimeUnit.SECONDS))
                            .hasRootCauseInstanceOf(RedisException.class).hasStackTraceContaining("not an integer");
                    assertThat(client.getAtomicLong("rejected:writes").get()).isEqualTo(batches + 1);
                    assertThat(client.getBucket("rejected:key", StringCodec.INSTANCE).get()).isEqualTo("value");
                }
                assertThat(logs.getWarnLogs()).satisfiesExactly(message -> assertThat(message)
                        .contains("CLIENT REPLY OFF", renamed ? "unknown command" : "NOPERM"));
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    @Timeout(20)
    public void testSkipResultWhenNodeBecomesReplicaBeforeExec() throws Exception {
        try (GenericContainer<?> container = createContainer()) {
            container.start();
            Config config = createConfig(container);
            config.useSingleServer().setConnectionMinimumIdleSize(1).setConnectionPoolSize(1)
                    .setPingConnectionInterval(0).setTimeout(2000).setRetryAttempts(0);
            RedissonClient client = Redisson.create(config);
            try {
                client.getAtomicLong("replica:counter").set(42);
                RBatch batch = client.createBatch(BatchOptions.defaults().executionMode(ExecutionMode.REDIS_WRITE_ATOMIC)
                        .skipResult().retryAttempts(0).responseTimeout(2, TimeUnit.SECONDS));
                RFuture<Void> write = batch.getBucket("replica:key", StringCodec.INSTANCE).setAsync("value");
                ((BatchPromise<?>) write.toCompletableFuture()).getSentPromise().get(5, TimeUnit.SECONDS);
                // Only this isolated test node changes role; the queued SET has not executed yet.
                assertThat(container.execInContainer("redis-cli", "REPLICAOF", "127.0.0.1", "1")
                        .getStdout()).contains("OK");
                assertThatThrownBy(() -> batch.executeAsync().toCompletableFuture().get(5, TimeUnit.SECONDS))
                        .hasRootCauseInstanceOf(RedisException.class).hasStackTraceContaining("READONLY");
                assertThat(client.getAtomicLong("replica:counter").get()).isEqualTo(42);
                assertThat(client.getBucket("replica:key", StringCodec.INSTANCE).get()).isNull();
            } finally {
                client.shutdown();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = ExecutionMode.class, names = {"IN_MEMORY", "IN_MEMORY_ATOMIC", "REDIS_WRITE_ATOMIC"})
    @Timeout(15)
    public void testSkipResultWithFragmentedReplies(ExecutionMode executionMode) throws Exception {
        AtomicBoolean fragmentReplies = new AtomicBoolean();
        AtomicInteger fragmentedBytes = new AtomicInteger();
        Config config = createConfig();
        config.useSingleServer()
                .setConnectionMinimumIdleSize(1)
                .setConnectionPoolSize(1)
                .setPingConnectionInterval(50)
                .setTimeout(2000)
                .setRetryAttempts(0);
        config.setNettyHook(new DefaultNettyHook() {
            @Override
            public void afterChannelInitialization(Channel channel) {
                if (channel.pipeline().get(CommandsQueue.class) == null) {
                    return;
                }
                channel.pipeline().addBefore(channel.pipeline().context(CommandDecoder.class).name(),
                        "fragment-batch-replies", new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                if (!fragmentReplies.get() || !(msg instanceof ByteBuf)) {
                                    ctx.fireChannelRead(msg);
                                    return;
                                }
                                ByteBuf replies = (ByteBuf) msg;
                                try {
                                    // Preserve Redis's actual bytes and order; TCP can split at any byte.
                                    while (replies.isReadable()) {
                                        fragmentedBytes.incrementAndGet();
                                        ctx.fireChannelRead(replies.readRetainedSlice(1));
                                    }
                                } finally {
                                    replies.release();
                                }
                            }
                        });
            }
        });
        RedissonClient client = Redisson.create(config);
        try {
            client.getAtomicLong("fragmented:counter").set(42);
            fragmentReplies.set(true);
            RBatch batch = client.createBatch(BatchOptions.defaults().executionMode(executionMode)
                    .skipResult().retryAttempts(0).responseTimeout(2, TimeUnit.SECONDS));
            batch.getBucket("fragmented:key", StringCodec.INSTANCE).setAsync("value");
            batch.executeAsync().toCompletableFuture().get(5, TimeUnit.SECONDS);

            assertThat(fragmentedBytes.get()).isPositive();
            assertThat(client.getBucket("fragmented:key", StringCodec.INSTANCE).get()).isEqualTo("value");
            assertThat(client.getAtomicLong("fragmented:counter").get()).isEqualTo(42);
        } finally {
            client.shutdown();
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    @Timeout(15)
    public void testPushMessageBetweenReplies(boolean skipResult, boolean fragmented) throws Exception {
        AtomicBoolean fragmentReplies = new AtomicBoolean();
        AtomicInteger fragmentedBytes = new AtomicInteger();
        Config config = createConfig();
        config.setProtocol(Protocol.RESP3);
        config.useSingleServer()
                .setConnectionMinimumIdleSize(1)
                .setConnectionPoolSize(1)
                .setRetryAttempts(0);
        config.setNettyHook(new DefaultNettyHook() {
            @Override
            public void afterChannelInitialization(Channel channel) {
                if (channel.pipeline().get(CommandsQueue.class) == null) {
                    return;
                }
                channel.pipeline().addBefore(channel.pipeline().context(CommandDecoder.class).name(),
                        "fragment-batch-replies", new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                if (!fragmentReplies.get() || !(msg instanceof ByteBuf)) {
                                    ctx.fireChannelRead(msg);
                                    return;
                                }
                                ByteBuf replies = (ByteBuf) msg;
                                try {
                                    while (replies.isReadable()) {
                                        fragmentedBytes.incrementAndGet();
                                        ctx.fireChannelRead(replies.readRetainedSlice(1));
                                    }
                                } finally {
                                    replies.release();
                                }
                            }
                        });
            }
        });
        String key = "push:" + skipResult + ":" + fragmented;
        RedissonClient client = Redisson.create(config);
        try {
            // the only command connection of the client tracks the key
            MasterSlaveEntry entry = ((Redisson) client).getCommandExecutor().getConnectionManager().getEntrySet().iterator().next();
            RedisConnection connection = entry.connectionWriteOp(RedisCommands.CLIENT_TRACKING).get(5, TimeUnit.SECONDS);
            connection.sync(RedisCommands.CLIENT_TRACKING, "ON");
            entry.releaseWrite(connection);
            client.getBucket(key, StringCodec.INSTANCE).get();

            fragmentReplies.set(fragmented);
            BatchOptions options = BatchOptions.defaults();
            if (skipResult) {
                options.skipResult();
            }
            // Redis invalidates the key right after it's set, also while replies are off:
            // the push message stands between the replies of the batch or before the reply which follows it
            RBatch batch = client.createBatch(options);
            batch.getBucket(key, StringCodec.INSTANCE).setAsync("1");
            batch.getBucket(key, StringCodec.INSTANCE).getAsync();
            batch.getAtomicLong(key + ":counter").incrementAndGetAsync();
            CompletableFuture<? extends BatchResult<?>> executed = batch.executeAsync().toCompletableFuture();
            // sent over the same connection before the replies of the batch are read
            RFuture<Long> counter = client.getAtomicLong(key + ":counter").incrementAndGetAsync();

            BatchResult<?> result = executed.get(5, TimeUnit.SECONDS);
            if (!skipResult) {
                assertThat((List<Object>) result.getResponses()).containsExactly(null, "1", 1L);
            }
            assertThat(counter.toCompletableFuture().get(5, TimeUnit.SECONDS)).isEqualTo(2);
            assertThat(client.getBucket(key, StringCodec.INSTANCE).get()).isEqualTo("1");
            assertThat(fragmentedBytes.get() > 0).isEqualTo(fragmented);
        } finally {
            client.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void testPingDuringLongBatchExecution(boolean skipResult) {
        Config config = createConfig();
        config.useSingleServer()
                .setConnectionMinimumIdleSize(1)
                .setConnectionPoolSize(1)
                .setPingConnectionInterval(50)
                .setTimeout(50);
        RedissonClient r = Redisson.create(config);
        try {
            BatchOptions options = BatchOptions.defaults()
                    .executionMode(ExecutionMode.IN_MEMORY)
                    .responseTimeout(5, TimeUnit.SECONDS)
                    .retryAttempts(0);
            if (skipResult) {
                options.skipResult();
            }

            // large enough to keep the connection busy for much longer than the PING timeout
            int size = 300_000;
            RBatch batch = r.createBatch(options);
            for (int i = 0; i < size; i++) {
                batch.getBucket("pingDuringBatch:" + i, StringCodec.INSTANCE).setAsync("v");
            }
            batch.execute();

            assertThat(r.getBucket("pingDuringBatch:0", StringCodec.INSTANCE).isExists()).isTrue();
            assertThat(r.getBucket("pingDuringBatch:" + (size - 1), StringCodec.INSTANCE).isExists()).isTrue();
        } finally {
            r.shutdown();
        }
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testBatchNPE(BatchOptions batchOptions) {
        RBatch batch = redisson.createBatch(batchOptions);
        batch.getBucket("A1").setAsync("001");
        batch.getBucket("A2").setAsync("001");
        batch.getBucket("A3").setAsync("001");
        batch.getKeys().deleteAsync("A1");
        batch.getKeys().deleteAsync("A2");
        batch.execute();
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testAtomic(BatchOptions batchOptions) {
        batchOptions
                                            .executionMode(ExecutionMode.IN_MEMORY_ATOMIC);

        RBatch batch = redisson.createBatch(batchOptions);
        RFuture<Long> f1 = batch.getAtomicLong("A1").addAndGetAsync(1);
        RFuture<Long> f2 = batch.getAtomicLong("A2").addAndGetAsync(2);
        RFuture<Long> f3 = batch.getAtomicLong("A3").addAndGetAsync(3);
        RFuture<Long> d1 = batch.getKeys().deleteAsync("A1", "A2");
        BatchResult<?> f = batch.execute();

        List<Object> list = (List<Object>) f.getResponses();
        assertThat(list).containsExactly(1L, 2L, 3L, 2L);
        assertThat(f1.toCompletableFuture().getNow(null)).isEqualTo(1);
        assertThat(f2.toCompletableFuture().getNow(null)).isEqualTo(2);
        assertThat(f3.toCompletableFuture().getNow(null)).isEqualTo(3);
        assertThat(d1.toCompletableFuture().getNow(null)).isEqualTo(2);
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testAtomicSyncSlaves(BatchOptions batchOptions) {
        testInCluster(client -> {
            Config config = client.getConfig();
            config.useClusterServers()
                    .setTimeout(123000);
            RedissonClient redisson = Redisson.create(config);

            batchOptions
                    .executionMode(ExecutionMode.IN_MEMORY_ATOMIC)
                    .sync(1, Duration.ofSeconds(1));

            RBatch batch = redisson.createBatch(batchOptions);
            for (int i = 0; i < 10; i++) {
                batch.getAtomicLong("{test}" + i).addAndGetAsync(i);
            }

            BatchResult<?> result = batch.execute();
            assertThat(result.getSyncedSlaves()).isEqualTo(1);
            int i = 0;
            for (Object res : result.getResponses()) {
                assertThat((Long)res).isEqualTo(i++);
            }

            redisson.shutdown();
        });
    }


    @ParameterizedTest
    @EnumSource(value = ExecutionMode.class, names = {"REDIS_READ_ATOMIC", "REDIS_WRITE_ATOMIC"})
    public void testAtomicBatchDiscard(ExecutionMode executionMode) {
        Config config = createConfig();
        config.useSingleServer()
                .setConnectionMinimumIdleSize(1)
                .setConnectionPoolSize(1);
        RedissonClient client = Redisson.create(config);
        try {
            client.getBucket("key", StringCodec.INSTANCE).set("value");

            RBatch batch = client.createBatch(BatchOptions.defaults().executionMode(executionMode));
            batch.getBucket("key", StringCodec.INSTANCE).getAsync();
            if (executionMode == ExecutionMode.REDIS_WRITE_ATOMIC) {
                batch.getBucket("key", StringCodec.INSTANCE).setAsync("changed");
            }
            batch.discard();

            assertThat(client.getBucket("key", StringCodec.INSTANCE).get()).isEqualTo("value");

            RBatch next = client.createBatch(BatchOptions.defaults().executionMode(executionMode));
            next.getBucket("key", StringCodec.INSTANCE).getAsync();
            assertThat((List<Object>) next.execute().getResponses()).containsExactly("value");
        } finally {
            client.shutdown();
        }
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testDifferentCodecs(BatchOptions batchOptions) {
        RBatch b = redisson.createBatch(batchOptions);
        b.getMap("test1").putAsync("1", "2");
        b.getMap("test2", StringCodec.INSTANCE).putAsync("21", "3");
        RFuture<Object> val1 = b.getMap("test1").getAsync("1");
        RFuture<Object> val2 = b.getMap("test2", StringCodec.INSTANCE).getAsync("21");
        b.execute();

        org.junit.jupiter.api.Assertions.assertEquals("2", val1.toCompletableFuture().getNow(null));
        org.junit.jupiter.api.Assertions.assertEquals("3", val2.toCompletableFuture().getNow(null));
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testDifferentCodecsAtomic(BatchOptions batchOptions) {
        RBatch b = redisson.createBatch(batchOptions.executionMode(ExecutionMode.IN_MEMORY_ATOMIC));
        b.getMap("test1").putAsync("1", "2");
        b.getMap("test2", StringCodec.INSTANCE).putAsync("21", "3");
        RFuture<Object> val1 = b.getMap("test1").getAsync("1");
        RFuture<Object> val2 = b.getMap("test2", StringCodec.INSTANCE).getAsync("21");
        b.execute();

        org.junit.jupiter.api.Assertions.assertEquals("2", val1.toCompletableFuture().getNow(null));
        org.junit.jupiter.api.Assertions.assertEquals("3", val2.toCompletableFuture().getNow(null));
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testMapOptions(BatchOptions batchOptions) {
        RBatch b = redisson.createBatch(batchOptions);
        MapOptions<String, String> options = MapOptions.defaults();
        RMapAsync<String, String> map1 = b.getMap("testMapOptions1", options);
        RMapAsync<String, String> map2 = b.getMap("testMapOptions2", StringCodec.INSTANCE, options);
        map1.putAsync("1", "2");
        map2.putAsync("21", "3");
        RFuture<String> val1 = map1.getAsync("1");
        RFuture<String> val2 = map2.getAsync("21");
        b.execute();

        org.junit.jupiter.api.Assertions.assertEquals("2", val1.toCompletableFuture().getNow(null));
        org.junit.jupiter.api.Assertions.assertEquals("3", val2.toCompletableFuture().getNow(null));
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testMapOptionsWithWriter(BatchOptions batchOptions) {
        Map<String, String> store = new ConcurrentHashMap<>();
        MapWriter<String, String> writer = new MapWriter<String, String>() {
            @Override
            public void write(Map<String, String> map) {
                store.putAll(map);
            }

            @Override
            public void delete(Collection<String> keys) {
                for (String key : keys) {
                    store.remove(key);
                }
            }
        };

        MapOptions<String, String> options = MapOptions.<String, String>defaults().writer(writer);
        RBatch b = redisson.createBatch(batchOptions);
        RMapAsync<String, String> map1 = b.getMap("testMapOptionsWriter1", options);
        RMapAsync<String, String> map2 = b.getMap("testMapOptionsWriter2", StringCodec.INSTANCE, options);
        map1.putAsync("k1", "v1");
        map2.putAsync("k2", "v2");
        b.execute();

        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
            assertThat(store.get("k1")).isEqualTo("v1");
            assertThat(store.get("k2")).isEqualTo("v2");
        });
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testBatchList(BatchOptions batchOptions) {
        RBatch b = redisson.createBatch(batchOptions);
        RListAsync<Integer> listAsync = b.getList("list");
        for (int i = 1; i < 540; i++) {
            listAsync.addAsync(i);
        }
        BatchResult<?> res = b.execute();
        org.junit.jupiter.api.Assertions.assertEquals(539, res.getResponses().size());
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testBatchCancel() {
        RedissonClient redisson = createInstance();

        BatchOptions batchOptions = BatchOptions.defaults().executionMode(ExecutionMode.IN_MEMORY);
        RBatch batch = redisson.createBatch(batchOptions);
        for (int i = 0; i < 10; i++) {
            RFuture<Void> f = batch.getBucket("test").setAsync(123);
            assertThat(f.cancel(true)).isTrue();
        }

        BatchResult<?> res = batch.execute();
        org.junit.jupiter.api.Assertions.assertEquals(0, res.getResponses().size());

        RBatch b2 = redisson.createBatch(batchOptions);
        RListAsync<Integer> listAsync2 = b2.getList("list");
        for (int i = 0; i < 6; i++) {
            RFuture<Boolean> t = listAsync2.addAsync(i);
            assertThat(t.cancel(true)).isTrue();
        }

        RFuture<BatchResult<?>> res2 = b2.executeAsync();
        assertThat(res2.cancel(true)).isFalse();
        org.junit.jupiter.api.Assertions.assertEquals(0, res.getResponses().size());

        redisson.shutdown();
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testBatchPing(BatchOptions batchOptions) throws InterruptedException {
        Config config = createConfig();
        config.useSingleServer().setPingConnectionInterval(100);
        RedissonClient redisson =  Redisson.create(config);

        RBatch batch = redisson.createBatch(batchOptions);
        batch.getBucket("test").trySetAsync("1232");
        Thread.sleep(500);
        BatchResult<?> r = batch.execute();
        assertThat((List<Object>)r.getResponses()).containsExactly(true);

        redisson.shutdown();
    }

    @ParameterizedTest
    @EnumSource(value = ExecutionMode.class, names = {"REDIS_READ_ATOMIC", "REDIS_WRITE_ATOMIC"})
    public void testBatchPingWhileQueued(ExecutionMode executionMode) throws InterruptedException {
        Config config = createConfig();
        config.useSingleServer()
                .setPingConnectionInterval(100)
                .setClientName("batch-ping");
        RedissonClient redisson = Redisson.create(config);
        redisson.getBucket("test").set("1232");

        RBatch batch = redisson.createBatch(BatchOptions.defaults().executionMode(executionMode));
        batch.getBucket("test").getAsync();
        Thread.sleep(500);
        BatchResult<?> r = batch.execute();
        assertThat((List<Object>) r.getResponses()).containsExactly("1232");

        RedisClientConfig clientConfig = new RedisClientConfig();
        clientConfig.setAddress(config.useSingleServer().getAddress());
        RedisClient client = RedisClient.create(clientConfig);
        RedisConnection connection = client.connect();
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            List<String> clients = connection.sync(StringCodec.INSTANCE, RedisCommands.CLIENT_LIST);
            assertThat(clients).anyMatch(c -> c.contains("name=batch-ping"));
            assertThat(clients).filteredOn(c -> c.contains("name=batch-ping")).noneMatch(c -> c.contains("cmd=exec"));
        });
        client.shutdown();
        redisson.shutdown();
    }

    @Test
    public void testBatchPingAfterFailedDiscard() throws InterruptedException {
        Config config = createConfig();
        config.useSingleServer()
                .setPingConnectionInterval(100)
                .setTimeout(200)
                .setRetryAttempts(0)
                .setClientName("discard-ping");
        RedissonClient redisson = Redisson.create(config);

        RedisClientConfig clientConfig = new RedisClientConfig();
        clientConfig.setAddress(config.useSingleServer().getAddress());
        RedisClient client = RedisClient.create(clientConfig);
        RedisConnection connection = client.connect();

        RBatch batch = redisson.createBatch(BatchOptions.defaults().executionMode(ExecutionMode.REDIS_WRITE_ATOMIC));
        batch.getBucket("test").setAsync("1");
        Thread.sleep(300);
        connection.sync(new RedisStrictCommand<Void>("CLIENT", "PAUSE"), 1000);
        assertThatThrownBy(batch::discard).isInstanceOf(RedisException.class);

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            List<String> clients = connection.sync(StringCodec.INSTANCE, RedisCommands.CLIENT_LIST);
            assertThat(clients).filteredOn(c -> c.contains("name=discard-ping")).noneMatch(c -> c.contains("cmd=discard"));
        });
        client.shutdown();
        redisson.shutdown();
    }

    @ParameterizedTest
    @MethodSource("data")
    @Timeout(3)
    public void testShutdownTimeout(BatchOptions batchOptions) {
        RedissonClient redisson = createInstance();

        RBatch batch = redisson.createBatch(batchOptions);
        for (int i = 0; i < 10; i++) {
            RFuture<Void> f = batch.getBucket("test").setAsync(123);
        }
        batch.execute();
        redisson.shutdown();
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testBatchBigRequest(BatchOptions batchOptions) {
        Config config = createConfig();
        config.useSingleServer().setTimeout(15000);
        RedissonClient redisson = Redisson.create(config);

        RBatch batch = redisson.createBatch(batchOptions);
        for (int i = 0; i < 210; i++) {
            batch.getMap("test").fastPutAsync("1", "2");
            batch.getMap("test").fastPutAsync("2", "3");
            batch.getMap("test").putAsync("2", "5");
            batch.getAtomicLong("counter").incrementAndGetAsync();
            batch.getAtomicLong("counter").incrementAndGetAsync();
        }
        BatchResult<?> res = batch.execute();
        org.junit.jupiter.api.Assertions.assertEquals(210*5, res.getResponses().size());

        redisson.shutdown();
    }

//    @ParameterizedTest
//@MethodSource("data")
//(expected=RedisException.class)
//    public void testExceptionHandling() {
//        RBatch batch = redisson.createBatch(batchOptions);
//        batch.getMap("test").putAsync("1", "2");
//        batch.getScript().evalAsync(Mode.READ_WRITE, "wrong_code", RScript.ReturnType.VALUE);
//        batch.execute();
//    }
//
//    @ParameterizedTest
//@MethodSource("data")
//(expected=IllegalStateException.class)
//    public void testTwice() {
//        RBatch batch = redisson.createBatch(batchOptions);
//        batch.getMap("test").putAsync("1", "2");
//        batch.execute();
//        batch.execute();
//    }


    @ParameterizedTest
    @MethodSource("data")
    public void testEmpty(BatchOptions batchOptions) {
        RBatch batch = redisson.createBatch(batchOptions);
        batch.execute();
    }

    @ParameterizedTest
    @MethodSource("data")
    public void testOrdering(BatchOptions batchOptions) throws InterruptedException {
        ExecutorService e = Executors.newFixedThreadPool(16);
        final RBatch batch = redisson.createBatch(batchOptions);
        final AtomicLong index = new AtomicLong(-1);
        final List<RFuture<Long>> futures = new CopyOnWriteArrayList<>();
        for (int i = 0; i < 500; i++) {
            futures.add(null);
        }
        for (int i = 0; i < 500; i++) {
            final int j = i;
            e.execute(() -> {
                synchronized (RedissonBatchTest.this) {
                    int i1 = (int) index.incrementAndGet();
                    int ind = j % 3;
                    RFuture<Long> f1 = batch.getAtomicLong("test" + ind).addAndGetAsync(j);
                    futures.set(i1, f1);
                }
            });
        }
        e.shutdown();
        org.junit.jupiter.api.Assertions.assertTrue(e.awaitTermination(30, TimeUnit.SECONDS));
        BatchResult<?> s = batch.execute();

        int i = 0;
        for (Object element : s.getResponses()) {
            RFuture<Long> a = futures.get(i);
            org.junit.jupiter.api.Assertions.assertEquals(a.toCompletableFuture().getNow(null), element);
            i++;
        }
    }

    @ParameterizedTest
    @MethodSource("data")
    public void test(BatchOptions batchOptions) {
        RBatch batch = redisson.createBatch(batchOptions);
        batch.getMap("test").fastPutAsync("1", "2");
        batch.getMap("test").fastPutAsync("2", "3");
        batch.getMap("test").putAsync("2", "5");
        batch.getAtomicLong("counter").incrementAndGetAsync();
        batch.getAtomicLong("counter").incrementAndGetAsync();

        List<?> res = batch.execute().getResponses();
        org.junit.jupiter.api.Assertions.assertEquals(5, res.size());
        org.junit.jupiter.api.Assertions.assertTrue((Boolean)res.get(0));
        org.junit.jupiter.api.Assertions.assertTrue((Boolean)res.get(1));
        org.junit.jupiter.api.Assertions.assertEquals("3", res.get(2));
        org.junit.jupiter.api.Assertions.assertEquals(1L, res.get(3));
        org.junit.jupiter.api.Assertions.assertEquals(2L, res.get(4));

        Map<String, String> map = new HashMap<String, String>();
        map.put("1", "2");
        map.put("2", "5");
        org.junit.jupiter.api.Assertions.assertEquals(map, redisson.getMap("test"));

        org.junit.jupiter.api.Assertions.assertEquals(redisson.getAtomicLong("counter").get(), 2);
    }

}
