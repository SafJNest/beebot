package com.safjnest.observability.ops;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.safjnest.lol.queue.Registry;
import com.safjnest.lol.queue.Registry.JobDetail;
import com.safjnest.lol.queue.Registry.LiveState;
import com.safjnest.lol.queue.Registry.OperationalJob;
import com.safjnest.lol.queue.Router;
import com.safjnest.lol.queue.job.JobPriority;
import com.safjnest.lol.queue.scheduler.AbstractScheduler;
import com.safjnest.lol.queue.scheduler.AbstractScheduler.QueueLoad;
import com.safjnest.observability.health.ComponentHealth;
import com.safjnest.observability.health.ComponentHealth.Component;
import com.safjnest.observability.health.ComponentHealth.Snapshot;
import com.safjnest.observability.metrics.JobMetrics;

public final class OpsService {

    private static final int LIST_LIMIT = 40;
    private static final int ROUTE_LIMIT = 64;

    public record Summary(String instanceId, Map<LiveState, Long> jobs, Workers workers,
            Map<Component, ComponentHealth.State> health, String freshness) {}

    public record Workers(int capacity, int occupied, Map<JobPriority, Integer> queued) {}

    public record Scheduler(String scheduler, int capacity, int occupied, List<QueueLoad> queues) {}

    public record Items<T>(String instanceId, int limit, List<T> items) {}

    private final Registry jobs;
    private final Router router;
    private final ComponentHealth health;

    public OpsService(Registry jobs, Router router, ComponentHealth health) {
        this.jobs = jobs;
        this.router = router;
        this.health = health;
    }

    public Summary summary() {
        List<AbstractScheduler<?>> schedulers = router.schedulers();
        Map<JobPriority, Integer> queues = new LinkedHashMap<>();
        for (JobPriority priority : JobPriority.values())
            queues.put(priority, schedulers.stream().mapToInt(scheduler -> scheduler.queued(priority)).sum());
        Workers workers = new Workers(schedulers.stream().mapToInt(AbstractScheduler::capacity).sum(),
            schedulers.stream().mapToInt(AbstractScheduler::occupied).sum(), Map.copyOf(queues));

        Map<Component, ComponentHealth.State> states = new LinkedHashMap<>();
        health.snapshot().forEach((component, snapshot) -> states.put(component, snapshot.state()));
        return new Summary(jobs.instanceId(), jobs.activeCounts(), workers, Map.copyOf(states), "UNKNOWN");
    }

    public Items<OperationalJob> jobs() {
        return new Items<>(jobs.instanceId(), LIST_LIMIT, jobs.activeJobs(LIST_LIMIT));
    }

    public JobDetail job(String instanceId, long pid) {
        return jobs.instanceId().equals(instanceId) ? jobs.jobDetail(pid) : null;
    }

    public Items<Scheduler> scheduler() {
        List<Scheduler> result = new ArrayList<>();
        for (AbstractScheduler<?> value : router.schedulers())
            result.add(new Scheduler(JobMetrics.scheduler(value.getClass()), value.capacity(),
                value.occupied(), value.operationalLoad(ROUTE_LIMIT)));
        return new Items<>(jobs.instanceId(), ROUTE_LIMIT, List.copyOf(result));
    }

    public Map<Component, Snapshot> health() {
        return health.snapshot();
    }

    public Map<String, String> freshness() {
        return Map.of("instanceId", jobs.instanceId(), "state", "UNKNOWN");
    }

    public Items<OperationalJob> errors() {
        return new Items<>(jobs.instanceId(), LIST_LIMIT, jobs.recentErrors(LIST_LIMIT));
    }
}
