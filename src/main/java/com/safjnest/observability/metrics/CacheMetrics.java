package com.safjnest.observability.metrics;

import java.util.Locale;

import com.safjnest.database.redis.RedisKey;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

public final class CacheMetrics {

    public enum Lookup {
        HIT, MISS, ERROR, UNAVAILABLE, INVALID, STALE, BYPASS, NEGATIVE_HIT;

        private final String label = name().toLowerCase(Locale.ROOT);
    }

    private final MeterRegistry registry;

    public CacheMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void lookup(RedisKey key, Lookup outcome) {
        lookup(key, outcome, 1);
    }

    public void lookup(RedisKey key, Lookup outcome, int count) {
        Counter.builder("beebot.cache.lookups").description("Final cache lookup outcomes per entry")
            .tags("family", family(key), "outcome", outcome.label).register(registry).increment(count);
    }

    public void mongoFallback(RedisKey key) {
        Counter.builder("beebot.cache.mongo.fallbacks").description("Cache fallback reads sent to MongoDB")
            .tag("family", family(key)).register(registry).increment();
    }

    private static String family(RedisKey key) {
        return key == null ? "other" : key.metricLabel();
    }
}
