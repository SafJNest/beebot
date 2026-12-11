package com.safjnest.observability.metrics;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

import com.safjnest.lol.queue.Registry;
import com.safjnest.lol.queue.Registry.LiveSnapshot;
import com.safjnest.lol.queue.Registry.LiveState;
import com.safjnest.lol.queue.Registry.SchedulerKind;
import com.safjnest.lol.queue.Router;
import com.safjnest.lol.queue.Router.SchedulerLoad;
import com.safjnest.lol.queue.job.Job;
import com.safjnest.lol.queue.job.JobOutcome;
import com.safjnest.lol.queue.job.JobPriority;
import com.safjnest.lol.queue.job.JobState;
import com.safjnest.lol.queue.scheduler.AbstractScheduler.Load;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

public final class JobMetrics {

    private record Snapshot(LiveSnapshot jobs, List<SchedulerLoad> workers) {}

    private final MeterRegistry registry;
    private final Registry jobs;
    private final Router router;
    private final ScopedValue<Snapshot> scrapeSnapshot = ScopedValue.newInstance();

    public JobMetrics(MeterRegistry registry, Registry jobs, Router router) {
        this.registry = registry;
        this.jobs = jobs;
        this.router = router;
        for (SchedulerKind scheduler : SchedulerKind.values()) {
            for (String name : scheduler.jobNames()) {
                for (LiveState state : LiveState.values())
                    Gauge.builder("beebot.jobs.active", () -> activeJobs(scheduler, name, state))
                        .tags("scheduler", scheduler.label(), "job_name", name, "state", tag(state)).register(registry);
            }
            Gauge.builder("beebot.workers.capacity", () -> workers(scheduler, Load::capacity))
                .tag("scheduler", scheduler.label()).register(registry);
            Gauge.builder("beebot.workers.active", () -> workers(scheduler, Load::occupied))
                .tag("scheduler", scheduler.label()).register(registry);
            for (JobPriority priority : JobPriority.values())
                Gauge.builder("beebot.queue.pending", () -> workers(scheduler, load -> load.queued().get(priority)))
                    .tags("scheduler", scheduler.label(), "priority", tag(priority)).register(registry);
        }
    }

    public String scrape(Supplier<String> write) {
        // Micrometer evaluates the gauges synchronously on the scraping thread.
        Snapshot snapshot = new Snapshot(jobs.liveSnapshot(), router.operationalLoads(0));
        return ScopedValue.where(scrapeSnapshot, snapshot).call(write::get);
    }

    public void started(Job<?> job, long waitMillis) {
        Timer.builder("beebot.job.queue.wait").tags("scheduler", SchedulerKind.of(job.scheduler()).label(), "priority", tag(job.priority()))
            .serviceLevelObjectives(Duration.ofMillis(10), Duration.ofMillis(100), Duration.ofSeconds(1),
                Duration.ofSeconds(10), Duration.ofMinutes(1)).register(registry)
            .record(waitMillis, TimeUnit.MILLISECONDS);
    }

    public void finished(Job<?> job, JobState state, JobOutcome outcome, Long elapsedMillis) {
        SchedulerKind scheduler = SchedulerKind.of(job.scheduler());
        String name = scheduler.jobName(job);
        registry.counter("beebot.jobs.completed", "scheduler", scheduler.label(), "job_name", name, "state", tag(state)).increment();
        registry.counter("beebot.jobs.outcomes", "scheduler", scheduler.label(), "job_name", name, "outcome", tag(outcome)).increment();
        if (elapsedMillis != null)
            registry.timer("beebot.job.duration", "scheduler", scheduler.label(), "job_name", name)
                .record(elapsedMillis, TimeUnit.MILLISECONDS);
    }

    public void deduplicated(Class<?> type) {
        registry.counter("beebot.jobs.deduplicated", "scheduler", SchedulerKind.of(type).label()).increment();
    }

    public void retried(Class<?> type) {
        registry.counter("beebot.jobs.retries", "scheduler", SchedulerKind.of(type).label()).increment();
    }

    private long activeJobs(SchedulerKind scheduler, String name, LiveState state) {
        LiveSnapshot live = scrapeSnapshot.isBound() ? scrapeSnapshot.get().jobs() : jobs.liveSnapshot();
        return live.count(scheduler, name, state);
    }

    private int workers(SchedulerKind scheduler, ToIntFunction<Load> count) {
        List<SchedulerLoad> loads = scrapeSnapshot.isBound() ? scrapeSnapshot.get().workers() : router.operationalLoads(0);
        return loads.stream().filter(value -> value.kind() == scheduler).map(SchedulerLoad::load).mapToInt(count).sum();
    }

    private static String tag(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
