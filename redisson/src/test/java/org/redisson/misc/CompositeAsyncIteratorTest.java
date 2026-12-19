package org.redisson.misc;

import org.junit.jupiter.api.Test;
import org.redisson.ScanResult;
import org.redisson.api.AsyncIterator;
import org.redisson.api.RFuture;
import org.redisson.client.RedisClient;
import org.redisson.client.protocol.decoder.ListScanResult;
import org.redisson.iterator.BaseAsyncIterator;

import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import static org.assertj.core.api.Assertions.assertThat;

public class CompositeAsyncIteratorTest {

    @Test
    public void testLimitInNextCallback() {
        CompletableFuture<ScanResult<String>> page = new CompletableFuture<>();
        AsyncIterator<String> source = new BaseAsyncIterator<String, String>() {
            @Override
            protected RFuture<ScanResult<String>> iterator(RedisClient client, String nextItPos) {
                return new CompletableFutureWrapper<>(page);
            }
        };
        AsyncIterator<String> iterator = new CompositeAsyncIterator<>(Collections.singletonList(source), 1);
        CompletionStage<Boolean> hasNext = iterator.next().thenCompose(key -> iterator.hasNext());

        page.complete(new ListScanResult<>("0", Arrays.asList("a", "b")));

        assertThat(hasNext.toCompletableFuture().join()).isFalse();
    }
}
