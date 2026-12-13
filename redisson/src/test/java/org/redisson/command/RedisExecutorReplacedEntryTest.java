package org.redisson.command;

import org.junit.jupiter.api.Test;
import org.redisson.config.MasterSlaveServersConfig;
import org.redisson.connection.MasterSlaveEntry;

import static org.junit.jupiter.api.Assertions.assertSame;

public class RedisExecutorReplacedEntryTest {

    @Test
    public void testReplacedEntryChain() {
        MasterSlaveEntry entry1 = new MasterSlaveEntry(null, new MasterSlaveServersConfig());
        MasterSlaveEntry entry2 = new MasterSlaveEntry(null, new MasterSlaveServersConfig());
        MasterSlaveEntry entry3 = new MasterSlaveEntry(null, new MasterSlaveServersConfig());

        entry1.setReplacedBy(entry2);
        entry2.setReplacedBy(entry3);

        assertSame(entry3, RedisExecutor.resolveReplacedEntry(entry1));
        assertSame(entry3, RedisExecutor.resolveReplacedEntry(entry2));
        assertSame(entry3, RedisExecutor.resolveReplacedEntry(entry3));
    }
}
