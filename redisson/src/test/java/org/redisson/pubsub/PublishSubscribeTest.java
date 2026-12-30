package org.redisson.pubsub;

import mockit.Injectable;
import mockit.Invocation;
import mockit.Expectations;
import mockit.Mock;
import mockit.MockUp;
import mockit.Mocked;
import mockit.Tested;
import mockit.Verifications;
import org.junit.jupiter.api.Test;
import org.redisson.RedissonLockEntry;
import org.redisson.client.BaseRedisPubSubListener;
import org.redisson.client.ChannelName;
import org.redisson.client.RedisNodeNotFoundException;
import org.redisson.client.RedisPubSubListener;
import org.redisson.client.RedisPubSubConnection;
import org.redisson.client.RedisTimeoutException;
import org.redisson.client.protocol.pubsub.PubSubType;
import org.redisson.client.codec.Codec;
import org.redisson.client.codec.LongCodec;
import org.redisson.config.MasterSlaveServersConfig;
import org.redisson.connection.ConnectionManager;
import org.redisson.connection.ServiceManager;
import org.redisson.misc.AsyncSemaphore;

import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

public class PublishSubscribeTest {

    @Tested
    private LockPubSub lockPubSub;

    @Injectable
    private PublishSubscribeService publishSubscribeService;

    @Test
    public void testSubscribeForRaceCondition() throws InterruptedException {
        AtomicReference<CompletableFuture<PubSubConnectionEntry>> sRef = new AtomicReference<>();
        new MockUp<PublishSubscribeService>() {

            @Mock
            AsyncSemaphore getSemaphore(ChannelName channelName) {
                return new AsyncSemaphore(1);
            }

            @Mock
            CompletableFuture<PubSubConnectionEntry> subscribeNoTimeout(
                    Codec codec, String channelName,
                    AsyncSemaphore semaphore, RedisPubSubListener<?>... listeners) {
                sRef.set(new CompletableFuture<>());
                return sRef.get();
            }
        };

        CompletableFuture<RedissonLockEntry> newPromise = lockPubSub.subscribe(
                "test", "redisson_lock__channel__test"
        );
        sRef.get().whenComplete((r, e) -> {
            try {
                Thread.sleep(1);
            } catch (InterruptedException ex) {
                throw new RuntimeException(ex);
            }
        });

        Thread thread1 = new Thread(() -> sRef.get().complete(null));
        Thread thread2 = new Thread(() -> newPromise.completeExceptionally(new RedisTimeoutException("test")));

        thread1.start();
        thread2.start();
        thread1.join();
        thread2.join();

        assertTrue(newPromise.isCompletedExceptionally());
        assertTrue(sRef.get().isDone());
        assertFalse(sRef.get().isCompletedExceptionally());

        CompletableFuture<RedissonLockEntry> secondPromise = lockPubSub.subscribe(
                "test", "redisson_lock__channel__test"
        );
        Thread thread3 = new Thread(() -> secondPromise.complete(null));
        thread3.start();
        thread3.join();
        assertTrue(secondPromise.isDone());
        assertFalse(secondPromise.isCompletedExceptionally());
    }

    @Test
    public void testSubscriptionReleasedIfCallerStopsWaitingBeforeHandover(@Mocked PubSubConnectionEntry connectionEntry) {
        ChannelName channelName = new ChannelName("redisson_lock__channel__test");
        AtomicReference<CompletableFuture<PubSubConnectionEntry>> sRef = new AtomicReference<>();
        new MockUp<PublishSubscribeService>() {

            @Mock
            AsyncSemaphore getSemaphore(ChannelName channelName) {
                return new AsyncSemaphore(1);
            }

            @Mock
            CompletableFuture<PubSubConnectionEntry> subscribeNoTimeout(
                    Codec codec, String channelName,
                    AsyncSemaphore semaphore, RedisPubSubListener<?>... listeners) {
                sRef.set(new CompletableFuture<>());
                return sRef.get();
            }
        };
        new Expectations() {{
            publishSubscribeService.unsubscribeLocked((ChannelName) any);
            result = CompletableFuture.completedFuture(null);
        }};

        CompletableFuture<RedissonLockEntry> newPromise = lockPubSub.subscribe("test", channelName.toString());
        // the subscription is made, and the caller stops waiting before it is handed over
        sRef.get().whenComplete((r, e) -> newPromise.cancel(false));
        sRef.get().complete(connectionEntry);

        assertTrue(newPromise.isCancelled());
        // the caller's hold was the only one: the channel is unsubscribed
        new Verifications() {{
            publishSubscribeService.unsubscribeLocked(channelName);
            times = 1;
        }};
    }

