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
package org.redisson.quarkus.client.it;

import io.quarkus.runtime.annotations.RegisterForReflection;
import org.redisson.config.Credentials;
import org.redisson.config.CredentialsResolver;

import java.net.InetSocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Named in application.properties, so a native image creates it by reflection.
 *
 * @author Nikita Koksharov
 *
 */
@RegisterForReflection
public final class MyCredentialsResolver implements CredentialsResolver {

    private final CompletionStage<Credentials> future = CompletableFuture.completedFuture(new Credentials());

    @Override
    public CompletionStage<Credentials> resolve(InetSocketAddress address) {
        return future;
    }

}
