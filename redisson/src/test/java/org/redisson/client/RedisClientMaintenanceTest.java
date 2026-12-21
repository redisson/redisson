package org.redisson.client;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.config.MaintenanceNotificationsMode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class RedisClientMaintenanceTest {

    private final List<MaintenanceEvent> received = new CopyOnWriteArrayList<>();
    private RedisClient client;

    @BeforeEach
    void setUp() {
        RedisClientConfig config = new RedisClientConfig()
                .setAddress("redis://127.0.0.1:6379")
                .setMaintenanceNotifications(MaintenanceNotificationsMode.AUTO)
                .setMaintenanceRelaxedTimeout(300)
                .setMaintenanceListener((c, event) -> {
                    received.add(event);
                    // a failing listener must not keep the following notifications from being handled
                    throw new IllegalStateException("listener failure");
                });
        client = RedisClient.create(config);
    }

    @AfterEach
    void tearDown() {
        client.shutdown();
    }

    private static List<Object> partsOf(MaintenanceEvent.Type type) {
        switch (type) {
            case MOVING:
                return Arrays.asList("MOVING", 1L, 1L, "127.0.0.1:6380");
            case SMIGRATED:
                return Arrays.asList("SMIGRATED", 1L,
                        Collections.singletonList(Arrays.asList("127.0.0.1:7000", "127.0.0.1:7001", "1-100")));
            default:
                return Arrays.asList(type.name(), 1L, 1L, "[\"1\"]");
        }
    }

    @Test
    void testEveryTypeIsHandled() {
        List<MaintenanceEvent> events = new ArrayList<>();
        for (MaintenanceEvent.Type type : MaintenanceEvent.Type.values()) {
            MaintenanceEvent event = MaintenanceEvent.parse(partsOf(type));
            assertThat(event).as(type.name()).isNotNull();
            events.add(event);
            client.onMaintenanceEvent(event);
        }

        await().atMost(Duration.ofSeconds(5)).until(() -> received.size() == events.size());
        assertThat(received).containsExactlyInAnyOrderElementsOf(events);
    }

    @Test
    void testShardMaintenance() {
        assertThat(client.isMaintenanceInProgress()).isFalse();

        client.onMaintenanceEvent(MaintenanceEvent.parse(Arrays.asList("FAILING_OVER", 1L, 5L, "[\"1\"]")));
        assertThat(client.isMaintenanceInProgress()).isTrue();

        // the window stays open for maintenanceRelaxedTimeout after the closing notification
        long closed = System.nanoTime();
        client.onMaintenanceEvent(MaintenanceEvent.parse(Arrays.asList("FAILED_OVER", 2L, "[\"1\"]")));
        assertThat(client.isMaintenanceInProgress()).isTrue();
        await().atMost(Duration.ofSeconds(5)).until(() -> !client.isMaintenanceInProgress());
        assertThat(Duration.ofNanos(System.nanoTime() - closed)).isGreaterThanOrEqualTo(Duration.ofMillis(300));
    }

    @Test
    void testIgnoredWhenOff() throws InterruptedException {
        client.getConfig().setMaintenanceNotifications(MaintenanceNotificationsMode.OFF);

        client.onMaintenanceEvent(MaintenanceEvent.parse(Arrays.asList("MIGRATING", 1L, 5L, "[\"1\"]")));
        client.onMaintenanceEvent(MaintenanceEvent.parse(Arrays.asList("MOVING", 2L, 5L, "127.0.0.1:6380")));

        assertThat(client.isMaintenanceInProgress()).isFalse();
        Thread.sleep(300);
        assertThat(received).isEmpty();
    }

    @Test
    void testMovingMaintenance() {
        long start = System.nanoTime();
        client.onMaintenanceEvent(MaintenanceEvent.parse(Arrays.asList("MOVING", 1L, 1L, "127.0.0.1:6380")));
        assertThat(client.isMaintenanceInProgress()).isTrue();

        await().atMost(Duration.ofSeconds(5)).until(() -> !client.isMaintenanceInProgress());
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofSeconds(1));
    }

}
