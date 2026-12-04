package org.redisson.quarkus.client.it;

import java.util.Map;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;

/**
 * Starts Redis on a free port and points the application at it, overriding the address in application.properties,
 * so a Redis already running on port 6379 doesn't get in the way.
 */
public class RedisTestResource implements QuarkusTestResourceLifecycleManager {

    static GenericContainer<?> server = new GenericContainer<>(
            DockerImageName.parse("redis:latest"))
            .withExposedPorts(6379);

    @Override
    public Map<String, String> start() {
        server.start();
        return Map.of("quarkus.redisson.single-server-config.address",
                String.format("redis://%s:%s", server.getHost(), server.getMappedPort(6379)));
    }

    @Override
    public void stop() {
        server.stop();
    }

}
