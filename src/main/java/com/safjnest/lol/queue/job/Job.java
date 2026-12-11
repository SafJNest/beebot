package com.safjnest.lol.queue.job;

import java.time.Clock;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;
import java.util.function.Function;

import com.safjnest.lol.model.status.JobProgress;

public final class Job<T> {

    private static final int MAX_FINISHED_DETAILS = 16;

    private static final String PENDING = "PENDING";
    private static final String DONE = "DONE";
    private static final String MISSING = "MISSING";
    private static final String FAILED = "FAILED";

    public record WaitStatus(JobWait reason, long changedAt) {}
    public record Context(String patch, ProgressScope scope, Integer championId) {}
    public record ProgressSnapshot(Map<ProgressKey, WorkProgress> work, boolean detailsEvicted) {}

    private static final WaitStatus NO_WAIT = new WaitStatus(JobWait.NONE, 0);

    private final Clock clock;
    private final LongConsumer parentProgress;
    private final Runnable retryObserver;
    private final AtomicLong lastProgress = new AtomicLong();
    private final LinkedHashMap<ProgressKey, WorkProgress> workProgress = new LinkedHashMap<>();
    private Set<ProgressKey> evictedDetails = Set.of();
    private int finishedDetails;
    private ProgressKey latestBatch;
    private long nextBatch;
    private boolean batchDetailsEvicted;
    private volatile WaitStatus wait = NO_WAIT;
    private volatile Context context;
    private volatile JobOutcome reportedOutcome;
    private int successfulItems;
    private int unsuccessfulItems;
    private int retries;

    private final long pid;
    private final long ppid;
    private final Class<?> scheduler;
    private final Object route;
    private final String key;
    private final String name;
    private volatile JobPriority priority;
    private final Function<Job<T>, T> work;
    private final ConcurrentHashMap<String, String> items;
    private final ConcurrentHashMap<String, String> itemLabels;
    private final AtomicInteger total;
    private final AtomicInteger processed;
    private volatile int progressTotal = -1;
    private volatile String phase;
    private volatile String currentItem;

    public Job(long pid, long ppid, Class<?> scheduler, Object route, String key, String name,
        JobPriority priority, Function<Job<T>, T> work) {
        this(pid, ppid, scheduler, route, key, name, priority, work, Clock.systemUTC(), time -> {}, () -> {});
    }

    public Job(long pid, long ppid, Class<?> scheduler, Object route, String key, String name,
        JobPriority priority, Function<Job<T>, T> work, Clock clock, LongConsumer parentProgress, Runnable retryObserver) {
        this.clock = clock;
        this.parentProgress = parentProgress;
        this.retryObserver = retryObserver;
        this.pid = pid;
        this.ppid = ppid;
        this.scheduler = scheduler;
        this.route = route;
        this.key = key;
        this.name = name;
        this.priority = priority;
        this.work = work;
        items = new ConcurrentHashMap<>();
        itemLabels = new ConcurrentHashMap<>();
        total = new AtomicInteger();
        processed = new AtomicInteger();
    }

    public long pid() { return pid; }
    public long ppid() { return ppid; }
    public Class<?> scheduler() { return scheduler; }
    public Object route() { return route; }
    public String key() { return key; }
    public String name() { return name; }
    public JobPriority priority() { return priority; }
    public synchronized boolean promote(JobPriority requested) {
        if (requested == null || requested.ordinal() >= priority.ordinal()) return false;
        priority = requested;
        return true;
    }
    public Function<Job<T>, T> work() { return work; }

    public void phase(String value) { phase = value; }
    public void currentItem(String value) { currentItem = value; }
    public void setProgressTotal(int value) { progressTotal = Math.max(0, value); }
    public void trackItems(Collection<String> values) { if (values != null) for (String value : values) trackItem(value); }
    public void trackItem(String value) { if (value != null && !value.isBlank() && items.putIfAbsent(value, PENDING) == null) total.incrementAndGet(); }
    public void labelItem(String value, String label) { if (value != null && !value.isBlank() && label != null && !label.isBlank()) itemLabels.put(value, label); }
    public void done(String value) { terminal(value, DONE); }
    public void missing(String value) { terminal(value, MISSING); }
    public void failed(String value) { terminal(value, FAILED); }

    public String phase() { return phase; }
    public Context context() { return context; }
    public void context(String patch, ProgressScope scope) { context(patch, scope, 0); }
    public void context(String patch, ProgressScope scope, int championId) {
        context = new Context(patch, scope, championId > 0 ? championId : null);
    }
    public String currentItem() { return currentItem; }
    public JobProgress progress() {
        int count = progressTotal >= 0 ? progressTotal : total.get();
        return count == 0 ? null : new JobProgress(Math.min(processed.get(), count), count);
    }
    public Map<String, String> items() { return items.isEmpty() ? Map.of() : Map.copyOf(new LinkedHashMap<>(items)); }
    public Map<String, String> itemLabels() { return itemLabels.isEmpty() ? Map.of() : Map.copyOf(new LinkedHashMap<>(itemLabels)); }

    public void setWorkProgress(ProgressScope scope, ProgressUnit unit, long current, Long total) {
        setWorkProgress(scope, unit, current, total, null);
    }

