package com.safjnest.observability;

import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.util.Properties;

import com.safjnest.config.Settings;
import com.safjnest.database.nosql.MongoDB;
import com.safjnest.lol.service.ChampionService;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

final class RuntimeMetrics {

    private RuntimeMetrics() {}

    static void bind(MeterRegistry registry, Settings.Runtime settings) {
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
}
