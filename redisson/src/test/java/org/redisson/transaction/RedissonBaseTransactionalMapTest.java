package org.redisson.transaction;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.redisson.RedisDockerTest;
import org.redisson.api.RMap;
import org.redisson.api.RTransaction;
import org.redisson.api.TransactionOptions;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

public abstract class RedissonBaseTransactionalMapTest extends RedisDockerTest {

    protected abstract RMap<String, String> getMap();
    
    protected abstract RMap<String, String> getTransactionalMap(RTransaction transaction);
    
    @Test
    public void testParallel(){
        Assertions.assertThrows(TransactionTimeoutException.class, () -> {
            RMap<Integer, String> m = redisson.getMap("test");
            m.put(1, "test");

            RTransaction transaction1 = redisson.createTransaction(TransactionOptions.defaults().timeout(10, TimeUnit.SECONDS));
            RMap<Integer, String> map1 = transaction1.getMap("put_test");
            map1.remove(1);

            RTransaction transaction2 = redisson.createTransaction(TransactionOptions.defaults());
            RMap<Integer, String> map2 = transaction2.getMap("put_test");
            map2.put(1,"aryan");

            try {
                transaction2.commit();
                Assertions.fail();
            } catch (TransactionTimeoutException e) {
                // skip
            }

            transaction1.commit();
            assertThat(m.size()).isZero();
        });
    }
    
    @Test
    public void testGetAll() {
        RMap<String, String> m = getMap();
        m.put("1", "2");
        m.put("3", "4");
        
        RTransaction t = redisson.createTransaction(TransactionOptions.defaults());
        RMap<String, String> map = getTransactionalMap(t);
        assertThat(map.getAll(new HashSet<String>(Arrays.asList("1", "3"))).values()).containsOnly("2", "4");
        
        t.commit();
    }
    
    @Test
    public void testFastPut() throws InterruptedException {
        ExecutorService executor = Executors.newFixedThreadPool(2000);
        for (int i = 0; i < 2000; i++) {
            executor.submit(() -> {
                for (int j = 0; j < 100; j++) {
                    RTransaction t = redisson.createTransaction(TransactionOptions.defaults());
                    RMap<String, String> map = getTransactionalMap(t);
                    map.fastPut("1", "1");
                    t.commit();
                }
            });
        }
        
        executor.shutdown();
        assertThat(executor.awaitTermination(2, TimeUnit.MINUTES)).isTrue();
    }
    
    
    @Test
    public void testPutAll() {
        RMap<String, String> m = getMap();
        m.put("1", "2");
        m.put("3", "4");
        
        RTransaction t = redisson.createTransaction(TransactionOptions.defaults());
        RMap<String, String> map = getTransactionalMap(t);
        Map<String, String> putMap = new HashMap<String, String>();
        putMap.put("4", "5");
        putMap.put("6", "7");
        map.putAll(putMap);
        assertThat(m.keySet()).containsOnly("1", "3");
        
        t.commit();
        
        assertThat(m.keySet()).containsOnly("1", "3", "4", "6");
    }

    @Test
    public void testKeySet() {
        RMap<String, String> m = getMap();
        m.put("1", "2");
        m.put("3", "4");
        
        RTransaction t = redisson.createTransaction(TransactionOptions.defaults());
        RMap<String, String> map = getTransactionalMap(t);
        map.remove("3");
        assertThat(map.keySet()).containsOnly("1");
        
        assertThat(m.keySet()).containsOnly("1", "3");
    }
    
    @Test
    public void testReplace2() {
        RMap<String, String> m = getMap();
        m.put("1", "2");
        m.put("3", "4");
        
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RMap<String, String> map = getTransactionalMap(transaction);
        assertThat(map.replace("3", "4", "10")).isTrue();
        assertThat(map.replace("1", "1", "3")).isFalse();
        assertThat(map.replace("3", "10", "11")).isTrue();
        
        assertThat(m.get("3")).isEqualTo("4");
        assertThat(m.get("1")).isEqualTo("2");
        assertThat(m.size()).isEqualTo(2);
        
        transaction.commit();
        
        assertThat(m.size()).isEqualTo(2);
        assertThat(m.get("3")).isEqualTo("11");
        assertThat(m.get("1")).isEqualTo("2");
    }
    
