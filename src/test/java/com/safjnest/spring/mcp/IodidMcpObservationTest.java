package com.safjnest.spring.mcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.safjnest.spring.ObservationTestServer;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;

public class IodidMcpObservationTest {

    @Test
    public void recordsRpcErrorAndToolOutcomesIndependentlyOfHttpStatus() throws Exception {
        IodidMcpTool ready = tool("fixture_ready", arguments -> Map.of("status", "ready"));
        IodidMcpTool error = tool("fixture_error", arguments -> IodidMcpResponse.problem("source_error", "fixture"));
        IodidMcpTool partial = tool("fixture_partial", arguments -> Map.of("status", "partial"));
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try (ObservationTestServer server = new ObservationTestServer(registry);
                HttpClient client = HttpClient.newHttpClient()) {
            install(server, registry, Duration.ofSeconds(2), ready, error, partial);
            HttpResponse<String> rpcError = send(client, call(server, "unregistered-secret"));
            assertEquals(200, rpcError.statusCode());
            assertTrue(rpcError.body().contains("\"error\""));
            assertEquals("no-store", rpcError.headers().firstValue("Cache-Control").orElseThrow());

            assertEquals(200, send(client, call(server, ready.name())).statusCode());
            assertTrue(send(client, call(server, error.name())).body().contains("\"isError\":true"));
            assertTrue(send(client, call(server, partial.name())).body().contains("\"status\":\"partial\""));
            HttpRequest unsupported = HttpRequest.newBuilder(server.uri("/mcp"))
                .header("Accept", "application/json, text/event-stream").header("Content-Type", "application/json")
                .header("MCP-Protocol-Version", "untrusted-version")
                .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                .build();
            assertEquals(400, send(client, unsupported).statusCode());
            ObservationTestServer.await(() -> registry.find("beebot.mcp.requests").tag("version", "unsupported").counter() != null);

            assertEquals(4, registry.get("beebot.http.requests").tags("route", "/mcp", "status", "200").counter().count(), 0.0);
            assertEquals(1, registry.get("beebot.mcp.requests").tags("outcome", "rpc_error", "version", "2025-11-25")
                .counter().count(), 0.0);
            assertEquals(1, registry.get("beebot.mcp.tool.calls").tags("tool", error.name(), "outcome", "tool_error")
                .counter().count(), 0.0);
            assertEquals(1, registry.get("beebot.mcp.tool.calls").tags("tool", partial.name(), "outcome", "partial")
                .counter().count(), 0.0);
            assertEquals(1, registry.get("beebot.mcp.tool.duration").tag("tool", ready.name()).timer().count());
            assertTrue(registry.get("beebot.http.body.declared").tag("direction", "request").summary().totalAmount() > 0);
            assertTrue(registry.get("beebot.http.body.declared").tag("direction", "response").summary().totalAmount() > 0);
            String output = registry.scrape();
            assertFalse(output.contains("unregistered-secret"));
            assertFalse(output.contains("untrusted-version"));
        }
    }

    @Test
    public void exposesFourOccupiedWorkersAndRejectsWithoutQueueing() throws Exception {
        CountDownLatch occupied = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        IodidMcpTool blocking = tool("fixture_block", arguments -> {
            occupied.countDown();
            waitFor(release);
            return Map.of("status", "ready");
        });
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try (ObservationTestServer server = new ObservationTestServer(registry);
                HttpClient client = HttpClient.newHttpClient()) {
            install(server, registry, Duration.ofSeconds(4), blocking);
            List<CompletableFuture<HttpResponse<String>>> running = new ArrayList<>();
            for (int worker = 0; worker < 4; worker++)
                running.add(client.sendAsync(call(server, blocking.name()), HttpResponse.BodyHandlers.ofString()));
            try {
                assertTrue(occupied.await(3, TimeUnit.SECONDS));
                assertEquals(4, registry.get("beebot.mcp.workers.active").gauge().value(), 0.0);
                assertEquals(4, registry.get("beebot.mcp.workers.capacity").gauge().value(), 0.0);
                assertEquals(4, registry.get("beebot.http.requests.in.flight").gauge().value(), 0.0);
                HttpResponse<String> busy = send(client, call(server, blocking.name()));
                assertEquals(200, busy.statusCode());
                assertEquals("1", busy.headers().firstValue("Retry-After").orElseThrow());
                assertTrue(busy.body().contains("\"code\":\"busy\""));
            } finally {
                release.countDown();
            }
            for (CompletableFuture<HttpResponse<String>> request : running)
                assertEquals(200, request.get(5, TimeUnit.SECONDS).statusCode());
            ObservationTestServer.await(() -> registry.get("beebot.http.requests.in.flight").gauge().value() == 0);
            assertEquals(1, registry.get("beebot.mcp.worker.events").tag("event", "rejected").counter().count(), 0.0);
            assertEquals(1, registry.get("beebot.mcp.tool.calls").tag("outcome", "busy").counter().count(), 0.0);
        }
    }

