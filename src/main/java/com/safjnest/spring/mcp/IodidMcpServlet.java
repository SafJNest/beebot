package com.safjnest.spring.mcp;

import static com.safjnest.spring.mcp.IodidMcpResponse.fields;
import static com.safjnest.spring.mcp.IodidMcpResponse.problem;
import static com.safjnest.spring.mcp.IodidMcpResponse.toolFailure;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import com.safjnest.observability.metrics.McpMetrics;
import com.safjnest.observability.metrics.RequestObservation;
import com.safjnest.observability.metrics.RequestObservation.McpOutcome;
import com.safjnest.observability.metrics.RequestObservation.WorkerEvent;

import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;

public final class IodidMcpServlet extends HttpServlet {

    private static final int MAX_REQUEST_BYTES = 16 * 1024;
    private static final int MAX_DATA_BYTES = 128 * 1024;
    private static final int REQUESTS_PER_BURST = 12;
    private static final String LEGACY_VERSION = "2025-11-25";
    private static final String MODERN_VERSION = "2026-07-28";
    private static final List<String> LEGACY_VERSIONS = List.of(LEGACY_VERSION, "2025-06-18", "2025-03-26");
    private static final List<String> VERSIONS = List.of(MODERN_VERSION, LEGACY_VERSION, "2025-06-18", "2025-03-26");
    private static final Set<String> HOSTS = Set.of("mcp.iodid.xyz", "localhost", "127.0.0.1", "::1", "[::1]");
    private static final Set<String> RPC_METHODS = Set.of("initialize", "server/discover", "ping", "tools/list",
        "tools/call", "notifications/initialized", "notifications/cancelled");
    private static final String HTTP_METHODS = "POST, OPTIONS";
    private static final String META_PREFIX = "io.modelcontextprotocol/";
    private static final Map<String, Object> SERVER = Map.of("name", "iodid", "title", "Iodid", "version", "1.0.0",
        "websiteUrl", IodidMcpResponse.SITE);
    private static final Map<String, Object> CAPABILITIES = Map.of("tools", Map.of("listChanged", false));
    private static final String INSTRUCTIONS = "Use get_metadata to check coverage, search/fetch to cite resources, "
        + "and tool-specific filters for analytics. Rates in analytics metrics are fractions unless marked otherwise. "
        + "Review sample sizes, timestamps and issues before interpreting comparisons.";
    private static final Logger log = LoggerFactory.getLogger(IodidMcpServlet.class);

    static final ObjectMapper JSON = JsonMapper.builder(JsonFactory.builder()
        .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(16).maxStringLength(4096).build())
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .addModule(new JavaTimeModule())
        .build();

    private final IodidMcpTools tools;
    private final ThreadPoolExecutor workers;
    private final Duration callTimeout;
    private double availableRequests = REQUESTS_PER_BURST;
    private long lastRefill = System.nanoTime();

    public IodidMcpServlet() {
        this(null);
    }

    public IodidMcpServlet(MeterRegistry registry) {
        this(Duration.ofSeconds(8), 4, null, registry);
    }

    IodidMcpServlet(Duration callTimeout, int concurrency, IodidMcpTools tools) {
        this(callTimeout, concurrency, tools, null);
    }

    IodidMcpServlet(Duration callTimeout, int concurrency, IodidMcpTools tools, MeterRegistry registry) {
        this.callTimeout = callTimeout;
        this.tools = tools == null ? new IodidMcpTools() : tools;
        this.workers = new ThreadPoolExecutor(concurrency, concurrency, 0, TimeUnit.SECONDS, new SynchronousQueue<>(),
            Thread.ofPlatform().daemon().name("iodid-mcp-", 1).factory());
        if (registry != null)
            McpMetrics.bindWorkers(registry, workers);
    }

    @Override
    public void destroy() {
        workers.shutdownNow();
        super.destroy();
    }