    @Test
    public void testReplace() {
        RMap<String, String> m = getMap();
        m.put("1", "2");
        m.put("3", "4");
        
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RMap<String, String> map = getTransactionalMap(transaction);
        assertThat(map.replace("3", "10")).isEqualTo("4");
        assertThat(map.replace("5", "0")).isNull();
        
        assertThat(m.get("3")).isEqualTo("4");
        assertThat(m.size()).isEqualTo(2);
        
        transaction.commit();
        
        assertThat(m.size()).isEqualTo(2);
        assertThat(m.get("3")).isEqualTo("10");
        assertThat(m.get("5")).isNull();
        
        RTransaction transaction2 = redisson.createTransaction(TransactionOptions.defaults());
        RMap<String, String> map2 = getTransactionalMap(transaction2);
        assertThat(map2.replace("3", "20")).isEqualTo("10");
        assertThat(map2.replace("3", "30")).isEqualTo("20");
        
        assertThat(m.get("3")).isEqualTo("10");
        assertThat(m.size()).isEqualTo(2);
        
        transaction2.commit();
        
        assertThat(m.get("3")).isEqualTo("30");
    }

    @Test
    public void testFastReplace() {
        RMap<String, String> m = getMap();
        m.put("1", "2");
        m.put("3", "4");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RMap<String, String> map = getTransactionalMap(transaction);
        assertThat(map.fastReplace("3", "10")).isTrue();
        assertThat(map.fastReplace("5", "0")).isFalse();
        assertThat(map.get("3")).isEqualTo("10");

        // Changes must stay local to the transaction until commit.
        assertThat(m.get("3")).isEqualTo("4");
        assertThat(m.size()).isEqualTo(2);

        transaction.rollback();

        assertThat(m.get("3")).isEqualTo("4");
        assertThat(m.get("5")).isNull();
        assertThat(m.size()).isEqualTo(2);

        RTransaction transaction2 = redisson.createTransaction(TransactionOptions.defaults());
        RMap<String, String> map2 = getTransactionalMap(transaction2);
        assertThat(map2.fastReplace("3", "20")).isTrue();
        assertThat(map2.fastReplace("3", "30")).isTrue();
        assertThat(map2.fastReplace("5", "0")).isFalse();

        assertThat(m.get("3")).isEqualTo("4");
        assertThat(m.size()).isEqualTo(2);

        transaction2.commit();

        assertThat(m.get("3")).isEqualTo("30");
        assertThat(m.get("5")).isNull();
        assertThat(m.size()).isEqualTo(2);
    }

    @Test
    public void testFastReplaceAsyncSameKeyChain() throws ExecutionException, InterruptedException, TimeoutException {
        RMap<String, String> m = getMap();
        m.put("1", "0");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RMap<String, String> map = getTransactionalMap(transaction);

        // Continuations usually run on another thread; the second write must
        // re-enter the transactional lock owned by the first write.
        Boolean replaced = map.fastReplaceAsync("1", "a")
                .thenCompose(r -> {
                    assertThat(r).isTrue();
                    return map.fastReplaceAsync("1", "b");
                })
                .thenCompose(r -> {
                    assertThat(r).isTrue();
                    return transaction.commitAsync().thenApply(v -> r);
                })
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);

