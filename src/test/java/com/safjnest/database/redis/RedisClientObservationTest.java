package com.safjnest.database.redis;

import static org.junit.Assert.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Set;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.Assume;
import org.junit.Test;

import com.fasterxml.jackson.core.type.TypeReference;
import com.safjnest.observability.metrics.CacheMetrics;
import com.safjnest.observability.metrics.CacheMetrics.Lookup;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.exceptions.JedisException;

public class RedisClientObservationTest {

    private static final RedisKey FAMILY = RedisKey.SUMMONER_STATISTICS;
    private static final String FAMILY_LABEL = "summoner_statistics";
    private static final String BAD = "example-sensitive-corrupt";
    private static final String GOOD = "example-sensitive-valid";

    @Test
    public void corruptJsonDoesNotTripCooldownOrLookLikeMiss() {
        try (Fixture fixture = new Fixture()) {
            fixture.redis.values.put(BAD, "{");
            fixture.redis.values.put(GOOD, "[1]");
            fixture.run(() -> {
                assertNull(RedisClient.get(FAMILY, BAD, new TypeReference<List<Integer>>() {}));
                assertTrue(RedisClient.available());
                assertEquals(List.of(1), RedisClient.get(FAMILY, GOOD, new TypeReference<List<Integer>>() {}));
                assertNull(RedisClient.get(FAMILY, "absent", Long.class));
            });
            assertEquals(1, count(fixture.registry, FAMILY_LABEL, "invalid"), 0);
            assertEquals(1, count(fixture.registry, FAMILY_LABEL, "hit"), 0);
            assertEquals(1, count(fixture.registry, FAMILY_LABEL, "miss"), 0);
            assertEquals(1, failure(fixture.registry, "get", "decode"), 0);
            assertFalse(fixture.registry.scrape().contains("example-sensitive"));
            assertEquals(3, fixture.borrows);
        }
    }

    @Test
    public void mgetPreservesTheOldMapIncludingInvalidValuesAndFollowingHits() {
        try (Fixture fixture = new Fixture()) {
            fixture.redis.values.put(BAD, "{");
            fixture.redis.values.put(GOOD, "12");
            fixture.redis.values.put("null", "null");
            fixture.run(() -> {
                Map<String, Long> result = RedisClient.get(FAMILY, List.of(BAD, "missing", GOOD, "null"), Long.class);
                assertEquals(3, result.size());
                assertTrue(result.containsKey(BAD));
                assertNull(result.get(BAD));
                assertTrue(result.containsKey("null"));
                assertFalse(result.containsKey("missing"));
                assertEquals(Long.valueOf(12), result.get(GOOD));
                assertTrue(RedisClient.available());
            });
            assertEquals(2, count(fixture.registry, FAMILY_LABEL, "invalid"), 0);
            assertEquals(1, count(fixture.registry, FAMILY_LABEL, "miss"), 0);
            assertEquals(1, count(fixture.registry, FAMILY_LABEL, "hit"), 0);
            assertEquals(1, failure(fixture.registry, "mget", "decode"), 0);
            assertEquals(1, fixture.registry.get("beebot.redis.command.duration")
                .tags("operation", "mget", "family", FAMILY_LABEL).timer().count());
            assertEquals(7, fixture.registry.get("beebot.redis.payload.bytes")
                .tags("operation", "mget", "family", FAMILY_LABEL, "direction", "read").counter().count(), 0);
        }
    }

    @Test
    public void reportsFinalStaleAndNegativeDecisionsWithoutCountingHitsTwice() {
        try (Fixture fixture = new Fixture()) {
            fixture.redis.values.put(GOOD, "12");
            fixture.redis.values.put("negative", "1");
            fixture.run(() -> {
                assertNull(RedisClient.getValidated(FAMILY, GOOD, Long.class, ignored -> Lookup.STALE));
                assertTrue(RedisClient.hasNegativeKey(RedisKey.R4J_SUMMONER_NOT_FOUND, "negative"));
                RedisClient.cacheBypass(FAMILY);
                assertEquals(2, fixture.borrows);
            });
            assertEquals(1, count(fixture.registry, FAMILY_LABEL, "stale"), 0);
            assertEquals(1, count(fixture.registry, FAMILY_LABEL, "bypass"), 0);
            assertEquals(0, count(fixture.registry, FAMILY_LABEL, "hit"), 0);
            assertEquals(1, count(fixture.registry, "r4j_summoner_not_found", "negative_hit"), 0);
        }
    }

