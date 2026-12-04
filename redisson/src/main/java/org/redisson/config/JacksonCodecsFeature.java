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

import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeReflection;
import org.redisson.codec.JsonJackson3Codec;
import org.redisson.codec.JsonJacksonCodec;

/**
 * GraalVM native-image feature, enabled by Redisson's native-image.properties. It registers the constructors of
 * JsonJacksonCodec and JsonJackson3Codec for reflection, each when the Jackson version it is built on is on the
 * image class path, so that a codec named in the configuration can be created by {@link ConfigSupport}.
 */
public final class JacksonCodecsFeature implements Feature {

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        // the constructors are looked up only behind these checks, as some of their parameter types are Jackson classes
        if (access.findClassByName("com.fasterxml.jackson.databind.ObjectMapper") != null) {
            RuntimeReflection.register(JsonJacksonCodec.class);
            RuntimeReflection.register(JsonJacksonCodec.class.getDeclaredConstructors());
        }
        if (access.findClassByName("tools.jackson.databind.ObjectMapper") != null) {
            RuntimeReflection.register(JsonJackson3Codec.class);
            RuntimeReflection.register(JsonJackson3Codec.class.getDeclaredConstructors());
        }
    }

}
