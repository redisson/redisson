package org.redisson.transaction;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.redisson.RedisDockerTest;
import org.redisson.api.RFuture;
import org.redisson.api.RSet;
import org.redisson.api.RTransaction;
import org.redisson.api.TransactionOptions;

import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

public class RedissonTransactionalSetTest extends RedisDockerTest {

    @Test
    public void testRemoveAll() {
        RSet<String> s = redisson.getSet("test");
        s.add("1");
        s.add("3");
        
        RTransaction t = redisson.createTransaction(TransactionOptions.defaults());
        RSet<String> set = t.getSet("test");
        Set<String> putSet = new HashSet<String>();
        putSet.add("4");
        putSet.add("3");
        set.removeAll(putSet);
        assertThat(s).containsOnly("1", "3");
        assertThat(set).containsOnly("1");
        
        t.commit();
        
        assertThat(s).containsOnly("1");
    }
    
    @Test
    public void testPutAll() {
        RSet<String> s = redisson.getSet("test");
        s.add("1");
        s.add("3");
        
        RTransaction t = redisson.createTransaction(TransactionOptions.defaults());
        RSet<String> set = t.getSet("test");
        Set<String> putSet = new HashSet<String>();
        putSet.add("4");
        putSet.add("6");
        set.addAll(putSet);
        assertThat(s).containsOnly("1", "3");
        assertThat(set).containsOnly("1", "3", "4", "6");
        
        t.commit();
        
        assertThat(s).containsOnly("1", "3", "4", "6");
    }
    
    @Test
    public void testKeySet() {
        RSet<String> s = redisson.getSet("test");
        s.add("1");
        s.add("3");
        
        RTransaction t = redisson.createTransaction(TransactionOptions.defaults());
        RSet<String> set = t.getSet("test");
        set.remove("3");
        assertThat(set).containsOnly("1");
        
        assertThat(s).containsOnly("1", "3");
    }

    @Test
    public void testAdd() {
        RSet<String> s = redisson.getSet("test");
        s.add("1");
        s.add("3");
        
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSet<String> set = transaction.getSet("test");
        assertThat(set.add("4")).isTrue();
        assertThat(set.add("3")).isFalse();
        assertThat(set.contains("4")).isTrue();
        
        assertThat(s.contains("4")).isFalse();
        
        transaction.commit();
        
        assertThat(s.size()).isEqualTo(3);
        assertThat(s.contains("1")).isTrue();
        assertThat(s.contains("3")).isTrue();
        assertThat(s.contains("4")).isTrue();
    }
    
    @Test
    public void testRemove() {
        RSet<String> s = redisson.getSet("test");
        s.add("1");
        s.add("3");
        
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSet<String> set = transaction.getSet("test");
        assertThat(set.contains("1")).isTrue();
        assertThat(set.remove("3")).isTrue();
        assertThat(set.remove("3")).isFalse();
        assertThat(set.remove("3")).isFalse();
        
        assertThat(s.contains("3")).isTrue();
        
        transaction.commit();
        
        assertThat(s.size()).isEqualTo(1);
        assertThat(s.contains("1")).isTrue();
        assertThat(s.contains("3")).isFalse();
    }

    @Test
    public void testExpire() throws InterruptedException {
        RSet<String> s = redisson.getSet("test");
        s.add("123");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSet<String> set = transaction.getSet("test");
        assertThat(set.clearExpire()).isFalse();
        assertThat(set.expire(Duration.ofSeconds(2))).isTrue();
        assertThat(set.clearExpire()).isTrue();
        transaction.commit();

        Thread.sleep(2200);

        assertThat(s).containsOnly("123");

        RTransaction transaction2 = redisson.createTransaction(TransactionOptions.defaults());
        RSet<String> set2 = transaction2.getSet("test");
        assertThat(set2.expire(Duration.ofSeconds(1))).isTrue();
        transaction2.commit();

        Thread.sleep(1100);
        assertThat(s.isExists()).isFalse();
    }

    @Test
    public void testAdd2() {
        RSet<String> s = redisson.getSet("test");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSet<String> set = transaction.getSet("test");

        set.add("hello");
        set.delete();
        transaction.commit();

        assertThat(s.isExists()).isFalse();
    }

