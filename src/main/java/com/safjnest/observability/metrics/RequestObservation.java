package com.safjnest.observability.metrics;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.http.HttpServletResponse;

public final class RequestObservation {

    static final String ATTRIBUTE = RequestObservation.class.getName();

    public enum Outcome { READY, PARTIAL, PENDING, NOT_FOUND, ERROR, REDIRECT }
    public enum Termination { COMPLETE, TIMEOUT, CLIENT_ABORT, IO_ERROR, ERROR }

    public record Completion(String route, String method, int status, long durationNanos,
            Outcome outcome, Termination termination, String traceId, Long jobPid) {}

    private final long startedAt = System.nanoTime();
    private final AtomicBoolean finished = new AtomicBoolean();
    private final AtomicBoolean asyncSignalsAttached = new AtomicBoolean();
    private final AtomicReference<Termination> termination = new AtomicReference<>(Termination.COMPLETE);
    private final HttpServletResponse response;
    private final String method;
    private final String traceId;
    private volatile Long jobPid;
    private volatile String route;
    private volatile Outcome outcome;
    private UUID requestId;

    RequestObservation(HttpServletResponse response, String method) {
        this.response = response;
        this.method = method;
        SpanContext span = Span.current().getSpanContext();
        traceId = span.isValid() ? span.getTraceId() : null;
    }

    public static RequestObservation get(ServletRequest request) {
        return (RequestObservation) request.getAttribute(ATTRIBUTE);
    }

    public static void recordOutcome(Outcome outcome) {
        RequestObservation observation = current();
        if (observation != null)
            observation.outcome = outcome;
    }

    public static void recordJob(long pid) {
        RequestObservation observation = current();
        if (observation != null)
            observation.linkJob(pid);
    }

    public synchronized UUID requestId() {
        if (requestId == null)
            requestId = UUID.randomUUID();

        return requestId;
    }

    void route(String pattern) {
        if (route == null)
            route = pattern;
    }

    boolean claimAsyncSignals() {
        return asyncSignalsAttached.compareAndSet(false, true);
    }

    void retryAsyncSignals() {
        asyncSignalsAttached.set(false);
    }

    void terminated(Termination reason) {
        termination.compareAndSet(Termination.COMPLETE, reason);
    }

    Completion finish() {
        if (!finished.compareAndSet(false, true))
            return null;

        int status = response.getStatus();
        String normalizedRoute = route == null ? "unmatched" : route;
        Termination reason = termination.get();

        return new Completion(normalizedRoute, method, status, System.nanoTime() - startedAt,
            functionalOutcome(status, reason), reason, traceId, jobPid);
    }

    private Outcome functionalOutcome(int status, Termination reason) {
        if (reason != Termination.COMPLETE)
            return Outcome.ERROR;
        if (status >= 400)
            return status == 404 ? Outcome.NOT_FOUND : Outcome.ERROR;
        if (outcome != null)
            return outcome;
        if (status == 202)
            return Outcome.PENDING;

        return status >= 300 ? Outcome.REDIRECT : Outcome.READY;
    }

    private static RequestObservation current() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)
            return get(attributes.getRequest());
        return null;
    }

    private synchronized void linkJob(long pid) {
        if (jobPid == null)
            jobPid = pid;
    }
}
