package com.safjnest.spring.mcp;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

public final class McpProtocol {

    public static final String LEGACY_VERSION = "2025-11-25";
    private static final String JSON_RPC = "2.0";
    static final ObjectMapper JSON = JsonMapper.builder(JsonFactory.builder()
        .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(16).maxStringLength(4096).build())
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .addModule(new JavaTimeModule())
        .build();

    public record Request(JsonNode id, String method, JsonNode params) {
        public boolean validId() {
            return id == null || id.isIntegralNumber() || id.isTextual();
        }
    }

    private McpProtocol() {}

    public static JsonNode parse(byte[] body) throws IOException {
        return JSON.readTree(body);
    }

    public static Request request(JsonNode message) {
        if (message == null || !message.isObject() || !JSON_RPC.equals(message.path("jsonrpc").textValue()))
            return null;

        JsonNode id = message.get("id");
        String method = message.path("method").textValue();
        return method == null ? null : new Request(id, method, message.path("params"));
    }

    public static Map<String, Object> initialize(String version, Map<String, Object> server,
            Map<String, Object> capabilities, String instructions) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocolVersion", version);
        result.put("serverInfo", server);
        result.put("capabilities", capabilities);
        if (instructions != null)
            result.put("instructions", instructions);
        return result;
    }

    public static Map<String, Object> toolResult(String text, Object structuredContent, boolean failed) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", List.of(Map.of("type", "text", "text", text)));
        if (structuredContent != null)
            result.put("structuredContent", structuredContent);
        result.put("isError", failed);
        return result;
    }

    public static Map<String, Object> result(JsonNode id, Object result) {
        return Map.of("jsonrpc", JSON_RPC, "id", id, "result", result);
    }

    public static Map<String, Object> error(JsonNode id, int code, String message, Map<String, Object> data) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        if (data != null)
            error.put("data", data);
        return Map.of("jsonrpc", JSON_RPC, "id", id == null ? NullNode.getInstance() : id, "error", error);
    }
}
