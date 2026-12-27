package com.safjnest.graphql;

import java.util.List;
import java.util.Objects;

public final class GraphQLException extends RuntimeException {

    public enum Type {
        INVALID_REQUEST,
        RATE_LIMITED,
        TIMEOUT,
        UNAVAILABLE,
        INVALID_RESPONSE,
        QUERY_FAILED
    }

    private final Type type;
    private final List<GraphError> errors;

    public GraphQLException(Type type, String message) {
        this(type, message, List.of(), null);
    }

    public GraphQLException(Type type, String message, Throwable cause) {
        this(type, message, List.of(), cause);
    }

    public GraphQLException(Type type, String message, List<GraphError> errors) {
        this(type, message, errors, null);
    }

    private GraphQLException(Type type, String message, List<GraphError> errors, Throwable cause) {
        super(message, cause);

        this.type = Objects.requireNonNull(type);
        this.errors = List.copyOf(errors);
    }

    public Type getType() {
        return type;
    }

    public List<GraphError> getErrors() {
        return errors;
    }
}
