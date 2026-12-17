package org.entur.vehicles.graphql.publishers;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.util.concurrent.Queues;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * A multicast sink split into shards, each with its own queue drained by one thread, so that
 * publishing costs the Pub/Sub executor threads the same however many subscriptions there are.
 *
 * <p>An emit only offers the update to each shard's queue. The shard's drain thread then passes
 * it to the shard's subscriptions, which filter it right there: only what a subscription matches
 * is handed on to its own queue ({@link SubscriberQueue}). Emits used to hand every update to
 * every subscription's queue, to be filtered on the other side. With 500 subscriptions that was
 * over half a million offers a second in prd, at most 1.5 % of them for a match, and the thread
 * handoffs took about half of the pod's CPU.
 *
 * <p>Filters run on the drain threads and not in the emit because clients choose them: an
 * expensive one can hold up the subscriptions on its drain thread, but never ingest. The drain
 * threads are the sink's own, as another sink's filters, or GraphQL execution and JSON
 * serialisation on Reactor's shared parallel threads, could otherwise hold up a whole shard.
 *
 * <p>Each subscription sees updates one at a time, in the order they were emitted to its shard.
 * Updates emitted at the same time - such as two versions of one journey processed by two
 * threads - can reach subscriptions in different shards in different orders. The next update for
 * that journey or vehicle corrects it.
 */
final class ShardedSink<T> {

    private static final Logger LOG = LoggerFactory.getLogger(ShardedSink.class);

    static final int DEFAULT_SHARDS = 8;

    /**
     * Updates waiting per shard: over ten seconds of vehicle updates at the normal rate. A drain
     * thread handles them many times faster than that, so it only fills if a filter is stuck.
     */
    static final int SHARD_CAPACITY = 16_384;

    private final Shard<T>[] shards;
    /** The shard the next subscription's choice starts from */
    private final AtomicInteger nextSubscriptionShard = new AtomicInteger();
    /** The shard the next emit starts from, so concurrent emits mostly start on different locks */
    private final AtomicInteger nextEmitShard = new AtomicInteger();

    private static final class Shard<T> {

        private final Sinks.Many<T> queue =
                Sinks.many().unicast().onBackpressureBuffer(Queues.<T>get(SHARD_CAPACITY).get());
        private final Sinks.Many<T> subscriptions = Sinks.many().multicast().directBestEffort();

        Shard(Scheduler drain) {
            queue.asFlux().publishOn(drain).subscribe(this::deliver);
        }

        /** A Reactor sink rejects overlapping emits, so they are serialised */
        synchronized Sinks.EmitResult offer(T value) {
            return queue.tryEmitNext(value);
        }

        /** Only called by the shard's drain, one update at a time, so this needs no lock */
        private void deliver(T value) {
            try {
                // The result is not checked: subscriptions request without bound (SubscriberQueue
                // counts what it cannot hold), and having no subscriptions is not a failure
                subscriptions.tryEmitNext(value);
            } catch (Throwable t) {
                // Reactor hands ordinary exceptions to the subscription that threw them, but
                // rethrows fatal ones, such as an OutOfMemoryError. Letting it out would end this
                // drain, and all its subscriptions' updates. Those after the one that threw miss
                // this update, so filters must not get here: see asFlux.
                LOG.error("Failed to deliver an update to a shard's subscriptions", t);
            }
        }
    }

    @SuppressWarnings("unchecked")
    /** @param name of the drain threads: publish-{name}-{n} */
    ShardedSink(String name, int shardCount) {
        if (shardCount < 1) {
            throw new IllegalArgumentException("shardCount must be at least 1, was " + shardCount);
        }
        // Daemon threads, so they do not keep the application running
        Scheduler drain = Schedulers.newParallel("publish-" + name, shardCount, true);
        shards = new Shard[shardCount];
        for (int i = 0; i < shardCount; i++) {
            shards[i] = new Shard<>(drain);
        }
    }

    /**
     * Offers {@code value} to every shard. Thread-safe, and never waits for a subscription.
     *
     * @param onFailure called at most once per emit, with the first failed shard's result, so a
     *                  lost update is counted once
     */
    void emit(T value, Consumer<Sinks.EmitResult> onFailure) {
        int start = Math.floorMod(nextEmitShard.getAndIncrement(), shards.length);
        Sinks.EmitResult failure = null;
        for (int n = 0; n < shards.length; n++) {
            Sinks.EmitResult result = shards[(start + n) % shards.length].offer(value);
            if (failure == null && result.isFailure()) {
                failure = result;
            }
        }
        if (failure != null) {
            onFailure.accept(failure);
        }
    }

    /**
     * A new subscription's stream of the updates {@code filter} accepts, filtered and delivered on
     * its shard's drain thread: what follows must be quick, and request without bound. A filter
     * that fails ends its own subscription only. The shard is chosen when it is subscribed to, not when
     * the Flux is created: the one with the fewest subscriptions, ties going round-robin, so a
     * burst of clients reconnecting at once is still spread out.
     */
    Flux<T> asFlux(Predicate<T> filter) {
        return Flux.defer(() -> leastLoaded().subscriptions.asFlux())
                .filter(value -> {
                    try {
                        return filter.test(value);
                    } catch (StackOverflowError e) {
                        // Fatal to Reactor, which would rethrow it: see Shard.deliver
                        throw new IllegalStateException("Filter overflowed the stack", e);
                    }
                });
    }

    private Shard<T> leastLoaded() {
        int offset = Math.floorMod(nextSubscriptionShard.getAndIncrement(), shards.length);
        Shard<T> least = null;
        int leastCount = Integer.MAX_VALUE;
        for (int n = 0; n < shards.length; n++) {
            Shard<T> shard = shards[(offset + n) % shards.length];
            int count = shard.subscriptions.currentSubscriberCount();
            if (count < leastCount) {
                least = shard;
                leastCount = count;
            }
        }
        return least;
    }

    int currentSubscriberCount() {
        int count = 0;
        for (Shard<T> shard : shards) {
            count += shard.subscriptions.currentSubscriberCount();
        }
        return count;
    }

    /** For tests */
    int[] subscribersPerShard() {
        int[] counts = new int[shards.length];
        for (int i = 0; i < shards.length; i++) {
            counts[i] = shards[i].subscriptions.currentSubscriberCount();
        }
        return counts;
    }
}
