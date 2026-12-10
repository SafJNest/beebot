package com.safjnest.lol.queue.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Predicate;

import com.safjnest.lol.queue.Registry;
import com.safjnest.lol.queue.job.Job;
import com.safjnest.lol.queue.job.JobPriority;
import com.safjnest.lol.queue.worker.JobQueue;
import com.safjnest.lol.queue.worker.JobWorker;
import com.safjnest.lol.model.status.SchedulerStatus;
import com.safjnest.lol.model.status.QueueStatus;
import com.safjnest.lol.model.status.RunStatus;
import com.safjnest.lol.model.status.JobStatus;

public abstract class AbstractScheduler<R> {

    private final String id;
    private final Registry registry;
    private final Object lifecycleLock;
    private final ConcurrentMap<Long, Job<?>> tasks;
    private final ConcurrentMap<Long, R> taskQueues;
    private final ConcurrentMap<R, JobQueue> queues;
    private final ConcurrentMap<R, JobWorker<R>> workers;
    private final List<R> routeOrder;
    private final String shutdownReason;

    protected AbstractScheduler(String id, String shutdownReason) {
        this(id, shutdownReason, Registry.instance());
    }

    protected AbstractScheduler(String id, String shutdownReason, Registry registry) {
        this.id = Objects.requireNonNull(id, "id");
        this.registry = Objects.requireNonNull(registry, "registry");
        lifecycleLock = new Object();
        tasks = new ConcurrentHashMap<>();
        taskQueues = new ConcurrentHashMap<>();
        queues = new ConcurrentHashMap<>();
        workers = new ConcurrentHashMap<>();
        routeOrder = new ArrayList<>();
        this.shutdownReason = Objects.requireNonNull(shutdownReason, "shutdownReason");
    }

    protected abstract String routeName(R route);

    protected abstract String workerThreadName(R route);

    protected abstract R routeForJob(Object route);

    protected R queueFor(R route) {
        return route;
    }

    public boolean acceptsRoute(Object route) {
        try {
            routeForJob(route);
            return true;
        } catch (RuntimeException exception) {
            return false;
        }
    }

    public JobStatus status(Job<?> job) {
        return registry.status(job);
    }

    protected void onQueued(Job<?> job) {
    }

    protected void onStarted(Job<?> job) {
    }

    protected void onBodyCompleted(Job<?> job) {
    }

    protected void onBodyFailed(Job<?> job, Throwable failure) {
    }

    protected final Object lifecycleLock() {
        return lifecycleLock;
    }

    protected final int load(R route) {
        JobWorker<R> worker = workers.get(route);
        return worker == null ? 0 : worker.load();
    }

    protected final boolean hasIncompleteTask(R queueRoute, Predicate<Job<?>> filter) {
        for (Job<?> job : tasks.values()) {
            if (Objects.equals(taskQueues.get(job.pid()), queueRoute) && !registry.bodyFinished(job) && filter.test(job)) return true;
        }
        return false;
    }

    public <T> void enqueue(Job<T> job) {
        R route = routeForJob(job.route());
        synchronized (lifecycleLock) {
            R queueRoute = queueFor(route);
            registerRoute(queueRoute);
            tasks.put(job.pid(), job);
            taskQueues.put(job.pid(), queueRoute);
            queue(queueRoute).offer(job);
            onQueued(job);
        }
    }

    public final boolean promote(Job<?> job, JobPriority priority) {
        if (job == null || priority == null) return false;
        synchronized (lifecycleLock) {
            R queueRoute = taskQueues.get(job.pid());
            if (tasks.get(job.pid()) != job || queueRoute == null) return false;
            return queue(queueRoute).promote(job, priority);
        }
    }

    protected final void registerRoutes(Iterable<R> routes) {
        synchronized (lifecycleLock) {
            for (R route : routes) registerRoute(route);
        }
    }

    public final void shutdownDispatcher() {
        List<JobWorker<R>> stoppedWorkers;
        synchronized (lifecycleLock) {
            stoppedWorkers = workersInOrder();
            for (JobWorker<R> worker : stoppedWorkers) worker.requestStop();
            for (JobQueue queue : queues.values()) for (Job<?> job : queue.drain()) cancel(job);
            tasks.clear();
            taskQueues.clear();
            workers.clear();
            routeOrder.clear();
            queues.clear();
        }
        for (JobWorker<R> worker : stoppedWorkers) worker.awaitStopped();
    }

