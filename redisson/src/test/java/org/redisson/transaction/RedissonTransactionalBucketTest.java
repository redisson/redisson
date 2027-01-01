package org.redisson.transaction;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.redisson.RedisDockerTest;
import org.redisson.Redisson;
import org.redisson.api.*;
import org.redisson.config.Config;
import org.redisson.config.NameMapper;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

public class RedissonTransactionalBucketTest extends RedisDockerTest {

    @Test
    public void testNameMapper() {
        Config c = createConfig();
        c.useSingleServer().setNameMapper(new NameMapper() {
            @Override
            public String map(String name) {
                return name + ":mysuffix";
            }

            @Override
            public String unmap(String name) {
                return name.replace(":mysuffix", "");
            }
        });
        RedissonClient redisson = Redisson.create(c);

        RTransaction t = redisson.createTransaction(TransactionOptions.defaults());
        t.getBucket("test").set("1");
        t.commit();

        assertThat(redisson.getBucket("test").get()).isEqualTo("1");

        redisson.shutdown();
    }

    @Test
    public void testTimeout() throws InterruptedException {
        RBucket<String> b = redisson.getBucket("test");
        b.set("123");
        
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults().timeout(3, TimeUnit.SECONDS));
        RBucket<String> bucket = transaction.getBucket("test");
        bucket.set("234");
        
        Thread.sleep(4000);
        
        try {
            transaction.commit();
            Assertions.fail();
        } catch (TransactionException e) {
            // skip
        }
        
        Thread.sleep(1000);
        
