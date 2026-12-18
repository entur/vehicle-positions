package org.entur.vehicles.graphql.interceptors;

import org.entur.vehicles.metrics.PrometheusMetricsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.graphql.server.WebSocketGraphQlInterceptor;
import org.springframework.graphql.server.WebSocketSessionInfo;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.Map;

import static org.entur.vehicles.graphql.interceptors.Constants.CLIENT_HEADER_KEY;

@Component
class HeaderWebsocketInterceptor implements WebSocketGraphQlInterceptor {

    private static final Logger LOG = LoggerFactory.getLogger(HeaderWebsocketInterceptor.class);


    @Value("${entur.vehicle-positions.client.name.header.name:Et-Client-Name}")
    private String CLIENT_HEADER_NAME;

    @Autowired
    PrometheusMetricsService metricsService;

    @Override
    public Mono<Object> handleConnectionInitialization(WebSocketSessionInfo sessionInfo, Map<String, Object> connectionInitPayload) {
        String clientName = clientName(connectionInitPayload);
        if (clientName != null) {
            // Read by HeaderInterceptor for every request on this connection
            sessionInfo.getAttributes().put(CLIENT_HEADER_KEY, clientName);
        }
        try {
            MDC.put(CLIENT_HEADER_KEY, clientName != null ? clientName : "");
            metricsService.markSubscriptionStarted();
        } finally {
            MDC.remove(CLIENT_HEADER_KEY);
        }

        return WebSocketGraphQlInterceptor.super.handleConnectionInitialization(sessionInfo, connectionInitPayload);
    }

    /** The client's name from connection_init's headers; header names are case-insensitive */
    private String clientName(Map<String, Object> connectionInitPayload) {
        if (connectionInitPayload != null && connectionInitPayload.get("headers") instanceof Map<?, ?> headers) {
            for (Map.Entry<?, ?> header : headers.entrySet()) {
                if (header.getKey() instanceof String name && name.equalsIgnoreCase(CLIENT_HEADER_NAME)
                        && header.getValue() instanceof String value) {
                    return value;
                }
            }
        }
        return null;
    }

    @Override
    public Mono<Void> handleCancelledSubscription(WebSocketSessionInfo sessionInfo, String subscriptionId) {
        LOG.debug("Subscription cancelled properly.");

        return WebSocketGraphQlInterceptor.super.handleCancelledSubscription(sessionInfo, subscriptionId);
    }

    @Override
    public void handleConnectionClosed(WebSocketSessionInfo sessionInfo, int statusCode, Map<String, Object> connectionInitPayload) {
        LOG.debug("Subscription closed.");
        try {
            // Counted under the same name as the start, which handleConnectionInitialization read
            MDC.put(CLIENT_HEADER_KEY, sessionInfo.getAttributes().get(CLIENT_HEADER_KEY) instanceof String name ? name : "");
            metricsService.markSubscriptionEnded();
        } finally {
            MDC.remove(CLIENT_HEADER_KEY);
        }
        WebSocketGraphQlInterceptor.super.handleConnectionClosed(sessionInfo, statusCode, connectionInitPayload);
    }
}
