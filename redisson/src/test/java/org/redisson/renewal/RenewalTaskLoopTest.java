package org.redisson.renewal;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.assertThat;

public class RenewalTaskLoopTest {

    // every step gives up after this many calls. A loop that is broken then fails
    // an assertion, and doesn't turn the test into one that never ends
    private static final int MAX_CALLS = 10;

    // asserts that the stage has failed already, so a stage left pending fails the test and doesn't block it
    private static Throwable failureOf(CompletionStage<Void> result) {
        CompletableFuture<Void> future = result.toCompletableFuture();
        assertThat(future).isCompletedExceptionally();
        return future.handle((r, e) -> e).join();
    }

    @Test
    void shouldNotOverflowStackOnCompletedStages() {
        AtomicInteger calls = new AtomicInteger();

        CompletionStage<Void> result = RenewalTask.repeat(() -> {
            if (calls.incrementAndGet() > 1_000_000) {
                return null;
            }
            return CompletableFuture.completedFuture(null);
        });

        assertThat(result.toCompletableFuture()).isCompleted();
        assertThat(calls).hasValue(1_000_001);
    }

    @Test
    void shouldEndWhenStepReturnsNull() {
        AtomicInteger calls = new AtomicInteger();

        CompletionStage<Void> result = RenewalTask.repeat(() -> {
            calls.incrementAndGet();
            return null;
        });

        assertThat(result.toCompletableFuture()).isCompleted();
        assertThat(calls).hasValue(1);
    }

    @Test
    void shouldWaitForPendingStageBeforeNextStep() {
        Iterator<String> iter = Arrays.asList("a", "b", "c").iterator();
        List<String> taken = new ArrayList<>();
        Deque<CompletableFuture<Void>> pending = new ArrayDeque<>();

        CompletionStage<Void> result = RenewalTask.repeat(() -> {
            if (!iter.hasNext()) {
                return null;
            }
            taken.add(iter.next());
            CompletableFuture<Void> stage = new CompletableFuture<>();
            pending.add(stage);
            return stage;
        });

        assertThat(taken).containsExactly("a");
        pending.poll().complete(null);
        assertThat(taken).containsExactly("a", "b");
        pending.poll().complete(null);
        assertThat(taken).containsExactly("a", "b", "c");
        assertThat(result.toCompletableFuture()).isNotDone();
        pending.poll().complete(null);
        assertThat(result.toCompletableFuture()).isCompleted();
    }

    @Test
    void shouldRunNestedLoopsInOrder() {
        // the shape of a round in cluster mode: a loop over the slots,
        // and for each slot a loop over its chunks
        Iterator<List<String>> slots = Arrays.asList(
                Arrays.asList("a", "b"), Collections.<String>emptyList(), Arrays.asList("c")).iterator();
        List<String> taken = new ArrayList<>();
        Deque<CompletableFuture<Void>> pending = new ArrayDeque<>();

        CompletionStage<Void> result = RenewalTask.repeat(() -> {
            if (!slots.hasNext()) {
                return null;
            }
            Iterator<String> names = slots.next().iterator();
            return RenewalTask.repeat(() -> {
                if (!names.hasNext()) {
                    return null;
                }
                taken.add(names.next());
                CompletableFuture<Void> stage = new CompletableFuture<>();
                pending.add(stage);
                return stage;
            });
        });

        assertThat(taken).containsExactly("a");
        pending.poll().complete(null);
        assertThat(taken).containsExactly("a", "b");
        // the second slot has no names, so the third one follows at once
        pending.poll().complete(null);
        assertThat(taken).containsExactly("a", "b", "c");
        assertThat(result.toCompletableFuture()).isNotDone();
        pending.poll().complete(null);
        assertThat(result.toCompletableFuture()).isCompleted();
    }

    @Test
    void shouldGoOnWhenStageCompletesWhileCallbackIsRegistered() {
        AtomicInteger calls = new AtomicInteger();

        CompletionStage<Void> result = RenewalTask.repeat(() -> {
            if (calls.incrementAndGet() > MAX_CALLS) {
                return null;
            }
            // pending when the step returns it, complete by the time the callback is attached.
            // With real stages another thread does this, and only now and then
            return new CompletableFuture<Void>() {
                @Override
                public CompletableFuture<Void> whenComplete(BiConsumer<? super Void, ? super Throwable> action) {
                    complete(null);
                    return super.whenComplete(action);
                }
            };
        });

        assertThat(result.toCompletableFuture()).isCompleted();
        assertThat(calls).hasValue(MAX_CALLS + 1);
    }

