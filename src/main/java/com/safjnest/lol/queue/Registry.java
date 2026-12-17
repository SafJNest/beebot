package com.safjnest.lol.queue;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.UUID;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;

import com.safjnest.bot.Bot;
import com.safjnest.bot.Chronos;
import com.safjnest.database.redis.RedisClient;
import com.safjnest.lol.model.status.JobProgress;
import com.safjnest.lol.model.status.JobStatus;
import com.safjnest.lol.model.status.RunStatus;
import com.safjnest.lol.queue.job.Job;
import com.safjnest.lol.queue.job.Job.WaitStatus;
import com.safjnest.lol.queue.job.JobPriority;
import com.safjnest.lol.queue.job.JobOutcome;
import com.safjnest.lol.queue.job.JobWait;
import com.safjnest.lol.queue.job.ProgressKey;
import com.safjnest.lol.queue.job.ProgressScope;
import com.safjnest.lol.queue.job.WorkProgress;
import com.safjnest.lol.queue.scheduler.ComputeScheduler;
import com.safjnest.lol.queue.scheduler.RiotScheduler;
import com.safjnest.lol.queue.scheduler.SyncScheduler;
import com.safjnest.observability.metrics.JobMetrics;
import com.safjnest.lol.queue.job.JobState;
import com.safjnest.utils.JsonCodec;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;
import io.opentelemetry.context.Scope;
import net.dv8tion.jda.api.JDA;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.exceptions.JedisException;

public final class Registry {

    private static final int RECENT_LIMIT = 128;
    private static final int DETAIL_LIMIT = 48;
    private static final long STALL_AFTER_MILLIS = 60_000;
    private static final long SLOW_JOB_MILLIS = 5_000;
    private static final int SNAPSHOT_INTERVAL_SECONDS = 5;
    private static final int SNAPSHOT_TTL_SECONDS = 30;
    private static final int HISTORY_TTL_SECONDS = 86_400;
    private static final String PUBLISH_ACTIVE = """
        local previous = redis.call('GET', KEYS[1])
        if previous and previous ~= ARGV[1] then
            local previousKey = 'registry:' .. previous .. ':active'
            local value = redis.call('GET', previousKey)
            if value then
                local ok, snapshot = pcall(cjson.decode, value)
                if ok and type(snapshot) == 'table' and snapshot.owner == ARGV[5] then
                    if redis.call('PTTL', previousKey) > tonumber(ARGV[4]) then return 0 end
                    redis.call('DEL', previousKey)
                end
            end
        end
        redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[6])
        redis.call('SET', KEYS[2], ARGV[2], 'EX', ARGV[3])
        return 1
        """;
    private static final String APPEND_HISTORY = """
        for i = 3, #ARGV do redis.call('LREM', KEYS[1], 0, ARGV[i]) end
        redis.call('LPUSH', KEYS[1], unpack(ARGV, 3))
        redis.call('LTRIM', KEYS[1], 0, tonumber(ARGV[1]) - 1)
        redis.call('EXPIRE', KEYS[1], ARGV[2])
        """;
    private static final long LOCK_TTL_MILLIS = 30_000;
    private static final long LOCK_RETRY_MILLIS = 500;
    private static final String CLAIM_LOCK = "return redis.call('SET', KEYS[1], ARGV[1], 'NX', 'PX', ARGV[2])";
    private static final String RENEW_LOCKS = """
        for i = 1, #KEYS do
            if redis.call('GET', KEYS[i]) == ARGV[i] then redis.call('PEXPIRE', KEYS[i], ARGV[#ARGV]) end
        end
        """;
    private static final String RELEASE_LOCK = """
        if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
        return 0
        """;
    private static final Logger LIFECYCLE = LoggerFactory.getLogger("beebot.jobs.lifecycle");
    private static final Registry INSTANCE = new Registry(Clock.systemUTC());

    public record OperationalJob(long pid, long parentPid, Long followingPid, String scheduler, JobPriority priority,
            JobState state, JobOutcome outcome, JobWait waitReason, boolean suspectedStall, int retries,
            long queuedAt, Long startedAt, Long completedAt, long lastProgressAt, long elapsedMillis,
            int childrenPending, int callbacksPending, String name, String phase, String patch, ProgressScope scope,
            String jobName, long queueMillis, String failureType, String traceId, Integer championId) {
        private OperationalJob withoutDescription() {
            return new OperationalJob(pid, parentPid, followingPid, scheduler, priority, state, outcome, waitReason,
                suspectedStall, retries, queuedAt, startedAt, completedAt, lastProgressAt, elapsedMillis,
                childrenPending, callbacksPending, null, null, patch, scope,
                jobName, queueMillis, failureType, traceId, championId);
        }
    }

    public record Progress(ProgressKey key, WorkProgress work, Double percent, Double perSecond, Long etaSeconds) {}

    public record JobDetail(String instanceId, OperationalJob job, JobProgress legacyProgress, List<Progress> progress,
            boolean progressTruncated, boolean progressDetailsEvicted) {}

    public record ActiveJob(String owner, OperationalJob job, JobProgress progress) {}

    public record ActiveSnapshot(String instanceId, String owner, long updatedAt, List<ActiveJob> jobs) {}

    private record StoredJob(String owner, JobDetail detail) {}

    public enum LiveState { QUEUED, RUNNING, WAITING, SUSPECTED_STALL }

