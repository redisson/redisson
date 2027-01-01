package org.redisson;

import io.netty.buffer.ByteBuf;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.Test;
import org.redisson.api.RFuture;
import org.redisson.client.codec.Codec;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.protocol.RedisCommand;
import org.redisson.command.CommandAsyncExecutor;
import org.redisson.config.Config;
import org.redisson.config.NameMapper;
import org.redisson.connection.ServiceManager;
import org.redisson.misc.CompletableFutureWrapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that pollLastFromAny() polls the entries with the highest scores, not the lowest ones.
 * Needs no Redis.
 */
public class RedissonScoredSortedSetPollLastFromAnyTest {

    @Test
    public void testPollLastFromAnyUsesMax() {
        List<Object[]> captured = new ArrayList<>();
        Config config = new Config();
        ServiceManager serviceManager = new MockUp<ServiceManager>() {
            @Mock
            public Codec getCodec(Codec codec) {
                if (codec == null) {
                    return StringCodec.INSTANCE;
                }
                return codec;
            }

            @Mock
            public NameMapper getNameMapper() {
                return NameMapper.direct();
            }

            @Mock
            public Config getCfg() {
                return config;
            }
        }.getMockInstance();
        CommandAsyncExecutor executor = new MockUp<CommandAsyncExecutor>() {
            @Mock
            public ServiceManager getServiceManager() {
                return serviceManager;
            }

            @Mock
            public ByteBuf encode(Codec codec, Object value) throws IOException {
                return codec.getValueEncoder().encode(value);
            }

            @Mock
            @SuppressWarnings("unchecked")
            public <T, R> RFuture<R> writeAsync(String key, Codec codec, RedisCommand<T> command, Object... params) {
                captured.add(params);
                return (RFuture<R>) new CompletableFutureWrapper<>(new CompletableFuture<>());
            }
        }.getMockInstance();

        RedissonScoredSortedSet<Integer> set = new RedissonScoredSortedSet<>(executor, "queue:pollany", null);
        set.pollLastFromAnyAsync(2, "queue:pollany1", "queue:pollany2");

        assertThat(captured).hasSize(1);
        assertThat(captured.get(0)).containsSequence("MAX", "COUNT", 2);
    }

}