    @Test
    void shouldHandleStagesCompletedByAnotherThread() throws Exception {
        AtomicInteger calls = new AtomicInteger();

        CompletionStage<Void> result = RenewalTask.repeat(() -> {
            int call = calls.incrementAndGet();
            if (call > 100) {
                return null;
            }
            // every 10th stage is completed by another thread, the rest are complete already
            if (call % 10 == 0) {
                return CompletableFuture.runAsync(() -> { });
            }
            return CompletableFuture.completedFuture(null);
        });

        result.toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertThat(calls).hasValue(101);
    }

    @Test
    void shouldFailWithCauseOfPendingStageAndStop() {
        AtomicInteger calls = new AtomicInteger();
        CompletableFuture<Void> stage = new CompletableFuture<>();
        RuntimeException failure = new RuntimeException("test error");

        CompletionStage<Void> result = RenewalTask.repeat(() -> {
            if (calls.incrementAndGet() > MAX_CALLS) {
                return null;
            }
            return stage;
        });
        stage.completeExceptionally(failure);

        assertThat(failureOf(result)).isSameAs(failure);
        assertThat(calls).hasValue(1);
    }

    @Test
    void shouldFailWithCauseOfFailedStageAndStop() {
        AtomicInteger calls = new AtomicInteger();
        CompletableFuture<Void> stage = new CompletableFuture<>();
        RuntimeException failure = new RuntimeException("test error");
        stage.completeExceptionally(failure);

        CompletionStage<Void> result = RenewalTask.repeat(() -> {
            if (calls.incrementAndGet() > MAX_CALLS) {
                return null;
            }
            return stage;
        });

        assertThat(failureOf(result)).isSameAs(failure);
        assertThat(calls).hasValue(1);
    }

    @Test
    void shouldUnwrapFailureOfDependentStage() {
        AtomicInteger calls = new AtomicInteger();
        CompletableFuture<String> reply = new CompletableFuture<>();
        RuntimeException failure = new RuntimeException("test error");

        // the shape of renewChunk(): the stage of a command with the handling of its reply.
        // Such a stage reports the failure of the command wrapped into a CompletionException
        CompletionStage<Void> result = RenewalTask.repeat(() -> {
            if (calls.incrementAndGet() > MAX_CALLS) {
                return null;
            }
            return reply.thenAccept(r -> { });
        });
        reply.completeExceptionally(failure);

        assertThat(failureOf(result)).isSameAs(failure);
    }

    @Test
    void shouldFailIfReplyHandlingThrows() {
        AtomicInteger calls = new AtomicInteger();
        CompletableFuture<String> reply = new CompletableFuture<>();
        RuntimeException failure = new RuntimeException("test error");

        CompletionStage<Void> result = RenewalTask.repeat(() -> {
            if (calls.incrementAndGet() > MAX_CALLS) {
                return null;
            }
            return reply.thenAccept(r -> {
                throw failure;
            });
        });
        reply.complete("reply");

        assertThat(failureOf(result)).isSameAs(failure);
        assertThat(calls).hasValue(1);
    }

    @Test
    void shouldFailIfStepThrows() {
        AtomicInteger calls = new AtomicInteger();
        RuntimeException failure = new RuntimeException("test error");

        CompletionStage<Void> result = RenewalTask.repeat(() -> {
            if (calls.incrementAndGet() > MAX_CALLS) {
                return null;
            }
            throw failure;
        });

        assertThat(failureOf(result)).isSameAs(failure);
    }

    @Test
    void shouldFailIfStepThrowsAfterPendingStage() {
        AtomicInteger calls = new AtomicInteger();
        CompletableFuture<Void> stage = new CompletableFuture<>();
        RuntimeException failure = new RuntimeException("test error");

        CompletionStage<Void> result = RenewalTask.repeat(() -> {
            int call = calls.incrementAndGet();
            if (call > MAX_CALLS) {
                return null;
            }
            if (call > 1) {
                throw failure;
            }
            return stage;
        });
        stage.complete(null);

        assertThat(failureOf(result)).isSameAs(failure);
    }

}
