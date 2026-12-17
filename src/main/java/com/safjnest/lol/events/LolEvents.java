package com.safjnest.lol.events;

import java.time.Instant;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.mongodb.MongoException;
import com.safjnest.database.redis.RedisClient;
import com.safjnest.lol.queue.Registry;
import com.safjnest.utils.JsonCodec;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;

public final class LolEvents {
    record Request(String type, UUID requestId, JsonNode payload) {
        Request {
            if (type == null || requestId == null || payload == null || !payload.isObject())
                throw new IllegalArgumentException("Invalid LoL request");
        }
    }

    public enum Status { QUEUED, RUNNING, READY, FAILED }

    /**
     * The one body written under {@code registry:} for Stream jobs, Pub/Sub requests and lookup results: what was
     * asked, which bot runs it, where it is and how it ended.
     */
    public record Entry(
        UUID id,
        String type,
        String owner,
        Object payload,
        Status status,
        Object progress,
        Object result,
        Error error,
        Instant createdAt,
        Instant updatedAt
    ) {
        public static Entry running(UUID id, String type, Object payload, Instant createdAt) {
            Instant now = Instant.now();
            return new Entry(id, type, Registry.owner(), payload, Status.RUNNING, null, null, null,
                createdAt == null ? now : createdAt, now);
        }

        public Entry progress(Object value) {
            return new Entry(id, type, owner, payload, Status.RUNNING, value, null, null, createdAt, Instant.now());
        }

        public Entry ready(Object value) {
            return new Entry(id, type, owner, payload, Status.READY, progress, value, null, createdAt, Instant.now());
        }

        public Entry failed(Error value) {
            return new Entry(id, type, owner, payload, Status.FAILED, progress, null, value, createdAt, Instant.now());
        }

        boolean terminal() {
            return status == Status.READY || status == Status.FAILED;
        }

        public void store(String key, int ttlSeconds) {
            RedisClient.setValue(key, JsonCodec.toJson(this), ttlSeconds);
        }
    }

    /** {@code cause} is the root exception and {@code traceId} the active trace, when there is one. */
    public record Error(String code, String message, String cause, String traceId) {
        public static Error of(String code, String message, Throwable failure) {
            Throwable root = root(failure);
            String cause = root == null ? null : root.getClass().getSimpleName()
                + (root.getMessage() == null ? "" : ": " + root.getMessage());
            SpanContext span = Span.current().getSpanContext();

            return new Error(code, message, cause, span.isValid() ? span.getTraceId() : null);
        }

        /** Maps an unexpected exception to the shared codes. */
        static Error from(Throwable failure) {
            Throwable root = root(failure);
            if (root instanceof Failure known)
                return known.error();
            if (root instanceof IllegalArgumentException)
                return of("INVALID_REQUEST", "The request payload is invalid.", root);
            if (root instanceof com.safjnest.exception.Exception)
                return of("REQUEST_REJECTED", "The request was rejected.", root);
            if (root instanceof MongoException)
                return of("PERSISTENCE_FAILED", "The result could not be saved.", root);
            if (root instanceof IllegalStateException && root.getMessage() != null && root.getMessage().startsWith("Riot"))
                return of("RIOT_UNAVAILABLE", "Riot did not answer.", root);
            return of("WORK_FAILED", "The request failed.", root);
        }

        private static Throwable root(Throwable failure) {
            Throwable root = failure;
            while (root != null && root.getCause() != null && !(root instanceof Failure))
                root = root.getCause();
            return root;
        }
    }

    /** Ends a request with a known code, for example {@code NOT_FOUND}. */
    static final class Failure extends RuntimeException {
        private final Error error;

        Failure(String code, String message) {
            this(Error.of(code, message, null));
        }

        Failure(Error error) {
            super(error.code());
            this.error = error;
        }

        Error error() {
            return error;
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