    @Test
    public void testRemove2() {
        RSet<String> s = redisson.getSet("test");
        s.add("hello");
        s.add("123");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSet<String> set = transaction.getSet("test");
        set.remove("hello");
        set.delete();
        transaction.commit();

        assertThat(s.isExists()).isFalse();
    }

    @Test
    public void testAddAllCounted() {
        RSet<String> s = redisson.getSet("test");
        s.add("1");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSet<String> set = transaction.getSet("test");
        assertThat(set.addAllCounted(Arrays.asList())).isZero();
        assertThat(set.addAllCounted(Arrays.asList("1", "2", "3", "3"))).isEqualTo(2);
        assertThat(set.addAllCounted(Arrays.asList("3", "4"))).isEqualTo(1);
        assertThat(set).containsOnly("1", "2", "3", "4");
        assertThat(s).containsOnly("1");

        transaction.commit();

        assertThat(s).containsOnly("1", "2", "3", "4");
    }

    @Test
    public void testRemoveAllCounted() {
        RSet<String> s = redisson.getSet("test");
        s.addAll(Arrays.asList("1", "2", "3"));

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSet<String> set = transaction.getSet("test");
        assertThat(set.add("4")).isTrue();
        assertThat(set.removeAllCounted(Arrays.asList())).isZero();
        assertThat(set.removeAllCounted(Arrays.asList("1", "1", "4", "5"))).isEqualTo(2);
        assertThat(set.removeAllCounted(Arrays.asList("1", "2"))).isEqualTo(1);
        assertThat(set).containsOnly("3");
        assertThat(s).containsOnly("1", "2", "3");

        transaction.commit();

        assertThat(s).containsOnly("3");
    }

    @Test
    public void testTryAdd() {
        RSet<String> s = redisson.getSet("test");
        s.add("1");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSet<String> set = transaction.getSet("test");
        assertThat(set.tryAdd("1", "2")).isFalse();
        assertThat(set.tryAdd("2", "3", "3")).isTrue();
        assertThat(set.tryAdd("3", "4")).isFalse();
        assertThat(set).containsOnly("1", "2", "3");
        assertThat(s).containsOnly("1");

        transaction.commit();

        assertThat(s).containsOnly("1", "2", "3");
    }

    @Test
    public void testRollbackBulkOperations() {
        RSet<String> s = redisson.getSet("test");
        s.addAll(Arrays.asList("1", "2"));

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSet<String> set = transaction.getSet("test");
        assertThat(set.addAllCounted(Arrays.asList("3"))).isEqualTo(1);
        assertThat(set.removeAllCounted(Arrays.asList("1"))).isEqualTo(1);
        assertThat(set.tryAdd("4")).isTrue();
        transaction.rollback();

        assertThat(s).containsOnly("1", "2");
    }

    @Test
    public void testFailedTryAddReleasesLocksAtTheEnd() {
        RSet<String> s = redisson.getSet("test");
        s.add("1");

        RTransaction transaction1 = redisson.createTransaction(TransactionOptions.defaults());
        assertThat(transaction1.<String>getSet("test").tryAdd("1", "2")).isFalse();
        transaction1.commit();

        RTransaction transaction2 = redisson.createTransaction(TransactionOptions.defaults());
        assertThat(transaction2.<String>getSet("test").tryAdd("1", "2")).isFalse();
        transaction2.rollback();

        RTransaction transaction3 = redisson.createTransaction(TransactionOptions.defaults().timeout(2, TimeUnit.SECONDS));
        assertThat(transaction3.<String>getSet("test").tryAdd("2")).isTrue();
        transaction3.commit();

        assertThat(s).containsOnly("1", "2");
    }

    @Test
    public void testBulkOperationsAfterDelete() {
        RSet<String> s = redisson.getSet("test");
        s.add("1");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSet<String> set = transaction.getSet("test");
        assertThat(set.delete()).isTrue();
        assertThat(set.removeAllCounted(Arrays.asList("1"))).isZero();
        assertThat(set.tryAdd("1")).isTrue();
        transaction.commit();

        assertThat(s).containsOnly("1");
    }

