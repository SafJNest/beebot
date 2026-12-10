package com.safjnest.observability.ops;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.safjnest.spring.mcp.McpProtocol;
import com.safjnest.status.StatusService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

public final class OpsHandler implements HttpHandler {

    private static final String JOB_PATH = "/ops/jobs/";
    private static final String MCP_PATH = "/ops/mcp";
    private static final int MAX_RPC_BYTES = 8_192;
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule());
    private static final Map<String, Object> SERVER = Map.of("name", "beebot-ops", "version", "1.0");
    private static final Map<String, Object> CAPABILITIES = Map.of("tools", Map.of());
    private static final List<Map<String, Object>> TOOLS = Arrays.stream(Operation.values())
        .sorted(Comparator.comparing(Operation::tool)).map(OpsHandler::toolDefinition).toList();

    private enum Operation {
        SUMMARY("/ops/summary", "get_summary", "Read the BeeBot operations summary"),
        JOBS("/ops/jobs", "list_jobs", "Read a bounded list of active BeeBot jobs"),
        JOB(JOB_PATH, "get_job", "Read one BeeBot job by process instance and PID"),
        SCHEDULER("/ops/scheduler", "get_scheduler", "Read queue and worker state"),
        HEALTH("/ops/health", "get_health", "Read the last known component health"),
        FRESHNESS("/ops/freshness", "get_freshness", "Read data freshness availability"),
        ERRORS("/ops/errors", "get_errors", "Read sanitized recent job failures");

        private final String path;
        private final String tool;
        private final String description;

        Operation(String path, String tool, String description) {
            this.path = path;
            this.tool = tool;
            this.description = description;
        }

        String tool() {
            return tool;
        }
    }

    private final StatusService service;
    private final byte[] expectedToken;

    public OpsHandler(StatusService service, String token) {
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

            Object result = path.startsWith(JOB_PATH) ? jobFromPath(exchange, path) : readFromPath(path);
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

    private Object readFromPath(String path) {
        for (Operation operation : Operation.values()) {
            if (operation.path.equals(path))
                return read(operation, null, 0);
        }
        return null;
    }

    private Object read(Operation operation, String instanceId, long pid) {
        return switch (operation) {
            case SUMMARY -> service.summary();
            case JOBS -> service.jobs();
            case JOB -> service.job(instanceId, pid);
            case SCHEDULER -> service.scheduler();
            case HEALTH -> service.health();
            case FRESHNESS -> service.freshness();
            case ERRORS -> service.errors();
        };
    }

    private Object jobFromPath(HttpExchange exchange, String path) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || !query.startsWith("instanceId="))
            return null;
        try {
            return read(Operation.JOB, query.substring("instanceId=".length()), Long.parseLong(path.substring(JOB_PATH.length())));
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

        McpProtocol.Request request;
        try {
            request = McpProtocol.request(McpProtocol.parse(body));
        } catch (IOException ignored) {
            rpcError(exchange, null, -32700, "Parse error");
            return;
        }
        if (request == null) {
            rpcError(exchange, null, -32600, "Invalid request");
            return;
        }

        JsonNode id = request.id();
        String method = request.method();
        if (id == null && "notifications/initialized".equals(method)) {
            exchange.sendResponseHeaders(202, -1);
            return;
        }
        if (id == null || !request.validId()) {
            rpcError(exchange, null, -32600, "Invalid request ID");
            return;
        }

        Object result = switch (method) {
            case "initialize" -> McpProtocol.initialize(McpProtocol.LEGACY_VERSION, SERVER, CAPABILITIES, null);
            case "ping" -> Map.of();
            case "tools/list" -> Map.of("tools", TOOLS);
            case "tools/call" -> toolCall(request.params());
            default -> null;
        };

        if (result == null)
            rpcError(exchange, id, "tools/call".equals(method) ? -32602 : -32601, "Unknown operation or job");
        else
            send(exchange, 200, McpProtocol.result(id, result));
    }

    private Object toolCall(JsonNode params) throws IOException {
        String name = params.path("name").textValue();
        JsonNode args = params.path("arguments");
        for (Operation operation : Operation.values()) {
            if (!operation.tool.equals(name))
                continue;

            JsonNode pid = args.path("pid");
            if (operation == Operation.JOB && (!pid.isIntegralNumber() || !pid.canConvertToLong()))
                return null;

            Object result = read(operation, args.path("instanceId").asText(), pid.longValue());
            return result == null ? null : McpProtocol.toolResult(JSON.writeValueAsString(result), null, false);
        }
        return null;
    }

    private static Map<String, Object> toolDefinition(Operation operation) {
        Map<String, Object> schema = operation == Operation.JOB
            ? Map.of("type", "object", "properties", Map.of("pid", Map.of("type", "integer"),
                "instanceId", Map.of("type", "string")), "required", List.of("pid", "instanceId"), "additionalProperties", false)
            : Map.of("type", "object", "properties", Map.of(), "additionalProperties", false);
        return Map.of("name", operation.tool, "description", operation.description, "inputSchema", schema,
            "annotations", Map.of("readOnlyHint", true, "destructiveHint", false));
    }

    private static void rpcError(HttpExchange exchange, JsonNode id, int code, String message) throws IOException {
        send(exchange, 200, McpProtocol.error(id, code, message, null));
    }

    private static void send(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
