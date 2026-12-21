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
 * Defines whether Redisson asks the server for maintenance notifications
 * (Redis Software and Redis Cloud smart client handoffs).
 *
 * @see Config#setMaintenanceNotifications(MaintenanceNotificationsMode)
 *
 * @author Nikita Koksharov
 *
 */
public enum MaintenanceNotificationsMode {

    /**
     * Request maintenance notifications on each connection.
     * A connection whose server rejects the request works without them.
     */
    AUTO,

    /**
     * Request maintenance notifications on each connection.
     * A connection whose server rejects the request fails.
     * Requires {@link Protocol#RESP3} protocol.
     */
    ON,

    /**
     * Don't request maintenance notifications, and ignore any that arrive.
     */
    OFF

}