    public synchronized void setWorkProgress(ProgressScope scope, ProgressUnit unit, long current, Long total, WorkPhase phase) {
        ProgressKey key = new ProgressKey(scope, unit);
        WorkProgress previous = workProgress.get(key);
        if (current < 0 || (total != null && total < 0))
            throw new IllegalArgumentException("Negative progress");
        if (evictedDetails.contains(key) || (previous != null && previous.finished()))
            return;

        long now = clock.millis();
        WorkProgress updated = previous == null
            ? new WorkProgress(current, total, 0, current, now, now, false, phase)
            : previous.update(current, total, phase, now);
        if (updated != previous)
            workProgress.put(key, updated);
        if (updated.current() > (previous == null ? 0 : previous.current()))
            advancedAt(now);
    }

    public synchronized ProgressScope openWorkBatch(ProgressScope scope, ProgressUnit unit, long total) {
        if (latestBatch != null) {
            WorkProgress previous = workProgress.remove(latestBatch);
            if (previous != null) {
                if (previous.finished())
                    finishedDetails--;
                batchDetailsEvicted = true;
            }
        }

        ProgressScope batch = new ProgressScope(scope.queue(), scope.region(), scope.tier(), scope.group(), ++nextBatch);
        latestBatch = new ProgressKey(batch, unit);
        setWorkProgress(batch, unit, 0, total, WorkPhase.READING);
        return batch;
    }

    public synchronized long advanceWorkProgress(ProgressScope scope, ProgressUnit unit, long increment) {
        if (increment < 0)
            throw new IllegalArgumentException("Negative progress increment");

        WorkProgress current = workProgress.get(new ProgressKey(scope, unit));
        if (current == null)
            return 0;

        long next = Math.addExact(current.current(), increment);
        setWorkProgress(scope, unit, next, current.total());
        return next;
    }

    public synchronized void addPhysicalWork(ProgressScope scope, ProgressUnit unit, long amount) {
        if (amount < 0)
            throw new IllegalArgumentException("Negative physical work");

        ProgressKey key = new ProgressKey(scope, unit);
        WorkProgress progress = workProgress.get(key);
        if (progress != null && !progress.finished() && amount > 0)
            workProgress.put(key, progress.addPhysical(amount));
    }

    public synchronized void finishWorkProgress(ProgressScope scope, ProgressUnit unit) {
        ProgressKey key = new ProgressKey(scope, unit);
        WorkProgress progress = workProgress.get(key);
        if (progress == null || progress.finished())
            return;

        workProgress.putLast(key, progress.complete());
        if (scope.detail() && ++finishedDetails > MAX_FINISHED_DETAILS)
            evictFinishedDetail();

        advancedAt(clock.millis());
    }

    public Map<ProgressKey, WorkProgress> workProgress() {
        return progressSnapshot().work();
    }

    public synchronized ProgressSnapshot progressSnapshot() {
        Map<ProgressKey, WorkProgress> snapshot = new LinkedHashMap<>();
        workProgress.forEach((key, work) -> {
            if (key.scope().equals(ProgressScope.GLOBAL))
                snapshot.put(key, work);
        });
        workProgress.forEach((key, work) -> {
            if (!work.finished())
                snapshot.put(key, work);
        });
        workProgress.forEach((key, work) -> {
            if (!key.scope().detail() || key.equals(latestBatch))
                snapshot.put(key, work);
        });
        workProgress.forEach(snapshot::putIfAbsent);
        return new ProgressSnapshot(Collections.unmodifiableMap(snapshot), batchDetailsEvicted || !evictedDetails.isEmpty());
    }

    public JobWait waitReason() { return wait.reason(); }
    public WaitStatus waitStatus() { return wait; }

    public synchronized void waitReason(JobWait reason) {
        if (wait.reason() != reason)
            wait = new WaitStatus(Objects.requireNonNull(reason), clock.millis());
    }

    public void reportOutcome(JobOutcome outcome) { reportedOutcome = Objects.requireNonNull(outcome); }

    public synchronized JobOutcome functionalOutcome() {
        if (reportedOutcome != null)
            return reportedOutcome;
        if (unsuccessfulItems == 0)
            return JobOutcome.SUCCEEDED;

        return successfulItems == 0 ? JobOutcome.FAILED : JobOutcome.PARTIAL;
    }

    public synchronized void retry() {
        retries++;
        retryObserver.run();
    }

    public synchronized int retries() { return retries; }
    public long lastProgressAt() { return lastProgress.get(); }

    public void advancedAt(long timestamp) {
        lastProgress.accumulateAndGet(timestamp, Math::max);
        parentProgress.accept(timestamp);
    }

    private void evictFinishedDetail() {
        ProgressKey oldest = null;
        for (Map.Entry<ProgressKey, WorkProgress> entry : workProgress.entrySet()) {
            ProgressKey key = entry.getKey();
            if (!entry.getValue().finished() || !key.scope().detail())
                continue;
            if (oldest == null || key.scope().batch() != null)
                oldest = key;
            if (key.scope().batch() != null)
                break;
        }
        workProgress.remove(oldest);
        if (evictedDetails.isEmpty())
            evictedDetails = new HashSet<>();
        // A retry must not reopen an already committed scope.
        evictedDetails.add(oldest);
        finishedDetails--;
    }

    private synchronized void terminal(String value, String target) {
        trackItem(value);
        String previous = items.put(value, target);
        if (Objects.equals(previous, target))
            return;
        if (PENDING.equals(previous))
            processed.incrementAndGet();
        if (DONE.equals(previous))
            successfulItems--;
        else if (FAILED.equals(previous) || MISSING.equals(previous))
            unsuccessfulItems--;

        if (DONE.equals(target))
            successfulItems++;
        else
            unsuccessfulItems++;
        advancedAt(clock.millis());
    }
}
