package org.redisson;

import io.netty.buffer.ByteBuf;
import io.netty.util.Timeout;
import io.netty.util.TimerTask;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RFuture;
import org.redisson.client.codec.Codec;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.protocol.RedisCommand;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.command.CommandAsyncExecutor;
import org.redisson.config.Config;
import org.redisson.config.NameMapper;
import org.redisson.connection.ConnectionManager;
import org.redisson.connection.ServiceManager;
import org.redisson.misc.CompletableFutureWrapper;
import org.redisson.pubsub.PublishSubscribeService;
import org.redisson.renewal.LockRenewalScheduler;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

public class RedissonFasterMultiLockRetryTest {

    // the lock names the acquisition scripts were sent with
    private final List<Object> lockNames = new CopyOnWriteArrayList<>();
    private ExecutorService retryThread;
    private CommandAsyncExecutor executor;

    @BeforeEach
    public void setUp() {
        retryThread = Executors.newSingleThreadExecutor();

        PublishSubscribeService publishSubscribeService = new MockUp<PublishSubscribeService>() {
        }.getMockInstance();
        ConnectionManager connectionManager = new MockUp<ConnectionManager>() {
            @Mock
            public PublishSubscribeService getSubscribeService() {
                return publishSubscribeService;
            }
        }.getMockInstance();

        ServiceManager serviceManager = new MockUp<ServiceManager>() {
            @Mock
            public boolean isClusterSetup() {
                return false;
            }

            @Mock
            public Config getCfg() {
                return new Config();
            }

            @Mock
            public Codec getCodec(Codec codec) {
                if (codec == null) {
                    return StringCodec.INSTANCE;
                }
                return codec;
            }

            @Mock
            public String getId() {
                return "nodeId";
            }

            @Mock
            public NameMapper getNameMapper() {
                return NameMapper.direct();
            }

            @Mock
            public LockRenewalScheduler getRenewalScheduler() {
                return new LockRenewalScheduler(executor);
            }

            @Mock
            public Timeout newTimeout(TimerTask task, long delay, TimeUnit unit) {
                return null;
            }

            // what a retry does: the supplier is called by another thread than the caller's
            @Mock
            public <T> RFuture<T> execute(Supplier<CompletionStage<T>> supplier) {
                CompletableFuture<T> result = CompletableFuture.supplyAsync(supplier, retryThread)
                                                                .thenCompose(stage -> stage);
                return new CompletableFutureWrapper<>(result);
            }
        }.getMockInstance();

        executor = new MockUp<CommandAsyncExecutor>() {
            @Mock
            public ServiceManager getServiceManager() {
                return serviceManager;
            }

            @Mock
            public ConnectionManager getConnectionManager() {
                return connectionManager;
            }

            // Every acquisition script of the fast multilock has the lock name as its third
            // argument. The reply is the one of a script that acquired the lock.
            @Mock
            @SuppressWarnings("unchecked")
            public <T> RFuture<T> syncedEval(String key, Codec codec, RedisCommand<T> returnType,
                                             String script, List<Object> keys, Object... params) {
                lockNames.add(params[2]);
                Object reply = null;
                if (returnType == RedisCommands.EVAL_BOOLEAN) {
                    reply = true;
                }
                return (RFuture<T>) new CompletableFutureWrapper<>(CompletableFuture.completedFuture(reply));
            }

            @Mock
            public ByteBuf encode(Codec codec, Object value) throws IOException {
                return codec.getValueEncoder().encode(value);
            }

            @Mock
            public <T> CompletionStage<T> handleNoSync(CompletionStage<T> stage,
                                                       Function<Throwable, CompletionStage<?>> supplier) {
                return stage;
            }
        }.getMockInstance();
    }

    @AfterEach
    public void tearDown() {
        retryThread.shutdownNow();
    }

    @Test
    public void testTryLockAsyncAcquiresForCallerThread() throws Exception {
        RedissonFasterMultiLock lock = new RedissonFasterMultiLock(executor, "lock", Collections.singletonList("member"));
        String lockName = lock.getLockName(Thread.currentThread().getId());

        assertThat(lock.tryLockAsync().toCompletableFuture().get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(lock.tryLockAsync(1, TimeUnit.SECONDS).toCompletableFuture().get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(lock.tryLockAsync(1, 10, TimeUnit.SECONDS).toCompletableFuture().get(5, TimeUnit.SECONDS)).isTrue();

        assertThat(lockNames).containsExactly(lockName, lockName, lockName);
    }

}