    @Test
    public void testHoldReleasedIfJoiningCallerStopsWaitingBeforeHandover(@Mocked PubSubConnectionEntry connectionEntry) {
        String channel = "redisson_lock__channel__test";
        AsyncSemaphore channelLock = new AsyncSemaphore(1);
        AtomicReference<CompletableFuture<PubSubConnectionEntry>> sRef = new AtomicReference<>();
        new MockUp<PublishSubscribeService>() {

            @Mock
            AsyncSemaphore getSemaphore(ChannelName channelName) {
                return channelLock;
            }

            @Mock
            CompletableFuture<PubSubConnectionEntry> subscribeNoTimeout(
                    Codec codec, String channelName,
                    AsyncSemaphore semaphore, RedisPubSubListener<?>... listeners) {
                sRef.set(new CompletableFuture<>());
                return sRef.get();
            }
        };
        new Expectations() {{
            publishSubscribeService.unsubscribeLocked((ChannelName) any);
            result = CompletableFuture.completedFuture(null);
        }};

        // the first caller makes the subscription. The fake doesn't release the channel lock, so it stays taken
        CompletableFuture<RedissonLockEntry> first = lockPubSub.subscribe("test", channel);
        sRef.get().complete(connectionEntry);
        RedissonLockEntry entry = first.join();

        // the second caller queues for the channel lock and stops waiting right after the isDone() check
        AtomicReference<CompletableFuture<RedissonLockEntry>> secondRef = new AtomicReference<>();
        new MockUp<RedissonLockEntry>() {
            @Mock
            void acquire(Invocation invocation, int permits) {
                if (secondRef.get() != null) {
                    secondRef.get().cancel(false);
                }
                invocation.proceed(permits);
            }
        };
        CompletableFuture<RedissonLockEntry> second = lockPubSub.subscribe("test", channel);
        secondRef.set(second);
        channelLock.release();
        assertTrue(second.isCancelled());

        // the first caller leaves: nobody holds the entry, and the channel is unsubscribed
        lockPubSub.unsubscribe(entry, "test", channel);
        assertEquals(0, entry.acquired());
        new Verifications() {{
            publishSubscribeService.unsubscribeLocked(new ChannelName(channel));
            times = 1;
        }};
    }

    @Test
    public void testCallerIsNotFailedByAnotherCallerThatStopsWaiting(@Mocked PubSubConnectionEntry connectionEntry) {
        String channel = "redisson_lock__channel__test";
        AsyncSemaphore channelLock = new AsyncSemaphore(1);
        AtomicReference<CompletableFuture<RedissonLockEntry>> firstRef = new AtomicReference<>();
        AtomicReference<CompletableFuture<RedissonLockEntry>> secondRef = new AtomicReference<>();
        new MockUp<PublishSubscribeService>() {

            @Mock
            AsyncSemaphore getSemaphore(ChannelName channelName) {
                return channelLock;
            }

            @Mock
            CompletableFuture<PubSubConnectionEntry> subscribeNoTimeout(
                    Codec codec, String channelName,
                    AsyncSemaphore semaphore, RedisPubSubListener<?>... listeners) throws InterruptedException {
                // as the service does for a channel that is already subscribed on the connection:
                // the subscription is complete and the channel lock is released before this method returns
                CompletableFuture<PubSubConnectionEntry> s = CompletableFuture.completedFuture(connectionEntry);
                semaphore.release();

                // the first caller's wait time ends, and a second caller takes the channel lock on another thread
                firstRef.get().cancel(false);
                Thread other = new Thread(() -> secondRef.set(lockPubSub.subscribe("test", channel)));
                other.start();
                other.join();
                return s;
            }
        };

        // the channel lock is taken, so the first caller queues and has its future before its turn comes
        channelLock.acquire().join();
        CompletableFuture<RedissonLockEntry> first = lockPubSub.subscribe("test", channel);
        firstRef.set(first);
        channelLock.release();

        assertTrue(first.isCancelled());
        // the second caller didn't stop waiting: it gets the subscription and holds it alone
        assertTrue(secondRef.get().isDone());
        assertFalse(secondRef.get().isCompletedExceptionally());
        assertEquals(1, secondRef.get().join().acquired());
    }