    @Test
    public void testContainsAfterRemoval() {
        RSet<String> s = redisson.getSet("test");
        s.addAll(Arrays.asList("1", "2"));

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSet<String> set = transaction.getSet("test");
        assertThat(set.removeAllCounted(Arrays.asList("1"))).isEqualTo(1);
        assertThat(set.contains("1")).isFalse();
        assertThat(set.contains("2")).isTrue();
        transaction.commit();

        assertThat(s).containsOnly("2");
    }

    @Test
    public void testFailedTryAddKeepsLocksUntilCommit() {
        RSet<String> s = redisson.getSet("test");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults().timeout(5, TimeUnit.MINUTES));
        RSet<String> set = transaction.getSet("test");
        assertThat(set.tryAdd("1")).isTrue();
        assertThat(set.tryAdd("1", "2")).isFalse();

        assertThat(redisson.getKeys().getKeysStream())
                .filteredOn(k -> k.endsWith(":lock"))
                .hasSize(2)
                .allSatisfy(k -> assertThat(redisson.getKeys().remainTimeToLive(k)).isGreaterThan(TimeUnit.MINUTES.toMillis(4)));

        transaction.commit();

        assertThat(s).containsOnly("1");
    }

    @Test
    public void testBulkOperationsAfterDeleteAndAdd() {
        RSet<String> s = redisson.getSet("test");
        s.addAll(Arrays.asList("1", "2", "3", "4"));

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSet<String> set = transaction.getSet("test");
        assertThat(set.delete()).isTrue();
        assertThat(set.tryAdd("1")).isTrue();
        assertThat(set.tryAdd("2")).isTrue();
        assertThat(set.addAllCounted(Arrays.asList("2", "3"))).isEqualTo(1);
        assertThat(set.removeAllCounted(Arrays.asList("3", "4"))).isEqualTo(1);
        transaction.commit();

        assertThat(s).containsOnly("1", "2");
    }

    @Test
    public void testTryAddAfterClear() {
        RSet<String> s = redisson.getSet("test");
        s.addAll(Arrays.asList("1", "2"));

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSet<String> set = transaction.getSet("test");
        set.clear();
        assertThat(set.tryAdd("1")).isTrue();
        set.clear();
        assertThat(set.tryAdd("1")).isTrue();
        assertThat(set.tryAdd("2")).isTrue();
        transaction.commit();

        assertThat(s).containsOnly("1", "2");
    }

    @ParameterizedTest
    @ValueSource(longs = {5000, -1})
    @Timeout(20)
    public void testBulkOperationsInDifferentThreads(long timeout) throws Exception {
        RSet<String> s = redisson.getSet("test");
        s.add("1");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults().timeout(timeout, TimeUnit.MILLISECONDS));
        RSet<String> set = transaction.getSet("test");
        assertThat(inNewThread(() -> set.tryAddAsync("2", "3"))).isTrue();
        assertThat(inNewThread(() -> set.tryAddAsync("1", "2"))).isFalse();
        assertThat(inNewThread(() -> set.addAllCountedAsync(Arrays.asList("1", "2", "4")))).isEqualTo(1);
        assertThat(inNewThread(() -> set.removeAllCountedAsync(Arrays.asList("1", "2")))).isEqualTo(2);

        RTransaction otherTransaction = redisson.createTransaction(TransactionOptions.defaults().timeout(500, TimeUnit.MILLISECONDS));
        RFuture<Boolean> blocked = otherTransaction.<String>getSet("test").tryAddAsync("4");
        Thread.sleep(300);
        assertThat(blocked.isDone()).isFalse();

        transaction.commit();
        blocked.get();
        otherTransaction.rollback();

        assertThat(s).containsOnly("3", "4");
        assertThat(redisson.getKeys().getKeysStream()).noneMatch(k -> k.endsWith(":lock"));
    }

    private <T> T inNewThread(Supplier<RFuture<T>> call) throws Exception {
        FutureTask<T> task = new FutureTask<>(() -> call.get().get());
        new Thread(task).start();
        return task.get();
    }

}