        assertThat(replaced).isTrue();
        assertThat(m.get("1")).isEqualTo("b");
    }

    @Test
    public void testFastReplaceThenFastPutAsyncMissingKey() throws ExecutionException, InterruptedException, TimeoutException {
        RMap<String, String> m = getMap();

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RMap<String, String> map = getTransactionalMap(transaction);

        // Redis does not contain the key. fastReplace locks it, then fastPut on
        // another thread must re-enter with the same lock-owner thread id.
        Boolean put = map.fastReplaceAsync("1", "a")
                .thenCompose(replaced -> {
                    assertThat(replaced).isFalse();
                    return map.fastPutAsync("1", "a");
                })
                .thenCompose(r -> {
                    assertThat(r).isTrue();
                    return transaction.commitAsync().thenApply(v -> r);
                })
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);

        assertThat(put).isTrue();
        assertThat(m.get("1")).isEqualTo("a");
    }

    @Test
    public void testAsyncSameKeyCrossMethodChain() throws ExecutionException, InterruptedException, TimeoutException {
        RMap<String, String> m = getMap();
        m.put("1", "0");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RMap<String, String> map = getTransactionalMap(transaction);

        String value = map.putAsync("1", "a")
                .thenCompose(prev -> {
                    assertThat(prev).isEqualTo("0");
                    return map.fastReplaceAsync("1", "b");
                })
                .thenCompose(replaced -> {
                    assertThat(replaced).isTrue();
                    return map.replaceAsync("1", "c");
                })
                .thenCompose(prev -> {
                    assertThat(prev).isEqualTo("b");
                    return map.fastPutAsync("1", "d").thenApply(r -> prev);
                })
                .thenCompose(prev -> transaction.commitAsync().thenApply(v -> "d"))
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);

        assertThat(value).isEqualTo("d");
        assertThat(m.get("1")).isEqualTo("d");
    }

    @Test
    public void testPutThenPutAllAsyncSharedKey() throws ExecutionException, InterruptedException, TimeoutException {
        RMap<String, String> m = getMap();
        m.put("1", "0");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RMap<String, String> map = getTransactionalMap(transaction);

        Map<String, String> entries = new HashMap<>();
        entries.put("1", "b");
        entries.put("2", "c");

        // putAll must re-enter the lock taken by put on key "1" using the stored owner id.
        map.putAsync("1", "a")
                .thenCompose(prev -> {
                    assertThat(prev).isEqualTo("0");
                    return map.putAllAsync(entries);
                })
                .thenCompose(v -> transaction.commitAsync())
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);

        assertThat(m.get("1")).isEqualTo("b");
        assertThat(m.get("2")).isEqualTo("c");
    }

    @Test
    public void testFastReplaceMissingThenFastRemoveAsync() throws ExecutionException, InterruptedException, TimeoutException {
        RMap<String, String> m = getMap();

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RMap<String, String> map = getTransactionalMap(transaction);

        // Failed fastReplace still buffers a lock-owning operation. fastRemove must
        // re-enter that lock and must not unlock it early just because Redis misses the key.
        Long removed = map.fastReplaceAsync("1", "a")
                .thenCompose(replaced -> {
                    assertThat(replaced).isFalse();
                    return map.fastRemoveAsync("1", "2");
                })
                .thenCompose(count -> {
                    assertThat(count).isEqualTo(0L);
                    return transaction.commitAsync().thenApply(v -> count);
                })
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);

        assertThat(removed).isEqualTo(0L);
        assertThat(m.get("1")).isNull();
        assertThat(m.get("2")).isNull();
    }

    @Test
    public void testPutThenExpireAsyncSharedLockOwner() throws ExecutionException, InterruptedException, TimeoutException {
        RMap<String, String> m = getMap();
        m.put("1", "0");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RMap<String, String> map = getTransactionalMap(transaction);

        map.putAsync("1", "a")
                .thenCompose(prev -> {
                    assertThat(prev).isEqualTo("0");
                    return map.expireAsync(1, TimeUnit.HOURS);
                })
                .thenCompose(expired -> {
                    assertThat(expired).isTrue();
                    return transaction.commitAsync();
                })
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);

        assertThat(m.get("1")).isEqualTo("a");
        assertThat(m.remainTimeToLive()).isGreaterThan(0);
    }
    
    @Test
    public void testPutIfAbsent() {
        RMap<String, String> m = getMap();
        m.put("1", "2");
        m.put("3", "4");
        
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RMap<String, String> map = getTransactionalMap(transaction);
        assertThat(map.putIfAbsent("3", "2")).isEqualTo("4");
        assertThat(map.putIfAbsent("5", "6")).isNull();
        assertThat(map.putIfAbsent("5", "7")).isEqualTo("6");
        
        assertThat(m.get("3")).isEqualTo("4");
        assertThat(m.size()).isEqualTo(2);
        
        transaction.commit();
        
        assertThat(m.get("1")).isEqualTo("2");
        assertThat(m.get("3")).isEqualTo("4");
        assertThat(m.get("5")).isEqualTo("6");
    }

    @Test
    public void testPutIfAbsentRemove() {
        RMap<String, String> m = getMap();
        m.put("1", "2");
        m.put("3", "4");
        
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RMap<String, String> map = getTransactionalMap(transaction);
        assertThat(map.putIfAbsent("3", "2")).isEqualTo("4");
        assertThat(map.putIfAbsent("5", "6")).isNull();
        assertThat(map.putIfAbsent("5", "7")).isEqualTo("6");
        assertThat(map.remove("5")).isEqualTo("6");
        assertThat(map.putIfAbsent("5", "8")).isNull();
        
        assertThat(m.get("3")).isEqualTo("4");
        assertThat(m.size()).isEqualTo(2);
        
        transaction.commit();
        
        assertThat(m.get("1")).isEqualTo("2");
        assertThat(m.get("3")).isEqualTo("4");
        assertThat(m.get("5")).isEqualTo("8");
    }

    @Test
    public void testFastRemove() {
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RMap<String, String> map = getTransactionalMap(transaction);
        assertThat(map.fastPut("1", "2")).isTrue();
        assertThat(map.fastRemove("1")).isEqualTo(1);
        transaction.commit();
        redisson.getKeys().deleteByPattern("*redisson_unlock_latch*");
        assertThat(redisson.getKeys().count()).isZero();
    }
    
    @Test
    public void testRemove() {
        RMap<String, String> m = getMap();
        m.put("1", "2");
        m.put("3", "4");
        
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RMap<String, String> map = getTransactionalMap(transaction);
        assertThat(map.get("1")).isEqualTo("2");
        assertThat(map.remove("3")).isEqualTo("4");
        assertThat(map.remove("3")).isNull();
        assertThat(map.remove("3")).isNull();
        
        assertThat(m.get("3")).isEqualTo("4");
        
        transaction.commit();
        
        assertThat(m.get("1")).isEqualTo("2");
        assertThat(m.get("3")).isNull();
    }
    
    @Test
    public void testPut() {
        RMap<String, String> m = getMap();
        m.put("1", "2");
        m.put("3", "4");
        
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RMap<String, String> map = getTransactionalMap(transaction);
        assertThat(map.put("3", "5")).isEqualTo("4");
        assertThat(map.get("3")).isEqualTo("5");
        
        assertThat(m.get("3")).isEqualTo("4");
        
        transaction.commit();
        
        assertThat(m.get("1")).isEqualTo("2");
        assertThat(m.get("3")).isEqualTo("5");
    }
    
    @Test
    public void testPutRemove() {
        RMap<String, String> m = getMap();
        m.put("1", "2");
        m.put("3", "4");
        
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RMap<String, String> map = getTransactionalMap(transaction);
        assertThat(map.get("1")).isEqualTo("2");
        assertThat(map.remove("3")).isEqualTo("4");
        assertThat(map.put("3", "5")).isNull();
        assertThat(map.get("3")).isEqualTo("5");
        
        assertThat(m.get("3")).isEqualTo("4");
        
        transaction.commit();
        
        assertThat(m.get("1")).isEqualTo("2");
        assertThat(m.get("3")).isEqualTo("5");
    }
    
    @Test
    public void testRollback() {
        RMap<String, String> m = getMap();
        m.put("1", "2");
        m.put("3", "4");
        
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RMap<String, String> map = getTransactionalMap(transaction);
        assertThat(map.get("1")).isEqualTo("2");
        assertThat(map.remove("3")).isEqualTo("4");
        
        assertThat(m.get("3")).isEqualTo("4");
        
        transaction.rollback();

        redisson.getKeys().deleteByPattern("*redisson_unlock_latch*");
        assertThat(redisson.getKeys().count()).isEqualTo(1);
        
        assertThat(m.get("1")).isEqualTo("2");
        assertThat(m.get("3")).isEqualTo("4");
    }

    @Test
    public void testFastRemoveNonExistentKeyDoesNotLeakLock() {
        RMap<String, String> m = getMap();

        // Remove a non-existent key in a transaction and commit
        RTransaction tx1 = redisson.createTransaction(TransactionOptions.defaults().timeout(5, TimeUnit.SECONDS));
        RMap<String, String> map1 = getTransactionalMap(tx1);
        map1.fastRemove("nonexistent-key");
        tx1.commit();

        // Second transaction removing the same non-existent key should NOT timeout
        RTransaction tx2 = redisson.createTransaction(TransactionOptions.defaults().timeout(5, TimeUnit.SECONDS));
        RMap<String, String> map2 = getTransactionalMap(tx2);
        map2.fastRemove("nonexistent-key");
        tx2.commit();

        assertThat(m.size()).isZero();
    }


}