    public enum SchedulerKind {
        COMPUTE("compute", "aggregate-rebuild", "champion-arena", "champion-build", "champion-data-refresh",
            "champion-stats-matrix", "leaderboard-counts", "leaderboard-index", "profile-activity",
            "profile-matchups", "profile-records", "profile-refresh", "profile-statistics"),
        RIOT("riot", "account", "account-refresh", "league-entries", "league-entries-refresh", "league-tier",
            "masteries", "masteries-refresh", "match", "match-list", "spectator", "summoner", "summoner-refresh"),
        SYNC("sync", "match", "rank-entries", "sample-games", "tracking", "tracking-summoner"),
        OTHER("other");

        private final String label;
        private final Set<String> names;

        SchedulerKind(String label, String... names) {
            this.label = label;
            Set<String> known = new HashSet<>(List.of(names));
            known.add("other");
            this.names = Set.copyOf(known);
        }

        public Set<String> jobNames() {
            return names;
        }

        public String jobName(Job<?> job) {
            String key = job.key();
            int start = 0;
            if (this == RIOT && job.route() instanceof LeagueShard shard && key.startsWith(shard.name() + ":"))
                start = shard.name().length() + 1;
            int end = key.indexOf(':', start);
            String prefix = end < 0 ? key.substring(start) : key.substring(start, end);
            return names.contains(prefix) ? prefix : "other";
        }

        public String label() {
            return label;
        }

        public static SchedulerKind of(Class<?> type) {
            if (type == ComputeScheduler.class)
                return COMPUTE;
            if (type == RiotScheduler.class)
                return RIOT;
            if (type == SyncScheduler.class)
                return SYNC;

            return OTHER;
        }
    }

    public record LiveSnapshot(Map<SchedulerKind, Map<String, Map<LiveState, Long>>> schedulers) {
        public long count(SchedulerKind scheduler, String jobName, LiveState state) {
            return schedulers.get(scheduler).getOrDefault(jobName, Map.of()).getOrDefault(state, 0L);
        }

        public Map<LiveState, Long> totals() {
            Map<LiveState, Long> totals = emptyCounts();
            schedulers.values().forEach(names -> names.values().forEach(counts ->
                counts.forEach((state, count) -> totals.merge(state, count, Long::sum))));
            return Map.copyOf(totals);
        }
    }

    private final String instanceId = UUID.randomUUID().toString();
    private final ArrayDeque<JobDetail> unpublishedHistory = new ArrayDeque<>();
    private ScheduledFuture<?> snapshotTask;
    private ScheduledFuture<?> claimTask;
    private boolean keepHistory;
    private volatile JobMetrics metrics;

    private final AtomicLong nextPid;
    private final ConcurrentMap<Long, Entry<?>> entries;
    private final ConcurrentMap<String, Long> active;
    private final ConcurrentMap<Long, Runnable> waiting;
    private final ThreadLocal<Entry<?>> current;
    private final Clock clock;

    public Registry(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
        nextPid = new AtomicLong();
        entries = new ConcurrentHashMap<>();
        active = new ConcurrentHashMap<>();
        waiting = new ConcurrentHashMap<>();
        current = new ThreadLocal<>();
    }

    public static Registry instance() {
        INSTANCE.startSnapshots();
        return INSTANCE;
    }

    private synchronized void startSnapshots() {
        if (snapshotTask == null)
            snapshotTask = Chronos.scheduleWithFixedDelay(this::publishSnapshot, 0,
                SNAPSHOT_INTERVAL_SECONDS, TimeUnit.SECONDS);
        if (claimTask == null)
            claimTask = Chronos.scheduleWithFixedDelay(this::retryClaims, LOCK_RETRY_MILLIS,
                LOCK_RETRY_MILLIS, TimeUnit.MILLISECONDS);
    }

    synchronized <T> Job<T> create(Class<?> scheduler, Object route, String key, String name, JobPriority priority,
        Function<Job<T>, T> work) {
        Objects.requireNonNull(scheduler, "scheduler");
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(priority, "priority");
        Entry<?> parent = current.get();
        long ppid = parent == null ? 0 : parent.job.pid();
        long pid = nextPid.incrementAndGet();
        JobPriority effectivePriority = parent == null ? priority : inheritedPriority(parent.job.priority(), priority);
        Job<T> job = new Job<>(pid, ppid, scheduler, route, key, name, effectivePriority, work, clock,
            parent == null ? time -> {} : parent.job::advancedAt,
            () -> recordMetrics(observer -> observer.retried(scheduler)));
        String dedupeKey = dedupeKey(scheduler, route, key);
        Long followingPid = active.get(dedupeKey);
        Entry<T> entry = new Entry<>(job, followingPid, clock.millis());
        entries.put(pid, entry);
        if (parent != null) {
            parent.children.add(pid);
            parent.activeChildren++;
            parent.childrenTotal++;
        }
        if (followingPid == null) {
            active.put(dedupeKey, pid);
        } else {
            Entry<T> source = entry(followingPid);
            source.future.whenComplete((value, failure) -> completeFollower(entry, value, failure));
            recordMetrics(observer -> observer.deduplicated(scheduler));
        }
        return job;
    }

    public <T> CompletableFuture<T> future(Job<T> job) {
        return entry(job).future;
    }

