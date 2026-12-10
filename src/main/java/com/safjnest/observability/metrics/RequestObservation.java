package com.safjnest.observability.metrics;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import jakarta.servlet.ServletRequest;
import jakarta.servlet.http.HttpServletResponse;

public final class RequestObservation {

    static final String ATTRIBUTE = RequestObservation.class.getName();

    public enum Outcome { READY, PARTIAL, PENDING, NOT_FOUND, ERROR, REDIRECT }
    public enum AuthScheme { BEEBOT, LOL }
    public enum AuthOutcome { ALLOWED, DENIED, INVALID_SESSION, ERROR }
    public enum SessionEvent { CREATED, LOGOUT }
    public enum Termination { COMPLETE, TIMEOUT, CLIENT_ABORT, IO_ERROR, ERROR }
    public enum McpOutcome { READY, PARTIAL, PENDING, RPC_ERROR, TOOL_ERROR, TIMEOUT, BUSY, RATE_LIMITED, REJECTED }
    public enum WorkerEvent { DEADLINE, REJECTED, INTERRUPTED }

    private record AuthCheck(AuthScheme scheme, AuthOutcome outcome) {}

    public record McpCall(String method, String tool, String version, McpOutcome outcome,
            long toolNanos, WorkerEvent workerEvent) {}

    public record Completion(String route, String method, int status, long durationNanos,
            Outcome outcome, Termination termination, long requestBytes, long responseBytes, McpCall mcp) {}

    private final long startedAt = System.nanoTime();
    private final AtomicBoolean finished = new AtomicBoolean();
    private final AtomicBoolean asyncSignalsAttached = new AtomicBoolean();
    private final AtomicReference<Termination> termination = new AtomicReference<>(Termination.COMPLETE);
    private final HttpServletResponse response;
    private final String method;
    private final long requestBytes;
    private volatile String route;
    private volatile Outcome outcome;
    private volatile AuthCheck auth;
    private volatile SessionEvent session;
    private volatile boolean mcp;
    private volatile String mcpMethod = "other";
    private volatile String tool = "none";
    private volatile String version = "unspecified";
    private volatile McpOutcome mcpOutcome;
    private volatile WorkerEvent workerEvent;
    private volatile long toolNanos = -1;
    private UUID requestId;

    RequestObservation(HttpServletResponse response, String method, long requestBytes) {
        this.response = response;
        this.method = method;
        this.requestBytes = requestBytes;
    }

    public static RequestObservation get(ServletRequest request) {
        return (RequestObservation) request.getAttribute(ATTRIBUTE);
    }

    public static void recordOutcome(Outcome outcome) {
        RequestObservation observation = current();
        if (observation != null)
            observation.outcome = outcome;
    }

    public static void recordAuth(ServletRequest request, AuthScheme scheme, AuthOutcome outcome) {
        RequestObservation observation = get(request);
        if (observation != null)
            observation.auth = new AuthCheck(scheme, outcome);
    }

    public static void recordSession(SessionEvent event) {
        RequestObservation observation = current();
        if (observation != null)
            observation.session = event;
    }

    public synchronized UUID requestId() {
        if (requestId == null)
            requestId = UUID.randomUUID();

        return requestId;
    }

    public void mcp(String method, String version) {
        mcp = true;
        mcpMethod = method;
        this.version = version;
    }

    public void mcpOutcome(McpOutcome outcome) {
        mcpOutcome = outcome;
    }

    public void mcpTool(String name, long durationNanos, WorkerEvent event, McpOutcome outcome) {
        tool = name;
        toolNanos = durationNanos;
        workerEvent = event;
        mcpOutcome = outcome;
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
        String normalizedRoute = mcp ? "/mcp" : route == null ? "unmatched" : route;
        Termination reason = termination.get();
        long bytes = status < 200 || status == 204 || status == 304 || "HEAD".equals(method)
            ? -1 : contentLength(response.getHeader("Content-Length"));
        McpCall call = mcp ? new McpCall(mcpMethod, tool, version, mcpOutcome == null
            ? (status >= 400 || reason != Termination.COMPLETE ? McpOutcome.REJECTED : McpOutcome.READY)
            : mcpOutcome, toolNanos, workerEvent) : null;

        return new Completion(normalizedRoute, method, status, System.nanoTime() - startedAt,
            functionalOutcome(status, reason, call), reason, requestBytes, bytes, call);
    }

    AuthScheme authScheme() {
        return auth == null ? null : auth.scheme();
    }

    AuthOutcome authOutcome() {
        return auth == null ? null : auth.outcome();
    }

    SessionEvent sessionEvent() {
        return session;
    }

    private Outcome functionalOutcome(int status, Termination reason, McpCall call) {
        if (reason != Termination.COMPLETE)
            return Outcome.ERROR;
        if (call != null) {
            return switch (call.outcome()) {
                case READY -> status == 202 ? Outcome.PENDING : Outcome.READY;
                case PARTIAL -> Outcome.PARTIAL;
                case PENDING -> Outcome.PENDING;
                default -> Outcome.ERROR;
            };
        }
        if (status >= 400)
            return status == 404 ? Outcome.NOT_FOUND : Outcome.ERROR;
        if (outcome != null)
            return outcome;
        if (status == 202)
            return Outcome.PENDING;

        return status >= 300 ? Outcome.REDIRECT : Outcome.READY;
    }

    private static long contentLength(String raw) {
        if (raw == null)
            return -1;

        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static RequestObservation current() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)
            return get(attributes.getRequest());
        return null;
    }
}
