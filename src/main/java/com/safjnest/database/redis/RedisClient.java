package com.safjnest.database.redis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.safjnest.observability.Observability;
import com.safjnest.observability.metrics.CacheMetrics;
import com.safjnest.observability.metrics.CacheMetrics.Lookup;
import com.safjnest.utils.JsonCodec;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;
import redis.clients.jedis.Pipeline;
import redis.clients.jedis.Response;
import redis.clients.jedis.Transaction;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.params.SetParams;

public class RedisClient {

    public record SortedSetEntry(byte[] member, double score) {}
    public record AuthValue<T>(boolean available, T value) {}

    public static final int SORTED_SET_BATCH_SIZE = 1_000;
    private static final int CONNECTION_TIMEOUT_MS = 500;
    private static final long RETRY_AFTER_FAILURE_MS = 30_000;

    private enum Access {
        NORMAL, CHECK_ONLY, RAW, OPTIONAL, STRICT, BUILD
    }

    private static volatile long disabledUntil;

    private static final class PoolHolder {
        private static final JedisPool POOL = createPool();
    }

    @FunctionalInterface
    private interface Decoder<T> {
        T read(String value) throws JsonProcessingException;
    }

    private static JedisPool createPool() {
        JedisPoolConfig config = new JedisPoolConfig();
        config.setMaxTotal(32);
        config.setMaxIdle(32);
        config.setMinIdle(8);
        config.setTestOnBorrow(false);
        config.setTestOnReturn(false);
        config.setTestWhileIdle(true);
        config.setMinEvictableIdleDuration(Duration.ofMinutes(1));
        config.setTimeBetweenEvictionRuns(Duration.ofSeconds(30));
        config.setNumTestsPerEvictionRun(-1);
        config.setBlockWhenExhausted(true);

        JedisPool pool = new JedisPool(config, endpoint(), CONNECTION_TIMEOUT_MS);

        List<Jedis> warmup = new ArrayList<>();
        try {
            for (int i = 0; i < 8; i++) warmup.add(pool.getResource());
        } catch (RuntimeException ignored) {
        } finally {
            for (Jedis jedis : warmup) {
                try { jedis.close(); }
                catch (RuntimeException ignored) {}
            }
        }
        return pool;
    }

    public static URI endpoint() {
        String configured = System.getenv("REDIS_URL");
        return URI.create(configured == null || configured.isBlank() ? "redis://localhost:6379" : configured);
    }

    public static Jedis openListenerConnection() {
        return new Jedis(endpoint(), CONNECTION_TIMEOUT_MS, 5_000);
    }

    public static boolean publish(String channel, String message) {
        return execute(false, jedis -> jedis.publish(channel, message) > 0);
    }

    public static void set(RedisKey key, String value, Object... args) {
        setCached(key, value, args);
    }

    public static <T> void set(RedisKey key, T value, Object... args) {
        if (key == null) return;
        String redisKey = key.of(args);
        set(redisKey, JsonCodec.toJson(value), key.ttlSeconds());
    }

    public static boolean claim(RedisKey key, String value, Object... args) {
        if (key == null) return false;
        return execute(false, jedis -> {
            int ttl = key.ttlSeconds();
            SetParams params = SetParams.setParams().nx();
            if (ttl > 0) params.ex(ttl);
            return "OK".equals(jedis.set(key.of(args), value, params));
        });
    }

    public static boolean setValue(String key, String value, int ttlSeconds) {
        return set(key, value, ttlSeconds);
    }

    public static boolean setCached(RedisKey key, String value, Object... args) {
        return key != null && set(key.of(args), value, key.ttlSeconds());
    }

    private static boolean set(String key, String value, int ttl) {
        if (key == null || value == null) return false;
        return execute(false, jedis -> {
            if (ttl > 0) jedis.setex(key, ttl, value);
            else jedis.set(key, value);
            return true;
        });
    }

    public static String get(String key) {
        return getRaw(null, key, Lookup.HIT);
    }

    public static String get(RedisKey family, Object... args) {
        return getRaw(family, family.of(args), Lookup.HIT);
    }

    public static boolean hasNegativeEntry(RedisKey family, Object... args) {
        return hasNegativeKey(family, family.of(args));
    }

    static boolean hasNegativeKey(RedisKey family, String key) {
        return getRaw(family, key, Lookup.NEGATIVE_HIT) != null;
    }