    @Override
    protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException {
        RequestObservation observation = RequestObservation.get(request);
        if (observation != null)
            observation.mcp("other", metricVersion(request.getHeader("MCP-Protocol-Version")));
        response.setHeader("Cache-Control", "no-store");
        String host = request.getServerName();
        if (host == null || !HOSTS.contains(host.toLowerCase(java.util.Locale.ROOT))) {
            response.setStatus(404);
            return;
        }

        response.setHeader("Access-Control-Allow-Origin", "*");

        String method = request.getMethod();
        if ("OPTIONS".equals(method)) {
            if (observation != null)
                observation.mcp("preflight", metricVersion(request.getHeader("MCP-Protocol-Version")));
            response.setHeader("Access-Control-Allow-Methods", HTTP_METHODS);
            response.setHeader("Access-Control-Allow-Headers", "content-type, accept, mcp-protocol-version, mcp-session-id");
            response.setHeader("Access-Control-Max-Age", "86400");
            response.setStatus(HttpServletResponse.SC_NO_CONTENT);
            return;
        }
        if (!"POST".equals(method)) {
            response.setHeader("Allow", HTTP_METHODS);
            response.setStatus(405);
            return;
        }
        response.setHeader("Access-Control-Expose-Headers", "mcp-session-id");

        if (!takeRequest()) {
            response.setHeader("Retry-After", "1");
            error(observation, response, 429, null, -32000, "MCP rate limit exceeded", null);
            return;
        }

        if (!acceptsJsonAndEvents(request)) {
            response.setStatus(406);
            return;
        }
        if (!hasJsonBody(request)) {
            response.setStatus(415);
            return;
        }
        if (request.getContentLengthLong() > MAX_REQUEST_BYTES) {
            response.setStatus(413);
            return;
        }
        byte[] body = request.getInputStream().readNBytes(MAX_REQUEST_BYTES + 1);
        if (body.length > MAX_REQUEST_BYTES) {
            response.setStatus(413);
            return;
        }

        JsonNode message;
        try {
            message = JSON.readTree(body);
        } catch (IOException malformed) {
            error(observation, response, 400, null, -32700, "Parse error", null);
            return;
        }
        if (message == null || message.isMissingNode()) {
            error(observation, response, 400, null, -32700, "Parse error", null);
            return;
        }
        handle(request, response, message, observation);
    }

    private void handle(HttpServletRequest request, HttpServletResponse response, JsonNode message,
            RequestObservation observation) throws IOException {
        JsonNode id = message.get("id");
        JsonNode params = message.path("params");
        String method = message.path("method").textValue();
        if (!message.isObject() || !"2.0".equals(message.path("jsonrpc").textValue()) || method == null || method.isEmpty()
                || (id != null && !id.isIntegralNumber() && !id.isTextual())
                || (!params.isMissingNode() && !params.isObject())) {
            error(observation, response, 400, null, -32600, "Invalid JSON-RPC request", null);
            return;
        }

        String version = request.getHeader("MCP-Protocol-Version");
        if (observation != null)
            observation.mcp(RPC_METHODS.contains(method) ? method : "other", metricVersion(version));
        JsonNode meta = params.path("_meta");
        boolean modern = "server/discover".equals(method) || meta.has(META_PREFIX + "protocolVersion")
            || MODERN_VERSION.equals(version) || request.getHeader("Mcp-Method") != null;
        if (modern) {
            if (!validateModern(request, response, id, params, method, version, observation))
                return;
        } else if (version != null && !LEGACY_VERSIONS.contains(version)) {
            error(observation, response, 400, id, -32602, "Unsupported MCP protocol version", Map.of("supported", LEGACY_VERSIONS));
            return;
        }

        if (id == null) {
            if (!modern && ("notifications/initialized".equals(method) || "notifications/cancelled".equals(method))) {
                response.setStatus(202);
                return;
            }
            response.setStatus(400);
            return;
        }

        Map<String, Object> result;
        switch (method) {
            case "initialize" -> {
                if (modern) {
                    error(observation, response, 404, id, -32601, "Method not found", null);
                    return;
                }
                String requested = params.path("protocolVersion").textValue();
                if (requested == null || !params.path("capabilities").isObject() || !params.path("clientInfo").isObject()
                        || !params.path("clientInfo").path("name").isTextual() || !params.path("clientInfo").path("version").isTextual()) {
                    error(observation, response, 400, id, -32602, "initialize requires protocolVersion, capabilities and clientInfo", null);
                    return;
                }
                String selected = LEGACY_VERSIONS.contains(requested) ? requested : LEGACY_VERSION;
                if (observation != null)
                    observation.mcp(method, selected);
                result = fields("protocolVersion", selected, "serverInfo", SERVER, "capabilities", CAPABILITIES, "instructions", INSTRUCTIONS);
            }
            case "server/discover" -> result = fields("supportedVersions", VERSIONS, "capabilities", CAPABILITIES, "instructions", INSTRUCTIONS);
            case "ping" -> result = fields();
            case "tools/list" -> result = fields("tools", tools.definitions());
            case "tools/call" -> {
                String name = params.path("name").textValue();
                IodidMcpTool tool = name == null ? null : tools.get(name);
                if (tool == null || (params.has("arguments") && !params.get("arguments").isObject())) {
                    error(observation, response, 200, id, -32602, tool == null ? "Unknown tool name" : "arguments must be an object", null);
                    return;
                }
                result = call(tool, params.get("arguments"), response, observation);
            }
            default -> {
                error(observation, response, modern ? 404 : 200, id, -32601, "Method not found", null);
                return;
            }
        }
        if (modern)
            result.put("_meta", Map.of(META_PREFIX + "serverInfo", SERVER));
        write(response, response.getStatus(), Map.of("jsonrpc", "2.0", "id", id, "result", result));
    }

