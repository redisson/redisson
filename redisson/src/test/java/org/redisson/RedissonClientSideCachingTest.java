package org.redisson;

import io.netty.util.IllegalReferenceCountException;
import org.assertj.core.api.Assertions;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.redisson.api.RBucket;
import org.redisson.api.RClientSideCaching;
import org.redisson.api.RFuture;
import org.redisson.api.RScoredSortedSet;
import org.redisson.api.RedissonClient;
import org.redisson.api.options.ClientSideCachingOptions;
import org.redisson.config.Config;
import org.redisson.config.Protocol;
import org.redisson.config.ReadMode;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;

public class RedissonClientSideCachingTest extends RedisDockerTest {

    @ParameterizedTest
    @EnumSource(value = ReadMode.class, names = {"MASTER", "SLAVE", "MASTER_SLAVE"})
    public void testBucketInCluster(ReadMode readMode) {
        testInCluster(writer -> {
            Config c = writer.getConfig();
            c.setProtocol(Protocol.RESP3);
            c.useClusterServers().setReadMode(readMode);
            RedissonClient rs = Redisson.create(c);
            try {
                RClientSideCaching csc = rs.getClientSideCaching(ClientSideCachingOptions.defaults());
                // a name in each slot range of the cluster
                List<String> names = Arrays.asList("{a}csc", "{b}csc", "{c}csc");
                for (String name : names) {
                    writer.getBucket(name).set("1");
                }
                for (String name : names) {
                    RBucket<String> b = csc.getBucket(name);
                    Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                        Assertions.assertThat(b.get()).isEqualTo("1");
                    });
                }

                // changed through another Redisson instance, so that only the invalidations sent by Redis
                // evict the cached values
                for (String name : names) {
                    writer.getBucket(name).set("2");
                }
                for (String name : names) {
                    RBucket<String> b = csc.getBucket(name);
                    Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                        Assertions.assertThat(b.get()).isEqualTo("2");
                    });
                }

                csc.destroy();
            } finally {
                rs.shutdown();
            }
        });
    }

    @Test
    public void testFailedReadIsNotCached() {
        Config c = createConfig();
        c.setProtocol(Protocol.RESP3);
        RedissonClient rs = Redisson.create(c);
        try {
            RClientSideCaching csc = rs.getClientSideCaching(ClientSideCachingOptions.defaults());
            for (int i = 0; i < 100; i++) {
                String name = "test" + i;
                rs.getBucket(name).set("1");
                RBucket<String> cached = csc.getBucket(name);
                RFuture<String> read = cached.getAsync();
                // read again in a callback of the read, as an async caller that retries a failed read does
                CompletionStage<String> retried = read.handle((r, e) -> r).thenCompose(r -> cached.getAsync());
                // a canceled read is a failed one that needs no failing server:
                // the cancel comes before the reply in most of the iterations
                read.cancel(true);
                Assertions.assertThat(retried.toCompletableFuture().join()).isEqualTo("1");
                Assertions.assertThat(cached.get()).isEqualTo("1");
            }
            csc.destroy();
        } finally {
            rs.shutdown();
        }
    }

    @Test
    public void testBucketReadAfterWrite() {
        Config c = createConfig();
        c.setProtocol(Protocol.RESP3);
        RedissonClient rs = Redisson.create(c);
        try {
            RClientSideCaching csc = rs.getClientSideCaching(ClientSideCachingOptions.defaults());
            RBucket<String> cached = csc.getBucket("test1");
            RBucket<String> plain = rs.getBucket("test1");
            for (int i = 0; i < 1000; i++) {
                cached.get();
                String value = "v" + i;
                // read in the callback of the write, which runs as soon as the write completes
                String read = plain.setAsync(value)
                                    .thenCompose(r -> cached.getAsync())
                                    .toCompletableFuture().join();
                Assertions.assertThat(read).isEqualTo(value);

                cached.get();
                plain.set(value + "s");
                Assertions.assertThat(cached.get()).isEqualTo(value + "s");
            }
            csc.destroy();
        } finally {
            rs.shutdown();
        }
    }

    @Test
    public void testBucket() {
        Config c = redisson.getConfig();
        c.setProtocol(Protocol.RESP3);

        RedissonClient rs = Redisson.create(c);

        RClientSideCaching csc = rs.getClientSideCaching(ClientSideCachingOptions.defaults());
        RBucket<String> b = csc.getBucket("test1");
        Assertions.assertThat(b.get()).isNull();
        Assertions.assertThat(b.get()).isNull();

        RBucket<Object> b2 = rs.getBucket("test1");
        b2.set("123");

        Assertions.assertThat(b.get()).isEqualTo("123");

        csc.destroy();

        RBucket<Object> b3 = rs.getBucket("test1");
        b3.set("123");

        rs.shutdown();
    }

    @Test
    public void testSortSet() throws InterruptedException {
        Config c = redisson.getConfig();
        c.setProtocol(Protocol.RESP3);

        RedissonClient rs = Redisson.create(c);

        RClientSideCaching csc = rs.getClientSideCaching(ClientSideCachingOptions.defaults());
        RScoredSortedSet<String> set = csc.getScoredSortedSet("sampleKey");

        set.add(0.1,"a");
        set.add(0.2,"b");


        Thread t1=new Thread(()->{
           set.revRank("a");
        });

        t1.start();
        t1.join();

        AtomicReference<Throwable> threadException = new AtomicReference<>();
        Thread t2 = new Thread(() -> {
            try {
                set.revRank("a");
            } catch (IllegalReferenceCountException e) {
                threadException.set(e);
            }
        });

        t2.start();
        t2.join();

        Assertions.assertThat(threadException.get()).isNull();

        rs.shutdown();

    }

}
