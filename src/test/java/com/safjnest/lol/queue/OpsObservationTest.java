package com.safjnest.lol.queue;

import static org.junit.Assert.*;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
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
    public void incompleteAdminBodyDoesNotBlockScrapes() throws Exception {
        int port = freePort();
        assertTrue(Observability.start(new Settings.Runtime(false, "test", "test", null,
            new Settings.Observability(port, TOKEN))));
        try (Socket stalled = new Socket("127.0.0.1", port); HttpClient client = HttpClient.newHttpClient()) {
            stalled.setSoTimeout(2000);
            String headers = "POST /ops/mcp HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer " + TOKEN
                + "\r\nExpect: 100-continue\r\nContent-Length: 1024\r\n\r\n";
            stalled.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII));
            BufferedReader response = new BufferedReader(new InputStreamReader(stalled.getInputStream(), StandardCharsets.US_ASCII));
            assertTrue(response.readLine().startsWith("HTTP/1.1 100"));
            assertEquals(200, send(client, port, "GET", "/metrics", false, "").statusCode());
            assertEquals(200, send(client, port, "GET", "/ops/health", true, "").statusCode());
        } finally {
            Observability.close();
        }
    }

    @Test
    public void exposesAuthenticatedReadOnlyOperations() throws Exception {
        int port = freePort();
        assertTrue(Observability.start(new Settings.Runtime(false, "test", "test", null,
            new Settings.Observability(port, TOKEN))));
        Registry jobs = Registry.instance();
        Job<Void> job = jobs.create(OpsObservationTest.class, null, "private-key", "private-name", JobPriority.NORMAL, ignored -> null);

        try (HttpClient client = HttpClient.newHttpClient()) {
            assertEquals(401, send(client, port, "GET", "/ops/summary", false, "").statusCode());
            assertEquals(405, send(client, port, "POST", "/ops/summary", true, "").statusCode());
            assertEquals(404, send(client, port, "GET", "/ops/mcp", true, "").statusCode());
            assertEquals(404, send(client, port, "GET", "/ops/jobs/" + job.pid() + "?instanceId=old", true, "").statusCode());
            assertEquals(404, send(client, port, "GET", "/ops/jobs/" + job.pid(), true, "").statusCode());

            jobs.started(job);
            job.phase("READING");
            job.context("16.23", new ProgressScope("SOLO", "EUW1", "GOLD", null, null));
            job.setWorkProgress(ProgressScope.GLOBAL, ProgressUnit.GAMES, 8, 24L, WorkPhase.READING);
            job.addPhysicalWork(ProgressScope.GLOBAL, ProgressUnit.GAMES, 10);
            job.setWorkProgress(new ProgressScope("SOLO", "EUW1", "GOLD", 1L, 2L), ProgressUnit.GAMES, 8, null);

            String summary = send(client, port, "GET", "/ops/summary", true, "").body();
            JsonNode summaryView = JSON.readTree(summary);
            assertEquals(1, summaryView.path("jobs").path("RUNNING").intValue());
            JsonNode running = summaryView.path("runningJobs").get(0);
            assertEquals(job.pid(), running.path("pid").longValue());
            assertEquals("private-name", running.path("name").asText());
            assertEquals("READING", running.path("phase").asText());
            assertEquals("16.23", running.path("patch").asText());
            assertEquals("SOLO", running.path("scope").path("queue").asText());
            String path = "/ops/jobs/" + job.pid() + "?instanceId=" + jobs.instanceId();
            String detail = send(client, port, "GET", path, true, "").body();
            JsonNode jobView = JSON.readTree(detail);
            assertEquals(jobs.instanceId(), jobView.path("instanceId").asText());
            assertEquals(2, jobView.path("progress").size());
            assertFalse(detail.contains("private-key"));
            JsonNode details = jobView.path("job");
            assertEquals(running.path("name"), details.path("name"));
            assertEquals(running.path("phase"), details.path("phase"));
            assertEquals(running.path("patch"), details.path("patch"));
            assertEquals(running.path("scope"), details.path("scope"));

            for (String endpoint : new String[] { "jobs", "scheduler", "health", "freshness", "errors" })
                assertEquals(200, send(client, port, "GET", "/ops/" + endpoint, true, "").statusCode());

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

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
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
