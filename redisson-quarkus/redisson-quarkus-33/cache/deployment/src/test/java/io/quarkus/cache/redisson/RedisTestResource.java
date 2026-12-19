package io.quarkus.cache.redisson;

import java.util.Map;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;

/**
 * Quarkus starts this resource once for all the test classes of a run and stops it after the last one, so the
 * classes share one Redis: each keeps to cache names of its own.
 */
public class RedisTestResource implements QuarkusTestResourceLifecycleManager {

    static GenericContainer<?> server = new GenericContainer<>(
            DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    @Override
    public Map<String, String> start() {
        server.start();
        return Map.of("quarkus.redisson.single-server-config.address", getEndpoint());
    }

    @Override
    public void stop() {
        server.stop();
    }

    public static String getEndpoint() {
        return String.format("redis://%s:%s", server.getHost(), server.getMappedPort(6379));
    }
}