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
package org.redisson.executor;

import org.junit.jupiter.api.Test;
import org.redisson.client.codec.BaseCodec;
import org.redisson.client.protocol.Decoder;
import org.redisson.client.protocol.Encoder;
import org.redisson.executor.params.TaskParameters;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class TasksRunnerServiceTest {

    @Test
    void testExecuteRunnableWithEmptyLambdaBody() throws IOException {
        AtomicBoolean executed = new AtomicBoolean();
        BaseCodec codec = new BaseCodec() {
            @Override
            public Decoder<Object> getValueDecoder() {
                return (buf, state) -> {
                    assertThat(buf.readByte()).isEqualTo((byte) 42);
                    return (Runnable) () -> executed.set(true);
                };
            }

            @Override
            public Encoder getValueEncoder() {
                throw new UnsupportedOperationException();
            }
        };
        TasksRunnerService runner = new TasksRunnerService(null, null, codec, "test") {
            @Override
            void finish(String requestId, boolean removeTask) {
                // No Redis connection is needed to execute this task.
            }
        };

        byte[] classBody;
        try (InputStream input = TasksRunnerServiceTest.class.getResourceAsStream("TasksRunnerServiceTest.class")) {
            assertThat(input).isNotNull();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) {
                bytes.write(buffer, 0, count);
            }
            classBody = bytes.toByteArray();
        }
        TaskParameters params = new TaskParameters(null, TasksRunnerServiceTest.class.getName(),
                classBody, new byte[0], new byte[] {42});

        runner.executeRunnable(params);

        assertThat(executed).isTrue();
    }

}
