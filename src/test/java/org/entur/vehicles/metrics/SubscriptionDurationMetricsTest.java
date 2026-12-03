package org.entur.vehicles.metrics;

import io.micrometer.core.instrument.Timer;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.entur.vehicles.data.QueryFilter;
import org.entur.vehicles.data.SituationFilter;
import org.entur.vehicles.graphql.publishers.EstimatedTimetableUpdateRxPublisher;
import org.entur.vehicles.graphql.publishers.SituationUpdateRxPublisher;
import org.entur.vehicles.graphql.publishers.VehicleUpdateRxPublisher;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

class SubscriptionDurationMetricsTest {

    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final PrometheusMetricsService metrics = new PrometheusMetricsService(registry);
    private final QueryFilter all = new QueryFilter(metrics, null, null, null, null, null, null, null,
            null, null, null, null, null, null, 20, 50);

    private Timer timer(String type) {
        Timer timer = registry.find("app.vehicles.subscription.duration").tag("dataType", type).timer();
        assertThat(timer).as("duration timer for %s", type).isNotNull();
        return timer;
    }

    @Test
    void everyPublisherRecordsASubscriptionOnceItEnds() {
        SituationFilter allSituations = Mockito.mock(SituationFilter.class);
        when(allSituations.getBufferSize()).thenReturn(20);
        when(allSituations.getBufferTimeMillis()).thenReturn(50);

        assertRecordedOnEnd("vehicle", new VehicleUpdateRxPublisher(metrics).getPublisher(all, "v"));
        assertRecordedOnEnd("timetable", new EstimatedTimetableUpdateRxPublisher(metrics).getPublisher(all, "t"));
        assertRecordedOnEnd("situation", new SituationUpdateRxPublisher(metrics).getPublisher(allSituations, "s"));
    }

    private void assertRecordedOnEnd(String type, Flux<?> publisher) {
        // Registered before the first subscription ends, so rate() and increase() see that one too
        assertThat(timer(type).count()).isZero();

        Disposable subscription = publisher.subscribe();
        assertThat(timer(type).count()).isZero();

        subscription.dispose();
        assertThat(timer(type).count()).isEqualTo(1);
    }

    @Test
    void eachSubscriptionIsTimedFromItsOwnStart() throws Exception {
        Flux<? extends List<?>> publisher = new VehicleUpdateRxPublisher(metrics).getPublisher(all, "v");

        Thread.sleep(300); // not subscribed yet: must not count
        Disposable first = publisher.subscribe();
        Thread.sleep(300);
        long secondStarted = System.nanoTime();
        publisher.subscribe().dispose();
        double secondAtMost = (System.nanoTime() - secondStarted) / 1e6;

        assertThat(timer("vehicle").totalTime(TimeUnit.MILLISECONDS)).isPositive().isLessThanOrEqualTo(secondAtMost);

        first.dispose();
        assertThat(timer("vehicle").count()).isEqualTo(2);
        assertThat(timer("vehicle").max(TimeUnit.MILLISECONDS)).isGreaterThanOrEqualTo(300);
    }

    @Test
    void durationsAreBucketedUpToADay() {
        metrics.recordSubscriptionDuration(PrometheusMetricsService.TYPE_VEHICLE, Duration.ofHours(10));

        assertThat(registry.scrape())
                .contains("app_vehicles_subscription_duration_seconds_bucket{dataType=\"vehicle\",le=\"1.0\"} 0")
                .contains("app_vehicles_subscription_duration_seconds_bucket{dataType=\"vehicle\",le=\"21600.0\"} 0")
                .contains("app_vehicles_subscription_duration_seconds_bucket{dataType=\"vehicle\",le=\"43200.0\"} 1")
                .contains("app_vehicles_subscription_duration_seconds_bucket{dataType=\"vehicle\",le=\"86400.0\"} 1");
    }
}
