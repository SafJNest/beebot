package com.safjnest.observability;

import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.util.Locale;
import java.util.Properties;

import com.safjnest.config.Settings;
import com.safjnest.database.nosql.MongoDB;
import com.safjnest.lol.service.ChampionService;
import com.safjnest.observability.health.ComponentHealth;
import com.safjnest.observability.health.ComponentHealth.Component;
import com.safjnest.observability.health.ComponentHealth.State;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

final class RuntimeMetrics {

    private RuntimeMetrics() {}

    static void bind(MeterRegistry registry, Settings.Runtime settings, ComponentHealth health) {
        bindDeployment(registry, settings);
        bindHealth(registry, health);
    }

    private static void bindDeployment(MeterRegistry registry, Settings.Runtime settings) {
        Properties git = new Properties();
        try (InputStream input = RuntimeMetrics.class.getResourceAsStream("/beebot-git.properties")) {
            if (input != null)
                git.load(input);
        } catch (IOException | IllegalArgumentException ignored) {
            git.clear();
        }

        String version = RuntimeMetrics.class.getPackage().getImplementationVersion();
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

    private static void bindHealth(MeterRegistry registry, ComponentHealth health) {
        for (Component component : Component.values()) {
            String name = component.name().toLowerCase(Locale.ROOT);
            for (State state : State.values()) {
                Gauge.builder("beebot.component.state", () -> health.snapshot(component).state() == state ? 1 : 0)
                    .tags("component", name, "state", state.name().toLowerCase(Locale.ROOT)).register(registry);
            }
            Gauge.builder("beebot.component.consecutive.failures", () -> health.snapshot(component).consecutiveFailures())
                .tag("component", name).register(registry);
            Gauge.builder("beebot.component.last.success.timestamp.seconds", () -> {
                ComponentHealth.Snapshot snapshot = health.snapshot(component);
                return snapshot.lastSuccessAt() == null ? Double.NaN : snapshot.lastSuccessAt().getEpochSecond();
            }).tag("component", name).register(registry);
            Gauge.builder("beebot.component.observed.timestamp.seconds", () -> {
                ComponentHealth.Snapshot snapshot = health.snapshot(component);
                return snapshot.observedAt() == null ? Double.NaN : snapshot.observedAt().getEpochSecond();
            }).tag("component", name).register(registry);
        }
    }
}
