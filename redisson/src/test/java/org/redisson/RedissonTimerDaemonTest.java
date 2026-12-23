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
package org.redisson;

import org.junit.jupiter.api.Test;
import org.redisson.config.Config;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class RedissonTimerDaemonTest {

    @Test
    void timerIsNonDaemonByDefault() throws Exception {
        assertTimerDaemon(new Config(), false);
    }

    @Test
    void timerCanRunAsDaemon() throws Exception {
        Config config = Config.fromYAML("timerDaemon: true\n");
        assertTimerDaemon(new Config(config), true);
    }

    private void assertTimerDaemon(Config config, boolean expected) throws Exception {
        config.setLazyInitialization(true).setNettyThreads(1);
        config.useSingleServer().setAddress("redis://127.0.0.1:6379");
        Redisson client = (Redisson) Redisson.create(config);
        try {
            CompletableFuture<Boolean> daemon = new CompletableFuture<>();
            client.getServiceManager().newTimeout(t -> daemon.complete(Thread.currentThread().isDaemon()),
                    1, TimeUnit.MILLISECONDS);
            assertThat(daemon.get(5, TimeUnit.SECONDS)).isEqualTo(expected);
        } finally {
            client.shutdown(0, 5, TimeUnit.SECONDS);
        }
    }
}