    @Test
    public void distinguishesDeadlineFromPartialReplyAndCountsRateLimit() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        IodidMcpTool slow = tool("fixture_timeout", arguments -> {
            waitFor(release);
            return Map.of("status", "ready");
        });
        IodidMcpTool progress = tool("fixture_progress", arguments -> {
            IodidMcpResponse.PROGRESS.get().set(Map.of("status", "partial"));
            waitFor(release);
            return Map.of("status", "ready");
        });
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try (ObservationTestServer server = new ObservationTestServer(registry);
                HttpClient client = HttpClient.newHttpClient()) {
            install(server, registry, Duration.ofMillis(200), slow, progress);
            HttpResponse<String> timeout = send(client, call(server, slow.name()));
            assertEquals(200, timeout.statusCode());
            assertTrue(timeout.body().contains("\"code\":\"timeout\""));
            HttpResponse<String> partial = send(client, call(server, progress.name()));
            assertEquals(200, partial.statusCode());
            assertTrue(partial.body().contains("\"isError\":false"));
            assertTrue(partial.body().contains("\"status\":\"partial\""));

            List<CompletableFuture<HttpResponse<String>>> burst = new ArrayList<>();
            for (int attempt = 0; attempt < 18; attempt++)
                burst.add(client.sendAsync(rpc(server, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}"),
                    HttpResponse.BodyHandlers.ofString()));
            int limited = 0;
            for (CompletableFuture<HttpResponse<String>> response : burst)
                if (response.get(6, TimeUnit.SECONDS).statusCode() == 429)
                    limited++;

            assertTrue(limited > 0);
            ObservationTestServer.await(() -> registry.get("beebot.http.requests.in.flight").gauge().value() == 0);
            assertEquals(limited, registry.get("beebot.mcp.requests").tag("outcome", "rate_limited").counter().count(), 0.0);
            assertEquals(2, registry.get("beebot.mcp.worker.events").tag("event", "deadline").counter().count(), 0.0);
            assertEquals(1, registry.get("beebot.mcp.tool.calls").tag("outcome", "timeout").counter().count(), 0.0);
        } finally {
            release.countDown();
        }
    }

    private static IodidMcpTool tool(String name,
            java.util.function.Function<IodidMcpTool.Arguments, Map<String, Object>> handler) {
        return new IodidMcpTool(name, "fixture", List.of(), handler);
    }

    private static void waitFor(CountDownLatch latch) {
        try {
            latch.await(6, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void install(ObservationTestServer server, PrometheusMeterRegistry registry, Duration timeout,
            IodidMcpTool... tools) throws Exception {
        Map<String, IodidMcpTool> catalog = new java.util.HashMap<>();
        for (IodidMcpTool tool : tools)
            catalog.put(tool.name(), tool);
        server.addServlet("mcp", "/mcp", new IodidMcpServlet(timeout, 4, new IodidMcpTools(catalog), registry));
        server.start();
    }

    private static HttpRequest call(ObservationTestServer server, String tool) {
        return rpc(server, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\"}}");
    }

    private static HttpRequest rpc(ObservationTestServer server, String body) {
        return HttpRequest.newBuilder(server.uri("/mcp")).timeout(Duration.ofSeconds(7))
            .header("Accept", "application/json, text/event-stream").header("Content-Type", "application/json")
            .header("MCP-Protocol-Version", "2025-11-25").POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private static HttpResponse<String> send(HttpClient client, HttpRequest request) throws Exception {
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