        assertThat(b.get()).isEqualTo("123");
    }
    
    @Test
    public void testSet() {
        RBucket<String> b = redisson.getBucket("test");
        b.set("123");
        
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RBucket<String> bucket = transaction.getBucket("test");
        assertThat(bucket.get()).isEqualTo("123");
        bucket.set("234");
        assertThat(bucket.get()).isEqualTo("234");

        transaction.commit();

        redisson.getKeys().deleteByPattern("*redisson_unlock_latch*");
        assertThat(redisson.getKeys().count()).isEqualTo(1);
        assertThat(b.get()).isEqualTo("234");
    }

    @Test
    public void testSetDuration() throws InterruptedException {
        RBucket<String> b = redisson.getBucket("test");
        b.set("123");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RBucket<String> bucket = transaction.getBucket("test");
        bucket.set("234", Duration.ofSeconds(2));
        assertThat(bucket.get()).isEqualTo("234");
        assertThat(b.get()).isEqualTo("123");
        transaction.commit();

        assertThat(b.get()).isEqualTo("234");
        Thread.sleep(2200);
        assertThat(b.get()).isNull();
    }

    @Test
    public void testExpire() throws InterruptedException {
        RBucket<String> b = redisson.getBucket("test");
        b.set("123");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RBucket<String> bucket = transaction.getBucket("test");
        assertThat(bucket.clearExpire()).isFalse();
        assertThat(bucket.expire(Duration.ofSeconds(2))).isTrue();
        assertThat(bucket.clearExpire()).isTrue();
        transaction.commit();

        Thread.sleep(2200);

        assertThat(b.get()).isEqualTo("123");

        RTransaction transaction2 = redisson.createTransaction(TransactionOptions.defaults());
        RBucket<String> bucket2 = transaction2.getBucket("test");
        assertThat(bucket2.expire(Duration.ofSeconds(1))).isTrue();
        transaction2.commit();

        Thread.sleep(1100);
        assertThat(b.get()).isNull();
    }

    @Test
    public void testGetAndSet() {
        RBucket<String> b = redisson.getBucket("test");
        b.set("123");
        
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RBucket<String> bucket = transaction.getBucket("test");
        assertThat(bucket.getAndSet("0")).isEqualTo("123");
        assertThat(bucket.get()).isEqualTo("0");
        assertThat(bucket.getAndSet("324")).isEqualTo("0");
        
        transaction.commit();

        redisson.getKeys().deleteByPattern("*redisson_unlock_latch*");
        assertThat(redisson.getKeys().count()).isEqualTo(1);
        assertThat(b.get()).isEqualTo("324");
    }
    
    @Test
    public void testCompareAndSet() {
        RBucket<String> b = redisson.getBucket("test");
        b.set("123");
        
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RBucket<String> bucket = transaction.getBucket("test");
        assertThat(bucket.compareAndSet("0", "434")).isFalse();
        assertThat(bucket.get()).isEqualTo("123");
        assertThat(bucket.compareAndSet("123", "232")).isTrue();
        assertThat(bucket.get()).isEqualTo("232");
        
        transaction.commit();

        redisson.getKeys().deleteByPattern("*redisson_unlock_latch*");
        assertThat(redisson.getKeys().count()).isEqualTo(1);
        assertThat(b.get()).isEqualTo("232");
    }
    
    @Test
    public void testTrySet() {
        RBucket<String> b = redisson.getBucket("test");
        b.set("123");
        
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RBucket<String> bucket = transaction.getBucket("test");
        assertThat(bucket.trySet("0")).isFalse();
        assertThat(bucket.delete()).isTrue();
        assertThat(bucket.trySet("324")).isTrue();
        assertThat(bucket.trySet("43")).isFalse();
        
        transaction.commit();

        redisson.getKeys().deleteByPattern("*redisson_unlock_latch*");
        assertThat(redisson.getKeys().count()).isEqualTo(1);
        assertThat(b.get()).isEqualTo("324");
    }
    
    @Test
    public void testGetAndRemove() {
        RBucket<String> m = redisson.getBucket("test");
        m.set("123");
        
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RBucket<String> set = transaction.getBucket("test");
        assertThat(set.get()).isEqualTo("123");
        assertThat(set.size()).isEqualTo(4);
        assertThat(set.getAndDelete()).isEqualTo("123");
        assertThat(set.size()).isEqualTo(0);
        assertThat(set.get()).isNull();
        assertThat(set.getAndDelete()).isNull();
        
        transaction.commit();

        redisson.getKeys().deleteByPattern("*redisson_unlock_latch*");
        assertThat(redisson.getKeys().count()).isEqualTo(0);
        assertThat(m.get()).isNull();
    }
    
    @Test
    public void testRollback() {
        RBucket<Object> b = redisson.getBucket("test");
        b.set("1234");
        
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RBucket<Object> bucket = transaction.getBucket("test");
        assertThat(bucket.get()).isEqualTo("1234");
        assertThat(bucket.getAndDelete()).isEqualTo("1234");
        
        assertThat(b.get()).isEqualTo("1234");
        
        transaction.rollback();

        redisson.getKeys().deleteByPattern("*redisson_unlock_latch*");
        assertThat(redisson.getKeys().count()).isEqualTo(1);
        
        assertThat(b.get()).isEqualTo("1234");
    }

    @Test
    public void testRollback2() {
        String key = "TRANS_TEST";
        RBucket<Object> b = redisson.getBucket(key);
        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());

        redisson.getKeys().delete(key);

        RBucket<String> bucket = transaction.getBucket(key);
        bucket.set("1");
        bucket.set("2");
        bucket.set("3");
        bucket.set("4");
        bucket.set("5");
        bucket.setIfAbsent("LAST_VALUE");
        transaction.rollback();

        assertThat(b.get()).isNull();
    }

    @Test
    public void testGetAndSetDuration() {
        RBucket<String> b = redisson.getBucket("test");
        b.set("123");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RBucket<String> bucket = transaction.getBucket("test");
        assertThat(bucket.getAndSet("0", Duration.ofMinutes(1))).isEqualTo("123");
        assertThat(bucket.get()).isEqualTo("0");
        assertThat(bucket.getAndSet("324", Duration.ofMinutes(5))).isEqualTo("0");
        assertThat(b.get()).isEqualTo("123");
        assertThat(b.remainTimeToLive()).isEqualTo(-1);

        transaction.commit();

        redisson.getKeys().deleteByPattern("*redisson_unlock_latch*");
        assertThat(redisson.getKeys().count()).isEqualTo(1);
        assertThat(b.get()).isEqualTo("324");
        assertThat(b.remainTimeToLive()).isBetween(Duration.ofMinutes(4).toMillis(), Duration.ofMinutes(5).toMillis());
    }

    @Test
    public void testGetAndSetDurationRollback() {
        RBucket<String> b = redisson.getBucket("test");
        b.set("123");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RBucket<String> bucket = transaction.getBucket("test");
        assertThat(bucket.getAndSet("0", Duration.ofMinutes(5))).isEqualTo("123");
        transaction.rollback();

        redisson.getKeys().deleteByPattern("*redisson_unlock_latch*");
        assertThat(redisson.getKeys().count()).isEqualTo(1);
        assertThat(b.get()).isEqualTo("123");
        assertThat(b.remainTimeToLive()).isEqualTo(-1);
    }

    @Test
    public void testSetIfExistsDuration() {
        RBucket<String> b = redisson.getBucket("test");
        b.set("123");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RBucket<String> bucket = transaction.getBucket("test");
        assertThat(bucket.setIfExists("0", 1, TimeUnit.MINUTES)).isTrue();
        assertThat(bucket.get()).isEqualTo("0");
        assertThat(bucket.setIfExists("324", Duration.ofMinutes(5))).isTrue();
        assertThat(bucket.get()).isEqualTo("324");
        assertThat(b.get()).isEqualTo("123");
        assertThat(b.remainTimeToLive()).isEqualTo(-1);

        transaction.commit();

        redisson.getKeys().deleteByPattern("*redisson_unlock_latch*");
        assertThat(redisson.getKeys().count()).isEqualTo(1);
        assertThat(b.get()).isEqualTo("324");
        assertThat(b.remainTimeToLive()).isBetween(Duration.ofMinutes(4).toMillis(), Duration.ofMinutes(5).toMillis());
    }

    @Test
    public void testSetIfExistsDurationMissing() {
        RBucket<String> b = redisson.getBucket("test");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RBucket<String> bucket = transaction.getBucket("test");
        assertThat(bucket.setIfExists("0", Duration.ofMinutes(1))).isFalse();
        assertThat(bucket.get()).isNull();
        bucket.set("1");
        assertThat(bucket.setIfExists("2", Duration.ofMinutes(1))).isTrue();
        assertThat(bucket.delete()).isTrue();
        assertThat(bucket.setIfExists("3", Duration.ofMinutes(1))).isFalse();
        assertThat(bucket.get()).isNull();

        transaction.commit();

        redisson.getKeys().deleteByPattern("*redisson_unlock_latch*");
        assertThat(redisson.getKeys().count()).isEqualTo(0);
        assertThat(b.get()).isNull();
    }

    @Test
    public void testSetIfExistsDurationRollback() {
        RBucket<String> b = redisson.getBucket("test");
        b.set("123");

        RTransaction transaction = redisson.createTransaction(TransactionOptions.defaults());
        RBucket<String> bucket = transaction.getBucket("test");
        assertThat(bucket.setIfExists("0", Duration.ofMinutes(1))).isTrue();
        assertThat(bucket.setIfExists("1", 1, TimeUnit.MINUTES)).isTrue();
        transaction.rollback();

        redisson.getKeys().deleteByPattern("*redisson_unlock_latch*");
        assertThat(redisson.getKeys().count()).isEqualTo(1);
        assertThat(b.get()).isEqualTo("123");
        assertThat(b.remainTimeToLive()).isEqualTo(-1);
    }

}
