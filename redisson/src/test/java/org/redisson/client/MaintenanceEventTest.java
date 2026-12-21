package org.redisson.client;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MaintenanceEventTest {

    @Test
    void testMoving() {
        MaintenanceEvent event = MaintenanceEvent.parse(Arrays.asList("MOVING", 7L, 15L, "10.0.0.2:12000"));

        assertThat(event.getType()).isEqualTo(MaintenanceEvent.Type.MOVING);
        assertThat(event.getSequence()).isEqualTo(7);
        assertThat(event.getTime()).isEqualTo(15);
        assertThat(event.getEndpoint()).isEqualTo("10.0.0.2:12000");
    }

    @Test
    void testMovingWithoutEndpoint() {
        // the none endpoint type: a RESP3 null, the "null" string Lettuce accepts too, or no element
        assertThat(MaintenanceEvent.parse(Arrays.asList("MOVING", 1L, 15L, null)).getEndpoint()).isNull();
        assertThat(MaintenanceEvent.parse(Arrays.asList("MOVING", 1L, 15L, "null")).getEndpoint()).isNull();
        assertThat(MaintenanceEvent.parse(Arrays.asList("MOVING", 1L, 15L)).getEndpoint()).isNull();
        assertThat(MaintenanceEvent.parse(Arrays.asList("MOVING", 1L, 15L)).getTime()).isEqualTo(15);
    }

    @Test
    void testMalformedMoving() {
        assertThat(MaintenanceEvent.parse(Arrays.asList("MOVING", 1L))).isNull();
        assertThat(MaintenanceEvent.parse(Arrays.asList("MOVING", 1L, "15", "10.0.0.2:12000"))).isNull();
        assertThat(MaintenanceEvent.parse(Arrays.asList("MOVING", 1L, 15L, 12000L))).isNull();
        assertThat(MaintenanceEvent.parse(Arrays.asList("MOVING", "1", 15L, "10.0.0.2:12000"))).isNull();
        assertThat(MaintenanceEvent.parse(Arrays.asList("MOVING", 1L, -1L, "10.0.0.2:12000"))).isNull();
        assertThat(MaintenanceEvent.parse(Arrays.asList("MOVING", 1L, 0L, "10.0.0.2:12000")).getTime()).isZero();

        // seconds that don't fit the nanosecond clock
        assertThat(MaintenanceEvent.parse(Arrays.asList("MOVING", 1L, Integer.MAX_VALUE + 1L, "10.0.0.2:12000"))).isNull();
        assertThat(MaintenanceEvent.parse(Arrays.asList("MOVING", 1L, Long.MAX_VALUE, "10.0.0.2:12000"))).isNull();
        assertThat(MaintenanceEvent.parse(Arrays.asList("MOVING", 1L, (long) Integer.MAX_VALUE, "10.0.0.2:12000")).getTime())
                .isEqualTo(Integer.MAX_VALUE);
    }

    @Test
    void testShardNotifications() {
        MaintenanceEvent migrating = MaintenanceEvent.parse(Arrays.asList("MIGRATING", 2L, 10L, "[\"1\"]"));
        assertThat(migrating.getType()).isEqualTo(MaintenanceEvent.Type.MIGRATING);
        assertThat(migrating.getTime()).isEqualTo(10);
        assertThat(migrating.getEndpoint()).isNull();

        MaintenanceEvent migrated = MaintenanceEvent.parse(Arrays.asList("MIGRATED", 3L, "[\"1\"]"));
        assertThat(migrated.getType()).isEqualTo(MaintenanceEvent.Type.MIGRATED);
        assertThat(migrated.getSequence()).isEqualTo(3);
        assertThat(migrated.getTime()).isZero();

        assertThat(MaintenanceEvent.parse(Arrays.asList("FAILING_OVER", 4L, 5L, "[\"2\"]")).getType())
                .isEqualTo(MaintenanceEvent.Type.FAILING_OVER);
        assertThat(MaintenanceEvent.parse(Arrays.asList("FAILED_OVER", 5L, "[\"2\"]")).getType())
                .isEqualTo(MaintenanceEvent.Type.FAILED_OVER);
        // nothing depends on the time and the shards of these, so they are accepted without them
        assertThat(MaintenanceEvent.parse(Arrays.asList("MIGRATING", 6L)).getType())
                .isEqualTo(MaintenanceEvent.Type.MIGRATING);
    }

    @Test
    void testSlotNotifications() {
        assertThat(MaintenanceEvent.parse(Arrays.asList("SMIGRATING", 8L, "123,456-789")).getType())
                .isEqualTo(MaintenanceEvent.Type.SMIGRATING);

        MaintenanceEvent migrated = MaintenanceEvent.parse(Arrays.asList("SMIGRATED", 9L,
                Collections.singletonList(Arrays.asList("127.0.0.1:7000", "127.0.0.1:7001", "1-100"))));
        assertThat(migrated.getType()).isEqualTo(MaintenanceEvent.Type.SMIGRATED);
        assertThat(migrated.getSequence()).isEqualTo(9);
        assertThat(migrated.getParts().get(2)).asList().hasSize(1);
    }

    @Test
    void testOtherMessages() {
        assertThat(MaintenanceEvent.parse(Collections.emptyList())).isNull();
        assertThat(MaintenanceEvent.parse(Arrays.asList("invalidate", Collections.singletonList("key")))).isNull();
        assertThat(MaintenanceEvent.parse(Arrays.asList("moving", 1L, 15L, "10.0.0.2:12000"))).isNull();
        assertThat(MaintenanceEvent.parse(Collections.singletonList("MIGRATED"))).isNull();
        assertThat(MaintenanceEvent.parse(Arrays.asList("MIGRATED", "3"))).isNull();
    }

    @Test
    void testCopiesAreEqual() {
        MaintenanceEvent event = MaintenanceEvent.parse(Arrays.asList("SMIGRATED", 9L,
                Collections.singletonList(Arrays.asList("127.0.0.1:7000", "127.0.0.1:7001", "1-100"))));
        MaintenanceEvent copy = MaintenanceEvent.parse(Arrays.asList("SMIGRATED", 9L,
                Collections.singletonList(Arrays.asList("127.0.0.1:7000", "127.0.0.1:7001", "1-100"))));
        MaintenanceEvent other = MaintenanceEvent.parse(Arrays.asList("SMIGRATED", 9L,
                Collections.singletonList(Arrays.asList("127.0.0.1:7000", "127.0.0.1:7002", "1-100"))));

        assertThat(copy).isEqualTo(event).hasSameHashCodeAs(event);
        assertThat(other).isNotEqualTo(event);
    }

    @Test
    void testKeepsItsOwnParts() {
        List<Object> parts = new ArrayList<>(Arrays.asList("MOVING", 1L, 15L, "10.0.0.2:12000"));
        MaintenanceEvent event = MaintenanceEvent.parse(parts);
        int hashCode = event.hashCode();

        parts.set(3, "10.0.0.3:12000");

        assertThat(event.getParts()).containsExactly("MOVING", 1L, 15L, "10.0.0.2:12000");
        assertThat(event.hashCode()).isEqualTo(hashCode);
    }

}
