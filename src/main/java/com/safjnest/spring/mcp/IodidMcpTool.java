package com.safjnest.spring.mcp;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

record IodidMcpTool(String name, String description, List<Parameter> parameters, Function<Arguments, Map<String, Object>> handler) {

    private static final TypeReference<Map<String, Object>> OBJECT_MAP = new TypeReference<>() {};

    static final class InvalidArgument extends IllegalArgumentException {
        InvalidArgument(String message) {
            super(message);
        }
    }

    record Parameter(String name, boolean required, Map<String, Object> schema) {
        Parameter requiredValue() {
            return new Parameter(name, true, schema);
        }

        Parameter documentedDefault(Object value) {
            Map<String, Object> attributes = new LinkedHashMap<>(schema);
            attributes.put("default", value);
            return new Parameter(name, required, attributes);
        }
    }

    record Arguments(Map<String, Object> values) {
        String text(String name) {
            return (String) values.get(name);
        }

        int integer(String name) {
            Number value = (Number) values.get(name);
            return value == null ? 0 : value.intValue();
        }

        long longValue(String name) {
            Number value = (Number) values.get(name);
            return value == null ? 0 : value.longValue();
        }

        @SuppressWarnings("unchecked")
        List<String> strings(String name) {
            return (List<String>) values.getOrDefault(name, List.of());
        }

        boolean has(String name) {
            return values.containsKey(name);
        }
    }

    static IodidMcpTool from(SyncToolSpecification specification, List<Parameter> parameters) {
        String name = specification.tool().name();
        return new IodidMcpTool(name, specification.tool().description(), parameters, arguments -> {
            CallToolRequest request = new CallToolRequest(name, arguments.values(), null);
            CallToolResult result = specification.callHandler().apply(McpTransportContext.EMPTY, request);
            return IodidMcpResponse.toolData(result);
        });
    }

    Map<String, Object> definition() {
        Map<String, Object> properties = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();
        for (Parameter parameter : parameters) {
            properties.put(parameter.name(), parameter.schema());
            if (parameter.required())
                required.add(parameter.name());
        }
        return Map.of("name", name, "description", description, "inputSchema", Map.of(
            "type", "object", "properties", properties, "required", required, "additionalProperties", false),
            "annotations", Map.of("readOnlyHint", true, "destructiveHint", false, "idempotentHint", true, "openWorldHint", false));
    }

    Arguments arguments(JsonNode input) {
        if (input != null && !input.isObject())
            throw invalid("arguments", "must be an object");
        Map<String, Object> values = new LinkedHashMap<>();
        for (Parameter parameter : parameters) {
            JsonNode value = input == null ? null : input.get(parameter.name());
            if (value == null) {
                if (parameter.required())
                    throw invalid(parameter.name(), "is required");
                if (parameter.schema().containsKey("default"))
                    values.put(parameter.name(), parameter.schema().get("default"));
                continue;
            }
            validate(parameter.name(), value, parameter.schema());
            values.put(parameter.name(), value);
        }
        if (input != null) {
            for (Map.Entry<String, JsonNode> field : input.properties())
                if (!values.containsKey(field.getKey()))
                    throw invalid("arguments", "contains an unknown parameter");
        }
        return new Arguments(IodidMcpServlet.JSON.convertValue(values, OBJECT_MAP));
    }

    static Parameter text(String name, String description, int maximum) {
        return string(name, description, 1, maximum, null);
    }

    static Parameter string(String name, String description, int minimum, int maximum, String pattern) {
        Map<String, Object> attributes = new LinkedHashMap<>(Map.of(
            "type", "string", "description", description, "minLength", minimum, "maxLength", maximum));
        if (pattern != null)
            attributes.put("pattern", pattern);
        return new Parameter(name, false, attributes);
    }

    static Parameter choice(String name, String description, List<String> values) {
        return new Parameter(name, false, Map.of("type", "string", "description", description, "enum", values));
    }

    static Parameter integer(String name, String description, long minimum, long maximum) {
        return new Parameter(name, false, Map.of("type", "integer", "description", description,
            "minimum", minimum, "maximum", maximum));
    }

    static Parameter array(String name, String description, Parameter items, int minimum, int maximum) {
        return new Parameter(name, false, Map.of("type", "array", "description", description,
            "items", items.schema(), "minItems", minimum, "maxItems", maximum, "uniqueItems", true));
    }

    static InvalidArgument invalid(String name, String detail) {
        return new InvalidArgument(name + " " + detail);
    }

    private static void validate(String name, JsonNode value, Map<String, Object> schema) {
        switch ((String) schema.get("type")) {
            case "string" -> {
                if (!value.isTextual() || value.textValue().isBlank())
                    throw invalid(name, "must be a non-blank string");
                String text = value.textValue();
                if (schema.get("enum") instanceof List<?> options && !options.contains(text))
                    throw invalid(name, "must be one of " + options);
                if (schema.get("maxLength") instanceof Integer maximum
                        && (text.codePointCount(0, text.length()) > maximum || text.codePointCount(0, text.length()) < (Integer) schema.get("minLength")))
                    throw invalid(name, "has an invalid length");
                if (schema.get("pattern") instanceof String pattern && !Pattern.matches(pattern, text))
                    throw invalid(name, "has an invalid format");
            }
            case "integer" -> {
                if (!value.isIntegralNumber() || !value.canConvertToLong()
                        || value.longValue() < (Long) schema.get("minimum") || value.longValue() > (Long) schema.get("maximum"))
                    throw invalid(name, "must be an integer between " + schema.get("minimum") + " and " + schema.get("maximum"));
            }
            case "array" -> {
                if (!value.isArray() || value.size() < (Integer) schema.get("minItems")
                        || value.size() > (Integer) schema.get("maxItems"))
                    throw invalid(name, "must be an array with " + schema.get("minItems") + " to " + schema.get("maxItems") + " items");
                Object items = schema.get("items");
                if (!(items instanceof Map<?, ?> itemSchema))
                    throw new IllegalStateException("Missing item schema");
                Map<String, Object> attributes = new LinkedHashMap<>();
                itemSchema.forEach((key, attribute) -> attributes.put((String) key, attribute));
                Set<JsonNode> unique = new HashSet<>();
                for (JsonNode item : value) {
                    validate(name + " item", item, attributes);
                    if (!unique.add(item))
                        throw invalid(name, "must contain unique values");
                }
            }
            default -> throw new IllegalStateException("Unsupported schema type");
        }
    }
}
