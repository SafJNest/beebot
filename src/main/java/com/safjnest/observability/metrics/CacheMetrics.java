package com.safjnest.observability.metrics;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

import com.safjnest.database.redis.RedisKey;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import redis.clients.jedis.JedisPool;

public final class CacheMetrics {

    public enum Operation {
        GET, MGET, SET, DELETE, TTL, EXPIRE, EXISTS, LIST, SET_MEMBERS, HASH,
        PIPELINE, SORTED_SET, TRANSACTION, AUTH, SERVER;

        private final String label = name().toLowerCase(Locale.ROOT);
    }

    public enum Lookup {
        HIT, MISS, ERROR, UNAVAILABLE, INVALID, STALE, BYPASS, NEGATIVE_HIT;

        private final String label = name().toLowerCase(Locale.ROOT);
    }

    public enum Stage {
        ACQUIRE, CONNECTION, COMMAND, RELEASE, DECODE;

        private final String label = name().toLowerCase(Locale.ROOT);
    }

    private final MeterRegistry registry;
    private volatile boolean poolBound;

    public CacheMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void bindPool(JedisPool pool) {
        if (poolBound)
            return;
        synchronized (this) {
            if (poolBound)
                return;
            Gauge.builder("beebot.redis.pool.active", pool, JedisPool::getNumActive)
                .description("Borrowed Redis connections").register(registry);
            Gauge.builder("beebot.redis.pool.idle", pool, JedisPool::getNumIdle)
                .description("Idle Redis connections").register(registry);
            Gauge.builder("beebot.redis.pool.waiting", pool, JedisPool::getNumWaiters)
                .description("Callers waiting for a Redis connection").register(registry);
            Gauge.builder("beebot.redis.pool.capacity", pool, JedisPool::getMaxTotal)
                .description("Configured maximum Redis pool connections").register(registry);
            poolBound = true;
        }
    }

    public void acquisition(long nanos, boolean acquired) {
        Timer.builder("beebot.redis.pool.acquire").description("Redis pool checkout duration")
            .tag("outcome", acquired ? "acquired" : "error").register(registry)
            .record(nanos, TimeUnit.NANOSECONDS);
    }

    public void command(Operation operation, RedisKey key, long nanos) {
        Timer.builder("beebot.redis.command.duration").description("Redis command or pipeline duration")
            .tags("operation", operation.label, "family", family(key)).register(registry)
            .record(nanos, TimeUnit.NANOSECONDS);
    }

    public void failure(Operation operation, Stage stage) {
        Counter.builder("beebot.redis.failures").description("Failures observed at Redis client stages")
            .tags("operation", operation.label, "stage", stage.label).register(registry).increment();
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

    public void invalidated(RedisKey key, long count) {
        Counter.builder("beebot.redis.invalidated.keys").description("Keys removed by instrumented Redis invalidations")
            .tag("family", family(key)).register(registry).increment(count);
    }

    private static String family(RedisKey key) {
        return key == null ? "other" : key.metricLabel();
    }
}
