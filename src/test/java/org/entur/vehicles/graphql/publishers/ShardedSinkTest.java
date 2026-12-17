package org.entur.vehicles.graphql.publishers;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Ingest used to emit to WebSocket subscriptions under a single lock, which capped a pod's
 * throughput whatever its number of Pub/Sub threads: in prd a pod fell ten minutes behind at the
 * morning peak. The sink is now split into shards, each with a queue and a thread that drains it.
 * That must not lose or duplicate updates, a stuck or failing subscription must not hold up
 * ingest or stop its shard, and subscriptions must stay spread over the shards.
 */
class ShardedSinkTest {

    private final List<Disposable> subscriptions = new ArrayList<>();

    @AfterEach
    void tearDown() {
        subscriptions.forEach(Disposable::dispose);
    }

    @Test
    void everySubscriptionGetsEveryUpdateWhenManyThreadsEmitAtOnce() throws Exception {
        ShardedSink<Integer> sink = new ShardedSink<>(4);
        int subscriberCount = 10;
        List<AtomicInteger> received = new ArrayList<>();
        for (int s = 0; s < subscriberCount; s++) {
            AtomicInteger count = new AtomicInteger();
            received.add(count);
            subscriptions.add(sink.asFlux().subscribe(v -> count.incrementAndGet()));
        }
        AtomicInteger failures = new AtomicInteger();

        int threads = 8;
        // Together they fit in a shard's queue, however far behind its drain is
        int perThread = ShardedSink.SHARD_CAPACITY / threads;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            Thread.ofPlatform().daemon().start(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        sink.emit(i, result -> failures.incrementAndGet());
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();

        // Overlapping emits to one shard would fail with FAIL_NON_SERIALIZED and be lost
        assertThat(failures).hasValue(0);
        for (AtomicInteger count : received) {
            await(() -> count.get() >= threads * perThread);
            assertThat(count).hasValue(threads * perThread);
        }
    }

    @Test
    void subscriptionsAreSpreadEvenlyAndRefillTheEmptiestShard() {
        ShardedSink<Integer> sink = new ShardedSink<>(4);
        List<Disposable> first = new ArrayList<>();
        for (int s = 0; s < 8; s++) {
            first.add(sink.asFlux().subscribe());
        }
        assertThat(sink.subscribersPerShard()).containsExactly(2, 2, 2, 2);

        // Two clients of the same shard leave; the next two subscriptions go there
        int[] before = sink.subscribersPerShard();
        first.get(0).dispose();
        first.get(4).dispose();
        int[] after = sink.subscribersPerShard();
        int emptied = -1;
        for (int i = 0; i < after.length; i++) {
            if (after[i] == before[i] - 2) {
                emptied = i;
            }
        }
        assertThat(emptied).as("both disposed subscriptions were in one shard").isNotNegative();

        subscriptions.add(sink.asFlux().subscribe());
        subscriptions.add(sink.asFlux().subscribe());
        assertThat(sink.subscribersPerShard()).containsExactly(2, 2, 2, 2);
        assertThat(sink.currentSubscriberCount()).isEqualTo(8);
        subscriptions.addAll(first);
    }

    @Test
    void theShardIsChosenWhenSubscribedNotWhenTheFluxIsCreated() {
        ShardedSink<Integer> sink = new ShardedSink<>(4);
        // Fluxes created together, then subscribed one by one - as when many clients reconnect
        List<Flux<Integer>> fluxes = new ArrayList<>();
        for (int s = 0; s < 4; s++) {
            fluxes.add(sink.asFlux());
        }
        fluxes.forEach(f -> subscriptions.add(f.subscribe()));
        assertThat(sink.subscribersPerShard()).containsExactly(1, 1, 1, 1);
    }

    /** In the first shard: stuck on its first update until released */
    private CountDownLatch stuckSubscription(ShardedSink<Integer> sink) {
        CountDownLatch release = new CountDownLatch(1);
        subscriptions.add(release::countDown);
        subscriptions.add(sink.asFlux().subscribe(v -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        return release;
    }

    @Test
    void aStuckSubscriptionHoldsUpNeitherEmitsNorOtherShards() throws Exception {
        ShardedSink<Integer> sink = new ShardedSink<>(2);
        stuckSubscription(sink);
        AtomicInteger otherReceived = new AtomicInteger();
        subscriptions.add(sink.asFlux().subscribe(v -> otherReceived.incrementAndGet()));
        assertThat(sink.subscribersPerShard()).containsExactly(1, 1);

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            for (int i = 0; i < 100; i++) {
                sink.emit(i, r -> { });
            }
        }, "emit waited for a subscription");

        await(() -> otherReceived.get() >= 100);
        assertThat(otherReceived).hasValue(100);
    }

    @Test
    void anUpdateFullShardsCannotTakeIsReportedOnce() {
        ShardedSink<Integer> sink = new ShardedSink<>(2);
        stuckSubscription(sink);
        stuckSubscription(sink);
        assertThat(sink.subscribersPerShard()).containsExactly(1, 1);

        List<Sinks.EmitResult> failures = new ArrayList<>();
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            // The queue, and what the drain thread had already taken from it
            for (int i = 0; i < ShardedSink.SHARD_CAPACITY + 1_024; i++) {
                sink.emit(i, r -> { });
            }
            sink.emit(-1, failures::add);
        });

        assertThat(failures).containsExactly(Sinks.EmitResult.FAIL_OVERFLOW);
    }

    @Test
    void aFatalErrorInOneSubscriptionDoesNotStopItsShard() throws Exception {
        ShardedSink<Integer> sink = new ShardedSink<>(1);
        // As a client's regular expression can; Reactor rethrows it instead of cancelling
        subscriptions.add(sink.asFlux().filter(v -> {
            if (v == 1) {
                throw new StackOverflowError("test");
            }
            return true;
        }).subscribe());
        List<Integer> received = Collections.synchronizedList(new ArrayList<>());
        subscriptions.add(sink.asFlux().subscribe(received::add));

        try {
            sink.emit(1, r -> { });
        } catch (StackOverflowError e) {
            // Must not reach the emitting thread either
            fail("the emitting thread got the subscription's error");
        }
        sink.emit(2, r -> { });

        await(() -> received.contains(2));
        assertThat(received).contains(2);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(2);
        }
    }

    @Test
    void noSubscribersIsNotAFailure() {
        ShardedSink<Integer> sink = new ShardedSink<>(3);
        List<Sinks.EmitResult> failures = new ArrayList<>();
        sink.emit(1, failures::add);
        assertThat(failures).isEmpty();
        assertThat(sink.currentSubscriberCount()).isZero();
    }

    @Test
    void atLeastOneShard() {
        assertThatThrownBy(() -> new ShardedSink<Integer>(0)).isInstanceOf(IllegalArgumentException.class);
    }
}
