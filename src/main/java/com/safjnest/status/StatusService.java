package com.safjnest.status;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import com.safjnest.lol.model.status.BotStatus;
import com.safjnest.lol.model.status.LeagueMetrics;
import com.safjnest.lol.model.status.JvmMetrics;
import com.safjnest.lol.model.status.MongoMetrics;
import com.safjnest.lol.model.status.SchedulerStatus;
import com.safjnest.lol.model.status.JobStatus;
import com.safjnest.lol.model.status.RedisMetrics;
import com.safjnest.lol.model.status.SystemMetrics;
import com.safjnest.lol.queue.Registry;
import com.safjnest.lol.queue.Registry.JobDetail;
import com.safjnest.lol.queue.Registry.LiveState;
import com.safjnest.lol.queue.Registry.OperationalJob;
import com.safjnest.lol.queue.Router;
import com.safjnest.lol.queue.Router.SchedulerLoad;
import com.safjnest.lol.queue.job.JobPriority;
import com.safjnest.lol.queue.job.JobState;
import com.safjnest.lol.queue.job.JobWait;
import com.safjnest.lol.queue.job.ProgressScope;
import com.safjnest.lol.queue.scheduler.AbstractScheduler.Load;
import com.safjnest.lol.queue.scheduler.AbstractScheduler.QueueLoad;
import com.safjnest.lol.queue.scheduler.ComputeScheduler;
import com.safjnest.lol.queue.scheduler.RiotScheduler;
import com.safjnest.lol.queue.scheduler.SyncScheduler;
import com.safjnest.observability.Observability;
import com.safjnest.observability.health.ComponentHealth;
import com.safjnest.observability.health.ComponentHealth.Component;
import com.safjnest.observability.health.ComponentHealth.Snapshot;

public class StatusService {

    private static final int STATUS_FULL_JOB_DEPTH = 3;
    private static final int STATUS_NEXT_JOB_DEPTH_LIMIT = 100;

    private static final int LIST_LIMIT = 40;
    private static final int ROUTE_LIMIT = 64;

    public record Summary(String instanceId, Map<LiveState, Long> jobs, Workers workers,
            Map<Component, ComponentHealth.State> health, String freshness, List<RunningJob> runningJobs) {}

    public record RunningJob(long pid, String name, String phase, JobState state, JobWait waitReason,
            String patch, ProgressScope scope) {}

    public record Workers(int capacity, int occupied, Map<JobPriority, Integer> queued) {}

    public record Scheduler(String scheduler, int capacity, int occupied, List<QueueLoad> queues) {}

    public record Items<T>(String instanceId, int limit, List<T> items) {}

    private final Registry jobs;
    private final Router router;
    private final ComponentHealth health;

    public StatusService() {
        this(Registry.instance(), Router.global(), Observability.health());
    }

    public StatusService(Registry jobs, Router router, ComponentHealth health) {
        this.jobs = jobs;
        this.router = router;
        this.health = health;
    }

    public BotStatus current() {
        SampledMetrics sampled = SystemMetricsSampler.snapshot();
        if (sampled == null) sampled = SampledMetrics.empty();

        LeagueMetrics league = leagueMetrics();
        List<SchedulerStatus> dispatchers = dispatcherStatus();
        List<JobStatus> jobStatuses = jobs.statusSnapshot(STATUS_FULL_JOB_DEPTH, STATUS_NEXT_JOB_DEPTH_LIMIT);
        JvmMetrics process = sampled.jvm();
        SystemMetrics system = sampled.system();
        RedisMetrics redis = sampled.redis();
        MongoMetrics mongo = sampled.mongo();
        return BotStatus.online(league, dispatchers, jobStatuses, process, system, redis, mongo);
    }

    public Summary summary() {
        Map<JobPriority, Integer> queues = new EnumMap<>(JobPriority.class);
        for (JobPriority priority : JobPriority.values())
            queues.put(priority, 0);

        int capacity = 0;
        int occupied = 0;
        for (SchedulerLoad scheduler : router.operationalLoads(0)) {
            Load load = scheduler.load();
            capacity += load.capacity();
            occupied += load.occupied();
            load.queued().forEach((priority, count) -> queues.merge(priority, count, Integer::sum));
        }

        Workers workers = new Workers(capacity, occupied, Map.copyOf(queues));
        Map<Component, ComponentHealth.State> states = new EnumMap<>(Component.class);
        health.snapshot().forEach((component, snapshot) -> states.put(component, snapshot.state()));
        List<RunningJob> running = jobs.activeJobs(8, true).stream()
            .map(job -> new RunningJob(job.pid(), job.name(), job.phase(), job.state(), job.waitReason(), job.patch(), job.scope()))
            .toList();
        return new Summary(jobs.instanceId(), jobs.activeCounts(), workers, Map.copyOf(states), "UNKNOWN", running);
    }

    public Items<OperationalJob> jobs() {
        return new Items<>(jobs.instanceId(), LIST_LIMIT, jobs.activeJobs(LIST_LIMIT));
    }

    public JobDetail job(String instanceId, long pid) {
        return jobs.instanceId().equals(instanceId) ? jobs.jobDetail(pid) : null;
    }

    public Items<Scheduler> scheduler() {
        List<Scheduler> result = router.operationalLoads(ROUTE_LIMIT).stream()
            .map(value -> new Scheduler(value.kind().label(), value.load().capacity(),
                value.load().occupied(), value.load().queues()))
            .toList();
        return new Items<>(jobs.instanceId(), ROUTE_LIMIT, result);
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

    // ============================================================================

    private static LeagueMetrics leagueMetrics() {
        try {
            return LeagueMetricsStore.snapshot();
        } catch (Exception ignored) {
            return new LeagueMetrics(0, 0, 0, Map.of());
        }
    }

    private static List<SchedulerStatus> dispatcherStatus() {
        try {
            return List.of(SyncScheduler.status(), RiotScheduler.status(), ComputeScheduler.status());
        } catch (Exception ignored) {
            return List.of();
        }
    }
}