    public boolean claim(Job<?> job) {
        Entry<?> entry = entry(job);
        RedisClient.AuthValue<Object> claimed = RedisClient.authEval(CLAIM_LOCK, List.of(lockKey(job)),
            List.of(lockToken(job), Long.toString(LOCK_TTL_MILLIS)));
        if (!claimed.available())
            return true;

        entry.locked = claimed.value() != null;
        return entry.locked;
    }

    public void awaitClaim(Job<?> job, Runnable enqueue) {
        job.waitReason(JobWait.DEDUPLICATED);
        waiting.put(job.pid(), enqueue);
    }

    long workPid(Job<?> job) {
        Long followingPid = entry(job).followingPid;
        return followingPid == null ? job.pid() : followingPid;
    }

    public Job<?> source(Job<?> job) {
        Entry<?> entry = entries.get(job.pid());
        if (entry == null) return null;
        Entry<?> source = entry.followingPid == null ? null : entries.get(entry.followingPid);
        return source == null ? null : source.job;
    }

    synchronized List<Job<?>> children(Job<?> job) {
        Entry<?> entry = entries.get(job.pid());
        if (entry == null) return List.of();
        List<Job<?>> children = new ArrayList<>();
        for (Long pid : entry.children) {
            Entry<?> child = entries.get(pid);
            if (child != null && !child.state.terminal()) children.add(child.job);
        }
        return children;
    }

    public boolean started(Job<?> job) {
        synchronized (this) {
            Entry<?> entry = entry(job);
            if (entry.followingPid != null || entry.state != JobState.QUEUED) return false;
            entry.startedAt = clock.millis();
            entry.state = JobState.RUNNING;
            recordMetrics(observer -> observer.started(job, Math.max(0, entry.startedAt - entry.queuedAt)));
            observeExecution(entry);
            return true;
        }
    }

    public <T> T execute(Job<T> job) {
        Entry<T> entry = entry(job);
        Throwable failure = null;
        T result = null;
        Entry<?> previous = current.get();
        current.set(entry);
        try (Scope ignored = entry.traceContext.makeCurrent()) {
            result = job.work().apply(job);
            return result;
        } catch (Throwable exception) {
            failure = exception;
            throw rethrow(exception);
        } finally {
            if (previous == null) current.remove();
            else current.set(previous);
            completeBody(entry, result, failure);
        }
    }

    public boolean bodyFinished(Job<?> job) {
        return entry(job).bodyFinished;
    }

    public void retain(Job<?> job) {
        synchronized (this) {
            Entry<?> entry = entry(job);
            if (entry.state.terminal()) throw new IllegalStateException("Job is not active");
            entry.pendingCallbacks++;
        }
    }

    public void resume(Job<?> job, Runnable callback) {
        Entry<?> entry = entry(job);
        Entry<?> previous = current.get();
        current.set(entry);
        try (Scope ignored = entry.traceContext.makeCurrent()) {
            callback.run();
        } catch (Throwable failure) {
            synchronized (this) {
                if (entry.failure == null) entry.failure = failure;
            }
            throw rethrow(failure);
        } finally {
            if (previous == null) current.remove();
            else current.set(previous);
            release(entry);
        }
    }

    public void cancelled(Job<?> job, Throwable failure) {
        synchronized (this) {
            Entry<?> entry = entry(job);
            if (entry.state.terminal()) return;
            entry.result = null;
            entry.failure = failure;
            entry.bodyFinished = true;
            entry.state = JobState.CANCELLED;
            terminal(entry);
        }
    }

    public void failed(Job<?> job, Throwable failure) {
        synchronized (this) {
            Entry<?> entry = entry(job);
            if (entry.state.terminal() || entry.bodyFinished) return;
            entry.failure = failure == null ? new IllegalStateException("Job execution failed") : failure;
            entry.bodyFinished = true;
            completeIfReady(entry);
        }
    }

    public JobStatus status(Job<?> job) {
        return status(entry(job), null, false);
    }

    public List<JobStatus> snapshot() {
        List<JobStatus> result = new ArrayList<>();
        for (Entry<?> entry : entries.values()) result.add(status(entry, null, true));
        result.sort(Comparator.comparingLong(JobStatus::pid));
        return List.copyOf(result);
    }

    public List<JobStatus> statusSnapshot(int maxDepth) {
        return statusSnapshot(maxDepth, 0);
    }

    public List<JobStatus> statusSnapshot(int fullDepth, int nextDepthLimit) {
        if (fullDepth < 1) throw new IllegalArgumentException("fullDepth must be positive");
        if (nextDepthLimit < 0) throw new IllegalArgumentException("nextDepthLimit cannot be negative");
        Set<Long> visible = new HashSet<>();
        List<Entry<?>> nextDepth = new ArrayList<>();
        for (Entry<?> entry : entries.values()) {
            if (entry.job.ppid() == 0) collectVisible(entry, 1, fullDepth, visible, nextDepth);
        }
        nextDepth.sort(Comparator
            .comparing((Entry<?> entry) -> entry.job.priority())
            .thenComparingLong(entry -> entry.queuedAt)
            .thenComparingLong(entry -> entry.job.pid()));
        for (int i = 0; i < nextDepth.size() && i < nextDepthLimit; i++) visible.add(nextDepth.get(i).job.pid());
        List<JobStatus> result = new ArrayList<>();
        for (Long pid : visible) {
            Entry<?> entry = entries.get(pid);
            if (entry != null) result.add(status(entry, visible, false));
        }
        result.sort(Comparator.comparingLong(JobStatus::pid));
        return List.copyOf(result);
    }

