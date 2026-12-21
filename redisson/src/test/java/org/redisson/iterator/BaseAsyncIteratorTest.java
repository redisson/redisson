package org.redisson.iterator;

import org.junit.jupiter.api.Test;
import org.redisson.ScanResult;
import org.redisson.api.RFuture;
import org.redisson.client.RedisClient;
import org.redisson.client.protocol.decoder.ListScanResult;
import org.redisson.misc.CompletableFutureWrapper;

import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class BaseAsyncIteratorTest {

    private BaseAsyncIterator<String, String> createIterator(RFuture<ScanResult<String>> secondPage) {
        return new BaseAsyncIterator<String, String>() {
            @Override
            protected RFuture<ScanResult<String>> iterator(RedisClient client, String nextItPos) {
                if ("0".equals(nextItPos)) {
                    return new CompletableFutureWrapper<>(new ListScanResult<>("17", Collections.emptyList()));
                }
                return secondPage;
            }
        };
    }

    @Test
    public void testSkipEmptyScanPage() {
        ListScanResult<String> page = new ListScanResult<>("0", Collections.singletonList("key"));
        BaseAsyncIterator<String, String> iterator = createIterator(new CompletableFutureWrapper<>(page));

        assertThat(iterator.hasNext().toCompletableFuture().join()).isTrue();
        assertThat(iterator.next().toCompletableFuture().join()).isEqualTo("key");
        assertThat(iterator.hasNext().toCompletableFuture().join()).isFalse();
    }

    @Test
    public void testScanFailureAfterEmptyPage() {
        IllegalStateException error = new IllegalStateException("scan failed");
        BaseAsyncIterator<String, String> iterator = createIterator(new CompletableFutureWrapper<>(error));

        assertThatThrownBy(() -> iterator.hasNext().toCompletableFuture().join())
                .hasCause(error);
    }
}
