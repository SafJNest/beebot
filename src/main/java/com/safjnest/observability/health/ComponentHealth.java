package com.safjnest.observability.health;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class ComponentHealth {

    public enum Component {
        EXPORTER, HTTP, MARIADB
    }

    public enum State {
        UP, DEGRADED, DOWN, DISABLED, UNKNOWN
    }

    public record Snapshot(State state, Instant observedAt, Instant lastSuccessAt, int consecutiveFailures) {}

    private static final Duration MIN_SUCCESS_INTERVAL = Duration.ofSeconds(10);
    private static final Duration MAX_EVIDENCE_AGE = Duration.ofSeconds(60);
    private static final Snapshot UNKNOWN = new Snapshot(State.UNKNOWN, null, null, 0);

    private final Clock clock;
    private final Map<Component, Snapshot> components = new ConcurrentHashMap<>();

    public ComponentHealth(Clock clock) {
        this.clock = clock;
    }

    public void record(Component component, State state) {
        components.compute(component, (ignored, previous) -> {
            Instant now = clock.instant();
            Instant lastSuccess = previous == null ? null : previous.lastSuccessAt();
            int failures = previous == null ? 0 : previous.consecutiveFailures();

            return switch (state) {
                case UP -> new Snapshot(state, now, now, 0);
                case DOWN, DEGRADED -> new Snapshot(state, now, lastSuccess, failures + 1);
                case DISABLED, UNKNOWN -> new Snapshot(state, now, lastSuccess, 0);
            };
        });
    }

    public void confirmAvailable(Component component) {
        Snapshot previous = components.get(component);
        if (previous == null || previous.state() != State.UP
                || clock.instant().getEpochSecond() - previous.observedAt().getEpochSecond() >= MIN_SUCCESS_INTERVAL.toSeconds())
            record(component, State.UP);
    }

    public Snapshot snapshot(Component component) {
        Snapshot observed = components.getOrDefault(component, UNKNOWN);
        if (observed.state() == State.DISABLED || observed.observedAt() == null)
            return observed;
        if (!clock.instant().isBefore(observed.observedAt().plus(MAX_EVIDENCE_AGE)))
            return new Snapshot(State.UNKNOWN, observed.observedAt(), observed.lastSuccessAt(),
                observed.consecutiveFailures());

        return observed;
    }

    public Map<Component, Snapshot> snapshot() {
        Map<Component, Snapshot> result = new EnumMap<>(Component.class);
        for (Component component : Component.values())
            result.put(component, snapshot(component));

        return Map.copyOf(result);
    }
}
