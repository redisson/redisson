package org.redisson;

import io.netty.buffer.ByteBuf;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.Test;
import org.redisson.api.RFuture;
import org.redisson.client.codec.Codec;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.protocol.RedisCommand;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.command.CommandAsyncExecutor;
import org.redisson.config.Config;
import org.redisson.config.NameMapper;
import org.redisson.connection.ServiceManager;
import org.redisson.misc.CompletableFutureWrapper;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that RBlockingDeque.pollFirstFromAny/pollLastFromAny pass the matching
 * direction keyword to BLMPOP.
 */
public class RedissonBlockingDequePollFromAnyTest {

    private List<Object[]> capture(Consumer<RedissonBlockingDeque<String>> call) {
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
                captured.add(new Object[] { command, params });
                return (RFuture<R>) new CompletableFutureWrapper<>(new CompletableFuture<>());
            }
        }.getMockInstance();

        RedissonBlockingDeque<String> d = new RedissonBlockingDeque<String>(executor, "deque", null);
        call.accept(d);
        return captured;
    }

    @Test
    public void pollFirstFromAnyUsesLeft() {
        List<Object[]> captured = capture(
                deque -> deque.pollFirstFromAnyAsync(Duration.ofSeconds(1), 2, "deque2"));

        assertThat(captured).hasSize(1);
        assertThat(captured.get(0)[0]).isSameAs(RedisCommands.BLMPOP);
        Object[] params = (Object[]) captured.get(0)[1];
        assertThat(params).contains("LEFT", "COUNT", 2);
    }

    @Test
    public void pollLastFromAnyUsesRight() {
        List<Object[]> captured = capture(
                deque -> deque.pollLastFromAnyAsync(Duration.ofSeconds(1), 2, "deque2"));

        assertThat(captured).hasSize(1);
        assertThat(captured.get(0)[0]).isSameAs(RedisCommands.BLMPOP);
        Object[] params = (Object[]) captured.get(0)[1];
        assertThat(params).contains("RIGHT", "COUNT", 2);
    }

}
