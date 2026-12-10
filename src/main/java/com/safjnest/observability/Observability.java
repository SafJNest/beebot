package com.safjnest.observability;

import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.safjnest.config.Settings;
import com.safjnest.database.nosql.MongoDB;
import com.safjnest.lol.service.ChampionService;
import com.safjnest.lol.queue.Registry;
import com.safjnest.lol.queue.Router;
import com.safjnest.observability.metrics.JobMetrics;
import com.safjnest.observability.ops.OpsHandler;
import com.safjnest.observability.ops.OpsService;
import com.safjnest.observability.health.ComponentHealth;
import com.safjnest.observability.health.ComponentHealth.Component;
import com.safjnest.observability.health.ComponentHealth.State;
import com.safjnest.observability.metrics.MariaDbMetrics;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.jvm.ClassLoaderMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics;
import io.micrometer.core.instrument.binder.system.ProcessorMetrics;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;

public final class Observability {

    private static final Logger LOG = LoggerFactory.getLogger(Observability.class);
    private static final MeterRegistry DISABLED = new SimpleMeterRegistry();
    private static final ComponentHealth HEALTH = new ComponentHealth(Clock.systemUTC());
    private static final String TEXT = "text/plain; version=0.0.4; charset=utf-8";
    private static final String OPEN_METRICS = "application/openmetrics-text";

    static {
        DISABLED.config().meterFilter(MeterFilter.deny());
    }

    private record Exporter(HttpServer server, ThreadPoolExecutor executor, PrometheusMeterRegistry registry,
            JvmGcMetrics gcMetrics, MariaDbMetrics mariaDb) {}

    private static volatile Exporter exporter;

    private Observability() {}

