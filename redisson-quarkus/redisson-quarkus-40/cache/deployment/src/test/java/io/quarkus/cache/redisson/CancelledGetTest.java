package io.quarkus.cache.redisson;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import jakarta.inject.Inject;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

import io.quarkus.cache.Cache;
import io.quarkus.cache.CacheName;
import io.quarkus.test.QuarkusExtensionTest;
import io.quarkus.test.common.WithTestResource;
import io.smallrye.mutiny.subscription.Cancellable;

/**
 * A get() cancelled while it waits for the key's lock, as @CacheResult's lockTimeout cancels it, doesn't leave the
 * lock held. The first cache goes through RMap.computeIfAbsentAsync(), the second through the expire-after-access path.
 */
@WithTestResource(RedisTestResource.class)
public class CancelledGetTest {

    @RegisterExtension
    static final QuarkusExtensionTest TEST = new QuarkusExtensionTest()
            .overrideConfigKey("quarkus.cache.redisson.cancelledAccessed.expire-after-access", "60s");

    @Inject
    @CacheName("cancelled")
    Cache cancelled;

    @Inject
    @CacheName("cancelledAccessed")
    Cache cancelledAccessed;

    @Inject
    RedissonClient redisson;

    @Test
    public void testCancelledGet() throws Exception {
        assertLockReleasedAfterCancelledGet(cancelled, redisson.getMap("cancelled").getLock("key"));
    }

    @Test
    public void testCancelledGetOfExpireAfterAccess() throws Exception {
        assertLockReleasedAfterCancelledGet(cancelledAccessed, redisson.getMapCache("cancelledAccessed").getLock("key"));
    }

    private static void assertLockReleasedAfterCancelledGet(Cache cache, RLock lock) throws Exception {
        CountDownLatch loading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        // run on another thread, as the lock owner is the calling thread and the second get must wait for the lock
        CompletableFuture<String> first = CompletableFuture.supplyAsync(() -> cache.get("key", key -> {
            loading.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return "first";
        }).await().atMost(Duration.ofSeconds(30)));
        assertTrue(loading.await(10, TimeUnit.SECONDS));

        Cancellable second = cache.get("key", key -> "second").subscribe().with(value -> { }, e -> { });
        // long enough for its lock request to be waiting
        Thread.sleep(500);
        second.cancel();
        release.countDown();
        assertEquals("first", first.get(30, TimeUnit.SECONDS));

        // The cancelled request takes the lock once the first releases it, so the lock is briefly free in between:
        // check after the second has had ample time to take it and, unless it is left held, give it back.
        Thread.sleep(2000);
        assertFalse(lock.isLocked());
    }

}