    @Test
    public void separatesAcquisitionConnectionAndCommandFailures() {
        try (Fixture fixture = new Fixture()) {
            fixture.checkoutFailure = new JedisException("pool exhausted");
            fixture.run(() -> {
                assertNull(RedisClient.get(FAMILY, GOOD, Long.class));
                assertFalse(RedisClient.available());
                assertNull(RedisClient.get(FAMILY, GOOD, Long.class));
                assertTrue(RedisClient.get(FAMILY, List.of(GOOD, BAD), Long.class).isEmpty());
                assertEquals(1, fixture.borrows);
            });
            assertEquals(1, failure(fixture.registry, "get", "acquire"), 0);
            assertEquals(4, count(fixture.registry, FAMILY_LABEL, "unavailable"), 0);
            assertEquals(0, count(fixture.registry, FAMILY_LABEL, "miss"), 0);

            fixture.checkoutFailure = new JedisException("factory", new JedisConnectionException("connection failed"));
            fixture.run(() -> assertNull(RedisClient.get(FAMILY, GOOD, Long.class)));
            assertEquals(1, failure(fixture.registry, "get", "connection"), 0);

            fixture.checkoutFailure = null;
            fixture.redis.getFailure = new JedisDataException("WRONGTYPE");
            fixture.run(() -> assertNull(RedisClient.get(FAMILY, GOOD, Long.class)));
            assertEquals(1, failure(fixture.registry, "get", "command"), 0);
            assertEquals(1, count(fixture.registry, FAMILY_LABEL, "error"), 0);
        }
    }

    @Test
    public void reportsAppliedTtlAndPreservesLegacyDefaultsAndOverrides() {
        try (Fixture fixture = new Fixture()) {
            assertEquals(60, RedisKey.CHAMPION_TIER_LIST.ttlSeconds());
            assertEquals(10, RedisKey.CONTEXTUAL_LEADERBOARD_BUILD.ttlSeconds() / 60);
            assertEquals(0, RedisKey.DDRAGON_VERSIONS.ttlSeconds());
            fixture.run(() -> {
                assertTrue(RedisClient.setValue("normal", "é🧪", RedisKey.CHAMPION_TIER_LIST.ttlSeconds()));
                assertTrue(RedisClient.setValue("override", "1", 125));
                assertTrue(RedisClient.setValue("persistent", "2", 0));
                assertEquals(Map.of("normal", 60L, "override", 125L), fixture.redis.expiries);
            });
            assertEquals(185, fixture.registry.get("beebot.redis.ttl.seconds")
                .tags("family", "other", "action", "set", "mode", "expiring").summary().totalAmount(), 0);
            assertEquals(1, fixture.registry.get("beebot.redis.ttl.seconds")
                .tags("family", "other", "action", "set", "mode", "persistent").summary().count());
            assertEquals(8, fixture.registry.get("beebot.redis.payload.bytes")
                .tags("operation", "set", "direction", "write", "family", "other").counter().count(), 0);
        }
    }

