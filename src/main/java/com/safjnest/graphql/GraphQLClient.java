package com.safjnest.graphql;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.safjnest.graphql.GraphQLException.Type;
import com.safjnest.graphql.generated.types.LeagueJob;
import com.safjnest.graphql.generated.types.LeagueJobStatus;
import com.safjnest.graphql.generated.types.ResourceStatus;
import com.safjnest.graphql.http.GraphTransport;
import com.safjnest.graphql.query.JobQueries;

public final class GraphQLClient {

    private static final String LOCAL_URL = "http://127.0.0.1:4000/graph";
    private static final long JOB_DELAY_MS = 1_000;
    private static final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private static final ObjectMapper mapper = JsonMapper.builder()
        .addModule(new JavaTimeModule())
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
        .enable(DeserializationFeature.READ_UNKNOWN_ENUM_VALUES_AS_NULL)
        .build();

    public static final class Builder {

        private String url = LOCAL_URL;
        private Duration timeout = Duration.ofSeconds(10);
        private int retries = 2;

        private Builder() {}

        public Builder url(String url) {
            this.url = Objects.requireNonNull(url);
            return this;
        }

        public Builder timeout(Duration timeout) {
            this.timeout = Objects.requireNonNull(timeout);
            return this;
        }

        public Builder retries(int retries) {
            if (retries < 0)
                throw new IllegalArgumentException("Retries cannot be negative");

            this.retries = retries;
            return this;
        }

        public GraphQLClient build() {
            return new GraphQLClient(this);
        }
    }

    private final GraphTransport transport;

    private GraphQLClient(Builder builder) {
        this.transport = new GraphTransport(URI.create(builder.url), builder.timeout, builder.retries, mapper);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static GraphQLClient local() {
        return builder().build();
    }

    // ============================================================================

    public <T> T get(GraphQuery<T> query) {
        return run(() -> read(query));
    }

    public <T> CompletableFuture<T> async(GraphQuery<T> query) {
        return CompletableFuture.supplyAsync(() -> read(query), executor);
    }

    public <T> GraphResponse<T> execute(GraphQuery<T> query) {
        return run(() -> respond(query, transport.send(query)));
    }

    /**
     * Asks again while selected data is still in preparation, then returns what is available.
     * Select {@code status} and {@code retryAfterMs} on the data to wait for.
     */
    public <T> T await(GraphQuery<T> query, Duration maximum) {
        return run(() -> {
            Instant deadline = Instant.now().plus(maximum);
            JsonNode body = transport.send(query);

            for (long delay = pendingDelay(body.path("data")); delay > 0; delay = pendingDelay(body.path("data"))) {
                long remaining = Duration.between(Instant.now(), deadline).toMillis();
                if (remaining <= 0 || query.mutation())
                    break;

                GraphTransport.pause(Math.min(delay, remaining));
                body = transport.send(query);
            }

            return data(query, respond(query, body));
        });
    }

    public LeagueJob awaitJob(String id, Duration maximum) {
        GraphQuery<LeagueJob> query = JobQueries.job(id);

        return run(() -> {
            Instant deadline = Instant.now().plus(maximum);
            LeagueJob job = read(query);

            while (job != null && isActive(job)) {
                long remaining = Duration.between(Instant.now(), deadline).toMillis();
                if (remaining <= 0)
                    break;

                GraphTransport.pause(Math.min(JOB_DELAY_MS, remaining));
                job = read(query);
            }

            return job;
        });
    }

    // ============================================================================

    private <T> T read(GraphQuery<T> query) {
        return data(query, respond(query, transport.send(query)));
    }

    private static <T> T data(GraphQuery<T> query, GraphResponse<T> response) {
        if (!response.hasErrors())
            return response.data();

        GraphError error = response.errors().getFirst();
        Type type = "RATE_LIMITED".equals(error.code()) ? Type.RATE_LIMITED : Type.QUERY_FAILED;
        throw new GraphQLException(type, query.name() + " failed: " + error.message(), response.errors());
    }

    private static <T> GraphResponse<T> respond(GraphQuery<T> query, JsonNode body) {
        JavaType type = query.list()
            ? mapper.getTypeFactory().constructCollectionType(List.class, query.type())
            : mapper.constructType(query.type());

        try {
            JsonNode data = body.path("data").path(query.field());
            GraphError[] errors = mapper.treeToValue(body.path("errors"), GraphError[].class);
            T value = data.isMissingNode() || data.isNull() ? null : mapper.treeToValue(data, type);

            return new GraphResponse<>(value, errors == null ? List.of() : List.of(errors));
        } catch (JsonProcessingException failure) {
            throw new GraphQLException(Type.INVALID_RESPONSE, query.name() + " cannot be read", failure);
        }
    }

    private static long pendingDelay(JsonNode node) {
        long delay = 0;
        if (node.path("retryAfterMs").isNumber() && isPending(node.path("status").asText()))
            delay = Math.max(1, node.path("retryAfterMs").asLong());

        for (JsonNode child : node) {
            long nested = child.isContainerNode() ? pendingDelay(child) : 0;
            if (nested > 0 && (delay == 0 || nested < delay))
                delay = nested;
        }

        return delay;
    }

    private static boolean isPending(String status) {
        return status.equals(ResourceStatus.REQUESTED.name()) || status.equals(ResourceStatus.PENDING.name());
    }

    private static boolean isActive(LeagueJob job) {
        return job.getStatus() == LeagueJobStatus.QUEUED || job.getStatus() == LeagueJobStatus.RUNNING;
    }

    /** The caller may be an interruptible platform thread, which the R4J limiter does not handle while it waits. */
    private static <T> T run(Supplier<T> operation) {
        try {
            return CompletableFuture.supplyAsync(operation, executor).join();
        } catch (CompletionException failure) {
            if (failure.getCause() instanceof RuntimeException cause)
                throw cause;

            throw failure;
        }
    }
}
