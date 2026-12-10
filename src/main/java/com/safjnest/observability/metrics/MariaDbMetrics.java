package com.safjnest.observability.metrics;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

public final class MariaDbMetrics {

    public enum Operation {
        QUERY, TRANSACTION, COMMIT, ROLLBACK
    }

    private final MeterRegistry registry;
    private final Map<Operation, Timer> successes;
    private final Map<Operation, Timer> failures;

    public MariaDbMetrics(MeterRegistry registry) {
        this.registry = registry;
        successes = new EnumMap<>(Operation.class);
        failures = new EnumMap<>(Operation.class);
        for (Operation operation : Operation.values()) {
            successes.put(operation, timer(registry, operation, "success"));
            failures.put(operation, timer(registry, operation, "error"));
        }
    }

    public void bindPool(HikariConfig config) {
        config.setMetricsTrackerFactory(new MicrometerMetricsTrackerFactory(registry));
    }

    public void record(Operation operation, long startedAt, boolean succeeded) {
        Timer timer = succeeded ? successes.get(operation) : failures.get(operation);
        timer.record(System.nanoTime() - startedAt, TimeUnit.NANOSECONDS);
    }

    private static Timer timer(MeterRegistry registry, Operation operation, String outcome) {
        return Timer.builder("beebot.mariadb.operation")
            .tags("operation", operation.name().toLowerCase(Locale.ROOT), "outcome", outcome)
            .register(registry);
    }
}