    @Test
    public void verifiesWireBehaviorAgainstAnIsolatedRedis() throws Exception {
        Integer port = Integer.getInteger("beebot.redis.testPort");
        Assume.assumeTrue("Requires an isolated Redis test port", port != null && port != 6379);
        String prefix = "beebot-observation-test:" + UUID.randomUUID() + ":";
        String payload = prefix + "payload";
        String sorted = prefix + "sorted";
        RedisKey segment = RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT;
        byte[] member = "é".getBytes(StandardCharsets.UTF_8);
        JedisPoolConfig config = new JedisPoolConfig();
        config.setMaxTotal(2);
        config.setTestWhileIdle(false);
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try (JedisPool pool = new JedisPool(config, "127.0.0.1", port, 500)) {
            RedisClient.withPool(pool, new CacheMetrics(registry), () -> {
                assertTrue(RedisClient.setValue(payload, "\"é🧪\"", 60));
                assertEquals("é🧪", RedisClient.get(FAMILY, payload, String.class));
                assertTrue(RedisClient.ttl(FAMILY, payload) > 0);
                assertEquals(Map.of(payload, "é🧪"), RedisClient.get(FAMILY, List.of(payload, prefix + "absent"), String.class));

                RedisClient.addSortedSet(segment, sorted, List.of(new RedisClient.SortedSetEntry(member, 42)));
                assertEquals(Set.of(sorted), RedisClient.existingSortedSets(segment, List.of(sorted, prefix + "absent")));
                assertEquals(List.of(0L), RedisClient.reverseRanks(segment, List.of(sorted), List.of(member)));
                assertArrayEquals(member, RedisClient.reverseRange(segment, sorted, 0, 0).getFirst());
                RedisClient.expire(segment, sorted, 45);
                assertTrue(RedisClient.ttl(segment, sorted) > 0);
                RedisClient.expire(segment, sorted, 0);
                assertEquals(-1, RedisClient.ttl(segment, sorted));
                RedisClient.delete(FAMILY, List.of(payload));
                assertNull(RedisClient.get(FAMILY, payload, String.class));
            });
            assertEquals(1, registry.get("beebot.redis.invalidated.keys").tag("family", FAMILY_LABEL).counter().count(), 0);
            assertEquals(2, registry.get("beebot.redis.pool.capacity").gauge().value(), 0);
            try (Jedis borrowed = pool.getResource()) {
                assertEquals("PONG", borrowed.ping());
                assertEquals(1, registry.get("beebot.redis.pool.active").gauge().value(), 0);
                assertEquals(0, registry.get("beebot.redis.pool.waiting").gauge().value(), 0);
            }
            String scrape = registry.scrape();
            assertFalse(scrape.contains(prefix));
            String path = System.getProperty("beebot.redis.fixture");
            if (path != null) Files.writeString(Path.of(path), scrape);
        } finally {
            registry.close();
        }
    }

    private static double count(PrometheusMeterRegistry registry, String family, String outcome) {
        io.micrometer.core.instrument.Counter counter = registry.find("beebot.cache.lookups").tags("family", family, "outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    private static double failure(PrometheusMeterRegistry registry, String operation, String stage) {
        return registry.get("beebot.redis.failures").tags("operation", operation, "stage", stage).counter().count();
    }

    private static final class Fixture implements AutoCloseable {
        private final MemoryRedis redis = new MemoryRedis();
        private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        private final CacheMetrics metrics = new CacheMetrics(registry);
        private RuntimeException checkoutFailure;
        private int borrows;
        private final JedisPool pool = new JedisPool() {
            @Override
            public Jedis getResource() {
                borrows++;
                if (checkoutFailure != null) throw checkoutFailure;
                return redis;
            }
        };

        private void run(Runnable task) {
            RedisClient.withPool(pool, metrics, task);
        }

        @Override
        public void close() {
            pool.close();
            registry.close();
        }
    }

    private static final class MemoryRedis extends Jedis {
        private final Map<String, String> values = new HashMap<>();
        private final Map<String, Long> expiries = new HashMap<>();
        private JedisDataException getFailure;

        @Override
        public String get(String key) {
            if (getFailure != null) throw getFailure;
            return values.get(key);
        }

        @Override
        public List<String> mget(String... keys) {
            List<String> result = new ArrayList<>();
            for (String key : keys) result.add(values.get(key));
            return result;
        }

        @Override
        public String set(String key, String value) {
            values.put(key, value);
            expiries.remove(key);
            return "OK";
        }

        @Override
        public String setex(String key, long seconds, String value) {
            values.put(key, value);
            expiries.put(key, seconds);
            return "OK";
        }

        @Override
        public void close() {}
    }
}
