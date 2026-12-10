package com.safjnest.lol.queue;

import java.time.Clock;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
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
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;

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

import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;

public final class Registry {

    private static final int RECENT_LIMIT = 128;
    private static final int DETAIL_LIMIT = 48;
    private static final long STALL_AFTER_MILLIS = 60_000;
    private static final Registry INSTANCE = new Registry(Clock.systemUTC());

    public record OperationalJob(long pid, long parentPid, Long followingPid, String scheduler, JobPriority priority,
            JobState state, JobOutcome outcome, JobWait waitReason, boolean suspectedStall, int retries,
            long queuedAt, Long startedAt, Long completedAt, long lastProgressAt, long elapsedMillis,
            int childrenPending, int callbacksPending, String name, String phase, String patch, ProgressScope scope) {
        private OperationalJob withoutDescription() {
            return new OperationalJob(pid, parentPid, followingPid, scheduler, priority, state, outcome, waitReason,
                suspectedStall, retries, queuedAt, startedAt, completedAt, lastProgressAt, elapsedMillis,
                childrenPending, callbacksPending, null, null, patch, scope);
        }
    }

    public record Progress(ProgressKey key, WorkProgress work, Double percent, Double perSecond, Long etaSeconds) {}

    public record JobDetail(String instanceId, OperationalJob job, JobProgress legacyProgress, List<Progress> progress,
            boolean progressTruncated, boolean progressDetailsEvicted) {}

    public enum LiveState { QUEUED, RUNNING, WAITING, SUSPECTED_STALL }

    public enum SchedulerKind {
        COMPUTE("compute"), RIOT("riot"), SYNC("sync"), OTHER("other");

        private final String label;

        SchedulerKind(String label) {
            this.label = label;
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

    public record LiveSnapshot(Map<SchedulerKind, Map<LiveState, Long>> schedulers) {
        public long count(SchedulerKind scheduler, LiveState state) {
            return schedulers.get(scheduler).get(state);
        }

        public Map<LiveState, Long> totals() {
            Map<LiveState, Long> totals = emptyCounts();
            for (Map<LiveState, Long> counts : schedulers.values())
                counts.forEach((state, count) -> totals.merge(state, count, Long::sum));
            return Map.copyOf(totals);
        }
    }

    private final String instanceId = UUID.randomUUID().toString();
    private final LinkedHashMap<Long, JobDetail> recent = new LinkedHashMap<>();
    private boolean keepHistory;
    private volatile JobMetrics metrics;

    private final AtomicLong nextPid;
    private final ConcurrentMap<Long, Entry<?>> entries;
    private final ConcurrentMap<String, Long> active;
    private final ThreadLocal<Entry<?>> current;
    private final Clock clock;

    public Registry(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
        nextPid = new AtomicLong();
        entries = new ConcurrentHashMap<>();
        active = new ConcurrentHashMap<>();
        current = new ThreadLocal<>();
    }

    public static Registry instance() {
        return INSTANCE;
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
            recent.clear();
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
        long[][] byState = new long[schedulers.length][states.length];
        long now = clock.millis();
        for (Entry<?> entry : entries.values()) {
            if (entry.followingPid != null || entry.state.terminal())
                continue;

            long[] counts = byState[SchedulerKind.of(entry.job.scheduler()).ordinal()];
            WaitStatus wait = entry.job.waitStatus();
            counts[liveState(entry, wait.reason()).ordinal()]++;
            if (stalled(entry, wait, now))
                counts[LiveState.SUSPECTED_STALL.ordinal()]++;
        }

        Map<SchedulerKind, Map<LiveState, Long>> byScheduler = new EnumMap<>(SchedulerKind.class);
        for (SchedulerKind scheduler : schedulers) {
            Map<LiveState, Long> counts = new EnumMap<>(LiveState.class);
            for (LiveState state : states)
                counts.put(state, byState[scheduler.ordinal()][state.ordinal()]);
            byScheduler.put(scheduler, Map.copyOf(counts));
        }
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

    public synchronized JobDetail jobDetail(long pid) {
        JobDetail completed = recent.get(pid);
        if (completed != null)
            return completed;

        Entry<?> entry = entries.get(pid);
        return entry == null ? null : detail(entry, clock.millis());
    }

    public synchronized List<OperationalJob> recentErrors(int limit) {
        return recent.reversed().values().stream().map(JobDetail::job)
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
        return new OperationalJob(job.pid(), job.ppid(), entry.followingPid, SchedulerKind.of(job.scheduler()).label(),
            job.priority(), entry.state, entry.outcome, wait, stall, job.retries(), entry.queuedAt,
            entry.startedAt == 0 ? null : entry.startedAt, entry.state.terminal() ? entry.completedAt : null,
            last, Math.max(0, end - (entry.startedAt == 0 ? entry.queuedAt : entry.startedAt)),
            entry.activeChildren, entry.pendingCallbacks, job.name(), job.phase(),
            context == null ? null : context.patch(), context == null ? null : context.scope());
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
        if (entry.followingPid == null) {
            if (keepHistory) {
                recent.put(job.pid(), detail(entry, entry.completedAt));
                if (recent.size() > RECENT_LIMIT)
                    recent.pollFirstEntry();
            }
            recordMetrics(observer -> observer.finished(job, entry.state, entry.outcome));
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
        private final Context traceContext = Context.current();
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
        private volatile T result;
        private volatile Throwable failure;

        private Entry(Job<T> job, Long followingPid, long queuedAt) {
            this.job = job;
            this.followingPid = followingPid;
            this.queuedAt = queuedAt;
            future = new CompletableFuture<>();
            children = new CopyOnWriteArrayList<>();
            state = JobState.QUEUED;
        }
    }
}
