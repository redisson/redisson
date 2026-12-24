package org.redisson.spring.transaction;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.redisson.api.RMap;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.UnexpectedRollbackException;

import static org.assertj.core.api.Assertions.assertThat;

@SpringJUnitConfig
@ContextConfiguration(classes = RedissonTransactionContextConfig.class)
public class RedissonTransactionManagerTest {

    @Autowired
    private RedissonClient redisson;
    
    @Autowired
    private TransactionalBean transactionalBean;
    
    @Test
    public void test() {
        transactionalBean.testTransactionIsNotNull();
        transactionalBean.testNoTransaction();
        
        transactionalBean.testCommit();
        RMap<String, String> map1 = redisson.getMap("test1");
        assertThat(map1.get("1")).isEqualTo("2");
        
        try {
            transactionalBean.testRollback();
            Assertions.fail();
        } catch (IllegalStateException e) {
            // skip
        }
        RMap<String, String> map2 = redisson.getMap("test2");
        assertThat(map2.get("1")).isNull();
        
        transactionalBean.testCommitAfterRollback();
        assertThat(map2.get("1")).isEqualTo("2");
        
        RMap<String, String> mapTr1 = redisson.getMap("tr1");
        assertThat(mapTr1.get("1")).isNull();
        RMap<String, String> mapTr2 = redisson.getMap("tr2");
        assertThat(mapTr2.get("2")).isNull();
        
        transactionalBean.testPropagationRequired();
        RMap<String, String> mapTr3 = redisson.getMap("tr3");
        assertThat(mapTr3.get("2")).isEqualTo("4");

        try {
            transactionalBean.testPropagationRequiredWithException();
            Assertions.fail();
        } catch (IllegalStateException e) {
            // skip
        }
        RMap<String, String> mapTr4 = redisson.getMap("tr4");
        assertThat(mapTr4.get("1")).isNull();
        RMap<String, String> mapTr5 = redisson.getMap("tr5");
        assertThat(mapTr5.get("2")).isNull();

    }

    @Test
    public void testRollbackOnlyByParticipatingTransaction() {
        Assertions.assertThrows(UnexpectedRollbackException.class, () -> {
            transactionalBean.testPropagationRequiredWithCaughtException();
        });

        assertThat(redisson.getMap("tr6").isExists()).isFalse();
        assertThat(redisson.getMap("tr5").isExists()).isFalse();

        // next transaction isn't affected
        transactionalBean.testPropagationRequired();
        assertThat(redisson.getMap("tr3").get("2")).isEqualTo("4");
    }
    
}