    public static String getForValidation(RedisKey family, Object... args) {
        return readRaw(family, family.of(args));
    }

    public static void recordLookup(RedisKey family, Lookup outcome) {
        observe(m -> m.lookup(family, outcome));
    }

    public static void recordMongoFallback(RedisKey family) {
        observe(m -> m.mongoFallback(family));
    }

    public static <T> T get(String key, Class<T> type) {
        return get(null, key, type);
    }

    public static <T> T get(String key, TypeReference<T> type) {
        return get(null, key, type);
    }

    public static <T> T get(RedisKey family, Class<T> type, Object... args) {
        return get(family, family.of(args), type);
    }

    public static <T> T get(RedisKey family, TypeReference<T> type, Object... args) {
        return get(family, family.of(args), type);
    }

    public static <T> T get(RedisKey family, String key, Class<T> type) {
        return read(family, key, value -> JsonCodec.readJson(value, type), true);
    }

    public static <T> T get(RedisKey family, String key, TypeReference<T> type) {
        return read(family, key, value -> JsonCodec.readJson(value, type), true);
    }

    public static <T> T getForValidation(RedisKey family, String key, Class<T> type) {
        return read(family, key, value -> JsonCodec.readJson(value, type), false);
    }

    private static <T> T read(RedisKey family, String key, Decoder<T> decoder, boolean recordHit) {
        String raw = readRaw(family, key);
        return raw == null ? null : decode(family, raw, decoder, recordHit);
    }

    private static String getRaw(RedisKey family, String key, Lookup present) {
        String raw = readRaw(family, key);
        if (raw != null)
            recordLookup(family, present);
        return raw;
    }

    private static String readRaw(RedisKey family, String key) {
        AuthValue<String> reply = execute(Access.NORMAL, null, family, 1,
            jedis -> new AuthValue<>(true, jedis.get(key)));
        if (reply == null) return null;
        if (reply.value() == null)
            recordLookup(family, Lookup.MISS);
        return reply.value();
    }

    public static <T> Map<String, T> get(List<String> keys, Class<T> type) {
        return get(null, keys, type);
    }

    public static <T> Map<String, T> get(RedisKey family, List<String> keys, Class<T> type) {
        return get(family, keys, type, true);
    }

    public static <T> Map<String, T> getForValidation(RedisKey family, List<String> keys, Class<T> type) {
        return get(family, keys, type, false);
    }

    private static <T> Map<String, T> get(RedisKey family, List<String> keys, Class<T> type, boolean recordHit) {
        Map<String, T> result = new HashMap<>();
        if (keys == null || keys.isEmpty()) return result;
        List<String> values = execute(Access.NORMAL, null, family, keys.size(),
            jedis -> jedis.mget(keys.toArray(new String[0])));
        if (values == null) return result;
        for (int i = 0; i < keys.size(); i++) {
            String value = values.get(i);
            if (value == null) {
                recordLookup(family, Lookup.MISS);
            } else {
                result.put(keys.get(i), decode(family, value, raw -> JsonCodec.readJson(raw, type), recordHit));
            }
        }
        return result;
    }

    private static <T> T decode(RedisKey family, String raw, Decoder<T> decoder,
            boolean recordHit) {
        T value;
        try {
            value = decoder.read(raw);
        } catch (JsonProcessingException | RuntimeException ignored) {
            recordLookup(family, Lookup.INVALID);
            return null;
        }
        if (value == null)
            recordLookup(family, Lookup.INVALID);
        else if (recordHit)
            recordLookup(family, Lookup.HIT);
        return value;
    }

    public static AuthValue<Object> authEval(String script, List<String> keys, List<String> arguments) {
        return execute(new AuthValue<>(false, null),
            jedis -> new AuthValue<>(true, jedis.eval(script, keys, arguments)));
    }

    public static AuthValue<String> authGet(String key) {
        AuthValue<String> unavailable = new AuthValue<>(false, null);
        if (key == null) return unavailable;
        return execute(unavailable,
            jedis -> new AuthValue<>(true, jedis.get(key)));
    }

    public static boolean authSet(String key, String value, int ttlSeconds) {
        return ttlSeconds > 0 && set(key, value, ttlSeconds);
    }

    public static boolean authDelete(String key) {
        return key != null && delete(key);
    }

    public static boolean delete(String key) {
        return execute(false, jedis -> {
            jedis.del(key);
            return true;
        });
    }

