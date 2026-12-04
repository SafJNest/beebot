package com.safjnest.lol.model.match;

import com.fasterxml.jackson.annotation.JsonProperty;

public record MatchHistoryStatus(
    State state,
    Integer total,
    int processed,
    int imported,
    int skipped,
    int failed,
    boolean pausedForTracker,
    Long intervalMillis,
    Long etaSeconds
) {

    public enum State {
        @JsonProperty("discovering") DISCOVERING,
        @JsonProperty("running") RUNNING,
        @JsonProperty("completed") COMPLETED,
        @JsonProperty("failed") FAILED
    }
}
