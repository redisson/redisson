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
 * Verifies that the reversed entry range methods ask Redis to walk the range in reverse order.
 * Needs no Redis.
 */
public class RedissonTimeSeriesEntryRangeReversedTest {

    private List<Object[]> capture(Function1<RedissonTimeSeries<String, String>, RFuture<?>> call) {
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
            public <V, R> RFuture<R> evalReadAsync(String key, Codec codec, RedisCommand<V> command, String script,
                                                   List<Object> keys, Object... params) {
                captured.add(params);
                return (RFuture<R>) new CompletableFutureWrapper<>(new CompletableFuture<>());
            }
        }.getMockInstance();

        call.apply(new RedissonTimeSeries<>(null, executor, "ts"));
        return captured;
    }

    @Test
    public void testEntryRangeReversedUsesReverseDirection() {
        List<Object[]> captured = capture(ts -> ts.entryRangeReversedAsync(1, 2));

        assertThat(captured).hasSize(1);
        assertThat(captured.get(0)[4]).isEqualTo(1);
    }

    @Test
    public void testEntryRangeReversedWithLabelUsesReverseDirection() {
        List<Object[]> captured = capture(ts -> ts.entryRangeReversedByLabelAsync(1, 2, "label", 5));

        assertThat(captured).hasSize(1);
        assertThat(captured.get(0)[4]).isEqualTo(1);
        assertThat(captured.get(0)[1]).isEqualTo(1L);
        assertThat(captured.get(0)[2]).isEqualTo(2L);
        assertThat(captured.get(0)[3]).isEqualTo(5);
    }

    @Test
    public void testEntryRangeUsesForwardDirection() {
        List<Object[]> captured = capture(ts -> ts.entryRangeAsync(1, 2));

        assertThat(captured).hasSize(1);
        assertThat(captured.get(0)[4]).isEqualTo(0);
    }

    interface Function1<T, R> {
        R apply(T t);
    }

}
