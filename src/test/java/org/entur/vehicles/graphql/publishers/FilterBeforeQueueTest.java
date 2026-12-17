package org.entur.vehicles.graphql.publishers;

import io.micrometer.core.instrument.Counter;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.entur.vehicles.data.EstimatedTimetableUpdate;
import org.entur.vehicles.data.QueryFilter;
import org.entur.vehicles.data.VehicleUpdate;
import org.entur.vehicles.data.model.Codespace;
import org.entur.vehicles.metrics.PrometheusMetricsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Only updates a subscription's filter matches may reach its queue. Every update used to be handed
 * to every subscription's own queue and filtered on the other side: with 500 subscriptions that
 * was over half a million thread handoffs a second in prd, of which about 1.5 % matched, and 48 %
 * of the pod's CPU.
 *
 * <p>A client that has stopped reading shows which updates reach its queue: only those can
 * overflow it.
 */
class FilterBeforeQueueTest {

    private static final int BUFFER_SIZE = 20;
    private static final int NOT_MATCHING = 2 * (SubscriberQueue.CAPACITY + SubscriberQueue.HANDOFF);

    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final PrometheusMetricsService metrics = new PrometheusMetricsService(registry);
    private final CountDownLatch stuck = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final List<Disposable> subscriptions = new ArrayList<>();

    @AfterEach
    void tearDown() {
        release.countDown();
        subscriptions.forEach(Disposable::dispose);
    }

    private QueryFilter codespace(String codespaceId) {
        return new QueryFilter(metrics, null, null, null, null, codespaceId, null, null,
                null, null, null, null, null, null, BUFFER_SIZE, 50);
    }

    private double dropped(String type) {
        return registry.find("app.vehicles.dropped").tag("dataType", type)
                .counters().stream().mapToDouble(Counter::count).sum();
    }

    @Test
    void vehicleUpdatesASubscriptionDoesNotMatchNeverReachItsQueue() throws Exception {
        VehicleUpdateRxPublisher publisher = new VehicleUpdateRxPublisher(metrics, 1);
        assertOnlyMatchesReachTheQueue("vehicle",
                publisher.getPublisher(codespace("AAA"), "stuck"),
                publisher.getPublisher(codespace("BBB"), "healthy"),
                codespaceId -> {
                    VehicleUpdate update = new VehicleUpdate();
                    update.setCodespace(Codespace.getCodespace(codespaceId));
                    publisher.publishUpdate(update);
                });
    }

    @Test
    void timetableUpdatesASubscriptionDoesNotMatchNeverReachItsQueue() throws Exception {
        EstimatedTimetableUpdateRxPublisher publisher = new EstimatedTimetableUpdateRxPublisher(metrics, 1);
        assertOnlyMatchesReachTheQueue("timetable",
                publisher.getPublisher(codespace("AAA"), "stuck"),
                publisher.getPublisher(codespace("BBB"), "healthy"),
                codespaceId -> {
                    EstimatedTimetableUpdate update = new EstimatedTimetableUpdate();
                    update.setCodespace(Codespace.getCodespace(codespaceId));
                    publisher.publishUpdate(update);
                });
    }

    private <T> void assertOnlyMatchesReachTheQueue(String type, Flux<List<T>> stuckClient, Flux<List<T>> healthyClient,
                                                    Consumer<String> publish) throws Exception {
        subscriptions.add(stuckClient.subscribe(batch -> {
            stuck.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        AtomicInteger received = new AtomicInteger();
        subscriptions.add(healthyClient.subscribe(batch -> received.addAndGet(batch.size())));
        for (int i = 0; i < BUFFER_SIZE; i++) {
            publish.accept("AAA");
        }
        assertThat(stuck.await(5, TimeUnit.SECONDS)).isTrue();

        // In chunks the healthy client keeps up with; once it has them all, so has the stuck one
        for (int published = 0; published < NOT_MATCHING; ) {
            for (int i = 0; i < 256; i++, published++) {
                publish.accept("BBB");
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (received.get() < published && System.nanoTime() < deadline) {
                Thread.sleep(2);
            }
            assertThat(received).hasValue(published);
        }

        assertThat(dropped(type)).as("updates for others took space in the stuck client's queue").isZero();
    }
}
