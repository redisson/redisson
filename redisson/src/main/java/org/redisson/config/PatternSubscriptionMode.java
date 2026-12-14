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
 *
 * @author Nikita Koksharov
 *
 */
public enum PatternSubscriptionMode {

    /**
     * Use pattern subscription only if it's available.
     * Availability is detected with the {@code PUBSUB NUMPAT} command
     * during cluster connection initialization.
     */
    AUTO,

    /**
     * Use pattern subscription without probing the server.
     */
    ON,

    /**
     * Don't use pattern subscription and don't probe the server.
     * Intended for servers which don't support pattern Pub/Sub,
     * such as AWS ElastiCache Serverless.
     */
    OFF

}
