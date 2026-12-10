package com.safjnest.database.redis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.safjnest.observability.Observability;
import com.safjnest.observability.metrics.CacheMetrics;
import com.safjnest.observability.metrics.CacheMetrics.Lookup;
import com.safjnest.observability.metrics.CacheMetrics.Operation;
import com.safjnest.observability.metrics.CacheMetrics.Stage;
import com.safjnest.utils.JsonCodec;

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
import redis.clients.jedis.exceptions.JedisException;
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

    private static final class Connection {
        private final JedisPool pool;
        private volatile long disabledUntil;

        private Connection(JedisPool pool) {
            this.pool = pool;
        }

        private boolean available() {
            return System.currentTimeMillis() >= disabledUntil;
        }
    }

    private static final class DefaultConnection {
        private static final Connection INSTANCE = new Connection(createPool());
    }

    private record Fixture(Connection connection, CacheMetrics metrics) {}

    @FunctionalInterface
    private interface Decoder<T> {
        T read(String value) throws JsonProcessingException;
    }

    private static final ScopedValue<Fixture> TEST_CONNECTION = ScopedValue.newInstance();

    static void withPool(JedisPool pool, CacheMetrics metrics, Runnable test) {
        ScopedValue.where(TEST_CONNECTION, new Fixture(new Connection(pool), metrics)).run(test);
    }

    private static Connection connection() {
        return TEST_CONNECTION.isBound() ? TEST_CONNECTION.get().connection() : DefaultConnection.INSTANCE;
    }

    private static CacheMetrics metrics() {
        return TEST_CONNECTION.isBound() ? TEST_CONNECTION.get().metrics() : Observability.cache();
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

        JedisPool pool = new JedisPool(config, "localhost", 6379, CONNECTION_TIMEOUT_MS);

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

    public static void set(RedisKey key, String value, Object... args) {
        setCached(key, value, args);
    }

    public static <T> void set(RedisKey key, T value, Object... args) {
        if (key == null) return;
        String redisKey = key.of(args);
        set(key, redisKey, JsonCodec.toJson(value), key.ttlSeconds(), Operation.SET);
    }

    public static boolean claim(RedisKey key, String value, Object... args) {
        if (key == null) return false;
        return execute(Operation.SET, key, Access.NORMAL, false, jedis -> {
            int ttl = key.ttlSeconds();
            SetParams params = SetParams.setParams().nx();
            if (ttl > 0) params.ex(ttl);
            return "OK".equals(jedis.set(key.of(args), value, params));
        });
    }

    public static boolean setValue(String key, String value, int ttlSeconds) {
        return set(null, key, value, ttlSeconds, Operation.SET);
    }

    public static boolean setCached(RedisKey key, String value, Object... args) {
        return key != null && set(key, key.of(args), value, key.ttlSeconds(), Operation.SET);
    }

    private static boolean set(RedisKey family, String key, String value, int ttl, Operation operation) {
        if (key == null || value == null) return false;
        return execute(operation, family, false, jedis -> {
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
        observe(metrics(), m -> m.lookup(family, outcome));
    }

    public static void recordMongoFallback(RedisKey family) {
        observe(metrics(), m -> m.mongoFallback(family));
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
        return raw == null ? null : decode(Operation.GET, family, raw, decoder, recordHit);
    }

    private static String getRaw(RedisKey family, String key, Lookup present) {
        String raw = readRaw(family, key);
        if (raw != null)
            recordLookup(family, present);
        return raw;
    }

    private static String readRaw(RedisKey family, String key) {
        AuthValue<String> reply = execute(Operation.GET, family, Access.NORMAL, null,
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
        List<String> values = execute(Operation.MGET, family, Access.NORMAL, null, keys.size(),
            jedis -> jedis.mget(keys.toArray(new String[0])));
        if (values == null) return result;
        for (int i = 0; i < keys.size(); i++) {
            String value = values.get(i);
            if (value == null) {
                recordLookup(family, Lookup.MISS);
            } else {
                result.put(keys.get(i), decode(Operation.MGET, family, value, raw -> JsonCodec.readJson(raw, type), recordHit));
            }
        }
        return result;
    }

    private static <T> T decode(Operation operation, RedisKey family, String raw, Decoder<T> decoder,
            boolean recordHit) {
        T value;
        try {
            value = decoder.read(raw);
        } catch (JsonProcessingException | RuntimeException ignored) {
            observe(metrics(), m -> m.failure(operation, Stage.DECODE));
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
        return execute(Operation.AUTH, null, Access.NORMAL, new AuthValue<>(false, null),
            jedis -> new AuthValue<>(true, jedis.eval(script, keys, arguments)));
    }

    public static AuthValue<String> authGet(String key) {
        AuthValue<String> unavailable = new AuthValue<>(false, null);
        if (key == null) return unavailable;
        return execute(Operation.AUTH, null, Access.NORMAL, unavailable,
            jedis -> new AuthValue<>(true, jedis.get(key)));
    }

    public static boolean authSet(String key, String value, int ttlSeconds) {
        return ttlSeconds > 0 && set(null, key, value, ttlSeconds, Operation.AUTH);
    }

    public static boolean authDelete(String key) {
        return key != null && delete(null, key, Operation.AUTH);
    }

    public static boolean delete(String key) {
        return delete(null, key, Operation.DELETE);
    }

    public static boolean delete(RedisKey family, Object... args) {
        return family != null && delete(family, family.of(args), Operation.DELETE);
    }

    private static boolean delete(RedisKey family, String key, Operation operation) {
        return execute(operation, family, Access.NORMAL, false, jedis -> {
            long removed = jedis.del(key);
            observe(metrics(), m -> m.invalidated(family, removed));
            return true;
        });
    }

    public static void delete(List<String> keys) {
        delete(null, keys);
    }

    public static void delete(RedisKey family, List<String> keys) {
        if (keys == null || keys.isEmpty()) return;
        execute(Operation.DELETE, family, null, jedis -> {
            long removed = jedis.unlink(keys.toArray(new String[0]));
            observe(metrics(), m -> m.invalidated(family, removed));
            return null;
        });
    }

    public static boolean exists(String key) {
        return execute(Operation.EXISTS, null, Access.RAW, false, jedis -> jedis.exists(key));
    }

    public static long rpush(RedisKey key, String element, Object... args) {
        if (key == null || element == null) return 0;
        return execute(Operation.LIST, key, 0L, jedis -> {
            String redisKey = key.of(args);
            long count = jedis.rpush(redisKey, element);
            applyTtl(jedis, redisKey, key.ttlSeconds());
            return count;
        });
    }

    public static long sadd(RedisKey key, String element, Object... args) {
        if (key == null || element == null) return 0;
        return execute(Operation.SET_MEMBERS, key, Access.CHECK_ONLY, 0L, jedis -> {
            String redisKey = key.of(args);
            long count = jedis.sadd(redisKey, element);
            applyTtl(jedis, redisKey, key.ttlSeconds());
            return count;
        });
    }

    public static Set<String> members(String key) {
        return execute(Operation.SET_MEMBERS, null, Access.RAW, Set.of(), jedis -> {
            Set<String> members = jedis.smembers(key);
            return members != null && !members.isEmpty() ? Set.copyOf(members) : Set.of();
        });
    }

    public static long countMembers(String key) {
        return execute(Operation.SET_MEMBERS, null, Access.OPTIONAL, 0L, jedis -> jedis.scard(key));
    }

    public static long removeMember(String key, String element) {
        return execute(Operation.SET_MEMBERS, null, Access.OPTIONAL, 0L, jedis -> jedis.srem(key, element));
    }

    public static List<String> lrangeAll(String key) {
        return execute(Operation.LIST, null, Access.RAW, null, jedis -> copyList(jedis.lrange(key, 0, -1)));
    }

    public static List<String> popList(String key) {
        return execute(Operation.TRANSACTION, null, Access.RAW, null, jedis -> {
            Transaction tx = jedis.multi();
            Response<List<String>> range = tx.lrange(key, 0, -1);
            tx.del(key);
            tx.exec();
            return copyList(range.get());
        });
    }

    public static Set<String> smembers(String key) {
        return execute(Operation.TRANSACTION, null, Access.RAW, Set.of(), jedis -> {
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
        return ttl(null, key);
    }

    public static long ttl(RedisKey family, String key) {
        if (key == null) return -2;
        return execute(Operation.TTL, family, -2L, jedis -> jedis.ttl(key));
    }

    public static void expire(RedisKey key, Object... args) {
        if (key != null)
            expire(key, key.of(args), key.ttlSeconds());
    }

    public static void expire(String key, int seconds) {
        expire(null, key, seconds);
    }

    public static void expire(RedisKey family, String key, int seconds) {
        if (key == null) return;
        execute(Operation.EXPIRE, family, null, jedis -> {
            applyTtl(jedis, key, seconds);
            return null;
        });
    }

    public static void addPersistentMember(String key, String member) {
        if (key == null || member == null) return;
        execute(Operation.SET_MEMBERS, null, null, jedis -> {
            jedis.sadd(key, member);
            applyTtl(jedis, key, 0);
            return null;
        });
    }

    public static void setPersistent(String key, long value) {
        set(null, key, Long.toString(value), 0, Operation.SET);
    }

    public static Long dbSize() {
        return execute(Operation.SERVER, null, null, Jedis::dbSize);
    }

    public static Long usedMemory() {
        return execute(Operation.SERVER, null, null, jedis -> RedisMemoryParser.parseUsedMemory(jedis.info("memory")));
    }

    public static boolean sortedSetExists(String key) {
        return sortedSetExists(null, key);
    }

    public static boolean sortedSetExists(RedisKey family, String key) {
        return key != null && execute(Operation.EXISTS, family, false, jedis -> jedis.exists(key));
    }

    public static Set<String> existingSortedSets(List<String> keys) {
        return existingSortedSets(null, keys);
    }

    public static Set<String> existingSortedSets(RedisKey family, List<String> keys) {
        Set<String> result = new HashSet<>();
        if (keys == null || keys.isEmpty()) return result;
        return execute(Operation.PIPELINE, family, result, jedis -> {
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
        addSortedSet(null, key, entries);
    }

    public static void addSortedSet(RedisKey family, String key, List<SortedSetEntry> entries) {
        if (key == null || entries == null || entries.isEmpty()) return;
        requireRedis();
        execute(Operation.SORTED_SET, family, Access.STRICT, null, jedis -> {
            writeSortedSet(jedis, key, entries, 0);
            return null;
        });
    }

    public static void removeSortedSetMember(String key, byte[] member) {
        removeSortedSetMember(null, key, member);
    }

    public static void removeSortedSetMember(RedisKey family, String key, byte[] member) {
        if (key == null || member == null || !available()) return;
        execute(Operation.SORTED_SET, family, Access.STRICT, null, jedis -> {
            jedis.eval("if redis.call('TYPE',KEYS[1]).ok=='zset' then return redis.call('ZREM',KEYS[1],ARGV[1]) end; return 0".getBytes(StandardCharsets.UTF_8),
                List.of(key.getBytes(StandardCharsets.UTF_8)), List.of(member));
            return null;
        });
    }

    public static boolean buildSortedSet(RedisKey temporaryRedisKey, Object[] temporaryValues,
            RedisKey redisKey, Object[] values, Consumer<Consumer<SortedSetEntry>> source) {
        String key = redisKey.of(values);
        if (!available()) return false;
        if (sortedSetExists(redisKey, key)) return true;
        String temporary = temporaryRedisKey.of(temporaryValues);
        List<SortedSetEntry> batch = new ArrayList<>(SORTED_SET_BATCH_SIZE);
        try {
            return execute(Operation.SORTED_SET, redisKey, Access.BUILD, false, jedis -> {
                source.accept(entry -> {
                    batch.add(entry);
                    if (batch.size() < SORTED_SET_BATCH_SIZE) return;
                    timedSortedSet(temporaryRedisKey, () -> writeSortedSet(jedis, temporary, batch, temporaryRedisKey.ttlSeconds()));
                    batch.clear();
                });
                if (!batch.isEmpty())
                    timedSortedSet(temporaryRedisKey, () -> writeSortedSet(jedis, temporary, batch, temporaryRedisKey.ttlSeconds()));
                timedSortedSet(redisKey, () -> jedis.eval("if redis.call('EXISTS',KEYS[2])==1 then return 1 end; "
                    + "if redis.call('EXISTS',KEYS[1])==0 then redis.call('SET',KEYS[2],'','EX',60); return 1 end; "
                    + "redis.call('RENAME',KEYS[1],KEYS[2]); if tonumber(ARGV[1])>0 then redis.call('EXPIRE',KEYS[2],ARGV[1]) else redis.call('PERSIST',KEYS[2]) end; return 1",
                    List.of(temporary, key), List.of(Integer.toString(redisKey.ttlSeconds()))));
                return true;
            });
        } finally {
            delete(temporaryRedisKey, temporary, Operation.DELETE);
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

    private static void timedSortedSet(RedisKey family, Runnable command) {
        CacheMetrics metrics = metrics();
        long start = metrics == null ? 0 : System.nanoTime();
        try {
            command.run();
        } finally {
            observe(metrics, m -> m.command(Operation.SORTED_SET, family, System.nanoTime() - start));
        }
    }

    public static List<Long> reverseRanks(List<String> keys, List<byte[]> members) {
        return reverseRanks(null, keys, members);
    }

    public static List<Long> reverseRanks(RedisKey family, List<String> keys, List<byte[]> members) {
        List<Long> result = new ArrayList<>();
        if (keys == null || members == null || keys.size() != members.size()) return result;
        return execute(Operation.PIPELINE, family, result, jedis -> {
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
        return reverseRange(null, key, start, stop);
    }

    public static List<byte[]> reverseRange(RedisKey family, String key, long start, long stop) {
        if (key == null || start < 0 || stop < start) return List.of();
        return execute(Operation.SORTED_SET, family, List.of(), jedis -> {
            if (!"zset".equals(jedis.type(key))) return List.of();
            return new ArrayList<>(jedis.zrevrange(key.getBytes(StandardCharsets.UTF_8), start, stop));
        });
    }

    public static long sortedSetCardinality(String key) {
        return sortedSetCardinality(null, key);
    }

    public static long sortedSetCardinality(RedisKey family, String key) {
        if (key == null) return 0;
        return execute(Operation.SORTED_SET, family, 0L, jedis -> ((Number) jedis.eval(
            "if redis.call('TYPE',KEYS[1]).ok=='zset' then return redis.call('ZCARD',KEYS[1]) end; return 0",
            List.of(key), List.of())).longValue());
    }

    public static Long memoryUsage(String key) {
        if (key == null) return null;
        return execute(Operation.SERVER, null, null, jedis -> jedis.memoryUsage(key));
    }

    public static Map<String, Long> getHashLongs(String key) {
        Map<String, Long> result = new HashMap<>();
        if (key == null) return result;
        return execute(Operation.HASH, null, result, jedis -> {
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
        execute(Operation.HASH, null, Access.STRICT, null, jedis -> {
            jedis.eval("redis.call('DEL',KEYS[1]); if #ARGV>0 then redis.call('HSET',KEYS[1],unpack(ARGV)) end; return 1", List.of(key), args);
            return null;
        });
    }

    public static void setHashLong(String key, String field, long value) {
        if (key == null || field == null) return;
        execute(Operation.HASH, null, null, jedis -> {
            jedis.hset(key, field, Long.toString(value));
            applyTtl(jedis, key, 0);
            return null;
        });
    }

    public static void removeHashField(String key, String field) {
        if (key == null || field == null) return;
        execute(Operation.HASH, null, null, jedis -> jedis.hdel(key, field));
    }

    public static void close() {
        connection().pool.close();
    }

    public static boolean available() {
        return connection().available();
    }

    private static void requireRedis() {
        if (!available()) throw new IllegalStateException("Redis is unavailable");
    }

    private static <T> T execute(Operation operation, RedisKey family, T fallback, Function<Jedis, T> command) {
        return execute(operation, family, Access.NORMAL, fallback, command);
    }

    private static <T> T execute(Operation operation, RedisKey family, Access access, T fallback,
            Function<Jedis, T> command) {
        return execute(operation, family, access, fallback, operation == Operation.GET ? 1 : 0, command);
    }

    private static <T> T execute(Operation operation, RedisKey family, Access access, T fallback,
            int lookups, Function<Jedis, T> command) {
        Connection connection = connection();
        CacheMetrics metrics = metrics();
        observe(metrics, m -> m.bindPool(connection.pool));
        if ((access == Access.NORMAL || access == Access.CHECK_ONLY) && !connection.available()) {
            if (lookups > 0)
                observe(metrics, m -> m.lookup(family, Lookup.UNAVAILABLE, lookups));
            return fallback;
        }
        Stage stage = Stage.ACQUIRE;
        long beforeAcquire = metrics == null ? 0 : System.nanoTime();
        try (Jedis jedis = connection.pool.getResource()) {
            observe(metrics, m -> m.acquisition(System.nanoTime() - beforeAcquire, true));
            stage = Stage.COMMAND;
            long beforeCommand = metrics == null ? 0 : System.nanoTime();
            T result;
            try {
                result = command.apply(jedis);
            } finally {
                if (access != Access.BUILD)
                    observe(metrics, m -> m.command(operation, family, System.nanoTime() - beforeCommand));
            }
            if (access == Access.NORMAL || access == Access.CHECK_ONLY || access == Access.STRICT)
                connection.disabledUntil = 0;
            stage = Stage.RELEASE;
            return result;
        } catch (RuntimeException failure) {
            if (access == Access.NORMAL || access == Access.STRICT || access == Access.BUILD)
                connection.disabledUntil = System.currentTimeMillis() + RETRY_AFTER_FAILURE_MS;
            if (stage == Stage.ACQUIRE)
                observe(metrics, m -> m.acquisition(System.nanoTime() - beforeAcquire, false));
            Stage reason = isConnectionFailure(failure) ? Stage.CONNECTION : stage;
            if (access != Access.BUILD || stage != Stage.COMMAND || failure instanceof JedisException)
                observe(metrics, m -> m.failure(operation, reason));
            if (lookups > 0) {
                Lookup outcome = stage == Stage.ACQUIRE || reason == Stage.CONNECTION ? Lookup.UNAVAILABLE : Lookup.ERROR;
                observe(metrics, m -> m.lookup(family, outcome, lookups));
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

    private static void observe(CacheMetrics metrics, Consumer<CacheMetrics> observer) {
        if (metrics != null) {
            try {
                observer.accept(metrics);
            } catch (RuntimeException | LinkageError ignored) {
                // Metrics are best effort and must never alter Redis availability.
            }
        }
    }
}
