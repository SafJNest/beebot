package com.safjnest.observability;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.safjnest.config.Settings;
import com.safjnest.lol.queue.Registry;
import com.safjnest.lol.queue.Router;
import com.safjnest.observability.metrics.JobMetrics;
import com.safjnest.observability.metrics.CacheMetrics;
import com.safjnest.observability.ops.OpsHandler;
import com.safjnest.status.StatusService;
import com.safjnest.observability.health.ComponentHealth;
import com.safjnest.observability.health.ComponentHealth.Component;
import com.safjnest.observability.health.ComponentHealth.State;
import com.safjnest.observability.metrics.MariaDbMetrics;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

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

    private record Exporter(HttpServer server, ThreadPoolExecutor executor, ThreadPoolExecutor opsExecutor, PrometheusMeterRegistry registry,
            JvmGcMetrics gcMetrics, MariaDbMetrics mariaDb, CacheMetrics cache) {}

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
        ThreadPoolExecutor opsExecutor = null;

        try {
            registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
            gcMetrics = new JvmGcMetrics();
            gcMetrics.bindTo(registry);
            new JvmMemoryMetrics().bindTo(registry);
            new JvmThreadMetrics().bindTo(registry);
            new ProcessorMetrics().bindTo(registry);
            new ClassLoaderMetrics().bindTo(registry);
            RuntimeMetrics.bind(registry, settings, HEALTH);
            Registry jobs = Registry.instance();
            Router router = Router.global();
            JobMetrics jobMetrics = new JobMetrics(registry, jobs, router);

            server = HttpServer.create();
            server.bind(new InetSocketAddress("127.0.0.1", port), 8);
            executor = new ThreadPoolExecutor(1, 2, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8),
                Thread.ofPlatform().daemon().name("beebot-metrics-", 0).factory());
            server.setExecutor(executor);

            PrometheusMeterRegistry scrapeRegistry = registry;
            server.createContext("/metrics", exchange -> scrape(exchange, scrapeRegistry, jobMetrics));
            String opsToken = settings.observability().opsBearerToken();
            opsExecutor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8),
                Thread.ofPlatform().daemon().name("beebot-ops-", 0).factory());
            ThreadPoolExecutor admin = opsExecutor;
            OpsHandler ops = new OpsHandler(new StatusService(jobs, router, HEALTH), opsToken);
            server.createContext("/ops/", exchange -> dispatchOps(exchange, admin, ops));
            Exporter started = new Exporter(server, executor, opsExecutor, registry, gcMetrics,
                new MariaDbMetrics(registry), new CacheMetrics(registry));
            startDaemon(server);
            jobs.observe(jobMetrics, opsToken != null && !opsToken.isBlank());
            HEALTH.record(Component.EXPORTER, State.UP);
            exporter = started;
            return true;
        } catch (IOException | RuntimeException | LinkageError failure) {
            release(server, executor, opsExecutor, gcMetrics, registry);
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

    public static CacheMetrics cache() {
        Exporter current = exporter;
        return current == null ? null : current.cache();
    }

    public static ComponentHealth health() {
        return HEALTH;
    }

    public static synchronized void close() {
        Exporter current = exporter;
        exporter = null;
        if (current != null) {
            Registry.instance().observe(null, false);
            release(current.server(), current.executor(), current.opsExecutor(), current.gcMetrics(), current.registry());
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

    private static void release(HttpServer server, ThreadPoolExecutor executor, ThreadPoolExecutor opsExecutor, JvmGcMetrics gcMetrics,
            PrometheusMeterRegistry registry) {
        try {
            if (server != null)
                server.stop(0);
        } finally {
            if (executor != null)
                executor.shutdownNow();
            if (opsExecutor != null)
                opsExecutor.shutdownNow();
            try {
                if (gcMetrics != null)
                    gcMetrics.close();
            } finally {
                if (registry != null)
                    registry.close();
            }
        }
    }

    private static void dispatchOps(HttpExchange exchange, ThreadPoolExecutor executor, OpsHandler handler) {
        try {
            executor.execute(() -> {
                try {
                    handler.handle(exchange);
                } catch (IOException ignored) {
                    // The exchange was closed by the handler.
                }
            });
        } catch (RejectedExecutionException ignored) {
            exchange.close();
        }
    }

    private static void scrape(HttpExchange exchange, PrometheusMeterRegistry registry, JobMetrics jobs) throws IOException {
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
            byte[] body = jobs.scrape(() -> registry.scrape(type)).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", type);
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

}
