package com.safjnest.observability;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLTransientConnectionException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.safjnest.config.Settings;
import com.safjnest.observability.health.ComponentHealth;
import com.safjnest.observability.health.ComponentHealth.Component;
import com.safjnest.observability.health.ComponentHealth.State;
import com.safjnest.observability.metrics.MariaDbMetrics.Operation;
import io.micrometer.core.instrument.MeterRegistry;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

public class ObservabilityTest {

    @After
    public void stopExporter() {
        Observability.close();
    }

    @Test
    public void readsYamlSettingsAndKeepsLegacyDefaults() throws Exception {
        ObjectMapper yaml = new ObjectMapper(new YAMLFactory());
        Settings.Runtime enabled = yaml.readValue("""
            testing: true
            host: test
            bot: test
            observability:
              metricsPort: 9464
            """, Settings.Runtime.class);
        Settings.Runtime disabled = yaml.readValue("testing: true", Settings.Runtime.class);
        assertEquals(9464, enabled.observability().metricsPort());
        assertEquals(0, disabled.observability().metricsPort());
        assertEquals(Integer.valueOf(2), enabled.championRefresh().timelineWorkers());
    }

    @Test
    public void disabledByDefaultAndOnPortCollision() throws Exception {
        assertFalse(Observability.start(new Settings.Runtime(false, "test", "test")));
        assertEquals(State.DISABLED, Observability.health().snapshot(Component.EXPORTER).state());
        assertTrue(Observability.registry().getMeters().isEmpty());

        try (ServerSocket existing = loopbackSocket()) {
            assertFalse(Observability.start(settings(existing.getLocalPort(), true)));
            assertEquals(State.DOWN, Observability.health().snapshot(Component.EXPORTER).state());
            Observability.registry().counter("beebot.disabled").increment();
            assertTrue(Observability.registry().getMeters().isEmpty());
        }
    }

