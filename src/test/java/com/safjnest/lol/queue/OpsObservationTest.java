package com.safjnest.lol.queue;

import static org.junit.Assert.*;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safjnest.config.Settings;
import com.safjnest.lol.queue.job.*;
import com.safjnest.observability.Observability;

public class OpsObservationTest {

    private static final String TOKEN = "local-test-ops-only";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    public void exposesAuthenticatedOperationsAndSeparateReadOnlyMcp() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
        }
        assertTrue(Observability.start(new Settings.Runtime(false, "test", "test", null,
            new Settings.Observability(port, TOKEN))));
        Registry jobs = Registry.instance();
        Job<Void> job = jobs.create(OpsObservationTest.class, null, "private-key", "private-name", JobPriority.NORMAL, ignored -> null);

        try (HttpClient client = HttpClient.newHttpClient()) {
            assertEquals(401, send(client, port, "GET", "/ops/summary", false, "").statusCode());
            assertEquals(401, send(client, port, "POST", "/ops/mcp", false, "{}").statusCode());
            assertEquals(405, send(client, port, "POST", "/ops/summary", true, "{}").statusCode());
            assertEquals(404, send(client, port, "GET", "/ops/jobs/" + job.pid() + "?instanceId=old", true, "").statusCode());
            assertEquals(404, send(client, port, "GET", "/ops/jobs/" + job.pid(), true, "").statusCode());

            jobs.started(job);
            job.setWorkProgress(ProgressScope.GLOBAL, ProgressUnit.GAMES, 8, 24L, WorkPhase.READING);
            job.addPhysicalWork(ProgressScope.GLOBAL, ProgressUnit.GAMES, 10);
            job.setWorkProgress(new ProgressScope("SOLO", "EUW1", "GOLD", 1L, 2L), ProgressUnit.GAMES, 8, null);

            String summary = send(client, port, "GET", "/ops/summary", true, "").body();
            assertEquals(1, JSON.readTree(summary).path("jobs").path("RUNNING").intValue());
            String path = "/ops/jobs/" + job.pid() + "?instanceId=" + jobs.instanceId();
            String detail = send(client, port, "GET", path, true, "").body();
            JsonNode jobView = JSON.readTree(detail);
            assertEquals(jobs.instanceId(), jobView.path("instanceId").asText());
            assertEquals(2, jobView.path("progress").size());
            assertFalse(detail.contains("private-key"));
            assertFalse(detail.contains("private-name"));

            for (String endpoint : new String[] { "jobs", "scheduler", "health", "freshness", "errors" })
                assertEquals(200, send(client, port, "GET", "/ops/" + endpoint, true, "").statusCode());

            JsonNode catalog = JSON.readTree(send(client, port, "POST", "/ops/mcp", true,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}").body());
            assertEquals(7, catalog.path("result").path("tools").size());
            JsonNode duplicateMethod = JSON.readTree(send(client, port, "POST", "/ops/mcp", true,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"method\":\"ping\"}").body());
            assertEquals(-32700, duplicateMethod.path("error").path("code").intValue());
            String adminInit = send(client, port, "POST", "/ops/mcp", true,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}").body();
            assertEquals("beebot-ops", JSON.readTree(adminInit).path("result").path("serverInfo").path("name").asText());
            String mcp = send(client, port, "POST", "/ops/mcp", true,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"get_summary\"}}").body();
            JsonNode content = JSON.readTree(mcp).path("result").path("content").path(0).path("text");
            assertEquals(JSON.readTree(summary), JSON.readTree(content.asText()));
            assertEquals(404, send(client, port, "POST", "/mcp", true, "{}").statusCode());
            String scrape = send(client, port, "GET", "/metrics", false, "").body();
            assertFalse(scrape.contains(jobs.instanceId()));
            assertFalse(scrape.contains("private-key"));
            assertTrue(scrape.contains("beebot_jobs_active{scheduler=\"other\",state=\"running\"} 1.0"));
            assertFalse(scrape.lines().anyMatch(line -> (line.startsWith("beebot_workers_")
                || line.startsWith("beebot_queue_pending{")) && line.contains(" NaN")));
            String fixtures = System.getProperty("beebot.ops.fixtureDir");
            if (fixtures != null) {
                Files.writeString(Path.of(fixtures, "summary.json"), summary);
                Files.writeString(Path.of(fixtures, "job.json"), detail);
                Files.writeString(Path.of(fixtures, "scrape.prom"), scrape);
            }

            jobs.execute(job);
            jobs.released(job);
            assertEquals("COMPLETED", JSON.readTree(send(client, port, "GET", path, true, "").body())
                .path("job").path("state").asText());
            String completedScrape = send(client, port, "GET", "/metrics", false, "").body();
            assertTrue(completedScrape.contains("beebot_jobs_active{scheduler=\"other\",state=\"running\"} 0.0"));
            if (fixtures != null)
                Files.writeString(Path.of(fixtures, "scrape-completed.prom"), completedScrape);
        } finally {
            jobs.shutdown("test cleanup");
            Observability.close();
        }
    }

    private static HttpResponse<String> send(HttpClient client, int port, String method, String path,
            boolean authorized, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(5)).method(method, body.isEmpty()
                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (authorized)
            request.header("Authorization", "Bearer " + TOKEN);

        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
