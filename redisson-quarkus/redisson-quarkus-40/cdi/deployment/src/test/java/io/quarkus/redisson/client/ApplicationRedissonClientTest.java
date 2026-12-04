package io.quarkus.redisson.client;

import static org.junit.jupiter.api.Assertions.assertSame;

import java.lang.reflect.Proxy;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.quarkus.test.QuarkusExtensionTest;
import org.redisson.api.RedissonClient;

/**
 * A RedissonClient bean of the application replaces the one of the extension, which is a reserve bean.
 */
public class ApplicationRedissonClientTest {

    @RegisterExtension
    static final QuarkusExtensionTest TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClass(ApplicationClientProducer.class));

    @Inject
    RedissonClient redisson;

    @Test
    public void testApplicationClientIsInjected() {
        assertSame(ApplicationClientProducer.CLIENT, redisson);
    }

    @ApplicationScoped
    public static class ApplicationClientProducer {

        // A client that never connects: the extension's client isn't created either, so the test needs no Redis.
        static final RedissonClient CLIENT = (RedissonClient) Proxy.newProxyInstance(
                RedissonClient.class.getClassLoader(), new Class<?>[] {RedissonClient.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("toString")) {
                        return "application client";
                    }
                    throw new UnsupportedOperationException(method.getName());
                });

        @Produces
        @Singleton
        RedissonClient client() {
            return CLIENT;
        }

    }

}