    public synchronized void shutdown(String reason) {
        Throwable failure = new java.util.concurrent.CancellationException(reason);
        List<Entry<?>> roots = new ArrayList<>();
        for (Entry<?> entry : entries.values()) if (entry.job.ppid() == 0 && !entry.state.terminal()) roots.add(entry);
        for (Entry<?> root : roots) cancelSubtree(root, failure);
        if (snapshotTask != null)
            snapshotTask.cancel(false);
        if (claimTask != null)
            claimTask.cancel(false);
    }

    public List<RunStatus> runs(Class<?> scheduler) {
        List<RunStatus> result = new ArrayList<>();
        for (Entry<?> entry : entries.values()) {
            Job<?> job = entry.job;
            if (job.scheduler() != scheduler || job.route() != null || entry.followingPid != null || entry.state.terminal()) continue;
            String runType = runType(job.key());
            if (runType == null) continue;
            List<JobStatus> children = new ArrayList<>();
            for (Long childPid : entry.children) {
                Entry<?> child = entries.get(childPid);
                if (child == null) continue;
                children.add(status(child, null, false));
            }
            result.add(new RunStatus(
                String.valueOf(job.pid()), runType, entry.state, entry.queuedAt,
                entry.startedAt == 0 ? null : entry.startedAt,
                progress(entry), List.copyOf(children)
            ));
        }
        result.sort(Comparator.comparing(RunStatus::queuedAt));
        return List.copyOf(result);
    }

    public String instanceId() {
        return instanceId;
    }

    public synchronized void observe(JobMetrics metrics, boolean keepHistory) {
        this.metrics = metrics;
        this.keepHistory = keepHistory;
        if (!keepHistory)
            unpublishedHistory.clear();
    }

    public static ActiveSnapshot activeSnapshot(String instanceId) {
        return RedisClient.get(redisKey(UUID.fromString(instanceId).toString(), "active"), ActiveSnapshot.class);
    }

    private void publishSnapshot() {
        renewLocks();

        JDA discord = Bot.getJDA();
        if (discord == null)
            return;

        String owner;
        try {
            owner = discord.getSelfUser().getId();
        } catch (IllegalStateException connecting) {
            return;
        }
        ActiveSnapshot snapshot;
        List<JobDetail> completed;
        synchronized (this) {
            if (snapshotTask == null || snapshotTask.isCancelled())
                return;

            long now = clock.millis();
            List<ActiveJob> jobs = new ArrayList<>();
            for (Entry<?> entry : entries.values()) {
                if (!entry.state.terminal())
                    jobs.add(new ActiveJob(owner, operational(entry, now), progress(entry)));
            }
            jobs.sort(Comparator.comparingLong(job -> job.job().pid()));
            snapshot = new ActiveSnapshot(instanceId, owner, now, jobs);
            completed = List.copyOf(unpublishedHistory);
        }

        try (Jedis client = RedisClient.openListenerConnection()) {
            long minimumLiveTtl = TimeUnit.SECONDS.toMillis(SNAPSHOT_TTL_SECONDS - 3L * SNAPSHOT_INTERVAL_SECONDS);
            Object published = client.eval(PUBLISH_ACTIVE,
                List.of("registry:owner:" + owner, redisKey(instanceId, "active")),
                List.of(instanceId, JsonCodec.toJson(snapshot), Integer.toString(SNAPSHOT_TTL_SECONDS),
                    Long.toString(minimumLiveTtl), owner, Integer.toString(HISTORY_TTL_SECONDS)));
            if (!Long.valueOf(1).equals(published) || completed.isEmpty())
                return;

            List<String> arguments = new ArrayList<>(completed.size() + 2);
            arguments.add(Integer.toString(RECENT_LIMIT));
            arguments.add(Integer.toString(HISTORY_TTL_SECONDS));
            for (JobDetail job : completed)
                arguments.add(JsonCodec.toJson(new StoredJob(owner, job)));

            client.eval(APPEND_HISTORY, List.of(redisKey(instanceId, "recent")), arguments);
            synchronized (this) {
                for (JobDetail job : completed)
                    unpublishedHistory.removeFirstOccurrence(job);
            }
        } catch (JedisException unavailable) {
            LIFECYCLE.debug("Cannot publish job registry to Redis");
        }
    }

    private List<JobDetail> recentJobs() {
        List<JobDetail> jobs;
        synchronized (this) {
            if (!keepHistory)
                return List.of();
            jobs = new ArrayList<>(unpublishedHistory.reversed());
        }

        Set<Long> seen = new HashSet<>();
        for (JobDetail job : jobs)
            seen.add(job.job().pid());
        if (jobs.size() == RECENT_LIMIT)
            return jobs;

        List<String> stored = RedisClient.lrangeAll(redisKey(instanceId, "recent"));
        if (stored != null) {
            for (String value : stored) {
                StoredJob archived = JsonCodec.fromJson(value, StoredJob.class);
                JobDetail job = archived == null ? JsonCodec.fromJson(value, JobDetail.class) : archived.detail();
                if (job != null && seen.add(job.job().pid()))
                    jobs.add(job);
                if (jobs.size() >= RECENT_LIMIT)
                    break;
            }
        }
        return jobs;
    }

    private void retryClaims() {
        for (Map.Entry<Long, Runnable> waiter : waiting.entrySet()) {
            Entry<?> entry = entries.get(waiter.getKey());
            if (entry == null || entry.state.terminal())
                waiting.remove(waiter.getKey());
            else if (claim(entry.job) && waiting.remove(waiter.getKey()) != null) {
                entry.job.waitReason(JobWait.NONE);
                waiter.getValue().run();
            }
        }
    }

