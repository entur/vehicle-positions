package org.entur.vehicles.metrics;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.entur.vehicles.graphql.interceptors.Constants.CLIENT_HEADER_KEY;

/**
 * A client's name is whatever it sends, and every name becomes a set of Prometheus series. A
 * script sending a new name with each request could grow the registry and the scrape without
 * limit. In prd a pod sees about 500 real names in two days.
 */
class ClientNameLabelsTest {

    @AfterEach
    void clearMdc() {
        MDC.remove(CLIENT_HEADER_KEY);
    }

    @Test
    void realNamesAreKeptAsTheyAre() {
        ClientNameLabels labels = new ClientNameLabels(10);

        assertThat(labels.label("entur-client-web")).isEqualTo("entur-client-web");
        assertThat(labels.label("G-TogInfo/1.0 (personal train map app; install-d47a1b995cfd4ed0)"))
                .isEqualTo("G-TogInfo/1.0 (personal train map app; install-d47a1b995cfd4ed0)");
        assertThat(labels.label("lwrail_loporail (+https://loporail.com)")).isEqualTo("lwrail_loporail (+https://loporail.com)");
    }

    @Test
    void noNameStaysEmpty() {
        ClientNameLabels labels = new ClientNameLabels(10);

        assertThat(labels.label(null)).isEmpty();
        assertThat(labels.label("")).isEmpty();
    }

    @Test
    void namesThatAreTooLongOrNotPrintableAreOther() {
        ClientNameLabels labels = new ClientNameLabels(10);

        assertThat(labels.label("x".repeat(ClientNameLabels.MAX_LENGTH))).hasSize(ClientNameLabels.MAX_LENGTH);
        assertThat(labels.label("x".repeat(ClientNameLabels.MAX_LENGTH + 1))).isEqualTo(ClientNameLabels.OTHER);
        assertThat(labels.label("line\nbreak")).isEqualTo(ClientNameLabels.OTHER);
        assertThat(labels.label("blåbær")).isEqualTo(ClientNameLabels.OTHER);
    }

    @Test
    void onlyTheFirstNamesGetTheirOwnLabel() {
        ClientNameLabels labels = new ClientNameLabels(3);

        assertThat(labels.label("a")).isEqualTo("a");
        assertThat(labels.label("b")).isEqualTo("b");
        assertThat(labels.label("c")).isEqualTo("c");
        assertThat(labels.label("d")).isEqualTo(ClientNameLabels.OTHER);
        assertThat(labels.label("a")).as("a name already seen keeps its label").isEqualTo("a");
    }

    @Test
    void theCapHoldsUnderConcurrentClients() throws Exception {
        ClientNameLabels labels = new ClientNameLabels(100);
        Set<String> given = java.util.concurrent.ConcurrentHashMap.newKeySet();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        IntStream.range(0, 10_000).forEach(i -> pool.execute(() -> given.add(labels.label("client-" + i))));
        pool.shutdown();
        assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();

        given.remove(ClientNameLabels.OTHER);
        assertThat(given).hasSize(100);
    }

    @Test
    void theMetricsUseTheLimitedLabel() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        PrometheusMetricsService metrics = new PrometheusMetricsService(registry);

        for (int i = 0; i < ClientNameLabels.MAX_NAMES + 50; i++) {
            MDC.put(CLIENT_HEADER_KEY, "client-" + i);
            metrics.markVehicleQuery();
        }
        MDC.put(CLIENT_HEADER_KEY, "x".repeat(ClientNameLabels.MAX_LENGTH + 1));
        metrics.markSubscriptionStarted();

        Set<String> names = new HashSet<>();
        registry.getMeters().forEach(meter -> {
            String name = meter.getId().getTag(CLIENT_HEADER_KEY);
            if (name != null) {
                names.add(name);
            }
        });
        assertThat(names).hasSize(ClientNameLabels.MAX_NAMES + 1).contains(ClientNameLabels.OTHER);
        assertThat(registry.find("app.vehicles.query").tag(CLIENT_HEADER_KEY, ClientNameLabels.OTHER).counter().count())
                .isEqualTo(50);
    }
}
