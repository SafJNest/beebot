package com.safjnest.observability.metrics;

import java.io.IOException;
import java.time.Duration;
import java.util.Locale;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.catalina.connector.ClientAbortException;
import org.springframework.web.servlet.HandlerMapping;

import com.safjnest.observability.Observability;
import com.safjnest.observability.health.ComponentHealth.Component;
import com.safjnest.observability.metrics.RequestObservation.Completion;
import com.safjnest.observability.metrics.RequestObservation.Termination;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestEvent;
import jakarta.servlet.ServletRequestListener;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

public final class HttpObservationFilter implements Filter, ServletRequestListener {

    private static final Duration[] BUCKETS = {
        Duration.ofMillis(5), Duration.ofMillis(10), Duration.ofMillis(25), Duration.ofMillis(50),
        Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(500),
        Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(5),
        Duration.ofSeconds(8), Duration.ofSeconds(15), Duration.ofSeconds(30)
    };

    private record AsyncSignals(RequestObservation observation) implements AsyncListener {
        @Override
        public void onComplete(AsyncEvent event) {}

        @Override
        public void onTimeout(AsyncEvent event) {
            observation.terminated(Termination.TIMEOUT);
        }

        @Override
        public void onError(AsyncEvent event) {
            observation.terminated(reason(event.getThrowable()));
        }

        @Override
        public void onStartAsync(AsyncEvent event) {
            event.getAsyncContext().addListener(this);
        }
    }

    private final MeterRegistry registry;
    private final McpMetrics mcp;
    private final ConcurrentMap<String, Timer> durations = new ConcurrentHashMap<>();
    private final DistributionSummary requestBytes;
    private final DistributionSummary responseBytes;
    private final AtomicInteger inFlight = new AtomicInteger();

    public HttpObservationFilter(MeterRegistry registry) {
        this.registry = registry;
        mcp = new McpMetrics(registry);
        requestBytes = declaredBytes(registry, "request");
        responseBytes = declaredBytes(registry, "response");
        Gauge.builder("beebot.http.requests.in.flight", inFlight, AtomicInteger::get).register(registry);
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest http = (HttpServletRequest) request;
        RequestObservation observation = RequestObservation.get(request);
        boolean initial = observation == null && http.getDispatcherType() == DispatcherType.REQUEST;
        if (initial) {
            observation = new RequestObservation((HttpServletResponse) response,
                method(http.getMethod()), http.getContentLengthLong());
            request.setAttribute(RequestObservation.ATTRIBUTE, observation);
            inFlight.incrementAndGet();
        }

        try {
            chain.doFilter(request, response);
        } catch (IOException | ServletException | RuntimeException | Error failure) {
            if (observation != null)
                observation.terminated(reason(failure));

            throw failure;
        } finally {
            if (observation != null) {
                Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
                if (pattern instanceof String template)
                    observation.route(template);
                if (request.isAsyncStarted() && observation.claimAsyncSignals()) {
                    try {
                        request.getAsyncContext().addListener(new AsyncSignals(observation));
                    } catch (IllegalStateException dispatchedOrCompleted) {
                        observation.retryAsyncSignals();
                    }
                }
            }
        }
    }

    @Override
    public void requestDestroyed(ServletRequestEvent event) {
        RequestObservation observation = RequestObservation.get(event.getServletRequest());
        if (observation == null)
            return;

        Completion result = observation.finish();
        if (result == null)
            return;

        try {
            registry.counter("beebot.http.requests", "route", result.route(), "method", result.method(),
                "status", Integer.toString(result.status())).increment();
            durations.computeIfAbsent(result.route(), route -> latency("beebot.http.request.duration", "route", route, registry))
                .record(result.durationNanos(), TimeUnit.NANOSECONDS);
            registry.counter("beebot.http.outcomes", "route", result.route(),
                "outcome", tag(result.outcome())).increment();
            if (result.termination() != Termination.COMPLETE)
                registry.counter("beebot.http.terminations", "reason", tag(result.termination())).increment();
            else
                Observability.health().confirmAvailable(Component.HTTP);

            if (result.requestBytes() >= 0)
                requestBytes.record(result.requestBytes());
            if (result.responseBytes() >= 0)
                responseBytes.record(result.responseBytes());
            if (observation.authScheme() != null)
                registry.counter("beebot.http.auth.checks", "scheme", tag(observation.authScheme()),
                    "outcome", tag(observation.authOutcome())).increment();
            if (observation.sessionEvent() != null)
                registry.counter("beebot.http.auth.sessions", "event", tag(observation.sessionEvent())).increment();
            if (result.mcp() != null)
                mcp.record(result.mcp());
        } finally {
            inFlight.decrementAndGet();
        }
    }

    static Timer latency(String name, String key, String value, MeterRegistry registry) {
        return Timer.builder(name).tag(key, value).serviceLevelObjectives(BUCKETS).register(registry);
    }

    static String tag(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }

    private static DistributionSummary declaredBytes(MeterRegistry registry, String direction) {
        return DistributionSummary.builder("beebot.http.body.declared").baseUnit("bytes")
            .tag("direction", direction).register(registry);
    }

    private static String method(String method) {
        return switch (method) {
            case "GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS" -> method;
            default -> "OTHER";
        };
    }

    private static Termination reason(Throwable failure) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = failure; cause != null && visited.add(cause); cause = cause.getCause()) {
            if (cause instanceof ClientAbortException)
                return Termination.CLIENT_ABORT;
        }
        return failure instanceof IOException ? Termination.IO_ERROR : Termination.ERROR;
    }
}
