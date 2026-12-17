package com.safjnest.lol.events;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.safjnest.database.redis.RedisClient;
import com.safjnest.lol.events.LolEvents.Entry;
import com.safjnest.lol.events.LolEvents.Error;
import com.safjnest.lol.events.LolEvents.Request;
import com.safjnest.utils.JsonCodec;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.StreamEntryID;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.exceptions.JedisException;
import redis.clients.jedis.params.SetParams;
import redis.clients.jedis.params.XReadGroupParams;
import redis.clients.jedis.resps.StreamEntry;

final class LolCommandWorker implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(LolCommandWorker.class);
    private static final String GROUP = "league";
    private static final String CONSUMER = "worker";
    private static final int CAPACITY = 8;
    private static final StreamEntryID START = new StreamEntryID("0-0");
    private static final String RENEW_WORKER = """
        local current = redis.call('GET', KEYS[1])
        if current == ARGV[1] then return redis.call('PEXPIRE', KEYS[1], 15000) end
        if not current and redis.call('SET', KEYS[1], ARGV[1], 'NX', 'PX', 15000) then return 1 end
        return 0
        """;
    private static final String COMPLETE_JOB = """
        if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
        if ARGV[4] ~= '' then
          redis.call('SET', KEYS[3], ARGV[4], 'EX', ARGV[5])
          redis.call('EXPIRE', KEYS[4], ARGV[5])
        end
        redis.call('XACK', KEYS[2], ARGV[2], ARGV[3])
        redis.call('XDEL', KEYS[2], ARGV[3])
        return 1
        """;

    /** Runs the job again in 30 seconds; after six attempts it ends with {@code error}. */
    static final class RetryCommand extends RuntimeException {
        private final Error error;

        RetryCommand(Error error, Throwable cause) {
            super(cause);
            this.error = error;
        }
    }

    /** Returns the job result. A known failure throws {@link LolEvents.Failure}. */
    @FunctionalInterface
    interface Command {
        Object run(Request request, CommandContext context) throws InterruptedException, ExecutionException;
    }

    record CommandContext(Consumer<Object> progress, UnaryOperator<String> pinPatch) {}

    private final Map<String, Command> handlers = new HashMap<>();
    private final String leaseToken = UUID.randomUUID().toString();
    private final Set<StreamEntryID> active = ConcurrentHashMap.newKeySet();
    private final ExecutorService work = Executors.newVirtualThreadPerTaskExecutor();
    private final Thread reader = Thread.ofVirtual().name("lol-commands").unstarted(this::consume);

    void on(String type, Command handler) {
        handlers.put(type, handler);
    }

    void start() {
        reader.start();
    }

    @Override
    public void close() {
        reader.interrupt();
        work.shutdownNow();
    }

    private void consume() {
        String stream = RedisEventKeys.COMMAND_STREAM;
        while (!Thread.currentThread().isInterrupted()) {
            try (Jedis readerClient = RedisClient.openListenerConnection()) {
                try {
                    readerClient.xgroupCreate(stream, GROUP, START, true);
                } catch (JedisDataException error) {
                    if (error.getMessage() == null || !error.getMessage().startsWith("BUSYGROUP"))
                        throw error;
                }

                while (!Thread.currentThread().isInterrupted()) {
                    if (!Long.valueOf(1).equals(readerClient.eval(RENEW_WORKER, List.of(RedisEventKeys.COMMAND_WORKER), List.of(leaseToken)))) {
                        Thread.sleep(1_000);
                        continue;
                    }
                    int available = CAPACITY - active.size();
                    if (available == 0) {
                        Thread.sleep(250);
                        continue;
                    }
                    XReadGroupParams pending = XReadGroupParams.xReadGroupParams().count(CAPACITY);
                    submit(stream, readerClient.xreadGroup(GROUP, CONSUMER, pending, Map.of(stream, START)));
                    available = CAPACITY - active.size();
                    if (available > 0) {
                        XReadGroupParams fresh = XReadGroupParams.xReadGroupParams().count(available).block(1_000);
                        submit(stream, readerClient.xreadGroup(GROUP, CONSUMER, fresh, Map.of(stream, StreamEntryID.UNRECEIVED_ENTRY)));
                    }
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException failure) {
                if (Thread.currentThread().isInterrupted())
                    return;
                LOG.warn("LoL Redis command reader disconnected ({})", failure.getClass().getSimpleName());
                try {
                    Thread.sleep(2_000);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private void submit(String stream, List<Map.Entry<String, List<StreamEntry>>> batches) {
        if (batches == null)
            return;
        for (Map.Entry<String, List<StreamEntry>> batch : batches)
            for (StreamEntry entry : batch.getValue()) {
                if (active.size() >= CAPACITY)
                    return;
                if (!active.add(entry.getID()))
                    continue;
                work.execute(() -> {
                    try {
                        execute(stream, entry);
                    } finally {
                        active.remove(entry.getID());
                    }
                });
            }
    }

    private void execute(String stream, StreamEntry entry) {
        String message = entry.getFields().get(RedisEventKeys.COMMAND_FIELD);
        Request request = message == null || message.length() > 20_000 ? null : JsonCodec.fromJson(message, Request.class);
        try (Jedis client = RedisClient.openListenerConnection()) {
            requireLease(client);
            String key = request == null ? RedisEventKeys.INVALID_COMMAND : RedisEventKeys.job(request.requestId());
            Entry stored = request == null ? null : JsonCodec.fromJson(client.get(key), Entry.class);
            Entry result = null;
            if (request != null && (stored == null || !stored.terminal())) {
                if (client.exists(RedisEventKeys.jobRetry(key)))
                    return;
                Entry running = Entry.running(request.requestId(), request.type(), request.payload(),
                    stored == null ? null : stored.createdAt());
                save(client, key, running);
                index(client, running);
                try {
                    result = run(client, key, request, running);
                } catch (RetryCommand retry) {
                    long attempts = client.incr(RedisEventKeys.jobAttempts(key));
                    client.expire(RedisEventKeys.jobAttempts(key), RedisEventKeys.JOB_TTL_SECONDS);
                    if (attempts < 6) {
                        client.setex(RedisEventKeys.jobRetry(key), 30, "1");
                        return;
                    }
                    result = running.failed(retry.error);
                } catch (JedisException redisUnavailable) {
                    throw redisUnavailable;
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }

            client.eval(COMPLETE_JOB, List.of(RedisEventKeys.COMMAND_WORKER, stream, key, RedisEventKeys.jobRequest(key)),
                List.of(leaseToken, GROUP, entry.getID().toString(), result == null ? "" : JsonCodec.toJson(result),
                    Integer.toString(RedisEventKeys.JOB_TTL_SECONDS)));
        } catch (RuntimeException failure) {
            LOG.warn("LoL Redis command receipt could not be settled ({})", failure.getClass().getSimpleName());
        }
    }

    /** Returns the terminal entry, keeping the last progress the handler reported. */
    private Entry run(Jedis client, String key, Request request, Entry running) throws InterruptedException {
        Command handler = handlers.get(request.type());
        if (handler == null)
            return running.failed(Error.of("UNKNOWN_COMMAND", "The command type is not supported.", null));

        AtomicReference<Entry> current = new AtomicReference<>(running);
        CommandContext context = new CommandContext(value -> save(client, key, current.updateAndGet(job -> job.progress(value))),
            patch -> pinPatch(client, key, patch));
        try {
            return current.get().ready(handler.run(request, context));
        } catch (RetryCommand | JedisException | InterruptedException passThrough) {
            throw passThrough;
        } catch (RuntimeException | ExecutionException failure) {
            Error error = Error.from(failure);
            if ("WORK_FAILED".equals(error.code()))
                LOG.warn("LoL Redis command {} failed ({})", request.requestId(), failure.getClass().getSimpleName());
            return current.get().failed(error);
        }
    }

    /** Lists the job under the bot that took it, most recent first. */
    private void index(Jedis client, Entry running) {
        if (running.owner() == null)
            return;

        String key = RedisEventKeys.ownerJobs(running.owner());
        String id = running.id().toString();
        client.lrem(key, 0, id);
        client.lpush(key, id);
        client.ltrim(key, 0, RedisEventKeys.OWNER_JOBS_LIMIT - 1);
        client.expire(key, RedisEventKeys.JOB_TTL_SECONDS);
    }

    private void requireLease(Jedis client) {
        if (!leaseToken.equals(client.get(RedisEventKeys.COMMAND_WORKER)))
            throw new JedisException("LoL command lease expired");
    }

    private String pinPatch(Jedis client, String key, String patch) {
        String patchKey = RedisEventKeys.jobPatch(key);
        if (patch != null)
            client.set(patchKey, patch, SetParams.setParams().nx().ex(RedisEventKeys.JOB_TTL_SECONDS));
        return client.get(patchKey);
    }

    private void save(Jedis client, String key, Entry status) {
        String update = "if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end;"
            + "redis.call('SET', KEYS[2], ARGV[2]); return 1";
        if (!Long.valueOf(1).equals(client.eval(update, List.of(RedisEventKeys.COMMAND_WORKER, key), List.of(leaseToken, JsonCodec.toJson(status)))))
            throw new JedisException("LoL command lease expired");
    }
}
