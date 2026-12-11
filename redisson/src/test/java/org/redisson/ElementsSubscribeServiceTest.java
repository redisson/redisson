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

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unsubscribing cancels the pending poll; that caller-requested stop must
 * not be logged as an ERROR. Needs no Redis: the service manager is never
 * touched on the unsubscribe path.
 */
public class ElementsSubscribeServiceTest {

    @Test
    public void testUnsubscribeDoesNotLogError() {
        Logger logger = (Logger) LoggerFactory.getLogger(ElementsSubscribeService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            ElementsSubscribeService service = new ElementsSubscribeService(null);
            Function<String, java.util.concurrent.CompletionStage<Void>> consumer =
                    v -> CompletableFuture.completedFuture(null);
            int listenerId = service.subscribeOnElements(CompletableFuture::new, consumer);

            service.unsubscribe(listenerId);

            assertThat(appender.list)
                    .noneMatch(event -> event.getLevel() == Level.ERROR);
        } finally {
            logger.detachAppender(appender);
        }
    }
}
