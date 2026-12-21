package org.entur.vehicles.graphql.interceptors;

import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.graphql.server.WebGraphQlInterceptor;
import org.springframework.graphql.server.WebGraphQlRequest;
import org.springframework.graphql.server.WebGraphQlResponse;
import org.springframework.graphql.server.WebSocketGraphQlRequest;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.UUID;

import static org.entur.vehicles.graphql.interceptors.Constants.CLIENT_HEADER_KEY;
import static org.entur.vehicles.graphql.interceptors.Constants.TRACING_HEADER_NAME;

/**
 * Puts the client's name in the MDC while a request is executed, for logging and metrics. The
 * only interceptor that does: Spring runs every interceptor for HTTP and WebSocket requests alike,
 * in no defined order, so a second one would overwrite it.
 */
@Component
class HeaderInterceptor implements WebGraphQlInterceptor {

    @Value("${entur.vehicle-positions.client.name.header.name:Et-Client-Name}")
    private String CLIENT_HEADER_NAME;

    @Override
    public Mono<WebGraphQlResponse> intercept(WebGraphQlRequest request, Chain chain) {
        MDC.put(TRACING_HEADER_NAME, UUID.randomUUID().toString());
        MDC.put(CLIENT_HEADER_KEY, clientName(request));

        return chain.next(request).doOnNext(response -> {
            MDC.remove(CLIENT_HEADER_KEY);
            MDC.remove(TRACING_HEADER_NAME);
        });
    }

    /**
     * A WebSocket client's name from its connection_init payload, which browsers must use as they
     * cannot set headers on the handshake; otherwise the request's own header.
     */
    private String clientName(WebGraphQlRequest request) {
        if (request instanceof WebSocketGraphQlRequest webSocketRequest
                && webSocketRequest.getSessionInfo().getAttributes().get(CLIENT_HEADER_KEY) instanceof String name) {
            return name;
        }
        String header = request.getHeaders().getFirst(CLIENT_HEADER_NAME);
        return header != null ? header : "";
    }
}