    @Test
    public void exportsCountersJvmDeploymentAndConfiguredChampionValues() throws Exception {
        int port = freePort();
        assertTrue(Observability.start(settings(port, false)));
        Observability.registry().counter("beebot.test.requests").increment(2);

        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> plain = request(client, port, "/metrics", "text/plain", "GET");
            assertEquals(200, plain.statusCode());
            assertTrue(plain.headers().firstValue("Content-Type").orElseThrow().startsWith("text/plain"));
            String metrics = plain.body();
            assertTrue(metrics.contains("beebot_test_requests_total 2.0"));
            assertTrue(metrics.contains("jvm_memory_used_bytes{"));
            assertTrue(metrics.contains("beebot_build_info{"));
            assertTrue(metrics.contains("java_version=\"" + Runtime.version()));
            assertTrue(metrics.contains("beebot_start_time_seconds "));
            assertTrue(metrics.contains("beebot_champion_timeline_workers_configured 3.0"));
            assertTrue(metrics.lines().anyMatch("beebot_champion_timeline_parser_info{strategy=\"json_object\"} 1"::equals));
            assertTrue(metrics.contains("beebot_champion_batch_size_configured{kind=\"filters\"} 17.0"));
            assertTrue(metrics.contains("beebot_champion_batch_size_configured{kind=\"matches\"} 10000.0"));
            assertTrue(metrics.contains("beebot_champion_batch_size_configured{kind=\"events\"} 5000.0"));
            assertTrue(metrics.contains("beebot_champion_batch_size_configured{kind=\"delta\"} 1000.0"));
            assertTrue(metrics.contains("beebot_component_state{component=\"exporter\",state=\"up\"} 1.0"));
            assertTrue(metrics.lines().filter(line -> line.startsWith("jvm_memory_used_bytes") && !line.startsWith("#"))
                .noneMatch(line -> line.contains("commit=") || line.contains("java_version=")));

            HttpResponse<String> openMetrics = request(client, port, "/metrics", "application/openmetrics-text", "GET");
            assertEquals(200, openMetrics.statusCode());
            assertTrue(openMetrics.body().contains("# EOF"));
            assertEquals(404, request(client, port, "/metrics/extra", "text/plain", "GET").statusCode());
            assertEquals(405, request(client, port, "/metrics", "text/plain", "POST").statusCode());
        }
    }

    @Test
    public void tracksPoolWaitAndTimeoutWithoutChangingPoolCapacity() throws Exception {
        int port = freePort();
        assertTrue(Observability.start(settings(port, true)));
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:beebot_metrics");
        config.setPoolName("test-mariadb");
        config.setMaximumPoolSize(1);
        config.setConnectionTimeout(1_000);
        Observability.mariaDb().bindPool(config);

        try (HikariDataSource pool = new HikariDataSource(config);
                Connection held = pool.getConnection();
                ExecutorService executor = Executors.newSingleThreadExecutor()) {
            CountDownLatch started = new CountDownLatch(1);
            Future<Connection> waiting = executor.submit(() -> {
                started.countDown();
                return pool.getConnection();
            });
            assertTrue(started.await(1, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(750);
            while (pool.getHikariPoolMXBean().getThreadsAwaitingConnection() == 0 && System.nanoTime() < deadline)
                Thread.sleep(5);

            assertEquals(1, pool.getHikariPoolMXBean().getThreadsAwaitingConnection());
            assertEquals(1, pool.getHikariPoolMXBean().getActiveConnections());
            assertNotNull(Observability.registry().find("hikaricp.connections.acquire").timer());
            assertEquals(1, Observability.registry().find("hikaricp.connections.acquire").timer().count());

            try {
                waiting.get(2, TimeUnit.SECONDS).close();
                throw new AssertionError("Expected a busy pool to time out");
            } catch (ExecutionException expected) {
                assertTrue(expected.getCause() instanceof SQLTransientConnectionException);
            }
            assertEquals(1.0, Observability.registry().find("hikaricp.connections.timeout").counter().count(), 0.0);
            long acquisitions = Observability.registry().find("hikaricp.connections.acquire").timer().count();
            try (HttpClient client = HttpClient.newHttpClient()) {
                for (int scrape = 0; scrape < 3; scrape++)
                    assertEquals(200, request(client, port, "/metrics", "text/plain", "GET").statusCode());
            }
            assertEquals(acquisitions, Observability.registry().find("hikaricp.connections.acquire").timer().count());
            assertEquals(1.0, Observability.registry().find("hikaricp.connections.timeout").counter().count(), 0.0);
            assertEquals(0, Observability.registry().get("beebot.mariadb.operation")
                .tags("operation", "query", "outcome", "success").timer().count());
        }
    }

    @Test
    public void releasesTheRegistryAndListenerAndStartsAgainAfterFailedBind() throws Exception {
        int port;
        try (ServerSocket existing = loopbackSocket()) {
            port = existing.getLocalPort();
            assertFalse(Observability.start(settings(port, true)));
        }
        assertTrue(Observability.start(settings(port, true)));
        MeterRegistry first = Observability.registry();
        first.counter("beebot.first").increment();

        Observability.close();
        Observability.close();
        assertTrue(first.isClosed());
        assertFalse(Observability.enabled());
        assertTrue(Observability.start(settings(port, true)));
        assertFalse(Observability.registry().isClosed());
        assertTrue(Observability.registry().find("beebot.first").counter() == null);
    }

    @Test
    public void convertsStaleEvidenceToUnknownWithoutLosingLastSuccess() {
        Instant first = Instant.parse("2026-12-10T09:00:00Z");
        AtomicReference<Instant> now = new AtomicReference<>(first);
        Clock clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        ComponentHealth health = new ComponentHealth(clock);
        health.confirmAvailable(Component.HTTP);
        assertEquals(State.UP, health.snapshot(Component.HTTP).state());

        now.set(first.plusSeconds(60));
        assertEquals(State.UNKNOWN, health.snapshot(Component.HTTP).state());
        assertEquals(first, health.snapshot(Component.HTTP).lastSuccessAt());
        health.confirmAvailable(Component.HTTP);
        assertEquals(State.UP, health.snapshot(Component.HTTP).state());
        health.record(Component.HTTP, State.DISABLED);
        now.set(first.plusSeconds(180));
        assertEquals(State.DISABLED, health.snapshot(Component.HTTP).state());
    }

    @Test
    public void retainsHealthObservationAndLastSuccess() {
        Instant now = Instant.parse("2026-12-10T09:00:00Z");
        ComponentHealth health = new ComponentHealth(Clock.fixed(now, ZoneOffset.UTC));
        assertEquals(State.UNKNOWN, health.snapshot(Component.HTTP).state());
        health.record(Component.HTTP, State.UP);
        health.record(Component.HTTP, State.DEGRADED);
        health.record(Component.HTTP, State.DOWN);
        ComponentHealth.Snapshot state = health.snapshot().get(Component.HTTP);
        assertEquals(State.DOWN, state.state());
        assertEquals(now, state.observedAt());
        assertEquals(now, state.lastSuccessAt());
        assertEquals(2, state.consecutiveFailures());
        health.record(Component.HTTP, State.DISABLED);
        assertEquals(State.DISABLED, health.snapshot(Component.HTTP).state());
        assertEquals(0, health.snapshot(Component.HTTP).consecutiveFailures());
    }

    @Test
    public void labelsSqlMetricsByOperationAndOutcomeOnly() throws Exception {
        assertTrue(Observability.start(settings(freePort(), true)));
        Observability.mariaDb().record(Operation.QUERY, System.nanoTime(), true);
        Observability.mariaDb().record(Operation.ROLLBACK, System.nanoTime(), false);
        assertEquals(1, Observability.registry().get("beebot.mariadb.operation")
            .tags("operation", "query", "outcome", "success").timer().count());
        assertEquals(1, Observability.registry().get("beebot.mariadb.operation")
            .tags("operation", "rollback", "outcome", "error").timer().count());
    }

    private static Settings.Runtime settings(int port, boolean streaming) {
        Settings.ChampionRefresh champion = new Settings.ChampionRefresh(null, null, null, 17, 3, streaming);
        return new Settings.Runtime(false, "test", "test", champion, new Settings.Observability(port));
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = loopbackSocket()) {
            return socket.getLocalPort();
        }
    }

    private static ServerSocket loopbackSocket() throws Exception {
        return new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
    }

    private static HttpResponse<String> request(HttpClient client, int port, String path, String accept, String method)
            throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(5)).header("Accept", accept).method(method, HttpRequest.BodyPublishers.noBody()).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
