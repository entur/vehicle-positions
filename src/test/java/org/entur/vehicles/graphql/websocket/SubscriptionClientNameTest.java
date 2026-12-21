package org.entur.vehicles.graphql.websocket;

import io.micrometer.core.instrument.Counter;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.entur.vehicles.data.EstimatedTimetableUpdate;
import org.entur.vehicles.data.model.Codespace;
import org.entur.vehicles.graphql.publishers.EstimatedTimetableUpdateRxPublisher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Browsers cannot set headers on a WebSocket handshake, so clients such as entur-client-web send
 * their name in the connection_init payload. Header names are case-insensitive, so the payload's
 * must be too; and the name must reach the counters of what the subscription delivers, which run
 * on other threads than the one that read it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.graphql.websocket.path=/subscriptions")
class SubscriptionClientNameTest {

    @LocalServerPort
    int port;

    @Autowired
    EstimatedTimetableUpdateRxPublisher timetables;

    @Autowired
    PrometheusMeterRegistry registry;

    private double count(String meter, String clientName) {
        return registry.find(meter).tag("EtClientName", clientName)
                .counters().stream().mapToDouble(Counter::count).sum();
    }

    private double delivered(String clientName) {
        return registry.find("app.vehicles.client.response").tag("EtClientName", clientName).tag("queryType", "SUBSCRIPTION")
                .counters().stream().mapToDouble(Counter::count).sum();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ET-Client-Name", "Et-Client-Name", "et-client-name"})
    void theNameInConnectionInitIsCountedForTheSubscription(String headerName) throws Exception {
        String clientName = "client-sending-" + headerName;
        CompletableFuture<String> data = new CompletableFuture<>();
        TextWebSocketHandler client = new TextWebSocketHandler() {
            @Override
            public void afterConnectionEstablished(WebSocketSession session) throws IOException {
                session.sendMessage(new TextMessage("{\"type\":\"connection_init\",\"payload\":{\"headers\":{\""
                        + headerName + "\":\"" + clientName + "\"}}}"));
            }

            @Override
            protected void handleTextMessage(WebSocketSession session, TextMessage message) throws IOException {
                if (message.getPayload().contains("\"connection_ack\"")) {
                    session.sendMessage(new TextMessage("{\"id\":\"1\",\"type\":\"subscribe\",\"payload\":{\"query\":"
                            + "\"subscription { timetables(codespaceId: \\\"CNT\\\", bufferTime: 10) { vehicleId } }\"}}"));
                } else if (message.getPayload().contains("\"next\"")) {
                    data.complete(message.getPayload());
                }
            }
        };
        WebSocketHttpHeaders headers = new WebSocketHttpHeaders();
        headers.setSecWebSocketProtocol(List.of("graphql-transport-ws"));
        int before = timetables.currentSubscribers();
        WebSocketSession session = new StandardWebSocketClient()
                .execute(client, headers, URI.create("ws://localhost:" + port + "/subscriptions"))
                .get(10, TimeUnit.SECONDS);
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (timetables.currentSubscribers() <= before && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            EstimatedTimetableUpdate update = new EstimatedTimetableUpdate();
            update.setCodespace(Codespace.getCodespace("CNT"));
            update.setVehicleId("vehicle-1");
            update.setLastUpdated(ZonedDateTime.now());
            timetables.publishUpdate(update);

            assertThat(data.get(10, TimeUnit.SECONDS)).contains("vehicle-1");
            assertThat(count("app.vehicles.subscription.started", clientName)).isEqualTo(1);
            assertThat(delivered(clientName)).isEqualTo(1);
        } finally {
            session.close();
        }
    }

    @Test
    void aQueryIsStillCountedUnderTheNameInItsHeader() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/graphql"))
                        .header("Content-Type", "application/json")
                        .header("ET-Client-Name", "client-sending-a-query")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"query\":\"{ vehicles { lastUpdated } }\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(count("app.vehicles.query", "client-sending-a-query")).isEqualTo(1);
    }
}
