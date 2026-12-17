package org.entur.vehicles.graphql.websocket;

import org.entur.vehicles.graphql.publishers.VehicleUpdateRxPublisher;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;

/**
 * A client whose subscription is rejected must be told why, as for a query. Filters that used to
 * be regular expressions are now rejected, and the client only got "Subscription error".
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.graphql.websocket.path=/subscriptions")
class SubscriptionErrorTest {

    @LocalServerPort
    int port;

    @MockitoSpyBean
    VehicleUpdateRxPublisher vehicles;

    /** Subscribes, and returns the first message about that subscription */
    private String subscribe(String subscription) throws Exception {
        CompletableFuture<String> answer = new CompletableFuture<>();
        TextWebSocketHandler client = new TextWebSocketHandler() {
            @Override
            public void afterConnectionEstablished(WebSocketSession session) throws IOException {
                session.sendMessage(new TextMessage("{\"type\":\"connection_init\",\"payload\":{}}"));
            }

            @Override
            protected void handleTextMessage(WebSocketSession session, TextMessage message) throws IOException {
                if (message.getPayload().contains("\"connection_ack\"")) {
                    session.sendMessage(new TextMessage("{\"id\":\"1\",\"type\":\"subscribe\",\"payload\":{\"query\":\""
                            + subscription.replace("\"", "\\\"") + "\"}}"));
                } else if (message.getPayload().contains("\"id\":\"1\"")) {
                    answer.complete(message.getPayload());
                }
            }
        };
        WebSocketHttpHeaders headers = new WebSocketHttpHeaders();
        headers.setSecWebSocketProtocol(List.of("graphql-transport-ws"));
        WebSocketSession session = new StandardWebSocketClient()
                .execute(client, headers, URI.create("ws://localhost:" + port + "/subscriptions"))
                .get(10, TimeUnit.SECONDS);
        try {
            return answer.get(10, TimeUnit.SECONDS);
        } finally {
            session.close();
        }
    }

    @Test
    void aRejectedFilterIsExplained() throws Exception {
        for (String field : List.of("vehicles", "timetables")) {
            assertThat(subscribe("subscription { " + field + "(lineRef: \"RUT:Line:(1|2)\") { lastUpdated } }"))
                    .as(field)
                    .contains("\"type\":\"error\"").contains("BAD_REQUEST")
                    .contains("lineRef does not support regular expressions");
        }
    }

    @Test
    void otherErrorsDoNotRevealTheirMessage() throws Exception {
        doReturn(Flux.error(new IllegalStateException("internal detail"))).when(vehicles).getPublisher(any(), any());

        assertThat(subscribe("subscription { vehicles { lastUpdated } }"))
                .contains("\"type\":\"error\"").contains("INTERNAL_ERROR").doesNotContain("internal detail");
    }
}
