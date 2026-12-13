package com.safjnest.lol.events;

import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;

final class LolEvents {
    record Request(String type, UUID requestId, JsonNode payload) {
        Request {
            if (type == null || requestId == null || payload == null || !payload.isObject())
                throw new IllegalArgumentException("Invalid LoL request");
        }
    }

    record JobStatus(UUID id, String status, String resourceId, Long nextRefreshAt, Object progress, String error) {
        static JobStatus failed(Request request, String error) {
            return new JobStatus(request.requestId(), "FAILED", null, null, null, error);
        }
    }

    private LolEvents() {}

    static String text(JsonNode payload, String field) {
        JsonNode value = payload.get(field);
        if (value == null || value.isNull())
            return null;
        if (!value.isTextual() || value.asText().isBlank() || value.asText().length() > 256)
            throw new IllegalArgumentException("Invalid " + field);
        return value.asText().strip();
    }

    static String required(JsonNode payload, String field) {
        String value = text(payload, field);
        if (value == null)
            throw new IllegalArgumentException("Missing " + field);
        return value;
    }

    static <E extends Enum<E>> E optionalEnum(JsonNode payload, String field, Class<E> type) {
        String value = text(payload, field);
        return value == null ? null : Enum.valueOf(type, value);
    }
}
