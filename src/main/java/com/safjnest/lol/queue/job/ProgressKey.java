package com.safjnest.lol.queue.job;

import java.util.Objects;

public record ProgressKey(ProgressScope scope, ProgressUnit unit) {
    public ProgressKey {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(unit, "unit");
    }
}
