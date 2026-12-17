package org.entur.vehicles.repository;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.entur.vehicles.data.EstimatedTimetableUpdate;
import org.entur.vehicles.data.QueryFilter;
import org.entur.vehicles.data.SituationFilter;
import org.entur.vehicles.data.SituationUpdate;
import org.entur.vehicles.data.VehicleUpdate;
import org.entur.vehicles.graphql.publishers.EstimatedTimetableUpdateRxPublisher;
import org.entur.vehicles.graphql.publishers.SituationUpdateRxPublisher;
import org.entur.vehicles.graphql.publishers.VehicleUpdateRxPublisher;
import org.entur.vehicles.metrics.PrometheusMetricsService;
import org.entur.vehicles.service.InvalidLocationRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A query's filter runs once per stored entry. The repositories used to return a lazy view that
 * filtered the whole map again on every size() and iteration - three times per vehicle query,
 * counting every match in app.vehicles.client.response three times too.
 */
class SingleFilterPassTest {

    private final PrometheusMetricsService metrics =
            new PrometheusMetricsService(new PrometheusMeterRegistry(PrometheusConfig.DEFAULT));

    /** What a GraphQL query does with a result: logs its size, then graphql-java sizes and reads it */
    private static void use(Collection<?> result) {
        assertThat(result.size()).isEqualTo(1);
        assertThat(result.size()).isEqualTo(1);
        assertThat(new ArrayList<>(result)).hasSize(1);
    }

    @Test
    void vehicles() {
        AutoPurgingVehicleMap map = new AutoPurgingVehicleMap(Duration.ofMinutes(5), Duration.ofMinutes(5));
        VehicleRepository repository = new VehicleRepository(metrics, null, null, map, 180, false,
                new VehicleUpdateRxPublisher(metrics), new InvalidLocationRegistry("0.0/0.0"));
        map.put(new StorageKey(null, "1", null, null, null), new VehicleUpdate());
        QueryFilter filter = Mockito.mock(QueryFilter.class);
        when(filter.isMatch(any(VehicleUpdate.class))).thenReturn(true);

        use(repository.getVehicles(filter));

        verify(filter, times(1)).isMatch(any(VehicleUpdate.class));
    }

    @Test
    void timetables() {
        AutoPurgingTimetableMap map = new AutoPurgingTimetableMap(Duration.ofMinutes(5), Duration.ofMinutes(5));
        TimetableRepository repository = new TimetableRepository(metrics, null, null, null, map, 180,
                new EstimatedTimetableUpdateRxPublisher(metrics));
        map.put(new StorageKey(null, "1", null, null, null), new EstimatedTimetableUpdate());
        QueryFilter filter = Mockito.mock(QueryFilter.class);
        when(filter.isMatch(any(EstimatedTimetableUpdate.class))).thenReturn(true);

        use(repository.getTimetables(filter));

        verify(filter, times(1)).isMatch(any(EstimatedTimetableUpdate.class));
    }

    @Test
    void situations() {
        AutoPurgingSituationMap map = new AutoPurgingSituationMap(Duration.ofMinutes(5), Duration.ofMinutes(5));
        SituationRepository repository = new SituationRepository(metrics, null, map,
                new SituationUpdateRxPublisher(metrics), null);
        map.put(new SituationKey(null, "1"), new SituationUpdate());
        SituationFilter filter = Mockito.mock(SituationFilter.class);
        when(filter.isMatch(any(SituationUpdate.class))).thenReturn(true);

        use(repository.getSituations(filter));

        verify(filter, times(1)).isMatch(any(SituationUpdate.class));
    }
}
