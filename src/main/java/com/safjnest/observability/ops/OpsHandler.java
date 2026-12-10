package com.safjnest.observability.ops;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

public final class OpsHandler implements HttpHandler {

    private static final String JOB_PATH = "/ops/jobs/";
    private static final String MCP_PATH = "/ops/mcp";
    private static final int MAX_RPC_BYTES = 8_192;
    private static final String VERSION = "2025-11-25";
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule());
    private static final Map<String, String> TOOLS = Map.of(
        "get_summary", "Read the BeeBot operations summary",
        "list_jobs", "Read a bounded list of active BeeBot jobs",
        "get_job", "Read one BeeBot job by process instance and PID",
        "get_scheduler", "Read queue and worker state",
        "get_health", "Read the last known component health",
        "get_freshness", "Read data freshness availability",
        "get_errors", "Read sanitized recent job failures"
    );

    private final OpsService service;
    private final byte[] expectedToken;

    public OpsHandler(OpsService service, String token) {
        this.service = service;
        expectedToken = token == null || token.isBlank() ? null : token.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            if (!authorized(exchange)) {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
                send(exchange, 401, Map.of("error", "unauthorized"));
                return;
            }

            String path = exchange.getRequestURI().getRawPath();
            boolean mcp = MCP_PATH.equals(path);
            String allowed = mcp ? "POST" : "GET";
            if (!allowed.equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", allowed);
                send(exchange, 405, Map.of("error", "method_not_allowed"));
                return;
            }

            if (mcp) {
                handleMcp(exchange);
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

    private void handleMcp(HttpExchange exchange) throws IOException {
        // This read-only HTTP transport never accepts a browser origin.
        if (exchange.getRequestHeaders().containsKey("Origin")) {
            send(exchange, 403, Map.of("error", "origin_not_allowed"));
            return;
        }
        byte[] body = exchange.getRequestBody().readNBytes(MAX_RPC_BYTES + 1);
        if (body.length > MAX_RPC_BYTES) {
            send(exchange, 413, Map.of("error", "request_too_large"));
            return;
        }

        JsonNode request;
        try {
            request = JSON.readTree(body);
        } catch (IOException ignored) {
            rpcError(exchange, null, -32700, "Parse error");
            return;
        }
        if (request == null || !request.isObject() || !"2.0".equals(request.path("jsonrpc").asText())
                || !request.path("method").isTextual()) {
            rpcError(exchange, null, -32600, "Invalid request");
            return;
        }

        JsonNode id = request.get("id");
        String method = request.path("method").textValue();
        if (id == null && "notifications/initialized".equals(method)) {
            exchange.sendResponseHeaders(202, -1);
            return;
        }
        if (id == null || (!id.isTextual() && !id.isIntegralNumber())) {
            rpcError(exchange, null, -32600, "Invalid request ID");
            return;
        }

        Object result = switch (method) {
            case "initialize" -> Map.of("protocolVersion", VERSION, "capabilities", Map.of("tools", Map.of()),
                "serverInfo", Map.of("name", "beebot-ops", "version", "1.0"));
            case "ping" -> Map.of();
            case "tools/list" -> Map.of("tools", TOOLS.keySet().stream().sorted().map(OpsHandler::toolDefinition).toList());
            case "tools/call" -> toolCall(request.path("params"));
            default -> null;
        };

        if (result == null)
            rpcError(exchange, id, "tools/call".equals(method) ? -32602 : -32601, "Unknown operation or job");
        else
            send(exchange, 200, Map.of("jsonrpc", "2.0", "id", id, "result", result));
    }

    private Object toolCall(JsonNode params) throws IOException {
        String tool = params.path("name").asText();
        JsonNode args = params.path("arguments");
        Object result = switch (tool) {
            case "get_summary" -> service.summary();
            case "list_jobs" -> service.jobs();
            case "get_job" -> args.path("pid").isIntegralNumber() && args.path("pid").canConvertToLong()
                ? service.job(args.path("instanceId").asText(), args.path("pid").longValue()) : null;
            case "get_scheduler" -> service.scheduler();
            case "get_health" -> service.health();
            case "get_freshness" -> service.freshness();
            case "get_errors" -> service.errors();
            default -> null;
        };
        return result == null ? null : Map.of("content", List.of(Map.of("type", "text",
            "text", JSON.writeValueAsString(result))), "isError", false);
    }

    private static Map<String, Object> toolDefinition(String name) {
        Map<String, Object> schema = "get_job".equals(name)
            ? Map.of("type", "object", "properties", Map.of("pid", Map.of("type", "integer"),
                "instanceId", Map.of("type", "string")), "required", List.of("pid", "instanceId"), "additionalProperties", false)
            : Map.of("type", "object", "properties", Map.of(), "additionalProperties", false);
        return Map.of("name", name, "description", TOOLS.get(name), "inputSchema", schema,
            "annotations", Map.of("readOnlyHint", true, "destructiveHint", false));
    }

    private static void rpcError(HttpExchange exchange, JsonNode id, int code, String message) throws IOException {
        send(exchange, 200, Map.of("jsonrpc", "2.0", "id", id == null ? JSON.nullNode() : id,
            "error", Map.of("code", code, "message", message)));
    }

    private static void send(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
