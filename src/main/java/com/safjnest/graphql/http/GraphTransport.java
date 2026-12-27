package com.safjnest.graphql.http;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safjnest.graphql.GraphQLException;
import com.safjnest.graphql.GraphQLException.Type;
import com.safjnest.graphql.GraphQuery;

public final class GraphTransport {

    private static final Logger logger = LoggerFactory.getLogger(GraphTransport.class);
    private static final int TOO_MANY_REQUESTS = 429;
    private static final long DEFAULT_RETRY_SECONDS = 5;
    private static final long RETRY_DELAY_MS = 250;

    private final GraphRateLimit limit = new GraphRateLimit();
    private final HttpClient client;
    private final ObjectMapper mapper;
    private final URI url;
    private final Duration timeout;
    private final int retries;

    public GraphTransport(URI url, Duration timeout, int retries, ObjectMapper mapper) {
        this.client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(timeout)
            .build();
        this.mapper = mapper;
        this.url = url;
        this.timeout = timeout;
        this.retries = retries;
    }

    /**
     * The server applies the rate limit after the operation has run, so a refused mutation may have taken effect:
     * only queries are sent again.
     */
    public JsonNode send(GraphQuery<?> query) {
        HttpRequest request = request(query);
        int remaining = query.mutation() ? 0 : retries;

        for (int attempt = 1; ; attempt++) {
            limit.acquire();

            HttpResponse<String> response;
            try {
                response = client.send(request, HttpResponse.BodyHandlers.ofString());
            } catch (HttpTimeoutException failure) {
                throw new GraphQLException(Type.TIMEOUT, query.name() + " timed out", failure);
            } catch (IOException failure) {
                if (attempt > remaining)
                    throw new GraphQLException(Type.UNAVAILABLE, "The server is unreachable", failure);

                pause(attempt * RETRY_DELAY_MS);
                continue;
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new GraphQLException(Type.UNAVAILABLE, query.name() + " was interrupted", failure);
            }

            limit.update(response.headers());

            int status = response.statusCode();
            if (status == TOO_MANY_REQUESTS) {
                long seconds = retryAfter(response);
                limit.stop(seconds);
                logger.warn("The server refused {}: rate limit reached, retry after {} s", query.name(), seconds);
            }

            boolean retryable = status == TOO_MANY_REQUESTS || status >= 502 && status <= 504;
            if (!retryable || attempt > remaining)
                return read(query, response);

            if (status != TOO_MANY_REQUESTS)
                pause(attempt * RETRY_DELAY_MS);
        }
    }

    public static void pause(long milliseconds) {
        try {
            Thread.sleep(milliseconds);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new GraphQLException(Type.UNAVAILABLE, "The wait for the server was interrupted", failure);
        }
    }

    // ============================================================================

    private HttpRequest request(GraphQuery<?> query) {
        Map<String, String> body = Map.of("query", query.text());

        try {
            return HttpRequest.newBuilder(url)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/graphql-response+json, application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build();
        } catch (JsonProcessingException failure) {
            throw new GraphQLException(Type.INVALID_REQUEST, query.name() + " cannot be written", failure);
        }
    }

    private JsonNode read(GraphQuery<?> query, HttpResponse<String> response) {
        int status = response.statusCode();
        if (status == TOO_MANY_REQUESTS)
            throw new GraphQLException(Type.RATE_LIMITED, query.name() + " reached the rate limit");
        if (status >= 500)
            throw new GraphQLException(Type.UNAVAILABLE, "The server answered HTTP " + status);

        JsonNode body;
        try {
            body = mapper.readTree(response.body());
        } catch (JsonProcessingException failure) {
            throw new GraphQLException(Type.INVALID_RESPONSE, "The server answered HTTP " + status + " without JSON", failure);
        }

        if (!body.has("data") && !body.has("errors"))
            throw new GraphQLException(Type.INVALID_RESPONSE, "The server answered HTTP " + status + " without data");

        return body;
    }

    private static long retryAfter(HttpResponse<?> response) {
        try {
            return response.headers().firstValueAsLong("Retry-After").orElse(DEFAULT_RETRY_SECONDS);
        } catch (NumberFormatException failure) {
            return DEFAULT_RETRY_SECONDS;
        }
    }
}