    private void renewLocks() {
        List<String> keys = new ArrayList<>();
        List<String> tokens = new ArrayList<>();
        for (Entry<?> entry : entries.values()) {
            if (entry.locked && !entry.state.terminal()) {
                keys.add(lockKey(entry.job));
                tokens.add(lockToken(entry.job));
            }
        }

        if (keys.isEmpty())
            return;

        tokens.add(Long.toString(LOCK_TTL_MILLIS));
        RedisClient.authEval(RENEW_LOCKS, keys, tokens);
    }

    private String lockToken(Job<?> job) {
        return instanceId + ':' + job.pid();
    }

    private static String lockKey(Job<?> job) {
        return "registry:lock:" + dedupeKey(job.scheduler(), job.route(), job.key());
    }

    private static String redisKey(String instanceId, String section) {
        return "registry:" + instanceId + ":" + section;
    }

    private void recordMetrics(Consumer<JobMetrics> record) {
        JobMetrics observer = metrics;
        if (observer != null) {
            try {
                record.accept(observer);
            } catch (RuntimeException | LinkageError ignored) {
                // Lifecycle state must survive a failed meter registration or recording.
            }
        }
    }

    public synchronized LiveSnapshot liveSnapshot() {
        SchedulerKind[] schedulers = SchedulerKind.values();
        LiveState[] states = LiveState.values();
        Map<SchedulerKind, Map<String, long[]>> byState = new EnumMap<>(SchedulerKind.class);
        for (SchedulerKind scheduler : schedulers)
            byState.put(scheduler, new java.util.HashMap<>());
        long now = clock.millis();
        for (Entry<?> entry : entries.values()) {
            if (entry.followingPid != null || entry.state.terminal())
                continue;

            long[] counts = byState.get(entry.scheduler).computeIfAbsent(entry.jobName, name -> new long[states.length]);
            WaitStatus wait = entry.job.waitStatus();
            counts[liveState(entry, wait.reason()).ordinal()]++;
            if (stalled(entry, wait, now))
                counts[LiveState.SUSPECTED_STALL.ordinal()]++;
        }

        Map<SchedulerKind, Map<String, Map<LiveState, Long>>> byScheduler = new EnumMap<>(SchedulerKind.class);
        byState.forEach((scheduler, names) -> {
            Map<String, Map<LiveState, Long>> jobs = new java.util.HashMap<>();
            names.forEach((name, values) -> {
                Map<LiveState, Long> counts = new EnumMap<>(LiveState.class);
                for (LiveState state : states)
                    counts.put(state, values[state.ordinal()]);
                jobs.put(name, Map.copyOf(counts));
            });
            byScheduler.put(scheduler, Map.copyOf(jobs));
        });
        return new LiveSnapshot(Map.copyOf(byScheduler));
    }

    public Map<LiveState, Long> activeCounts() {
        return liveSnapshot().totals();
    }

    private static Map<LiveState, Long> emptyCounts() {
        Map<LiveState, Long> counts = new EnumMap<>(LiveState.class);
        for (LiveState state : LiveState.values())
            counts.put(state, 0L);
        return counts;
    }

    private static LiveState liveState(Entry<?> entry, JobWait wait) {
        if (entry.state == JobState.QUEUED)
            return LiveState.QUEUED;

        return entry.state == JobState.WAITING_CHILDREN || wait != JobWait.NONE
            ? LiveState.WAITING : LiveState.RUNNING;
    }

    public List<OperationalJob> activeJobs(int limit) {
        return activeJobs(limit, false);
    }

    public synchronized List<OperationalJob> activeJobs(int limit, boolean startedOnly) {
        if (limit < 1)
            return List.of();

        long now = clock.millis();
        Comparator<Entry<?>> order = Comparator.comparingLong(entry -> entry.job.pid());
        if (startedOnly)
            order = Comparator.<Entry<?>, Boolean>comparing(entry -> entry.job.ppid() != 0).thenComparing(order);
        PriorityQueue<Entry<?>> oldest = new PriorityQueue<>(order.reversed());
        for (Entry<?> entry : entries.values()) {
            if (entry.state.terminal() || (startedOnly && (entry.startedAt == 0 || entry.followingPid != null)))
                continue;
            if (oldest.size() < limit || order.compare(entry, oldest.element()) < 0) {
                oldest.add(entry);
                if (oldest.size() > limit)
                    oldest.remove();
            }
        }
        return oldest.stream().sorted(order).map(e -> operational(e, now)).toList();
    }

    public JobDetail jobDetail(long pid) {
        synchronized (this) {
            Entry<?> entry = entries.get(pid);
            if (entry != null)
                return detail(entry, clock.millis());
        }

        for (JobDetail job : recentJobs()) {
            if (job.job().pid() == pid)
                return job;
        }
        return null;
    }

    public List<OperationalJob> recentErrors(int limit) {
        return recentJobs().stream().map(JobDetail::job)
            .filter(job -> job.outcome() == JobOutcome.FAILED || job.outcome() == JobOutcome.PARTIAL
                || job.state() == JobState.CANCELLED)
            .limit(limit).map(OperationalJob::withoutDescription).toList();
    }

