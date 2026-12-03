package org.entur.vehicles.graphql.publishers;

import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Counts a publisher's open GraphQL subscriptions, from subscribe until cancel, completion or
 * error, and reports how long each one lasted when it ends.
 *
 * <p>Counted here rather than from the sink's subscriber count, so the count does not depend on
 * when {@link SubscriberQueue} subscribes to the sink. It used to do so only once the initial
 * snapshot had been sent, and the sink's count then read low right after a reconnect storm.
 */
final class ActiveSubscriptions {

    private final AtomicInteger count = new AtomicInteger();
    private final Consumer<Duration> onEnded;

    /** @param onEnded called once per subscription, with how long it lasted */
    ActiveSubscriptions(Consumer<Duration> onEnded) {
        this.onEnded = onEnded;
    }

    <T> Flux<T> track(Flux<T> subscription) {
        // Deferred, so that each subscriber gets its own start time
        return Flux.defer(() -> {
            long started = System.nanoTime();
            return subscription
                    .doOnSubscribe(s -> count.incrementAndGet())
                    .doFinally(signal -> {
                        count.decrementAndGet();
                        onEnded.accept(Duration.ofNanos(System.nanoTime() - started));
                    });
        });
    }

    int count() {
        return count.get();
    }
}