    public static synchronized boolean start(Settings.Runtime settings) {
        if (exporter != null)
            return true;

        int port = settings.observability().metricsPort();
        if (port == 0) {
            HEALTH.record(Component.EXPORTER, State.DISABLED);
            return false;
        }

        PrometheusMeterRegistry registry = null;
        JvmGcMetrics gcMetrics = null;
        HttpServer server = null;
        ThreadPoolExecutor executor = null;

        try {
            registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
            gcMetrics = new JvmGcMetrics();
            gcMetrics.bindTo(registry);
            new JvmMemoryMetrics().bindTo(registry);
            new JvmThreadMetrics().bindTo(registry);
            new ProcessorMetrics().bindTo(registry);
            new ClassLoaderMetrics().bindTo(registry);
            bindDeployment(registry, settings);
            bindHealth(registry);
            Registry jobs = Registry.instance();
            Router router = Router.global();
            JobMetrics jobMetrics = new JobMetrics(registry, jobs, router);

            server = HttpServer.create();
            server.bind(new InetSocketAddress("127.0.0.1", port), 8);
            executor = new ThreadPoolExecutor(1, 2, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8),
                Thread.ofPlatform().daemon().name("beebot-metrics-", 0).factory());
            server.setExecutor(executor);

            PrometheusMeterRegistry scrapeRegistry = registry;
            server.createContext("/metrics", exchange -> scrape(exchange, scrapeRegistry));
            server.createContext("/ops/", new OpsHandler(new OpsService(jobs, router, HEALTH),
                settings.observability().opsBearerToken()));
            Exporter started = new Exporter(server, executor, registry, gcMetrics, new MariaDbMetrics(registry));
            startDaemon(server);
            exporter = started;
            jobs.observe(jobMetrics);
            HEALTH.record(Component.EXPORTER, State.UP);
            return true;
        } catch (IOException | RuntimeException | LinkageError failure) {
            release(server, executor, gcMetrics, registry);
            HEALTH.record(Component.EXPORTER, State.DOWN);
            LOG.warn("Cannot start the metrics listener on loopback port {} ({})", port,
                failure.getClass().getSimpleName());
            return false;
        }
    }

    public static boolean enabled() {
        return exporter != null;
    }

    public static MeterRegistry registry() {
        Exporter current = exporter;
        return current == null ? DISABLED : current.registry();
    }

    public static MariaDbMetrics mariaDb() {
        Exporter current = exporter;
        return current == null ? null : current.mariaDb();
    }

    public static ComponentHealth health() {
        return HEALTH;
    }

    public static synchronized void close() {
        Exporter current = exporter;
        exporter = null;
        if (current != null) {
            Registry.instance().observe(null);
            release(current.server(), current.executor(), current.gcMetrics(), current.registry());
            HEALTH.record(Component.EXPORTER, State.DISABLED);
        }
    }

    private static void startDaemon(HttpServer server) {
        CompletableFuture<Void> started = new CompletableFuture<>();
        Thread.ofPlatform().daemon().name("beebot-metrics-start").start(() -> {
            try {
                server.start();
                started.complete(null);
            } catch (RuntimeException | LinkageError failure) {
                started.completeExceptionally(failure);
            }
        });
        started.join();
    }

    private static void release(HttpServer server, ThreadPoolExecutor executor, JvmGcMetrics gcMetrics,
            PrometheusMeterRegistry registry) {
        try {
            if (server != null)
                server.stop(0);
        } finally {
            if (executor != null)
                executor.shutdownNow();
            try {
                if (gcMetrics != null)
                    gcMetrics.close();
            } finally {
                if (registry != null)
                    registry.close();
            }
        }
    }

    private static void scrape(HttpExchange exchange, PrometheusMeterRegistry registry) throws IOException {
        try (exchange) {
            if (!"/metrics".equals(exchange.getRequestURI().getPath())) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            if (!"GET".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "GET");
                exchange.sendResponseHeaders(405, -1);
                return;
            }

            HEALTH.record(Component.EXPORTER, State.UP);
            String accept = exchange.getRequestHeaders().getFirst("Accept");
            String type = accept != null && accept.contains(OPEN_METRICS) ? OPEN_METRICS + "; version=1.0.0; charset=utf-8" : TEXT;
            byte[] body = registry.scrape(type).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", type);
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private static void bindDeployment(MeterRegistry registry, Settings.Runtime settings) {
        Properties git = new Properties();
        try (InputStream input = Observability.class.getResourceAsStream("/beebot-git.properties")) {
            if (input != null)
                git.load(input);
        } catch (IOException | IllegalArgumentException ignored) {
            git.clear();
        }

        String version = Observability.class.getPackage().getImplementationVersion();
        Gauge.builder("beebot.build.info", () -> 1)
            .tags("version", version == null ? "unknown" : version,
                "commit", git.getProperty("git.commit.id.full", "unknown"),
                "dirty", git.getProperty("git.dirty", "unknown"),
                "java_version", Runtime.version().toString())
            .register(registry);
        Gauge.builder("beebot.start.time.seconds", () -> ManagementFactory.getRuntimeMXBean().getStartTime() / 1000.0)
            .register(registry);

        Settings.ChampionRefresh champion = settings.championRefresh();
        Gauge.builder("beebot.champion.timeline.workers.configured", champion::timelineWorkers).register(registry);
        Gauge.builder("beebot.champion.timeline.parser.info", () -> 1)
            .tag("strategy", champion.timelineStreaming() ? "streaming" : "json_object").register(registry);
        bindBatchSize(registry, "filters", champion.filterBatchSize());
        bindBatchSize(registry, "matches", MongoDB.CHAMPION_MATCH_BATCH_SIZE);
        bindBatchSize(registry, "events", MongoDB.CHAMPION_EVENT_BATCH_SIZE);
        bindBatchSize(registry, "delta", ChampionService.championDeltaPageSize());
    }

    private static void bindBatchSize(MeterRegistry registry, String kind, int size) {
        Gauge.builder("beebot.champion.batch.size.configured", () -> size).tag("kind", kind).register(registry);
    }

    private static void bindHealth(MeterRegistry registry) {
        for (Component component : Component.values()) {
            String name = component.name().toLowerCase(Locale.ROOT);
            for (State state : State.values()) {
                Gauge.builder("beebot.component.state", () -> HEALTH.snapshot(component).state() == state ? 1 : 0)
                    .tags("component", name, "state", state.name().toLowerCase(Locale.ROOT)).register(registry);
            }
            Gauge.builder("beebot.component.consecutive.failures", () -> HEALTH.snapshot(component).consecutiveFailures())
                .tag("component", name).register(registry);
            Gauge.builder("beebot.component.last.success.timestamp.seconds", () -> {
                ComponentHealth.Snapshot snapshot = HEALTH.snapshot(component);
                return snapshot.lastSuccessAt() == null ? Double.NaN : snapshot.lastSuccessAt().getEpochSecond();
            }).tag("component", name).register(registry);
            Gauge.builder("beebot.component.observed.timestamp.seconds", () -> {
                ComponentHealth.Snapshot snapshot = HEALTH.snapshot(component);
                return snapshot.observedAt() == null ? Double.NaN : snapshot.observedAt().getEpochSecond();
            }).tag("component", name).register(registry);
        }
    }
}
