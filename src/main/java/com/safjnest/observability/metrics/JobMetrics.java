package com.safjnest.observability.metrics;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.ToIntFunction;

import com.safjnest.lol.queue.Registry;
import com.safjnest.lol.queue.Registry.LiveState;
import com.safjnest.lol.queue.Router;
import com.safjnest.lol.queue.job.Job;
import com.safjnest.lol.queue.job.JobOutcome;
import com.safjnest.lol.queue.job.JobPriority;
import com.safjnest.lol.queue.job.JobState;
import com.safjnest.lol.queue.scheduler.AbstractScheduler;
import com.safjnest.lol.queue.scheduler.ComputeScheduler;
import com.safjnest.lol.queue.scheduler.RiotScheduler;
import com.safjnest.lol.queue.scheduler.SyncScheduler;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

public final class JobMetrics {

    private static final List<String> SCHEDULERS = List.of("compute", "riot", "sync", "other");

    private final MeterRegistry registry;

    public JobMetrics(MeterRegistry registry, Registry jobs, Router router) {
        this.registry = registry;
        for (String scheduler : SCHEDULERS) {
            for (LiveState state : LiveState.values())
                Gauge.builder("beebot.jobs.active", () -> jobs.liveJobs(scheduler, state))
                    .tags("scheduler", scheduler, "state", tag(state)).register(registry);
            Gauge.builder("beebot.workers.capacity", () -> workers(router, scheduler, AbstractScheduler::capacity))
                .tag("scheduler", scheduler).register(registry);
            Gauge.builder("beebot.workers.active", () -> workers(router, scheduler, AbstractScheduler::occupied))
                .tag("scheduler", scheduler).register(registry);
            for (JobPriority priority : JobPriority.values())
                Gauge.builder("beebot.queue.pending", () -> workers(router, scheduler, value -> value.queued(priority)))
                    .tags("scheduler", scheduler, "priority", tag(priority)).register(registry);
        }
    }

    public void started(Job<?> job, long waitMillis) {
        Timer.builder("beebot.job.queue.wait").tags("scheduler", scheduler(job.scheduler()), "priority", tag(job.priority()))
            .serviceLevelObjectives(Duration.ofMillis(10), Duration.ofMillis(100), Duration.ofSeconds(1),
                Duration.ofSeconds(10), Duration.ofMinutes(1)).register(registry)
            .record(waitMillis, TimeUnit.MILLISECONDS);
    }

    public void finished(Job<?> job, JobState state, JobOutcome outcome) {
        String scheduler = scheduler(job.scheduler());
        registry.counter("beebot.jobs.completed", "scheduler", scheduler, "state", tag(state)).increment();
        registry.counter("beebot.jobs.outcomes", "scheduler", scheduler, "outcome", tag(outcome)).increment();
    }

    public void deduplicated(Class<?> type) {
        registry.counter("beebot.jobs.deduplicated", "scheduler", scheduler(type)).increment();
    }

    public void retried(Class<?> type) {
        registry.counter("beebot.jobs.retries", "scheduler", scheduler(type)).increment();
    }

    public static String scheduler(Class<?> type) {
        if (type == ComputeScheduler.class)
            return "compute";
        if (type == RiotScheduler.class)
            return "riot";
        if (type == SyncScheduler.class)
            return "sync";
        return "other";
    }

    private static int workers(Router router, String scheduler, ToIntFunction<AbstractScheduler<?>> count) {
        return router.schedulers().stream().filter(value -> scheduler.equals(scheduler(value.getClass()))).mapToInt(count).sum();
    }

    private static String tag(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
