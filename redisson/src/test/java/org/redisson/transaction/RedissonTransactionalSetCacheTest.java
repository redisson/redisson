package org.redisson.transaction;

import org.junit.jupiter.api.Test;
import org.redisson.RedisDockerTest;
import org.redisson.api.RSetCache;
import org.redisson.api.RTransaction;
import org.redisson.api.TransactionOptions;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

public class RedissonTransactionalSetCacheTest extends RedisDockerTest {

    @Test
    public void testRemoveAll() {
        RSetCache<String> s = redisson.getSetCache("test");
        s.add("1");
        s.add("3");
        
        RTransaction t = redisson.createTransaction(TransactionOptions.defaults());
        RSetCache<String> set = t.getSetCache("test");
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
        RSetCache<String> s = redisson.getSetCache("test");
        s.add("1");
        s.add("3");
        
        RTransaction t = redisson.createTransaction(TransactionOptions.defaults());
        RSetCache<String> set = t.getSetCache("test");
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
        RSetCache<String> s = redisson.getSetCache("test");
        s.add("1");
        s.add("3");
        
        RTransaction t = redisson.createTransaction(TransactionOptions.defaults());
        RSetCache<String> set = t.getSetCache("test");
        set.remove("3");
        assertThat(set).containsOnly("1");
        
        assertThat(s).containsOnly("1", "3");
    }

    @Test
    public void testAdd() {
        RSetCache<String> s = redisson.getSetCache("test");
        s.add("1");
        s.add("3");
        
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSetCache<String> set = transaction.getSetCache("test");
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
    public void testAddTTL() throws InterruptedException {
        RSetCache<String> s = redisson.getSetCache("test");
        s.add("1");
        s.add("3");
        
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSetCache<String> set = transaction.getSetCache("test");
        assertThat(set.add("4", 2, TimeUnit.SECONDS)).isTrue();
        assertThat(set.add("3")).isFalse();
        assertThat(set.contains("4")).isTrue();
        
        assertThat(s.contains("4")).isFalse();
        
        transaction.commit();
        
        assertThat(s.size()).isEqualTo(3);
        assertThat(s.contains("1")).isTrue();
        assertThat(s.contains("3")).isTrue();
        assertThat(s.contains("4")).isTrue();
        
        Thread.sleep(2000);
        
        assertThat(s.contains("4")).isFalse();
    }

    
    @Test
    public void testRemove() {
        RSetCache<String> s = redisson.getSetCache("test");
        s.add("1");
        s.add("3");
        
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSetCache<String> set = transaction.getSetCache("test");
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
    public void testAdd2() {
        RSetCache<String> s = redisson.getSetCache("test");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSetCache<String> set = transaction.getSetCache("test");

        set.add("hello");
        set.delete();
        transaction.commit();

        assertThat(s.isExists()).isFalse();
    }

    @Test
    public void testRemove2() {
        RSetCache<String> s = redisson.getSetCache("test");
        s.add("hello");
        s.add("123");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSetCache<String> set = transaction.getSetCache("test");
        set.remove("hello");
        set.delete();
        transaction.commit();

        assertThat(s.isExists()).isFalse();
    }

    @Test
    public void testAddAllCounted() {
        RSetCache<String> s = redisson.getSetCache("test");
        s.add("1");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSetCache<String> set = transaction.getSetCache("test");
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
        RSetCache<String> s = redisson.getSetCache("test");
        s.addAll(Arrays.asList("1", "2", "3"));

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSetCache<String> set = transaction.getSetCache("test");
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
        RSetCache<String> s = redisson.getSetCache("test");
        s.add("1");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSetCache<String> set = transaction.getSetCache("test");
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
        RSetCache<String> s = redisson.getSetCache("test");
        s.addAll(Arrays.asList("1", "2"));

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSetCache<String> set = transaction.getSetCache("test");
        assertThat(set.addAllCounted(Arrays.asList("3"))).isEqualTo(1);
        assertThat(set.removeAllCounted(Arrays.asList("1"))).isEqualTo(1);
        assertThat(set.tryAdd("4")).isTrue();
        transaction.rollback();

        assertThat(s).containsOnly("1", "2");
    }

    @Test
    public void testFailedTryAddReleasesLocksAtTheEnd() {
        RSetCache<String> s = redisson.getSetCache("test");
        s.add("1");

        RTransaction transaction1 = redisson.createTransaction(TransactionOptions.defaults());
        assertThat(transaction1.<String>getSetCache("test").tryAdd("1", "2")).isFalse();
        transaction1.commit();

        RTransaction transaction2 = redisson.createTransaction(TransactionOptions.defaults());
        assertThat(transaction2.<String>getSetCache("test").tryAdd("1", "2")).isFalse();
        transaction2.rollback();

        RTransaction transaction3 = redisson.createTransaction(TransactionOptions.defaults().timeout(2, TimeUnit.SECONDS));
        assertThat(transaction3.<String>getSetCache("test").tryAdd("2")).isTrue();
        transaction3.commit();

        assertThat(s).containsOnly("1", "2");
    }

    @Test
    public void testTryAddTTL() throws InterruptedException {
        RSetCache<String> s = redisson.getSetCache("test");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSetCache<String> set = transaction.getSetCache("test");
        assertThat(set.tryAdd(1, TimeUnit.SECONDS, "1", "2")).isTrue();
        assertThat(s.size()).isZero();
        transaction.commit();

        assertThat(s).containsOnly("1", "2");

        Thread.sleep(1500);

        assertThat(s.contains("1")).isFalse();
        assertThat(s.contains("2")).isFalse();
    }

    @Test
    public void testBulkOperationsAfterDelete() {
        RSetCache<String> s = redisson.getSetCache("test");
        s.add("1");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSetCache<String> set = transaction.getSetCache("test");
        assertThat(set.delete()).isTrue();
        assertThat(set.removeAllCounted(Arrays.asList("1"))).isZero();
        assertThat(set.tryAdd("1")).isTrue();
        transaction.commit();

        assertThat(s).containsOnly("1");
    }

    @Test
    public void testContainsAfterRemoval() {
        RSetCache<String> s = redisson.getSetCache("test");
        s.addAll(Arrays.asList("1", "2"));

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RSetCache<String> set = transaction.getSetCache("test");
        assertThat(set.removeAllCounted(Arrays.asList("1"))).isEqualTo(1);
        assertThat(set.contains("1")).isFalse();
        assertThat(set.contains("2")).isTrue();
        transaction.commit();

        assertThat(s).containsOnly("2");
    }

    @Test
    public void testFailedTryAddKeepsLocksUntilCommit() {
        RSetCache<String> s = redisson.getSetCache("test");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults().timeout(5, TimeUnit.MINUTES));
        RSetCache<String> set = transaction.getSetCache("test");
        assertThat(set.tryAdd("1")).isTrue();
        assertThat(set.tryAdd("1", "2")).isFalse();

        assertThat(redisson.getKeys().getKeysStream())
                .filteredOn(k -> k.endsWith(":lock"))
                .hasSize(2)
                .allSatisfy(k -> assertThat(redisson.getKeys().remainTimeToLive(k)).isGreaterThan(TimeUnit.MINUTES.toMillis(4)));

        transaction.commit();

        assertThat(s).containsOnly("1");
    }

}