    private static boolean validateModern(HttpServletRequest request, HttpServletResponse response, JsonNode id,
            JsonNode params, String method, String version, RequestObservation observation) throws IOException {
        JsonNode meta = params.path("_meta");
        String bodyVersion = meta.path(META_PREFIX + "protocolVersion").textValue();
        if (version == null || !version.equals(bodyVersion) || !method.equals(request.getHeader("Mcp-Method"))) {
            error(observation, response, 400, id, -32020, "MCP headers do not match the request body", null);
            return false;
        }
        if (!MODERN_VERSION.equals(version)) {
            error(observation, response, 400, id, -32022, "Unsupported protocol version", Map.of("supported", VERSIONS, "requested", version));
            return false;
        }
        String namedField = switch (method) {
            case "tools/call", "prompts/get" -> "name";
            case "resources/read" -> "uri";
            default -> null;
        };
        if (namedField != null) {
            String value = params.path(namedField).textValue();
            if (value == null || !value.equals(decodedName(request.getHeader("Mcp-Name")))) {
                error(observation, response, 400, id, -32020, "Mcp-Name does not match the request body", null);
                return false;
            }
        }
        if (!meta.path(META_PREFIX + "clientCapabilities").isObject()) {
            error(observation, response, 400, id, -32602, "Missing or invalid clientCapabilities metadata", null);
            return false;
        }
        return true;
    }