    private JobDetail detail(Entry<?> entry, long now) {
        Job.ProgressSnapshot snapshot = entry.job.progressSnapshot();
        OperationalJob job = operational(entry, now);
        boolean estimate = job.state() == JobState.RUNNING && job.waitReason() == JobWait.NONE && !job.suspectedStall();
        List<Progress> details = snapshot.work().entrySet().stream().limit(DETAIL_LIMIT).map(item -> {
            WorkProgress work = item.getValue();
            Double rate = work.perSecond();
            return new Progress(item.getKey(), work, work.percent(), rate, estimate ? work.etaSeconds(rate) : null);
        }).toList();

        return new JobDetail(instanceId, job, progress(entry), details, snapshot.work().size() > DETAIL_LIMIT,
            snapshot.detailsEvicted());
    }

    private OperationalJob operational(Entry<?> entry, long now) {
        Job<?> job = entry.job;
        WaitStatus observedWait = job.waitStatus();
        JobWait wait = entry.followingPid != null && !entry.state.terminal() ? JobWait.DEDUPLICATED : observedWait.reason();
        if (entry.state == JobState.WAITING_CHILDREN)
            wait = entry.activeChildren > 0 ? JobWait.CHILDREN : JobWait.CALLBACK;
        if (entry.state.terminal())
            wait = JobWait.NONE;
        long last = Math.max(entry.startedAt, job.lastProgressAt());
        boolean stall = stalled(entry, observedWait, now);
        long end = entry.state.terminal() ? entry.completedAt : now;
        Job.Context context = job.context();
        ProgressScope scope = context == null ? null : context.scope();
        if (scope == null && job.route() instanceof LeagueShard shard)
            scope = new ProgressScope(null, shard.name(), null, null, null);
        Span trace = Span.fromContext(entry.traceContext);
        return new OperationalJob(job.pid(), job.ppid(), entry.followingPid, SchedulerKind.of(job.scheduler()).label(),
            job.priority(), entry.state, entry.outcome, wait, stall, job.retries(), entry.queuedAt,
            entry.startedAt == 0 ? null : entry.startedAt, entry.state.terminal() ? entry.completedAt : null,
            last, Math.max(0, end - (entry.startedAt == 0 ? entry.queuedAt : entry.startedAt)),
            entry.activeChildren, entry.pendingCallbacks, job.name(), job.phase(),
            context == null ? null : context.patch(), scope, entry.jobName,
            Math.max(0, (entry.startedAt == 0 ? end : entry.startedAt) - entry.queuedAt),
            entry.failure == null ? null : entry.failure.getClass().getName(),
            trace.getSpanContext().isValid() ? trace.getSpanContext().getTraceId() : null,
            context == null ? null : context.championId());
    }

    private static boolean stalled(Entry<?> entry, WaitStatus wait, long now) {
        return entry.state == JobState.RUNNING && wait.reason() == JobWait.NONE
            && now - Math.max(Math.max(entry.startedAt, entry.job.lastProgressAt()), wait.changedAt())
                >= STALL_AFTER_MILLIS;
    }

    // ============================================================================

    private synchronized <T> void completeBody(Entry<T> entry, T result, Throwable failure) {
        if (entry.state.terminal()) return;
        entry.result = result;
        if (failure != null || entry.failure == null)
            entry.failure = failure;
        entry.bodyFinished = true;
        completeIfReady(entry);
    }

    private void release(Entry<?> entry) {
        synchronized (this) {
            entry.pendingCallbacks--;
            completeIfReady(entry);
        }
    }

    private void completeIfReady(Entry<?> entry) {
        if (!entry.bodyFinished || entry.activeChildren > 0 || entry.pendingCallbacks > 0 || entry.state.terminal()) {
            if (entry.bodyFinished && !entry.state.terminal()) entry.state = JobState.WAITING_CHILDREN;
            return;
        }
        if (entry.failure != null) entry.state = JobState.FAILED;
        else if (entry.childFailed) entry.state = JobState.COMPLETED_WITH_ERRORS;
        else entry.state = JobState.COMPLETED;
        terminal(entry);
    }

    private void terminal(Entry<?> entry) {
        entry.completedAt = clock.millis();
        Job<?> job = entry.job;
        if (entry.outcome == JobOutcome.PENDING) {
            entry.outcome = switch (entry.state) {
                case CANCELLED -> JobOutcome.CANCELLED;
                case FAILED -> JobOutcome.FAILED;
                default -> job.functionalOutcome();
            };
            if (entry.outcome == JobOutcome.SUCCEEDED && entry.childUnsuccessful)
                entry.outcome = JobOutcome.PARTIAL;
        }
        active.remove(dedupeKey(job.scheduler(), job.route(), job.key()), job.pid());
        if (entry.locked) {
            entry.locked = false;
            List<String> key = List.of(lockKey(job));
            List<String> token = List.of(lockToken(job));
            Thread.ofVirtual().start(() -> RedisClient.authEval(RELEASE_LOCK, key, token));
        }
        if (entry.followingPid == null) {
            if (keepHistory) {
                unpublishedHistory.addLast(detail(entry, entry.completedAt));
                if (unpublishedHistory.size() > RECENT_LIMIT)
                    unpublishedHistory.removeFirst();
            }
            recordMetrics(observer -> observer.finished(job, entry.state, entry.outcome,
                entry.startedAt == 0 ? null : Math.max(0, entry.completedAt - entry.startedAt)));
            observeExecution(entry);
        }
        if (entry.failure == null) complete(entry);
        else entry.future.completeExceptionally(entry.failure);
        Entry<?> parent = entries.get(job.ppid());
        if (parent != null) {
            parent.activeChildren--;
            if (entry.state != JobState.COMPLETED) parent.childFailed = true;
            if (entry.outcome != JobOutcome.SUCCEEDED)
                parent.childUnsuccessful = true;
            parent.completedChildren++;
            parent.job.advancedAt(entry.completedAt);
            completeIfReady(parent);
        }
        removeIfReleased(entry);
    }