    public static void delete(List<String> keys) {
        if (keys == null || keys.isEmpty()) return;
        execute(null, jedis -> jedis.unlink(keys.toArray(new String[0])));
    }

    public static boolean exists(String key) {
        return execute(Access.RAW, false, jedis -> jedis.exists(key));
    }

    public static long rpush(RedisKey key, String element, Object... args) {
        if (key == null || element == null) return 0;
        return execute(0L, jedis -> {
            String redisKey = key.of(args);
            long count = jedis.rpush(redisKey, element);
            applyTtl(jedis, redisKey, key.ttlSeconds());
            return count;
        });
    }

    public static long sadd(RedisKey key, String element, Object... args) {
        if (key == null || element == null) return 0;
        return execute(Access.CHECK_ONLY, 0L, jedis -> {
            String redisKey = key.of(args);
            long count = jedis.sadd(redisKey, element);
            applyTtl(jedis, redisKey, key.ttlSeconds());
            return count;
        });
    }

    public static Set<String> members(String key) {
        return execute(Access.RAW, Set.of(), jedis -> {
            Set<String> members = jedis.smembers(key);
            return members != null && !members.isEmpty() ? Set.copyOf(members) : Set.of();
        });
    }

    public static long countMembers(String key) {
        return execute(Access.OPTIONAL, 0L, jedis -> jedis.scard(key));
    }

    public static long removeMember(String key, String element) {
        return execute(Access.OPTIONAL, 0L, jedis -> jedis.srem(key, element));
    }

    public static List<String> lrangeAll(String key) {
        return execute(Access.RAW, null, jedis -> copyList(jedis.lrange(key, 0, -1)));
    }

    public static List<String> popList(String key) {
        return execute(Access.RAW, null, jedis -> {
            Transaction tx = jedis.multi();
            Response<List<String>> range = tx.lrange(key, 0, -1);
            tx.del(key);
            tx.exec();
            return copyList(range.get());
        });
    }

    public static Set<String> smembers(String key) {
        return execute(Access.RAW, Set.of(), jedis -> {
            Transaction tx = jedis.multi();
            Response<Set<String>> members = tx.smembers(key);
            tx.del(key);
            tx.exec();
            Set<String> set = members.get();
            return set != null && !set.isEmpty() ? set : Set.of();
        });
    }

    private static List<String> copyList(List<String> values) {
        return values == null ? new ArrayList<>() : new ArrayList<>(values);
    }

