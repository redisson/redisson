package org.redisson.pubsub;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.client.protocol.RedisCommand;
import org.redisson.client.RedisConnection;
import org.redisson.client.RedisException;
import org.redisson.config.Config;
import org.redisson.config.MasterSlaveServersConfig;
import org.redisson.config.PatternSubscriptionMode;
import org.redisson.config.ReadMode;
import org.redisson.connection.ConnectionManager;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

public class PublishSubscribeServiceTest {

    private ConnectionManager manager;
    private PublishSubscribeService service;

    private static final class CountingConnection extends RedisConnection {

        private final AtomicInteger syncCalls = new AtomicInteger();
        private final boolean fail;

        private CountingConnection(boolean fail) {
            super(null);
            this.fail = fail;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T sync(RedisCommand<T> command, Object... params) {
            syncCalls.incrementAndGet();
            if (fail) {
                throw new RedisException("ERR unknown subcommand 'numpat'. Try PUBSUB HELP.");
            }
            return null;
        }
    }

    @BeforeEach
    public void setUp() {
        Config config = new Config();
        config.setLazyInitialization(true);
        MasterSlaveServersConfig msConfig = config.useMasterSlaveServers();
        msConfig.setMasterAddress("redis://127.0.0.1:6379");
        msConfig.setReadMode(ReadMode.MASTER);
        manager = ConnectionManager.create(config);
        service = new PublishSubscribeService(manager);
    }

    @AfterEach
    public void tearDown() {
        manager.shutdown(0, 0, TimeUnit.SECONDS);
    }

    @Test
    public void testPatternSubscriptionOffSkipsProbe() {
        CountingConnection connection = new CountingConnection(true);

        service.checkPatternSupport(PatternSubscriptionMode.OFF, connection);

        assertThat(connection.syncCalls).hasValue(0);
        assertThat(service.isPatternSupported()).isFalse();
    }

    @Test
    public void testPatternSubscriptionOnSkipsProbe() {
        CountingConnection connection = new CountingConnection(true);
        service.setPatternSupported(false);

        service.checkPatternSupport(PatternSubscriptionMode.ON, connection);

        assertThat(connection.syncCalls).hasValue(0);
        assertThat(service.isPatternSupported()).isTrue();
    }

    @Test
    public void testPatternSubscriptionAutoProbesAndDisablesOnFailure() {
        CountingConnection connection = new CountingConnection(true);

        service.checkPatternSupport(PatternSubscriptionMode.AUTO, connection);

        assertThat(connection.syncCalls).hasValue(1);
        assertThat(service.isPatternSupported()).isFalse();
    }

    @Test
    public void testPatternSubscriptionAutoProbesAndEnablesOnSuccess() {
        CountingConnection connection = new CountingConnection(false);
        service.setPatternSupported(false);

        service.checkPatternSupport(PatternSubscriptionMode.AUTO, connection);

        assertThat(connection.syncCalls).hasValue(1);
        assertThat(service.isPatternSupported()).isTrue();
    }
}
