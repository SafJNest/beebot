package com.safjnest.observability.metrics;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

import com.safjnest.database.redis.RedisKey;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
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
        ACQUIRE, CONNECTION, COMMAND, RELEASE, ENCODE, DECODE, SOURCE;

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
            Gauge.builder("beebot.redis.pool.active", pool, JedisPool::getNumActive).register(registry);
            Gauge.builder("beebot.redis.pool.idle", pool, JedisPool::getNumIdle).register(registry);
            Gauge.builder("beebot.redis.pool.waiting", pool, JedisPool::getNumWaiters).register(registry);
            Gauge.builder("beebot.redis.pool.capacity", pool, JedisPool::getMaxTotal).register(registry);
            poolBound = true;
        }
    }

    public void acquisition(long nanos, boolean acquired) {
        registry.timer("beebot.redis.pool.acquire", "outcome", acquired ? "acquired" : "error")
            .record(nanos, TimeUnit.NANOSECONDS);
    }

    public void command(Operation operation, RedisKey key, long nanos) {
        registry.timer("beebot.redis.command.duration", "operation", operation.label, "family", family(key))
            .record(nanos, TimeUnit.NANOSECONDS);
    }

    public void codec(Operation operation, Stage stage, long nanos) {
        registry.timer("beebot.redis.codec.duration", "operation", operation.label, "stage", stage.label)
            .record(nanos, TimeUnit.NANOSECONDS);
    }

    public void failure(Operation operation, Stage stage) {
        registry.counter("beebot.redis.failures", "operation", operation.label, "stage", stage.label).increment();
    }

    public void skipped(Operation operation) {
        registry.counter("beebot.redis.skipped", "operation", operation.label).increment();
    }

    public void lookup(RedisKey key, Lookup outcome) {
        lookup(key, outcome, 1);
    }

    public void lookup(RedisKey key, Lookup outcome, int count) {
        registry.counter("beebot.cache.lookups", "family", family(key), "outcome", outcome.label).increment(count);
    }

    public void bytes(Operation operation, RedisKey key, boolean write, long bytes) {
        if (bytes > 0) {
            registry.counter("beebot.redis.payload.bytes", "operation", operation.label, "family", family(key),
                "direction", write ? "write" : "read").increment(bytes);
        }
    }

    public void expiry(RedisKey key, String action, long seconds) {
        registry.summary("beebot.redis.ttl.seconds", "family", family(key), "action", action,
            "mode", seconds < 0 ? "persistent" : "expiring")
            .record(Math.max(0, seconds));
    }

    public void invalidated(RedisKey key, long count) {
        registry.counter("beebot.redis.invalidated.keys", "family", family(key)).increment(count);
    }

    private static String family(RedisKey key) {
        return key == null ? "other" : key.metricLabel();
    }
}