    private Map<String, Object> call(IodidMcpTool tool, JsonNode input, HttpServletResponse response,
            RequestObservation observation) throws IOException {
        long start = System.nanoTime();
        Map<String, Object> data;
        boolean failed = false;
        WorkerEvent workerEvent = null;
        try {
            IodidMcpTool.Arguments args = tool.arguments(input);
            AtomicReference<Map<String, Object>> progress = new AtomicReference<>();
            Future<Map<String, Object>> work = workers.submit(() -> ScopedValue.where(IodidMcpResponse.PROGRESS, progress)
                .call(() -> tool.handler().apply(args)));
            try {
                data = work.get(callTimeout.toNanos(), TimeUnit.NANOSECONDS);
                failed = "unavailable".equals(data.get("status"));
            } catch (TimeoutException timeout) {
                workerEvent = WorkerEvent.DEADLINE;
                work.cancel(true);
                Map<String, Object> completed = progress.get();
                failed = completed == null;
                data = failed ? problem("timeout", "Tool deadline exceeded") : completed;
            } catch (InterruptedException interrupted) {
                workerEvent = WorkerEvent.INTERRUPTED;
                work.cancel(true);
                Thread.currentThread().interrupt();
                data = problem("interrupted", "Tool request was interrupted");
                failed = true;
            } catch (ExecutionException failure) {
                data = toolFailure(failure.getCause());
                failed = true;
            }
        } catch (RejectedExecutionException saturated) {
            workerEvent = WorkerEvent.REJECTED;
            response.setHeader("Retry-After", "1");
            data = problem("busy", "All Iodid MCP tool workers are busy");
            failed = true;
        } catch (IllegalArgumentException invalid) {
            data = toolFailure(invalid);
            failed = true;
        }

        byte[] json = JSON.writeValueAsBytes(data);
        if (json.length > MAX_DATA_BYTES) {
            data = problem("response_too_large", "Use a smaller limit or request fewer sections");
            json = JSON.writeValueAsBytes(data);
            failed = true;
        }
        Object outcome = failed ? data.getOrDefault("code", "unavailable") : data.getOrDefault("status", "ready");
        long elapsed = System.nanoTime() - start;
        if (observation != null) {
            McpOutcome measured = "busy".equals(outcome) ? McpOutcome.BUSY : "timeout".equals(outcome) ? McpOutcome.TIMEOUT
                : failed ? McpOutcome.TOOL_ERROR : "partial".equals(outcome) ? McpOutcome.PARTIAL
                : "pending".equals(outcome) ? McpOutcome.PENDING : McpOutcome.READY;
            observation.mcpTool(tool.name(), elapsed, workerEvent, measured);
        }
        log.info("Iodid MCP tool={} outcome={} durationMs={}", tool.name(), outcome,
            TimeUnit.NANOSECONDS.toMillis(elapsed));
        return fields("content", List.of(Map.of("type", "text", "text", new String(json, StandardCharsets.UTF_8))),
            "structuredContent", data, "isError", failed);
    }

    private synchronized boolean takeRequest() {
        long now = System.nanoTime();
        availableRequests = Math.min(REQUESTS_PER_BURST, availableRequests + (now - lastRefill) / 1_000_000_000d);
        lastRefill = now;
        if (availableRequests < 1)
            return false;
        availableRequests--;
        return true;
    }

    private static boolean acceptsJsonAndEvents(HttpServletRequest request) {
        try {
            List<MediaType> accepted = MediaType.parseMediaTypes(java.util.Collections.list(request.getHeaders("Accept")));
            return accepts(accepted, MediaType.APPLICATION_JSON) && accepts(accepted, MediaType.TEXT_EVENT_STREAM);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean accepts(List<MediaType> accepted, MediaType target) {
        return accepted.stream().anyMatch(value -> value.getQualityValue() > 0
            && value.getType().equals(target.getType()) && value.getSubtype().equals(target.getSubtype()));
    }

    private static boolean hasJsonBody(HttpServletRequest request) {
        try {
            String contentType = request.getContentType();
            if (contentType == null)
                return false;
            MediaType mediaType = MediaType.parseMediaType(contentType);
            return MediaType.APPLICATION_JSON.includes(mediaType)
                && (mediaType.getCharset() == null || StandardCharsets.UTF_8.equals(mediaType.getCharset()));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static String decodedName(String value) {
        if (value == null || !value.startsWith("=?base64?") || !value.endsWith("?="))
            return value;
        try {
            byte[] decoded = Base64.getDecoder().decode(value.substring(9, value.length() - 2));
            return new String(decoded, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String metricVersion(String version) {
        if (version == null)
            return "unspecified";

        return VERSIONS.contains(version) ? version : "unsupported";
    }

    private static void error(RequestObservation observation, HttpServletResponse response, int status, JsonNode id,
            int code, String message, Map<String, Object> data) throws IOException {
        if (observation != null)
            observation.mcpOutcome(status == 429 ? McpOutcome.RATE_LIMITED : McpOutcome.RPC_ERROR);
        write(response, status, Map.of("jsonrpc", "2.0", "id", id == null ? NullNode.getInstance() : id,
            "error", fields("code", code, "message", message, "data", data)));
    }

    private static void write(HttpServletResponse response, int status, Map<String, Object> value) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(value);
        response.setStatus(status);
        response.setContentType("application/json");
        response.setContentLength(bytes.length);
        response.getOutputStream().write(bytes);
    }
}