    @Test
    public void testSubscribeNoTimeoutReleasesSemaphoreIfEntryIsMissing(@Mocked ServiceManager serviceManager) {
        String channelName = "redisson_lock__channel__test";
        AsyncSemaphore semaphore = new AsyncSemaphore(1);
        CompletableFuture<PubSubConnectionEntry> failedFuture = new CompletableFuture<>();
        failedFuture.completeExceptionally(new RedisNodeNotFoundException("missing node"));
        ConnectionManager connectionManager = (ConnectionManager) Proxy.newProxyInstance(
                ConnectionManager.class.getClassLoader(), new Class[] {ConnectionManager.class},
                (proxy, method, args) -> {
                    if ("getServiceManager".equals(method.getName())) {
                        return serviceManager;
                    }
                    if ("calcSlot".equals(method.getName())) {
                        return 1;
                    }
                    if ("getWriteEntry".equals(method.getName())) {
                        // Return null to simulate the case where the Redis node is unavailable
                        return null;
                    }
                    return null;
                });

        new Expectations() {{
            serviceManager.getConfig();
            result = new MasterSlaveServersConfig();
            serviceManager.createNodeNotFoundFuture(channelName, 1);
            result = failedFuture;
        }};

        PublishSubscribeService service = new PublishSubscribeService(connectionManager);

        // Simulate the caller already holding the semaphore permit, subscribeNoTimeout should return it when no master node exists.
        semaphore.acquire().join();
        CompletableFuture<Void> waiter = semaphore.acquire();
        assertFalse(waiter.isDone());

        CompletableFuture<PubSubConnectionEntry> subscribeFuture = service.subscribeNoTimeout(
                LongCodec.INSTANCE, channelName, semaphore, new BaseRedisPubSubListener());

        assertSame(failedFuture, subscribeFuture);
        assertTrue(subscribeFuture.isCompletedExceptionally());
        assertTrue(waiter.isDone());
    }

    @Test
    public void testSynchronousSubscribeFailureReleasesSemaphore(
            @Mocked RedisPubSubConnection connection, @Mocked ServiceManager serviceManager) {
        ChannelName channelName = new ChannelName("redisson_lock__channel__test");
        ConnectionManager connectionManager = (ConnectionManager) Proxy.newProxyInstance(
                ConnectionManager.class.getClassLoader(), new Class[] {ConnectionManager.class},
                (proxy, method, args) -> {
                    if ("getServiceManager".equals(method.getName())) {
                        return serviceManager;
                    }
                    if ("getSubscribeService".equals(method.getName())) {
                        return publishSubscribeService;
                    }
                    return null;
                });

        new Expectations() {{
            serviceManager.getConfig();
            result = new MasterSlaveServersConfig();
            connection.ssubscribe((CompletableFuture<Void>) any, (Codec) any, (ChannelName[]) any);
            result = new NullPointerException("codec is null");
            publishSubscribeService.unsubscribe((ChannelName) any, (PubSubConnectionEntry) any, (PubSubType) any);
            result = CompletableFuture.completedFuture(null);
        }};

        PubSubConnectionEntry entry = new PubSubConnectionEntry(connection, connectionManager, null);
        AsyncSemaphore semaphore = new AsyncSemaphore(1);
        semaphore.acquire().join();
        CompletableFuture<Void> waiter = semaphore.acquire();
        assertFalse(waiter.isDone());

        CompletableFuture<PubSubConnectionEntry> promise = new CompletableFuture<>();
        entry.subscribe(LongCodec.INSTANCE, Collections.singletonList(channelName), promise,
                PubSubType.SSUBSCRIBE, semaphore, new RedisPubSubListener[] {new BaseRedisPubSubListener()});

        assertTrue(promise.isCompletedExceptionally());
        assertTrue(waiter.isDone());
    }
}
