package com.safjnest.graphql;

import java.util.List;
import java.util.Map;

public record GraphError(String message, List<Object> path, Map<String, Object> extensions) {

    public GraphError {
        path = path == null ? List.of() : path;
        extensions = extensions == null ? Map.of() : extensions;
    }

    public String code() {
        Object code = extensions.get("code");
        return code == null ? null : code.toString();
    }
}