    public static Long getLong(String key) {
        String value = get(key);
        if (value == null || value.isBlank()) return null;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static long ttl(String key) {
        if (key == null) return -2;
        return execute(-2L, jedis -> jedis.ttl(key));
    }

    public static void expire(RedisKey key, Object... args) {
        if (key != null)
            expire(key.of(args), key.ttlSeconds());
    }

    public static void expire(String key, int seconds) {
        if (key == null) return;
        execute(null, jedis -> {
            applyTtl(jedis, key, seconds);
            return null;
        });
    }

    public static void addPersistentMember(String key, String member) {
        if (key == null || member == null) return;
        execute(null, jedis -> {
            jedis.sadd(key, member);
            applyTtl(jedis, key, 0);
            return null;
        });
    }

    public static void setPersistent(String key, long value) {
        set(key, Long.toString(value), 0);
    }

    public static boolean sortedSetExists(String key) {
        return key != null && execute(false, jedis -> jedis.exists(key));
    }

    public static Set<String> existingSortedSets(List<String> keys) {
        Set<String> result = new HashSet<>();
        if (keys == null || keys.isEmpty()) return result;
        return execute(result, jedis -> {
            Pipeline pipeline = jedis.pipelined();
            List<Response<Boolean>> responses = new ArrayList<>(keys.size());
            for (String key : keys) responses.add(pipeline.exists(key));
            pipeline.sync();
            for (int index = 0; index < keys.size(); index++) {
                if (Boolean.TRUE.equals(responses.get(index).get()))
                    result.add(keys.get(index));
            }
            return result;
        });
    }

    public static void addSortedSet(String key, List<SortedSetEntry> entries) {
        if (key == null || entries == null || entries.isEmpty()) return;
        requireRedis();
        execute(Access.STRICT, null, jedis -> {
            writeSortedSet(jedis, key, entries, 0);
            return null;
        });
    }

    public static void removeSortedSetMember(String key, byte[] member) {
        if (key == null || member == null || !available()) return;
        execute(Access.STRICT, null, jedis -> {
            jedis.eval("if redis.call('TYPE',KEYS[1]).ok=='zset' then return redis.call('ZREM',KEYS[1],ARGV[1]) end; return 0".getBytes(StandardCharsets.UTF_8),
                List.of(key.getBytes(StandardCharsets.UTF_8)), List.of(member));
            return null;
        });
    }

    public static boolean buildSortedSet(RedisKey temporaryRedisKey, Object[] temporaryValues,
            RedisKey redisKey, Object[] values, Consumer<Consumer<SortedSetEntry>> source) {
        String key = redisKey.of(values);
        if (!available()) return false;
        if (sortedSetExists(key)) return true;
        String temporary = temporaryRedisKey.of(temporaryValues);
        List<SortedSetEntry> batch = new ArrayList<>(SORTED_SET_BATCH_SIZE);
        try {
            return execute(Access.BUILD, false, jedis -> {
                source.accept(entry -> {
                    batch.add(entry);
                    if (batch.size() < SORTED_SET_BATCH_SIZE) return;
                    writeSortedSet(jedis, temporary, batch, temporaryRedisKey.ttlSeconds());
                    batch.clear();
                });
                if (!batch.isEmpty())
                    writeSortedSet(jedis, temporary, batch, temporaryRedisKey.ttlSeconds());
                jedis.eval("if redis.call('EXISTS',KEYS[2])==1 then return 1 end; "
                    + "if redis.call('EXISTS',KEYS[1])==0 then redis.call('SET',KEYS[2],'','EX',60); return 1 end; "
                    + "redis.call('RENAME',KEYS[1],KEYS[2]); if tonumber(ARGV[1])>0 then redis.call('EXPIRE',KEYS[2],ARGV[1]) else redis.call('PERSIST',KEYS[2]) end; return 1",
                    List.of(temporary, key), List.of(Integer.toString(redisKey.ttlSeconds())));
                return true;
            });
        } finally {
            delete(temporary);
        }
    }

    private static void writeSortedSet(Jedis jedis, String key, List<SortedSetEntry> entries, int ttl) {
        List<byte[]> args = new ArrayList<>(entries.size() * 2 + 1);
        args.add(Integer.toString(ttl).getBytes(StandardCharsets.UTF_8));
        for (SortedSetEntry entry : entries) {
            args.add(Double.toString(entry.score()).getBytes(StandardCharsets.UTF_8));
            args.add(entry.member());
        }
        jedis.eval(("if redis.call('TYPE',KEYS[1]).ok=='string' then redis.call('UNLINK',KEYS[1]) end; "
            + "redis.call('ZADD',KEYS[1],unpack(ARGV,2)); if tonumber(ARGV[1])>0 then redis.call('EXPIRE',KEYS[1],ARGV[1]) end; return 1").getBytes(StandardCharsets.UTF_8),
            List.of(key.getBytes(StandardCharsets.UTF_8)), args);
    }

    public static List<Long> reverseRanks(List<String> keys, List<byte[]> members) {
        List<Long> result = new ArrayList<>();
        if (keys == null || members == null || keys.size() != members.size()) return result;
        return execute(result, jedis -> {
            Pipeline pipeline = jedis.pipelined();
            List<Response<Object>> responses = new ArrayList<>(keys.size());
            for (int index = 0; index < keys.size(); index++)
                responses.add(pipeline.eval("if redis.call('TYPE',KEYS[1]).ok~='zset' then return false end; return redis.call('ZREVRANK',KEYS[1],ARGV[1])".getBytes(StandardCharsets.UTF_8),
                    List.of(keys.get(index).getBytes(StandardCharsets.UTF_8)), List.of(members.get(index))));
            pipeline.sync();
            for (Response<Object> response : responses)
                result.add(response.get() instanceof Number value ? value.longValue() : null);
            return result;
        });
    }

    public static List<byte[]> reverseRange(String key, long start, long stop) {
        if (key == null || start < 0 || stop < start) return List.of();
        return execute(List.of(), jedis -> {
            if (!"zset".equals(jedis.type(key))) return List.of();
            return new ArrayList<>(jedis.zrevrange(key.getBytes(StandardCharsets.UTF_8), start, stop));
        });
    }

    public static long sortedSetCardinality(String key) {
        if (key == null) return 0;
        return execute(0L, jedis -> ((Number) jedis.eval(
            "if redis.call('TYPE',KEYS[1]).ok=='zset' then return redis.call('ZCARD',KEYS[1]) end; return 0",
            List.of(key), List.of())).longValue());
    }

    public static Long memoryUsage(String key) {
        if (key == null) return null;
        return execute(null, jedis -> jedis.memoryUsage(key));
    }

    public static Map<String, Long> getHashLongs(String key) {
        Map<String, Long> result = new HashMap<>();
        if (key == null) return result;
        return execute(result, jedis -> {
            for (Map.Entry<String, String> entry : jedis.hgetAll(key).entrySet()) {
                try { result.put(entry.getKey(), Long.parseLong(entry.getValue())); }
                catch (NumberFormatException ignored) {}
            }
            return result;
        });
    }

    public static void replaceHash(String key, Map<String, Long> values) {
        requireRedis();
        List<String> args = new ArrayList<>();
        for (Map.Entry<String, Long> value : values.entrySet()) {
            args.add(value.getKey());
            args.add(value.getValue().toString());
        }
        execute(Access.STRICT, null, jedis -> {
            jedis.eval("redis.call('DEL',KEYS[1]); if #ARGV>0 then redis.call('HSET',KEYS[1],unpack(ARGV)) end; return 1", List.of(key), args);
            return null;
        });
    }

    public static void setHashLong(String key, String field, long value) {
        if (key == null || field == null) return;
        execute(null, jedis -> {
            jedis.hset(key, field, Long.toString(value));
            applyTtl(jedis, key, 0);
            return null;
        });
    }

    public static void removeHashField(String key, String field) {
        if (key == null || field == null) return;
        execute(null, jedis -> jedis.hdel(key, field));
    }

    public static void close() {
        PoolHolder.POOL.close();
    }

    public static boolean available() {
        return System.currentTimeMillis() >= disabledUntil;
    }

    private static void requireRedis() {
        if (!available()) throw new IllegalStateException("Redis is unavailable");
    }

    private static <T> T execute(T fallback, Function<Jedis, T> command) {
        return execute(Access.NORMAL, fallback, command);
    }

    private static <T> T execute(Access access, T fallback, Function<Jedis, T> command) {
        return execute(access, fallback, null, 0, command);
    }

    private static <T> T execute(Access access, T fallback, RedisKey family,
            int lookups, Function<Jedis, T> command) {
        if ((access == Access.NORMAL || access == Access.CHECK_ONLY) && !available()) {
            if (lookups > 0)
                observe(m -> m.lookup(family, Lookup.UNAVAILABLE, lookups));
            return fallback;
        }
        boolean acquired = false;
        try (Jedis jedis = PoolHolder.POOL.getResource()) {
            acquired = true;
            T result = command.apply(jedis);
            if (access == Access.NORMAL || access == Access.CHECK_ONLY || access == Access.STRICT)
                disabledUntil = 0;
            return result;
        } catch (RuntimeException failure) {
            if (access == Access.NORMAL || access == Access.STRICT || access == Access.BUILD)
                disabledUntil = System.currentTimeMillis() + RETRY_AFTER_FAILURE_MS;
            if (lookups > 0) {
                Lookup outcome = !acquired || isConnectionFailure(failure) ? Lookup.UNAVAILABLE : Lookup.ERROR;
                observe(m -> m.lookup(family, outcome, lookups));
            }
            if (access == Access.STRICT || access == Access.BUILD || access == Access.RAW)
                throw failure;
            return fallback;
        }
    }

    private static boolean isConnectionFailure(Throwable failure) {
        for (int depth = 0; failure != null && depth < 8; depth++, failure = failure.getCause()) {
            if (failure instanceof JedisConnectionException) return true;
        }
        return false;
    }

    private static void applyTtl(Jedis jedis, String key, int ttlSeconds) {
        if (ttlSeconds > 0) jedis.expire(key, ttlSeconds);
        else jedis.persist(key);
    }

    private static void observe(Consumer<CacheMetrics> observer) {
        CacheMetrics metrics = Observability.cache();
        if (metrics != null) {
            try {
                observer.accept(metrics);
            } catch (RuntimeException | LinkageError ignored) {
                // Metrics are best effort and must never alter Redis availability.
            }
        }
    }
}
