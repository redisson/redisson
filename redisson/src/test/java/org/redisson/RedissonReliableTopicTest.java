package org.redisson;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.redisson.api.RFuture;
import org.redisson.api.RReliableTopic;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.redisson.client.codec.Codec;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.protocol.RedisCommand;
import org.redisson.command.CommandAsyncService;
import org.redisson.config.Config;
import org.redisson.misc.CompletableFutureWrapper;
import org.testcontainers.containers.GenericContainer;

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
    public void testRenamedGroupCommand() {
        try (GenericContainer<?> redis = createContainer("--rename-command", "XGROUP", "MAPPEDGROUP")) {
            redis.start();
            Config config = createConfig(redis);
            config.setCommandMapper(name -> "xgroup".equalsIgnoreCase(name) ? "MAPPEDGROUP" : name);
            RedissonClient client = Redisson.create(config);
            try {
                RReliableTopic topic = client.getReliableTopic("mapped");
                String id = topic.addListener(Integer.class, (channel, msg) -> { });
                assertThat(topic.countSubscribers()).isOne();
                topic.removeListener(id);
                assertThat(topic.countSubscribers()).isZero();
            } finally {
                client.shutdown();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"remove", "{remove}:timeout"})
    public void testRemovalReportsWrongType(String key) {
        RReliableTopic topic = redisson.getReliableTopic("remove");
        topic.addListener(Integer.class, (channel, msg) -> { });
        redisson.getBucket(key).set("wrong type");

        assertThatThrownBy(topic::removeAllListeners)
                .isInstanceOf(RedisException.class).hasMessageContaining("WRONGTYPE");
        assertThat(redisson.getBucket(key).get()).isEqualTo("wrong type");
    }

    @ParameterizedTest
    @ValueSource(strings = {"failed", "{failed}:timeout"})
    public void testFailedRegistrationCanBeRetried(String key) {
        RReliableTopic topic = redisson.getReliableTopic("failed");
        redisson.getBucket(key).set("wrong type");
        assertThatThrownBy(() -> topic.addListener(Integer.class, (channel, msg) -> { }))
                .isInstanceOf(RedisException.class).hasMessageContaining("WRONGTYPE");
        assertThat(topic.countListeners()).isZero();
        assertThat(redisson.getBucket(key).get()).isEqualTo("wrong type");
        assertThat(redisson.getKeys().countExists("failed", "{failed}:timeout")).isOne();
        redisson.getKeys().delete(key);

        Queue<Integer> messages = new ConcurrentLinkedQueue<>();
        topic.addListener(Integer.class, (channel, msg) -> messages.add(msg));
        assertSingleListenerReceivesMessage(topic, messages);
    }

    private RReliableTopic delayedRegistration(CompletableFuture<Void> reply) {
        AtomicInteger attempts = new AtomicInteger();
        CommandAsyncService executor = new CommandAsyncService(((Redisson) redisson).getCommandExecutor(), false) {
            @Override
            public <T, R> RFuture<R> evalWriteNoRetryAsync(String key, Codec codec, RedisCommand<T> command,
                                                           String script, List<Object> keys, Object... params) {
                RFuture<R> registration = super.evalWriteNoRetryAsync(key, codec, command, script, keys, params);
                if (attempts.getAndIncrement() > 0) {
                    return registration;
                }
                R result = get(registration);
                return new CompletableFutureWrapper<>(reply.thenApply(r -> result));
            }
        };
        return new RedissonReliableTopic(executor, "delayed");
    }

    @Test
    public void testLostRegistrationReplyFailsAllListeners() {
        CompletableFuture<Void> reply = new CompletableFuture<>();
        RReliableTopic topic = delayedRegistration(reply);
        RFuture<String> first = topic.addListenerAsync(Integer.class, (channel, msg) -> { });
        RFuture<String> second = topic.addListenerAsync(Integer.class, (channel, msg) -> { });
        assertThat(topic.countSubscribers()).isOne();
        assertThat(second.isDone()).isFalse();

        RedisException failure = new RedisException("lost reply");
        reply.completeExceptionally(failure);
        assertThatThrownBy(() -> first.get(5, TimeUnit.SECONDS)).hasCause(failure);
        assertThatThrownBy(() -> second.get(5, TimeUnit.SECONDS)).hasCause(failure);
        assertRegistrationRemoved(topic);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void testCancelWhileRegistering(boolean cancelAdd) {
        CompletableFuture<Void> reply = new CompletableFuture<>();
        RReliableTopic topic = cancelWhileRegistering(reply, cancelAdd);
        reply.complete(null);
        assertRegistrationRemoved(topic);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void testCancellationPreservesReplacedStream(boolean cancelAdd) {
        CompletableFuture<Void> reply = new CompletableFuture<>();
        RReliableTopic topic = cancelWhileRegistering(reply, cancelAdd);
        redisson.getBucket("delayed").set("replacement");
        reply.complete(null);

        assertThat(topic.countListeners()).isZero();
        Awaitility.waitAtMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(redisson.getKeys().countExists("{delayed}:timeout")).isZero());
        assertThat(redisson.getBucket("delayed").get()).isEqualTo("replacement");
    }

    private RReliableTopic cancelWhileRegistering(CompletableFuture<Void> reply, boolean cancelAdd) {
        RReliableTopic topic = delayedRegistration(reply);
        RFuture<String> add = topic.addListenerAsync(Integer.class, (channel, msg) -> { });
        assertThat(topic.countSubscribers()).isOne();

        RFuture<?> operation = cancelAdd ? add : topic.removeAllListenersAsync();
        assertThat(operation.cancel(false)).isTrue();
        return topic;
    }

    private void assertRegistrationRemoved(RReliableTopic topic) {
        assertThat(topic.countListeners()).isZero();
        Awaitility.waitAtMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(topic.countSubscribers()).isZero();
            assertThat(redisson.getKeys().countExists("{delayed}:timeout")).isZero();
        });
    }

    @Test
    public void testLateFailureAfterCancellationKeepsNewSubscriber() throws Exception {
        CompletableFuture<Void> reply = new CompletableFuture<>();
        RReliableTopic topic = delayedRegistration(reply);
        RFuture<String> first = topic.addListenerAsync(Integer.class, (channel, msg) -> { });
        assertThat(first.cancel(false)).isTrue();

        Queue<Integer> messages = new ConcurrentLinkedQueue<>();
        RFuture<String> second = topic.addListenerAsync(Integer.class, (channel, msg) -> messages.add(msg));
        reply.completeExceptionally(new RedisException("lost reply"));
        second.get(5, TimeUnit.SECONDS);
        Awaitility.waitAtMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(topic.countSubscribers()).isOne());
        String group = redisson.getStream("delayed").listGroups().get(0).getName();
        assertThat(redisson.getScoredSortedSet("{delayed}:timeout", StringCodec.INSTANCE).readAll()).containsExactly(group);
        assertSingleListenerReceivesMessage(topic, messages);
    }

    @Test
    public void testCancelOneOfTwoListeners() throws Exception {
        CompletableFuture<Void> reply = new CompletableFuture<>();
        RReliableTopic topic = delayedRegistration(reply);
        Queue<Integer> messages = new ConcurrentLinkedQueue<>();
        RFuture<String> first = topic.addListenerAsync(Integer.class, (channel, msg) -> messages.add(-msg));
        RFuture<String> second = topic.addListenerAsync(Integer.class, (channel, msg) -> messages.add(msg));
        assertThat(first.toCompletableFuture().cancel(false)).isTrue();
        reply.complete(null);
        second.get(5, TimeUnit.SECONDS);
        assertSingleListenerReceivesMessage(topic, messages);
    }

    private void assertSingleListenerReceivesMessage(RReliableTopic topic, Queue<Integer> messages) {
        assertThat(topic.countListeners()).isOne();
        assertThat(topic.publish(1)).isOne();
        Awaitility.waitAtMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(messages).containsExactly(1));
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
    public void testReattach() throws InterruptedException {
        RReliableTopic rt = redisson.getReliableTopic("test2");
        AtomicInteger i = new AtomicInteger();
        String id = rt.addListener(String.class, (ch, m) -> {
            i.incrementAndGet();
        });

        rt.publish("1");
        Thread.sleep(5);
        assertThat(i).hasValue(1);
        rt.removeListener(id);

        assertThat(rt.publish("2")).isEqualTo(0);

        String id2 = rt.addListener(String.class, (ch, m) -> {
            i.incrementAndGet();
        });

        assertThat(rt.publish("3")).isEqualTo(1);
        Thread.sleep(50);
        assertThat(i).hasValue(3);
    }

    @Test
    public void testListener() throws InterruptedException {
        RReliableTopic rt = redisson.getReliableTopic("test2");
        AtomicInteger i = new AtomicInteger();
        String id = rt.addListener(String.class, (ch, m) -> {
            i.incrementAndGet();
        });

        rt.publish("1");
        Thread.sleep(5);
        assertThat(i).hasValue(1);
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
        Thread.sleep(5);
        assertThat(rt.size()).isEqualTo(0);
    }

}
