package org.redisson;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.redisson.api.RFuture;
import org.redisson.api.RReliableTopic;
import org.redisson.api.RScoredSortedSet;
import org.redisson.api.RStream;
import org.redisson.api.RedissonClient;
import org.redisson.api.stream.StreamGroup;
import org.redisson.client.RedisException;
import org.redisson.client.codec.Codec;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.protocol.RedisCommand;
import org.redisson.command.CommandAsyncService;
import org.redisson.config.Config;
import org.redisson.misc.CompletableFutureWrapper;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 *
 * @author Nikita Koksharov
 *
 */
public class RedissonReliableTopicTest extends RedisDockerTest {

    @Test
    public void testRemoveAllListenersOnNotSubscribedTopic() {
        RReliableTopic topic = redisson.getReliableTopic("testRemoveAllFresh");

        // no listener was ever added, so no subscription exists - removing
        // listeners must be a no-op instead of throwing NullPointerException
        assertThatNoException().isThrownBy(topic::removeAllListeners);
    }

    @Test
    public void testConcurrency() throws InterruptedException {
        RReliableTopic rt = redisson.getReliableTopic("test1");

        AtomicInteger sent = new AtomicInteger();
        ExecutorService ee = Executors.newFixedThreadPool(8);
        for (int i = 0; i < 500; i++) {
            int j = i;
            ee.submit(() -> {
                rt.publish(j);
                try {
                    Thread.sleep(ThreadLocalRandom.current().nextInt(10));
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }
                sent.incrementAndGet();
            });
        }

        AtomicInteger ii = new AtomicInteger();
        rt.addListener(Integer.class, (channel, msg) -> ii.incrementAndGet());


        ee.shutdown();
        assertThat(ee.awaitTermination(10, TimeUnit.SECONDS)).isTrue();

        Thread.sleep(1000);
        assertThat(sent.get()).isEqualTo(500);
        assertThat(ii.get()).isEqualTo(500);
        rt.removeAllListeners();
    }

    @Test
    public void testRemoveExpiredSubscribers() throws InterruptedException {
        RReliableTopic rt = redisson.getReliableTopic("test1");
        AtomicInteger counter = new AtomicInteger();
        rt.addListener(Integer.class, (ch, m) -> {
            counter.incrementAndGet();
        });

        Config config =  createConfig();
        config.setReliableTopicWatchdogTimeout(1000);
        RedissonClient secondInstance = Redisson.create(config);
        RReliableTopic rt2 = secondInstance.getReliableTopic("test1");
        rt2.addListener(Integer.class, (ch, m) -> {
            counter.incrementAndGet();
        });

        assertThat(rt2.countSubscribers()).isEqualTo(2);

        secondInstance.shutdown();

        Thread.sleep(1500);

        for (int i = 0; i < 10; i++) {
            rt.publish(i);
        }

        Thread.sleep(100);

        assertThat(rt.countSubscribers()).isEqualTo(1);
        assertThat(counter.get()).isEqualTo(10);
        Thread.sleep(2000);
        assertThat(rt.size()).isEqualTo(0);
    }

    @Test
    public void testAutoTrim() throws InterruptedException {
        RReliableTopic rt = redisson.getReliableTopic("test1");
        AtomicInteger counter = new AtomicInteger();
        rt.addListener(Integer.class, (ch, m) -> {
            counter.incrementAndGet();
        });
        RReliableTopic rt2 = redisson.getReliableTopic("test1");
        rt2.addListener(Integer.class, (ch, m) -> {
            counter.incrementAndGet();
        });

        for (int i = 0; i < 10; i++) {
            assertThat(rt.publish(i)).isEqualTo(2);
        }

        Awaitility.waitAtMost(Duration.ofSeconds(2)).until(() -> counter.get() == 20);
    }

    @Test
    public void testListenerOldMessages() throws InterruptedException {
        RReliableTopic rt = redisson.getReliableTopic("test2");

        rt.publish("1");

        Queue<String> messages = new ArrayDeque<>();
        String id = rt.addListener(String.class, (ch, m) -> {
            messages.add(m);
        });

        Thread.sleep(50);
        assertThat(messages).containsOnly("1");

        rt.publish("2");

        Thread.sleep(50);
        assertThat(messages).containsOnly("1", "2");

        messages.clear();
        rt.removeListener(id);

        String id2 = rt.addListener(String.class, (ch, m) -> {
            messages.add(m);
        });

        Thread.sleep(50);
        assertThat(messages).isEmpty();

    }

