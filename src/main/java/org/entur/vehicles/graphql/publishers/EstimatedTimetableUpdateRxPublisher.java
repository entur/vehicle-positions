package org.entur.vehicles.graphql.publishers;

import org.entur.vehicles.data.EstimatedTimetableUpdate;
import org.entur.vehicles.data.QueryFilter;
import org.entur.vehicles.metrics.PrometheusMetricsService;
import org.entur.vehicles.repository.TimetableRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;

@Component
public class EstimatedTimetableUpdateRxPublisher {

    private final ShardedSink<EstimatedTimetableUpdate> sink;
    private final PrometheusMetricsService metricsService;
    private final ActiveSubscriptions activeSubscriptions;
    private TimetableRepository repository;

    public EstimatedTimetableUpdateRxPublisher(PrometheusMetricsService metricsService) {
        this(metricsService, ShardedSink.DEFAULT_SHARDS);
    }

    @Autowired
    public EstimatedTimetableUpdateRxPublisher(PrometheusMetricsService metricsService,
            @Value("${entur.vehicle-positions.publisher.shards:" + ShardedSink.DEFAULT_SHARDS + "}") int shards) {
        this.metricsService = metricsService;
        this.sink = new ShardedSink<>("timetable", shards);
        this.activeSubscriptions = new ActiveSubscriptions(
                duration -> metricsService.recordSubscriptionDuration(PrometheusMetricsService.TYPE_TIMETABLE, duration));
        metricsService.registerActiveSubscriptions(PrometheusMetricsService.TYPE_TIMETABLE, this::currentSubscribers);
        metricsService.registerSubscriptionDuration(PrometheusMetricsService.TYPE_TIMETABLE);
    }

    public void setRepository(TimetableRepository repository) {
        this.repository = repository;
    }

    /**
     * Called from several Pub/Sub executor threads at once. The only work here is offering the
     * update to each shard's queue ({@link ShardedSink}); filtering, buffering and WebSocket
     * sends all run on other threads.
     */
    public void publishUpdate(EstimatedTimetableUpdate vehicleUpdate) {
        sink.emit(vehicleUpdate, result ->
                metricsService.markDropped(PrometheusMetricsService.TYPE_TIMETABLE, result.name().toLowerCase(Locale.ROOT), 1));
    }

    /**
     * {@code template} is required - Subscription always supplies a filter. It runs before the
     * subscription's queue: most updates match no more than a few subscriptions, and handing
     * one to a queue costs far more than filtering it.
     */
    public Flux<List<EstimatedTimetableUpdate>> getPublisher(QueryFilter template, String uuid) {
        return activeSubscriptions.track(SubscriberQueue.decouple(
                        sink.asFlux(template::isMatch), () -> initialData(template),
                        dropped -> metricsService.markDropped(PrometheusMetricsService.TYPE_TIMETABLE, SubscriberQueue.OVERFLOW_REASON, 1))
                .bufferTimeout(template.getBufferSize(), Duration.of(template.getBufferTimeMillis(), ChronoUnit.MILLIS))
                .onBackpressureDrop(batch -> metricsService.markDropped(PrometheusMetricsService.TYPE_TIMETABLE, "backpressure", batch.size())));
    }

    /** What a new subscription starts with; read only once it receives live updates */
    private List<EstimatedTimetableUpdate> initialData(QueryFilter template) {
        return repository == null ? List.of() : List.copyOf(repository.getTimetables(template));
    }

    /** Open subscriptions, including those still receiving their initial snapshot */
    public int currentSubscribers() {
        return activeSubscriptions.count();
    }
}