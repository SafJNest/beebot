package com.safjnest.observability.ops;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.safjnest.status.StatusService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

public final class OpsHandler implements HttpHandler {

    private static final String JOB_PATH = "/ops/jobs/";
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule());

    private final StatusService service;
    private final byte[] expectedToken;

    public OpsHandler(StatusService service, String token) {
        this.service = service;
        expectedToken = token == null || token.isBlank() ? null : token.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            // Closing before sending headers avoids draining an incomplete request body.
            String length = exchange.getRequestHeaders().getFirst("Content-Length");
            if ((length != null && !"0".equals(length)) || exchange.getRequestHeaders().containsKey("Transfer-Encoding"))
                return;

            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            if (!authorized(exchange)) {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
                send(exchange, 401, Map.of("error", "unauthorized"));
                return;
            }

            String path = exchange.getRequestURI().getRawPath();
            if (!"GET".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "GET");
                send(exchange, 405, Map.of("error", "method_not_allowed"));
                return;
            }

            Object result = switch (path) {
                case "/ops/summary" -> service.summary();
                case "/ops/jobs" -> service.jobs();
                case "/ops/scheduler" -> service.scheduler();
                case "/ops/health" -> service.health();
                case "/ops/freshness" -> service.freshness();
                case "/ops/errors" -> service.errors();
                default -> path.startsWith(JOB_PATH) ? jobFromPath(exchange, path) : null;
            };
            send(exchange, result == null ? 404 : 200, result == null ? Map.of("error", "not_found") : result);
        }
    }

    private boolean authorized(HttpExchange exchange) {
        List<String> values = exchange.getRequestHeaders().get("Authorization");
        if (expectedToken == null || values == null || values.size() != 1)
            return false;
        String value = values.getFirst();
        return value.regionMatches(true, 0, "Bearer ", 0, 7)
            && MessageDigest.isEqual(expectedToken, value.substring(7).getBytes(StandardCharsets.UTF_8));
    }

    private Object jobFromPath(HttpExchange exchange, String path) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || !query.startsWith("instanceId="))
            return null;
        try {
            return service.job(query.substring("instanceId=".length()), Long.parseLong(path.substring(JOB_PATH.length())));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static void send(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
