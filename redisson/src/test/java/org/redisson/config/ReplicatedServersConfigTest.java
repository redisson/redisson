package org.redisson.config;

import org.junit.jupiter.api.Test;
import org.redisson.misc.RedisURI;

import static org.assertj.core.api.Assertions.assertThat;

public class ReplicatedServersConfigTest {

    @Test
    public void testCopyConstructorKeepsNatMapper() {
        Config source = new Config();
        source.useReplicatedServers().setNatMapper(uri -> new RedisURI("redis://b:6379"));

        Config copy = new Config(source);

        RedisURI mapped = copy.useReplicatedServers().getNatMapper().map(new RedisURI("redis://a:6379"));
        assertThat(mapped.getHost()).isEqualTo("b");
    }

    @Test
    public void testCopyConstructorKeepsDefaultNatMapper() {
        Config source = new Config();
        source.useReplicatedServers();

        Config copy = new Config(source);

        RedisURI mapped = copy.useReplicatedServers().getNatMapper().map(new RedisURI("redis://a:6379"));
        assertThat(mapped.getHost()).isEqualTo("a");
    }
}