    private void observeExecution(Entry<?> entry) {
        Job<?> job = entry.job;
        boolean terminal = entry.state.terminal();
        boolean unsuccessful = terminal && entry.outcome != JobOutcome.SUCCEEDED;
        long duration = entry.startedAt == 0 ? 0 : Math.max(0, entry.completedAt - entry.startedAt);
        boolean detailed = entry.scheduler == SchedulerKind.COMPUTE
            || (job.ppid() == 0 && entry.scheduler != SchedulerKind.RIOT && !"match".equals(entry.jobName));
        try {
            if (!terminal && detailed) {
                entry.span = GlobalOpenTelemetry.getTracer("beebot.jobs").spanBuilder("job " + entry.jobName)
                    .setParent(entry.traceContext)
                    .setAttribute("job.name", entry.jobName).setAttribute("job.scheduler", entry.scheduler.label())
                    .setAttribute("job.pid", job.pid()).setAttribute("job.instance_id", instanceId)
                    .setAttribute("job.parent_pid", job.ppid()).startSpan();
                entry.traceContext = entry.traceContext.with(entry.span);
            }

            try (Scope ignored = entry.traceContext.makeCurrent()) {
                Job.Context context = job.context();
                ProgressScope scope = context == null ? null : context.scope();
                String region = scope != null && scope.region() != null ? scope.region()
                    : job.route() instanceof LeagueShard shard ? shard.name() : null;
                if (terminal && entry.span != null) {
                    entry.span.setAttribute("job.state", entry.state.name()).setAttribute("job.outcome", entry.outcome.name());
                    if (job.waitReason() != JobWait.NONE)
                        entry.span.setAttribute("job.wait_reason", job.waitReason().name());
                    if (entry.failure != null)
                        entry.span.setAttribute("error.type", entry.failure.getClass().getName());
                    if (unsuccessful && entry.state != JobState.CANCELLED)
                        entry.span.setStatus(StatusCode.ERROR);
                    if (context != null && context.patch() != null)
                        entry.span.setAttribute("job.patch", context.patch());
                    if (region != null)
                        entry.span.setAttribute("job.region", region);
                    if (context != null && context.championId() != null)
                        entry.span.setAttribute("job.champion_id", context.championId().longValue());
                    if (scope != null && scope.queue() != null)
                        entry.span.setAttribute("job.queue", scope.queue());
                    if (scope != null && scope.tier() != null)
                        entry.span.setAttribute("job.tier", scope.tier());
                }
                if (!detailed && !unsuccessful && duration < SLOW_JOB_MILLIS)
                    return;

                LoggingEventBuilder event = LIFECYCLE.atInfo()
                    .addKeyValue("event", terminal ? "job.finished" : "job.started")
                    .addKeyValue("job_name", entry.jobName).addKeyValue("scheduler", entry.scheduler.label())
                    .addKeyValue("job_pid", job.pid()).addKeyValue("parent_pid", job.ppid())
                    .addKeyValue("instance_id", instanceId).addKeyValue("state", entry.state.name());
                if (Span.current().getSpanContext().isValid())
                    event.addKeyValue("traceId", Span.current().getSpanContext().getTraceId());
                if (!"other".equals(entry.jobName) && !job.name().contains(" riotId="))
                    event.addKeyValue("job_description", job.name());
                if (entry.startedAt != 0)
                    event.addKeyValue("queue_ms", Math.max(0, entry.startedAt - entry.queuedAt));
                if (region != null)
                    event.addKeyValue("region", region);
                if (context != null && context.patch() != null)
                    event.addKeyValue("patch", context.patch());
                if (scope != null && scope.queue() != null)
                    event.addKeyValue("queue", scope.queue());
                if (scope != null && scope.tier() != null)
                    event.addKeyValue("tier", scope.tier());
                if (context != null && context.championId() != null)
                    event.addKeyValue("champion_id", context.championId());
                if (terminal) {
                    event.addKeyValue("outcome", entry.outcome.name()).addKeyValue("duration_ms", duration);
                    if (job.waitReason() != JobWait.NONE)
                        event.addKeyValue("wait_reason", job.waitReason().name());
                    if (entry.failure != null)
                        event.addKeyValue("error_type", entry.failure.getClass().getName());
                }
                event.log(terminal ? "job finished" : "job started");
            }
        } catch (RuntimeException | LinkageError ignored) {
            // Telemetry must not interrupt state transitions.
        } finally {
            if (terminal && entry.span != null) {
                try {
                    entry.span.end();
                } catch (RuntimeException | LinkageError ignored) {}
            }
        }
    }

    private void cancelSubtree(Entry<?> entry, Throwable failure) {
        if (entry.state.terminal()) return;
        entry.state = JobState.CANCELLED;
        for (Long childPid : entry.children) {
            Entry<?> child = entries.get(childPid);
            if (child != null) cancelSubtree(child, failure);
        }
        entry.result = null;
        entry.failure = failure;
        entry.bodyFinished = true;
        terminal(entry);
    }

