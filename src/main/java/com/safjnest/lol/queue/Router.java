package com.safjnest.lol.queue;

import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;

import com.safjnest.lol.queue.job.Job;
import com.safjnest.lol.queue.job.JobPriority;
import com.safjnest.lol.queue.Registry.SchedulerKind;
import com.safjnest.lol.queue.scheduler.AbstractScheduler;
import com.safjnest.lol.queue.scheduler.AbstractScheduler.Load;
import com.safjnest.lol.queue.scheduler.SyncScheduler;
import com.safjnest.status.log.BotLogger;
import com.safjnest.observability.metrics.RequestObservation;

public final class Router {

    public static final ContextKey<AtomicLong> FIRST_JOB = ContextKey.named("beebot.first-job");
    private static final Router GLOBAL = new Router(Registry.instance());

    private final Registry registry;
    private final Map<Class<?>, AbstractScheduler<?>> schedulers;

    public record SchedulerLoad(SchedulerKind kind, Load load) {}

    public Router(Registry registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
        schedulers = new HashMap<>();
    }

    public static Router global() {
        return GLOBAL;
    }

    public synchronized List<AbstractScheduler<?>> schedulers() {
        return List.copyOf(schedulers.values());
    }

    public List<SchedulerLoad> operationalLoads(int routeLimit) {
        return schedulers().stream()
            .map(scheduler -> new SchedulerLoad(SchedulerKind.of(scheduler.getClass()), scheduler.operationalLoad(routeLimit)))
            .toList();
    }

    public synchronized void register(AbstractScheduler<?> scheduler) {
        Objects.requireNonNull(scheduler, "scheduler");
        AbstractScheduler<?> existing = schedulers.putIfAbsent(scheduler.getClass(), scheduler);
        if (existing != null) throw new IllegalStateException("Scheduler already registered for type=" + scheduler.getClass().getSimpleName());
    }

    public <T> CompletableFuture<T> submit(Class<?> type, Object route, String key, String name,
        JobPriority priority, java.util.function.Function<Job<T>, T> work) {
        return submitTracked(type, route, key, name, priority, work).future();
    }

    public record Submission<T>(long pid, CompletableFuture<T> future) {}

    public <T> Submission<T> submitTracked(Class<?> type, Object route, String key, String name,
        JobPriority priority, java.util.function.Function<Job<T>, T> work) {
        Objects.requireNonNull(work, "work");
        AbstractScheduler<?> scheduler;
        synchronized (this) {
            scheduler = schedulers.get(type);
        }
        if (scheduler == null) throw new IllegalArgumentException("No scheduler registered for type=" + type);
        if (!scheduler.acceptsRoute(route)) {
            throw new IllegalArgumentException("Invalid route for scheduler type=" + type + ": " + route);
        }
        Job<T> job = registry.create(type, route, key, name, priority, work);
        CompletableFuture<T> future = registry.future(job);
        long pid = registry.workPid(job);
        if (pid == job.pid()) {
            Runnable enqueue = () -> {
                try {
                    scheduler.enqueue(job);
                } catch (Throwable failure) {
                    registry.cancelled(job, failure);
                    registry.released(job);
                }
            };
            if (registry.claim(job))
                enqueue.run();
            else
                registry.awaitClaim(job, enqueue);
        } else {
            Job<?> source = registry.source(job);
            if (source != null) {
                if (source.scheduler() == SyncScheduler.class && source.key().startsWith("match:")) {
                    promote(source, job.priority());
                } else {
                    scheduler.promote(source, job.priority());
                }
            }
            registry.released(job);
        }
        RequestObservation.recordJob(pid);
        AtomicLong firstJob = Context.current().get(FIRST_JOB);
        if (firstJob != null)
            firstJob.compareAndSet(0, pid);
        return new Submission<>(pid, future);
    }

    private void promote(Job<?> job, JobPriority priority) {
        Job<?> source = registry.source(job);
        if (source != null) job = source;
        AbstractScheduler<?> scheduler;
        synchronized (this) {
            scheduler = schedulers.get(job.scheduler());
        }
        JobPriority before = job.priority();
        boolean promoted = scheduler != null && scheduler.promote(job, priority);
        if (!promoted) promoted = job.promote(priority);
        if (promoted) BotLogger.info("[Queue] Promoted key=" + job.key() + " route=" + job.route()
            + " " + before + " -> " + job.priority());
        for (Job<?> child : registry.children(job)) promote(child, priority);
    }
}