    @Test
    public void testReattach() {
        RReliableTopic rt = redisson.getReliableTopic("test2");
        AtomicInteger i = new AtomicInteger();
        String id = rt.addListener(String.class, (ch, m) -> {
            i.incrementAndGet();
        });

        rt.publish("1");
        Awaitility.waitAtMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            assertThat(i).hasValue(1);
            assertThat(rt.size()).isZero();
        });
        rt.removeListener(id);

        assertThat(rt.publish("2")).isEqualTo(0);

        String id2 = rt.addListener(String.class, (ch, m) -> {
            i.incrementAndGet();
        });

        assertThat(rt.publish("3")).isEqualTo(1);
        Awaitility.waitAtMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(i).hasValue(3));
    }

    @Test
    public void testListener() {
        RReliableTopic rt = redisson.getReliableTopic("test2");
        AtomicInteger i = new AtomicInteger();
        String id = rt.addListener(String.class, (ch, m) -> {
            i.incrementAndGet();
        });

        rt.publish("1");
        Awaitility.waitAtMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(i).hasValue(1));
        rt.removeListener(id);

        assertThat(rt.publish("2")).isEqualTo(0);
        assertThat(i).hasValue(1);
    }

    @Test
    public void testListenerFailureDoesNotStopPolling() {
        RReliableTopic topic = redisson.getReliableTopic("testListenerFailure");
        AtomicInteger attempts = new AtomicInteger();
        Queue<String> messages = new ConcurrentLinkedQueue<>();
        topic.addListener(String.class, (channel, message) -> {
            if (attempts.getAndIncrement() == 0) {
                throw new IllegalStateException("listener failure");
            }
            messages.add(message);
        });

        topic.publish("first");
        Awaitility.await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(messages).containsExactly("first"));

        assertThat(topic.countSubscribers()).isOne();
        assertThat(topic.publish("second")).isOne();
        Awaitility.await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(messages).containsExactly("first", "second"));
        assertThat(attempts).hasValue(3);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void testGroupRemovalWhileSubscribed(boolean deleteStream) {
        RReliableTopic topic = redisson.getReliableTopic("removed");
        Queue<Integer> messages = new ConcurrentLinkedQueue<>();
        topic.addListener(Integer.class, (channel, msg) -> messages.add(msg));
        RStream<String, Integer> stream = redisson.getStream(topic.getName());
        RScoredSortedSet<String> timeout = redisson.getScoredSortedSet("{removed}:timeout", StringCodec.INSTANCE);
        String group = stream.listGroups().get(0).getName();
        assertThat(timeout.readAll()).containsExactly(group);

        if (deleteStream) {
            stream.delete();
        } else {
            stream.removeGroup(group);
        }
        Awaitility.waitAtMost(Duration.ofSeconds(5)).until(timeout::isEmpty);

        assertThat(topic.publish(1)).isZero();
        topic.addListener(String.class, (channel, msg) -> { });
        assertThat(topic.publish(2)).isOne();
        Awaitility.waitAtMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(messages).containsExactly(1, 2));
    }

    @ParameterizedTest
    @ValueSource(strings = {"failed", "{failed}:timeout"})
    public void testFailedRegistrationCanBeRetried(String key) {
        RReliableTopic topic = redisson.getReliableTopic("failed");
        redisson.getBucket(key).set("wrong type");
        assertThatThrownBy(() -> topic.addListener(Integer.class, (channel, msg) -> { }))
                .isInstanceOf(RedisException.class).hasMessageContaining("WRONGTYPE");
        redisson.getKeys().delete(key);
        assertThat(topic.countListeners()).isZero();
        assertThat(redisson.getKeys().countExists("{failed}:timeout")).isZero();

        Queue<Integer> messages = new ConcurrentLinkedQueue<>();
        topic.addListener(Integer.class, (channel, msg) -> messages.add(msg));
        assertThat(topic.publish(1)).isOne();
        Awaitility.waitAtMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(messages).containsExactly(1));
    }

    private RReliableTopic delayedRegistration(CompletableFuture<Void> release) {
        CommandAsyncService executor = new CommandAsyncService(((Redisson) redisson).getCommandExecutor(), false) {
            @Override
            public <T, R> RFuture<R> evalWriteNoRetryAsync(String key, Codec codec, RedisCommand<T> command,
                                                           String script, List<Object> keys, Object... params) {
                R result = get(super.evalWriteNoRetryAsync(key, codec, command, script, keys, params));
                return new CompletableFutureWrapper<>(release.thenApply(r -> result));
            }
        };
        return new RedissonReliableTopic(executor, "cancel");
    }

    @Test
    public void testLostRegistrationReply() {
        CompletableFuture<Void> release = new CompletableFuture<>();
        RReliableTopic topic = delayedRegistration(release);
        RFuture<String> add = topic.addListenerAsync(Integer.class, (channel, msg) -> { });
        CompletionStage<Integer> remaining = add.handle((id, error) -> topic.countListeners());
        assertThat(topic.countSubscribers()).isOne();
        release.completeExceptionally(new RedisException("lost reply"));

        assertThat(add.toCompletableFuture()).isCompletedExceptionally();
        assertThat(remaining.toCompletableFuture().join()).isZero();
        Awaitility.waitAtMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(topic.countSubscribers()).isZero();
            assertThat(redisson.getKeys().countExists("{cancel}:timeout")).isZero();
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void testCancelledRegistrationCleanup(boolean cancelAdd) throws Exception {
        CompletableFuture<Void> release = new CompletableFuture<>();
        RReliableTopic topic = delayedRegistration(release);
        RStream<String, Integer> stream = redisson.getStream(topic.getName());
        RScoredSortedSet<String> timeout = redisson.getScoredSortedSet("{cancel}:timeout", StringCodec.INSTANCE);
        RFuture<String> add = topic.addListenerAsync(Integer.class, (channel, msg) -> { });
        assertThat(timeout.readAll()).containsExactly(stream.listGroups().get(0).getName());

        RFuture<?> operation = cancelAdd ? add : topic.removeAllListenersAsync();
        assertThat(operation.cancel(false)).isTrue();
        release.complete(null);
        Awaitility.waitAtMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(stream.listGroups()).isEmpty();
            assertThat(timeout.readAll()).isEmpty();
        });
        assertThat(topic.countListeners()).isZero();
        assertThat(topic.publish(1)).isZero();

        Queue<Integer> messages = new ConcurrentLinkedQueue<>();
        topic.addListenerAsync(Integer.class, (channel, msg) -> messages.add(msg)).get(5, TimeUnit.SECONDS);
        Awaitility.waitAtMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(messages).containsExactly(1));
    }

    @Test
    public void testCancelledListenerDoesNotCancelSharedRegistration() throws Exception {
        CompletableFuture<Void> release = new CompletableFuture<>();
        RReliableTopic topic = delayedRegistration(release);
        Queue<Integer> messages = new ConcurrentLinkedQueue<>();
        RFuture<String> first = topic.addListenerAsync(Integer.class, (channel, msg) -> messages.add(-msg));
        RFuture<String> second = topic.addListenerAsync(Integer.class, (channel, msg) -> messages.add(msg));
        assertThat(first.cancel(false)).isTrue();
        release.complete(null);
        second.get(5, TimeUnit.SECONDS);

        assertThat(topic.countListeners()).isOne();
        assertThat(topic.publish(1)).isOne();
        Awaitility.waitAtMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(messages).containsExactly(1));
    }

    @Test
    public void testMissingRegistrationAfterMessage() {
        RReliableTopic topic = redisson.getReliableTopic("unregistered");
        Queue<Integer> messages = new ConcurrentLinkedQueue<>();
        topic.addListener(Integer.class, (channel, msg) -> messages.add(msg));
        RScoredSortedSet<String> timeout = redisson.getScoredSortedSet("{unregistered}:timeout", StringCodec.INSTANCE);
        assertThat(timeout.delete()).isTrue();

        assertThat(topic.publish(1)).isOne();
        Awaitility.waitAtMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(topic.countSubscribers()).isZero());

        topic.addListener(String.class, (channel, msg) -> { });
        assertThat(topic.publish(2)).isOne();
        Awaitility.waitAtMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(messages).containsExactly(1, 2));
    }

    @Test
    public void testMissingRegistrationWhileIdle() {
        Config config = createConfig().setReliableTopicWatchdogTimeout(1500);
        RedissonClient client = Redisson.create(config);
        try {
            RReliableTopic topic = client.getReliableTopic("idle");
            topic.addListener(Integer.class, (channel, msg) -> { });
            RScoredSortedSet<String> timeout = client.getScoredSortedSet("{idle}:timeout", StringCodec.INSTANCE);
            String group = timeout.first();
            RReliableTopic other = redisson.getReliableTopic(topic.getName());
            other.addListener(Integer.class, (channel, msg) -> { });
            String survivor = timeout.last();

            assertThat(timeout.remove(group)).isTrue();
            RStream<String, Integer> stream = redisson.getStream(topic.getName());
            Awaitility.waitAtMost(Duration.ofSeconds(5)).untilAsserted(() ->
                    assertThat(stream.listGroups()).extracting(StreamGroup::getName).containsExactly(survivor));
            assertThat(timeout.readAll()).containsExactly(survivor);

            Queue<Integer> messages = new ConcurrentLinkedQueue<>();
            topic.addListener(Integer.class, (channel, msg) -> messages.add(msg));
            assertThat(topic.publish(1)).isEqualTo(2);
            Awaitility.waitAtMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(messages).containsExactly(1));
            other.removeAllListeners();
        } finally {
            client.shutdown();
        }
    }

    @Test
    public void testNoGroupWithExistingGroupOnMaster() {
        AtomicInteger reads = new AtomicInteger();
        CommandAsyncService executor = new CommandAsyncService(((Redisson) redisson).getCommandExecutor(), false) {
            @Override
            public <T, R> RFuture<R> evalReadAsync(String key, Codec codec, RedisCommand<T> command,
                                                   String script, List<Object> keys, Object... params) {
                if (reads.getAndIncrement() == 0) {
                    return new CompletableFutureWrapper<>(new RedisException("NOGROUP No such consumer group"));
                }
                return super.evalReadAsync(key, codec, command, script, keys, params);
            }
        };
        RReliableTopic topic = new RedissonReliableTopic(executor, "delayed");
        Queue<Integer> messages = new ConcurrentLinkedQueue<>();
        topic.addListener(Integer.class, (channel, msg) -> messages.add(msg));
        RStream<String, Integer> stream = redisson.getStream(topic.getName());
        String group = stream.listGroups().get(0).getName();

        assertThat(topic.publish(1)).isOne();
        Awaitility.waitAtMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(messages).containsExactly(1));
        assertThat(reads.get()).isGreaterThan(1);
        assertThat(stream.listGroups()).extracting(StreamGroup::getName).containsExactly(group);
    }

    @Test
    public void testListenerRetryCannotRedeliverToNewSubscription() throws InterruptedException {
        RReliableTopic topic = redisson.getReliableTopic("reattach");
        CountDownLatch first = new CountDownLatch(1);
        CompletableFuture<Void> fail = new CompletableFuture<>();
        topic.addListener(Integer.class, (channel, msg) -> {
            first.countDown();
            fail.join();
            throw new IllegalStateException("old listener");
        });
        CompletableFuture<Void> release = new CompletableFuture<>();
        try {
            topic.publish(1);
            assertThat(first.await(5, TimeUnit.SECONDS)).isTrue();
            topic.removeAllListeners();
            Queue<Integer> messages = new ConcurrentLinkedQueue<>();
            topic.addListener(Integer.class, (channel, msg) -> {
                messages.add(msg);
                release.join();
            });
            Awaitility.waitAtMost(Duration.ofSeconds(5)).until(() -> messages.contains(1));
            fail.complete(null);
            Awaitility.await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(3))
                    .untilAsserted(() -> assertThat(messages).containsExactly(1));
        } finally {
            fail.complete(null);
            release.complete(null);
        }
    }

    @Test
    public void testTransientUpdateFailureDoesNotStopPolling() {
        RReliableTopic topic = redisson.getReliableTopic("update");
        Queue<Integer> messages = new ConcurrentLinkedQueue<>();
        topic.addListener(Integer.class, (channel, msg) -> messages.add(msg));
        failSubscriberWrite("{update}:timeout", () -> assertThat(topic.publish(1)).isOne());

        assertThat(topic.publish(2)).isOne();
        Awaitility.waitAtMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(messages).containsExactly(1, 2));
    }

    @Test
    public void testRenewalFailureDoesNotStopWatchdog() {
        Config config = createConfig().setReliableTopicWatchdogTimeout(3000);
        RedissonClient client = Redisson.create(config);
        try {
            RReliableTopic topic = client.getReliableTopic("renewal");
            topic.addListener(Integer.class, (channel, msg) -> { });
            RScoredSortedSet<String> timeout = client.getScoredSortedSet("{renewal}:timeout", StringCodec.INSTANCE);
            String member = timeout.first();
            double score = timeout.getScore(member);

            failSubscriberWrite(timeout.getName(), () -> { });
            Awaitility.waitAtMost(Duration.ofSeconds(5)).until(() -> timeout.getScore(member) > score);
        } finally {
            client.shutdown();
        }
    }

    private void failSubscriberWrite(String key, Runnable action) {
        RScoredSortedSet<String> timeout = redisson.getScoredSortedSet(key, StringCodec.INSTANCE);
        assertThat(timeout.copy("backup")).isTrue();
        execute(CONTAINER, "redis-cli", "config", "resetstat");
        redisson.getBucket(key).set("wrong type");
        action.run();
        Awaitility.waitAtMost(Duration.ofSeconds(5)).until(() ->
                execute(CONTAINER, "redis-cli", "info", "errorstats").contains("errorstat_WRONGTYPE"));
        redisson.getKeys().rename("backup", key);
    }

    @Test
    public void testUnmatchedMessageDoesNotStopPolling() {
        RReliableTopic topic = redisson.getReliableTopic("testUnmatchedMessage");
        Queue<String> messages = new ConcurrentLinkedQueue<>();
        topic.publish("first");
        topic.publish(1);

        topic.addListener(String.class, (channel, message) -> {
            messages.add(message);
            if (message.equals("first")) {
                topic.publish("second");
            }
        });

        Awaitility.await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(messages).containsExactly("first", "second"));
        topic.removeAllListeners();
    }

    @Test
    public void testMultipleUnmatchedMessagesDoNotStopPolling() {
        RReliableTopic topic = redisson.getReliableTopic("testMultipleUnmatchedMessages");
        Queue<String> messages = new ConcurrentLinkedQueue<>();
        for (int i = 0; i < 101; i++) {
            topic.publish(i);
        }
        topic.publish("before");

        topic.addListener(String.class, (channel, message) -> messages.add(message));
        topic.publish("after");

        Awaitility.await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(messages).containsExactly("before", "after"));
        topic.removeAllListeners();
    }

    @Test
    public void test() throws InterruptedException {
        RReliableTopic rt = redisson.getReliableTopic("test3");
        CountDownLatch a = new CountDownLatch(1);
        CountDownLatch twoMessages = new CountDownLatch(3);
        rt.addListener(String.class, (ch, m) -> {
            assertThat(m).isIn("m1", "m2");
            a.countDown();
            twoMessages.countDown();
        });

        assertThat(rt.publish("m1")).isEqualTo(1);
        assertThat(a.await(1, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(200);
        assertThat(rt.size()).isEqualTo(0);

        RReliableTopic rt2 = redisson.getReliableTopic("test3");
        rt2.addListener(String.class, (ch, m) -> {
            assertThat(m).isEqualTo("m2");
            twoMessages.countDown();
        });

        assertThat(rt.publish("m2")).isEqualTo(2);
        assertThat(twoMessages.await(1, TimeUnit.SECONDS)).isTrue();
        Awaitility.waitAtMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(rt.size()).isZero());
    }

}