    public record QueueLoad(String route, int capacity, int occupied, Map<JobPriority, Integer> queued) {}

    public record Load(int capacity, int occupied, Map<JobPriority, Integer> queued, List<QueueLoad> queues) {}

    public Load operationalLoad(int limit) {
        List<QueueLoad> result = new ArrayList<>();
        Map<JobPriority, Integer> depths = new EnumMap<>(JobPriority.class);
        for (JobPriority priority : JobPriority.values())
            depths.put(priority, 0);
        int capacity = 0;
        int occupied = 0;
        for (Map.Entry<R, JobWorker<R>> entry : workers.entrySet()) {
            JobWorker<R> worker = entry.getValue();
            int available = worker.availableForWork() ? 1 : 0;
            int busy = worker.occupied() ? 1 : 0;
            Map<JobPriority, Integer> queued = worker.queueDepths();
            capacity += available;
            occupied += busy;
            queued.forEach((priority, count) -> depths.merge(priority, count, Integer::sum));
            if (limit > 0)
                result.add(new QueueLoad(routeName(entry.getKey()), available, busy, queued));
        }
        List<QueueLoad> routes = result.stream().sorted(java.util.Comparator.comparing(QueueLoad::route)).limit(limit).toList();
        return new Load(capacity, occupied, Map.copyOf(depths), routes);
    }

    public int occupied() {
        return (int) workers.values().stream().filter(JobWorker::occupied).count();
    }

    public int queued(JobPriority priority) {
        return workers.values().stream().mapToInt(worker -> worker.queued(priority)).sum();
    }

    public final SchedulerStatus snapshot() {
        synchronized (lifecycleLock) {
            List<QueueStatus> statuses = new ArrayList<>();
            for (R route : routeOrder) {
                JobWorker<R> worker = workers.get(route);
                if (worker != null) statuses.add(new QueueStatus(routeName(route), worker.status()));
            }
            List<RunStatus> runStatuses = new ArrayList<>();
            runStatuses.addAll(registry.runs(getClass()));
            runStatuses.sort((left, right) -> left.queuedAt().compareTo(right.queuedAt()));
            return new SchedulerStatus(id, List.copyOf(statuses), List.copyOf(runStatuses));
        }
    }

    // ============================================================================

    public final Throwable execute(Job<?> job, R queueRoute, int worker) {
        try {
            if (!registry.started(job))
                return null;
            onStarted(job);
            registry.execute(job);
            onBodyCompleted(job);
            return null;
        } catch (Throwable failure) {
            registry.failed(job, failure);
            onBodyFailed(job, failure);
            return failure;
        } finally {
            tasks.remove(job.pid(), job);
            taskQueues.remove(job.pid());
        }
    }

    public final void workerReleased(Job<?> job) {
        registry.released(job);
    }

    private void registerRoute(R route) {
        if (workers.containsKey(route)) return;
        JobQueue queue = new JobQueue();
        JobWorker<R> worker = new JobWorker<>(this, route, routeOrder.size() + 1, queue);
        queues.put(route, queue);
        workers.put(route, worker);
        routeOrder.add(route);
        worker.start(workerThreadName(route));
    }

    private JobQueue queue(R route) {
        JobQueue queue = queues.get(route);
        if (queue == null) throw new IllegalStateException("Missing queue for route=" + route);
        return queue;
    }

    private List<JobWorker<R>> workersInOrder() {
        List<JobWorker<R>> result = new ArrayList<>();
        for (R route : routeOrder) {
            JobWorker<R> worker = workers.get(route);
            if (worker != null) result.add(worker);
        }
        return result;
    }

    private void cancel(Job<?> job) {
        tasks.remove(job.pid(), job);
        taskQueues.remove(job.pid());
        registry.cancelled(job, new java.util.concurrent.CancellationException(shutdownReason));
        registry.released(job);
    }
}
