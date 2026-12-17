package org.entur.vehicles.graphql.publishers;

import org.entur.vehicles.data.QueryFilter;
import org.entur.vehicles.data.VehicleUpdate;
import org.entur.vehicles.metrics.PrometheusMetricsService;
import org.entur.vehicles.repository.VehicleRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;

@Component
public class VehicleUpdateRxPublisher {

    private final ShardedSink<VehicleUpdate> sink;
    private final PrometheusMetricsService metricsService;
    private final ActiveSubscriptions activeSubscriptions;
    private VehicleRepository repository;

    public VehicleUpdateRxPublisher(PrometheusMetricsService metricsService) {
        this(metricsService, ShardedSink.DEFAULT_SHARDS);
    }

    @Autowired
    public VehicleUpdateRxPublisher(PrometheusMetricsService metricsService,
            @Value("${entur.vehicle-positions.publisher.shards:" + ShardedSink.DEFAULT_SHARDS + "}") int shards) {
        this.metricsService = metricsService;
        this.sink = new ShardedSink<>("vehicle", shards);
        this.activeSubscriptions = new ActiveSubscriptions(
                duration -> metricsService.recordSubscriptionDuration(PrometheusMetricsService.TYPE_VEHICLE, duration));
        metricsService.registerActiveSubscriptions(PrometheusMetricsService.TYPE_VEHICLE, this::currentSubscribers);
        metricsService.registerSubscriptionDuration(PrometheusMetricsService.TYPE_VEHICLE);
    }

    public void setRepository(VehicleRepository repository) {
        this.repository = repository;
    }

    /**
     * Called from several Pub/Sub executor threads at once. The only work here is offering the
     * update to each shard's queue ({@link ShardedSink}); filtering, buffering and WebSocket
     * sends all run on other threads.
     */
    public void publishUpdate(VehicleUpdate vehicleUpdate) {
        sink.emit(vehicleUpdate, result ->
                metricsService.markDropped(PrometheusMetricsService.TYPE_VEHICLE, result.name().toLowerCase(Locale.ROOT), 1));
    }

    /**
     * {@code template} is required - Subscription always supplies a filter. It runs before the
     * subscription's queue: most updates match no more than a few subscriptions, and handing
     * one to a queue costs far more than filtering it.
     */
    public Flux<List<VehicleUpdate>> getPublisher(QueryFilter template, String uuid) {
        return activeSubscriptions.track(SubscriberQueue.decouple(
                        sink.asFlux(template::isMatch), () -> initialData(template),
                        dropped -> metricsService.markDropped(PrometheusMetricsService.TYPE_VEHICLE, SubscriberQueue.OVERFLOW_REASON, 1))
                .bufferTimeout(template.getBufferSize(), Duration.of(template.getBufferTimeMillis(), ChronoUnit.MILLIS))
                .onBackpressureDrop(batch -> metricsService.markDropped(PrometheusMetricsService.TYPE_VEHICLE, "backpressure", batch.size())));
    }

    /** What a new subscription starts with; read only once it receives live updates */
    private List<VehicleUpdate> initialData(QueryFilter template) {
        return repository == null ? List.of() : List.copyOf(repository.getVehicles(template));
    }

    /** Open subscriptions, including those still receiving their initial snapshot */
    public int currentSubscribers() {
        return activeSubscriptions.count();
    }
}