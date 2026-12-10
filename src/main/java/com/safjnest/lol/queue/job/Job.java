package com.safjnest.lol.queue.job;

import java.time.Clock;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;
import java.util.function.Function;

import com.safjnest.lol.model.status.JobProgress;

public final class Job<T> {

    private static final int MAX_ACTIVE_PROGRESS = 96;
    private static final int MAX_FINISHED_PROGRESS = 16;

    private static final String PENDING = "PENDING";
    private static final String DONE = "DONE";
    private static final String MISSING = "MISSING";
    private static final String FAILED = "FAILED";

    private final Clock clock;
    private final LongConsumer parentProgress;
    private final Runnable retryObserver;
    private final AtomicLong lastProgress = new AtomicLong();
    private final Map<ProgressKey, WorkProgress> workProgress = new LinkedHashMap<>();
    private final LinkedHashMap<ProgressKey, WorkProgress> finishedProgress = new LinkedHashMap<>();
    private volatile JobWait wait = JobWait.NONE;
    private volatile long waitChangedAt;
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
        if (previous == null && (workProgress.size() >= MAX_ACTIVE_PROGRESS || finishedProgress.containsKey(key)))
            return;

        long now = clock.millis();
        long logical = previous == null ? current : Math.max(current, previous.current());
        boolean advanced = previous != null ? logical > previous.current() : current > 0;
        workProgress.put(key, new WorkProgress(logical, total, previous == null ? 0 : previous.physical(),
            previous == null ? current : previous.baseline(), previous == null ? now : previous.startedAt(),
            previous == null || advanced ? now : previous.updatedAt(), false, phase == null && previous != null ? previous.phase() : phase));
        if (advanced)
            advancedAt(now);
    }

    public synchronized void addPhysicalWork(ProgressScope scope, ProgressUnit unit, long amount) {
        if (amount < 0)
            throw new IllegalArgumentException("Negative physical work");

        ProgressKey key = new ProgressKey(scope, unit);
        WorkProgress progress = workProgress.get(key);
        if (progress != null && amount > 0) {
            workProgress.put(key, new WorkProgress(progress.current(), progress.total(),
                progress.physical() + Math.min(amount, Long.MAX_VALUE - progress.physical()), progress.baseline(),
                progress.startedAt(), progress.updatedAt(), false, progress.phase()));
        }
    }

    public synchronized void finishWorkProgress(ProgressScope scope, ProgressUnit unit) {
        ProgressKey key = new ProgressKey(scope, unit);
        WorkProgress progress = workProgress.remove(key);
        if (progress == null)
            return;

        finishedProgress.put(key, new WorkProgress(progress.current(), progress.total(), progress.physical(),
            progress.baseline(), progress.startedAt(), progress.updatedAt(), true, WorkPhase.COMPLETE));
        if (finishedProgress.size() > MAX_FINISHED_PROGRESS)
            finishedProgress.pollFirstEntry();

        advancedAt(clock.millis());
    }

    public synchronized Map<ProgressKey, WorkProgress> workProgress() {
        Map<ProgressKey, WorkProgress> snapshot = new LinkedHashMap<>(workProgress);
        snapshot.putAll(finishedProgress);
        return Collections.unmodifiableMap(snapshot);
    }

    public JobWait waitReason() { return wait; }
    public synchronized void waitReason(JobWait reason) {
        if (wait != reason) {
            wait = Objects.requireNonNull(reason);
            waitChangedAt = clock.millis();
        }
    }

    public long waitChangedAt() { return waitChangedAt; }
    public void reportOutcome(JobOutcome outcome) { reportedOutcome = java.util.Objects.requireNonNull(outcome); }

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
