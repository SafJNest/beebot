package com.safjnest.graphql;

import java.util.List;

public record GraphResponse<T>(T data, List<GraphError> errors) {

    public boolean hasErrors() {
        return !errors.isEmpty();
    }
}