    private <T> void completeFollower(Entry<T> follower, T result, Throwable failure) {
        synchronized (this) {
            if (follower.state.terminal()) return;
            follower.result = result;
            follower.failure = failure;
            follower.bodyFinished = true;
            Entry<?> source = follower.followingPid == null ? null : entries.get(follower.followingPid);
            follower.state = source == null ? JobState.COMPLETED : source.state;
            if (source != null)
                follower.outcome = source.outcome;
            terminal(follower);
        }
    }

    public void released(Job<?> job) {
        synchronized (this) {
            Entry<?> entry = entry(job);
            entry.released = true;
            removeIfReleased(entry);
        }
    }

    private void removeIfReleased(Entry<?> entry) {
        if (entry.released && entry.state.terminal()) entries.remove(entry.job.pid(), entry);
    }

    private void collectVisible(Entry<?> entry, int depth, int fullDepth, Set<Long> visible, List<Entry<?>> nextDepth) {
        if (!visible.add(entry.job.pid())) return;
        if (depth == fullDepth) {
            for (Long childPid : entry.children) {
                Entry<?> child = entries.get(childPid);
                if (child != null) nextDepth.add(child);
            }
            return;
        }
        for (Long childPid : entry.children) {
            Entry<?> child = entries.get(childPid);
            if (child != null) collectVisible(child, depth + 1, fullDepth, visible, nextDepth);
        }
    }

    private JobStatus status(Entry<?> entry, Set<Long> visible, boolean includeItems) {
        Job<?> job = entry.job;
        return new JobStatus(
            job.pid(), job.ppid(), job.scheduler().getSimpleName(), job.key(), job.name(),
            job.route() == null ? null : job.route().toString(), job.priority(), entry.state,
            entry.followingPid, entry.queuedAt, entry.startedAt == 0 ? null : entry.startedAt,
            entry.completedAt == 0 ? null : entry.completedAt, job.phase(), job.currentItem(), progress(entry),
            includeItems ? job.items() : java.util.Map.of(), includeItems ? job.itemLabels() : java.util.Map.of(),
            activeChildren(entry, visible)
        );
    }

    private JobProgress progress(Entry<?> entry) {
        JobProgress jobProgress = entry.job.progress();
        if (jobProgress != null) return jobProgress;
        if (entry.childrenTotal == 0) return null;
        return new JobProgress(Math.min(entry.completedChildren, entry.childrenTotal), entry.childrenTotal);
    }

    private List<Long> activeChildren(Entry<?> entry, Set<Long> visible) {
        List<Long> result = new ArrayList<>();
        for (Long childPid : entry.children) {
            if (entries.containsKey(childPid) && (visible == null || visible.contains(childPid))) result.add(childPid);
        }
        return List.copyOf(result);
    }

    @SuppressWarnings("unchecked")
    private <T> Entry<T> entry(long pid) {
        Entry<?> entry = entries.get(pid);
        if (entry == null) throw new IllegalArgumentException("Unknown job pid=" + pid);
        return (Entry<T>) entry;
    }

    private <T> Entry<T> entry(Job<T> job) {
        return entry(job.pid());
    }

    private static String runType(String key) {
        if ("tracking".equals(key)) return "TRACKING";
        if (key.startsWith("sample-games:")) return "SAMPLE_GAMES";
        if ("rank-entries".equals(key)) return "RANK_ENTRIES";
        return null;
    }

    private static String dedupeKey(Class<?> scheduler, Object route, String key) {
        return scheduler.getName() + ':' + (route == null ? "<global>" : route) + ':' + key;
    }

    private static JobPriority inheritedPriority(JobPriority parent, JobPriority requested) {
        return parent.ordinal() <= requested.ordinal() ? parent : requested;
    }

    @SuppressWarnings("unchecked")
    private static <T> void complete(Entry<?> entry) {
        ((CompletableFuture<T>) entry.future).complete((T) entry.result);
    }

    private static RuntimeException rethrow(Throwable exception) {
        if (exception instanceof RuntimeException runtime) return runtime;
        return new IllegalStateException(exception);
    }

    private static final class Entry<T> {

        private final Job<T> job;
        private final SchedulerKind scheduler;
        private final String jobName;
        private volatile Context traceContext = Context.current();
        private Span span;
        private final CompletableFuture<T> future;
        private final List<Long> children;
        private final Long followingPid;
        private final long queuedAt;
        private volatile JobState state;
        private volatile long startedAt;
        private volatile long completedAt;
        private volatile int activeChildren;
        private volatile int completedChildren;
        private volatile int childrenTotal;
        private volatile int pendingCallbacks;
        private volatile boolean bodyFinished;
        private volatile boolean childFailed;
        private volatile boolean childUnsuccessful;
        private volatile JobOutcome outcome = JobOutcome.PENDING;
        private volatile boolean released;
        private volatile boolean locked;
        private volatile T result;
        private volatile Throwable failure;

        private Entry(Job<T> job, Long followingPid, long queuedAt) {
            this.job = job;
            scheduler = SchedulerKind.of(job.scheduler());
            jobName = scheduler.jobName(job);
            this.followingPid = followingPid;
            this.queuedAt = queuedAt;
            future = new CompletableFuture<>();
            children = new CopyOnWriteArrayList<>();
            state = JobState.QUEUED;
        }
    }
}
