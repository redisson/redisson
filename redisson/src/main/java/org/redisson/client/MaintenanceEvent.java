/**
 * Copyright (c) 2013-2026 Nikita Koksharov
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.redisson.client;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Maintenance notification of Redis Software or Redis Cloud, received as a RESP3 push message
 * after <code>CLIENT MAINT_NOTIFICATIONS ON</code>.
 * <p>
 * Formats:
 * <ul>
 * <li><code>MOVING seq time endpoint</code> - the endpoint moves to <code>host:port</code> within
 * <code>time</code> seconds. The endpoint is null for the <code>none</code> endpoint type.</li>
 * <li><code>MIGRATING seq time shards</code>, <code>FAILING_OVER seq time shards</code> - shard migration
 * or failover starts within <code>time</code> seconds.</li>
 * <li><code>MIGRATED seq shards</code>, <code>FAILED_OVER seq shards</code> - shard migration or failover
 * is over.</li>
 * <li><code>SMIGRATING seq slots</code>, <code>SMIGRATED seq [[source destination slots] ...]</code> - slot
 * migration of the OSS Cluster API starts or is over.</li>
 * </ul>
 *
 * @author Nikita Koksharov
 *
 */
public final class MaintenanceEvent {

    private static final Logger log = LoggerFactory.getLogger(MaintenanceEvent.class);

    public enum Type {

        MOVING, MIGRATING, MIGRATED, FAILING_OVER, FAILED_OVER, SMIGRATING, SMIGRATED

    }

    private final Type type;
    private final long sequence;
    private final long time;
    private final String endpoint;
    private final List<Object> parts;

    private MaintenanceEvent(Type type, long sequence, long time, String endpoint, List<Object> parts) {
        this.type = type;
        this.sequence = sequence;
        this.time = time;
        this.endpoint = endpoint;
        this.parts = Collections.unmodifiableList(new ArrayList<>(parts));
    }

    public static MaintenanceEvent parse(List<Object> parts) {
        if (parts.isEmpty()) {
            return null;
        }

        Type type = null;
        for (Type value : Type.values()) {
            if (value.name().equals(parts.get(0))) {
                type = value;
                break;
            }
        }
        if (type == null) {
            return null;
        }

        boolean timed = parts.size() > 2 && parts.get(2) instanceof Long;
        long time = 0;
        if (timed) {
            time = (Long) parts.get(2);
        }

        Object endpoint = null;
        if (type == Type.MOVING && parts.size() > 3 && !"null".equals(parts.get(3))) {
            endpoint = parts.get(3);
        }

        boolean sequenced = parts.size() > 1 && parts.get(1) instanceof Long;

        boolean movable = type != Type.MOVING
                            || (timed && time >= 0 && time <= Integer.MAX_VALUE
                                    && (endpoint == null || endpoint instanceof String));
        if (!sequenced || !movable) {
            log.warn("Malformed maintenance notification: {}", parts);
            return null;
        }

        return new MaintenanceEvent(type, (Long) parts.get(1), time, (String) endpoint, parts);
    }

    public Type getType() {
        return type;
    }

    /**
     * Returns the sequence number assigned by the server.
     *
     * @return sequence number
     */
    public long getSequence() {
        return sequence;
    }

    /**
     * Returns the time in seconds of MOVING, MIGRATING and FAILING_OVER notifications.
     *
     * @return time in seconds, <code>0</code> if absent
     */
    public long getTime() {
        return time;
    }

    /**
     * Returns the endpoint in <code>host:port</code> format of a MOVING notification.
     *
     * @return endpoint, <code>null</code> if the server sent none
     */
    public String getEndpoint() {
        return endpoint;
    }

    /**
     * Returns the push message as received.
     *
     * @return message parts
     */
    public List<Object> getParts() {
        return parts;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        MaintenanceEvent that = (MaintenanceEvent) o;
        return parts.equals(that.parts);
    }

    @Override
    public int hashCode() {
        return parts.hashCode();
    }

    @Override
    public String toString() {
        return parts.toString();
    }

}
