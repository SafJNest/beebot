package com.safjnest.observability.metrics;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import com.safjnest.observability.metrics.RequestObservation.McpCall;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

public final class McpMetrics {

    private final MeterRegistry registry;
    private final ConcurrentMap<String, Timer> durations = new ConcurrentHashMap<>();

    McpMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public static void bindWorkers(MeterRegistry registry, ThreadPoolExecutor workers) {
        Gauge.builder("beebot.mcp.workers.active", workers, ThreadPoolExecutor::getActiveCount).register(registry);
        Gauge.builder("beebot.mcp.workers.capacity", workers, ThreadPoolExecutor::getMaximumPoolSize).register(registry);
    }

    void record(McpCall call) {
        registry.counter("beebot.mcp.requests", "method", call.method(), "version", call.version(),
            "outcome", HttpObservationFilter.tag(call.outcome())).increment();
        if (call.toolNanos() >= 0) {
            registry.counter("beebot.mcp.tool.calls", "tool", call.tool(),
                "outcome", HttpObservationFilter.tag(call.outcome())).increment();
            durations.computeIfAbsent(call.tool(), tool -> HttpObservationFilter.latency(
                "beebot.mcp.tool.duration", "tool", tool, registry)).record(call.toolNanos(), TimeUnit.NANOSECONDS);
        }
        if (call.workerEvent() != null)
            registry.counter("beebot.mcp.worker.events", "event", HttpObservationFilter.tag(call.workerEvent())).increment();
    }
}
