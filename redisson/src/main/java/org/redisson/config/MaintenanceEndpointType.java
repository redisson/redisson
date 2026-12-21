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
package org.redisson.config;

/**
 * Defines the endpoint format which the server uses in a MOVING maintenance notification,
 * the <code>moving-endpoint-type</code> argument of the <code>CLIENT MAINT_NOTIFICATIONS</code> command.
 *
 * @see Config#setMaintenanceEndpointType(MaintenanceEndpointType)
 *
 * @author Nikita Koksharov
 *
 */
public enum MaintenanceEndpointType {

    /**
     * Chosen for each connection. A private or loopback server address selects an internal endpoint,
     * any other address an external one. A TLS connection selects a fully qualified domain name,
     * any other connection an IP address.
     */
    AUTO(null),

    /**
     * Internal IP address.
     */
    INTERNAL_IP("internal-ip"),

    /**
     * Internal fully qualified domain name.
     */
    INTERNAL_FQDN("internal-fqdn"),

    /**
     * External IP address.
     */
    EXTERNAL_IP("external-ip"),

    /**
     * External fully qualified domain name.
     */
    EXTERNAL_FQDN("external-fqdn"),

    /**
     * No endpoint. Redisson connects to the configured address again after half of the grace period
     * of the move. For an endpoint whose address stays the same during a move, like one behind
     * a load balancer.
     */
    NONE("none");

    private final String value;

    MaintenanceEndpointType(String value) {
        this.value = value;
    }

    /**
     * Returns the argument value sent to the server.
     *
     * @return argument value, <code>null</code> for {@link #AUTO}, which is never sent
     */
    public String getValue() {
        return value;
    }

}
