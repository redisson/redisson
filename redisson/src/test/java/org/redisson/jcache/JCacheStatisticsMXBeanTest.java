package org.redisson.jcache;

import org.junit.jupiter.api.Test;
import org.redisson.jcache.bean.JCacheStatisticsMXBean;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that the average remove time is calculated per removal, not per put.
 */
public class JCacheStatisticsMXBeanTest {

    @Test
    public void testAverageRemoveTimeUsesRemovals() {
        JCacheStatisticsMXBean bean = new JCacheStatisticsMXBean();
        bean.addPuts(10);
        bean.addRemovals(2);
        bean.addRemoveTime(TimeUnit.MILLISECONDS.toNanos(6));

        assertThat(bean.getAverageRemoveTime()).isEqualTo(3000F);
    }

}
