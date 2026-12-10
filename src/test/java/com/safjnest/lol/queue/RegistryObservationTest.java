package com.safjnest.lol.queue;

import static org.junit.Assert.*;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

import com.safjnest.lol.queue.Registry.LiveState;
import com.safjnest.lol.queue.job.*;
import com.safjnest.lol.queue.scheduler.AbstractScheduler;
import com.safjnest.observability.metrics.JobMetrics;
import com.safjnest.spring.ObservationTestServer;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.config.MeterFilter;

public class RegistryObservationTest {

    @Test
    public void brokenMetricsDoNotInterruptSubmissionRetryOrCompletion() throws Exception {
        Registry jobs = new Registry(Clock.systemUTC());
        Router router = new Router(jobs);
        Fixture scheduler = new Fixture(jobs);
        router.register(scheduler);
        PrometheusMeterRegistry registry = metrics(jobs, router);
        Set<String> attempted = ConcurrentHashMap.newKeySet();
        Set<String> broken = Set.of("beebot.job.queue.wait", "beebot.jobs.completed",
            "beebot.jobs.deduplicated", "beebot.jobs.retries");
        registry.config().meterFilter(new MeterFilter() {
            @Override
            public Meter.Id map(Meter.Id id) {
                if (broken.contains(id.getName())) {
                    attempted.add(id.getName());
                    throw new IllegalStateException("metrics unavailable");
                }
                return id;
            }
        });
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        CompletableFuture<Integer> child = new CompletableFuture<>();
        try {
            Router.Submission<Integer> parent = router.submitTracked(Fixture.class, "one", "parent", "parent",
                JobPriority.NORMAL, job -> {
                    router.<Integer>submit(Fixture.class, "one", "child", "child", JobPriority.NORMAL, ignored -> 3)
                        .whenComplete((value, error) -> {
                            if (error == null) child.complete(value);
                            else child.completeExceptionally(error);
                        });
                    job.retry();
                    running.countDown();
                    await(finish);
                    return 2;
                });
            assertTrue(running.await(2, TimeUnit.SECONDS));
            Router.Submission<Integer> follower = router.submitTracked(Fixture.class, "one", "parent", "parent",
                JobPriority.NORMAL, ignored -> { throw new AssertionError("deduplicated job executed"); });
            assertEquals(parent.pid(), follower.pid());
            finish.countDown();
            assertEquals(Integer.valueOf(3), child.get(3, TimeUnit.SECONDS));
            assertEquals(Integer.valueOf(2), parent.future().get(3, TimeUnit.SECONDS));
            assertEquals(Integer.valueOf(2), follower.future().get(3, TimeUnit.SECONDS));
            Router.Submission<Integer> next = router.submitTracked(Fixture.class, "one", "parent", "parent",
                JobPriority.NORMAL, ignored -> 4);
            assertNotEquals(parent.pid(), next.pid());
            assertEquals(Integer.valueOf(4), next.future().get(3, TimeUnit.SECONDS));
            assertEquals(broken, attempted);
            assertEquals(1, jobs.jobDetail(parent.pid()).job().retries());
            ObservationTestServer.await(() -> scheduler.occupied() == 0 && jobs.activeJobs(40).isEmpty());
        } finally {
            finish.countDown();
            scheduler.shutdownDispatcher();
            registry.close();
        }
    }

    @Test
    public void doesNotKeepHistoryWhenObservabilityHasNoConsumer() {
        Registry jobs = new Registry(Clock.systemUTC());
        Job<Integer> job = jobs.create(Fixture.class, "one", "history", "history", JobPriority.NORMAL, ignored -> 3);
        CompletableFuture<Integer> result = jobs.future(job);
        assertTrue(jobs.started(job));
        jobs.execute(job);
        jobs.released(job);
        assertEquals(Integer.valueOf(3), result.join());
        assertNull(jobs.jobDetail(job.pid()));
        assertTrue(jobs.recentErrors(40).isEmpty());
    }

    @Test
    public void acceptsProgressBeyondTheOldActiveLimit() {
        Registry jobs = new Registry(Clock.systemUTC());
        Job<Void> job = jobs.create(Fixture.class, "one", "large-progress", "large", JobPriority.NORMAL, ignored -> null);
        for (long batch = 0; batch < 100; batch++)
            job.setWorkProgress(new ProgressScope("SOLO", null, null, 0L, batch), ProgressUnit.GAMES, 1, 2L);
        job.setWorkProgress(ProgressScope.GLOBAL, ProgressUnit.GAMES, 100, 200L);
        assertEquals(101, job.workProgress().size());
        Registry.JobDetail detail = jobs.jobDetail(job.pid());
        assertEquals(100, detail.progress().getFirst().work().current());
        assertTrue(detail.progressTruncated());
        assertFalse(detail.progressDetailsEvicted());
    }

    @Test
    public void deduplicatesConcurrentSubmissionsAndExpiresLiveCounts() throws Exception {
        Registry jobs = new Registry(Clock.systemUTC());
        Router router = new Router(jobs);
        Fixture scheduler = new Fixture(jobs);
        router.register(scheduler);
        PrometheusMeterRegistry registry = metrics(jobs, router);
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        AtomicInteger executed = new AtomicInteger();

        try (ExecutorService clients = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Router.Submission<Integer>>> results = new ArrayList<>();
            for (int i = 0; i < 12; i++)
                results.add(clients.submit(() -> router.submitTracked(Fixture.class, "one", "same", "private work",
                    JobPriority.NORMAL, job -> {
                        executed.incrementAndGet();
                        running.countDown();
                        await(finish);
                        job.retry();
                        job.done("completed");
                        job.failed("failed");
                        return 7;
                    })));

            Set<Long> pids = new HashSet<>();
            List<Router.Submission<Integer>> submissions = new ArrayList<>();
            try {
                for (Future<Router.Submission<Integer>> result : results) {
                    Router.Submission<Integer> submission = result.get(3, TimeUnit.SECONDS);
                    submissions.add(submission);
                    pids.add(submission.pid());
                }
                assertTrue(running.await(3, TimeUnit.SECONDS));
                assertEquals(1, pids.size());
                assertEquals(1, live(registry, "running"), 0);
                assertEquals(11, registry.get("beebot.jobs.deduplicated").counter().count(), 0);
            } finally {
                finish.countDown();
            }
            for (Router.Submission<Integer> submission : submissions)
                assertEquals(Integer.valueOf(7), submission.future().get(3, TimeUnit.SECONDS));

            ObservationTestServer.await(() -> scheduler.occupied() == 0);
            assertEquals(1, executed.get());
            assertEquals(0, live(registry, "running"), 0);
            assertEquals(0, live(registry, "waiting"), 0);
            assertEquals(1, registry.get("beebot.jobs.completed").tag("state", "completed").counter().count(), 0);
            assertEquals(1, registry.get("beebot.jobs.retries").counter().count(), 0);
            assertEquals(1, registry.get("beebot.jobs.outcomes").tag("outcome", "partial").counter().count(), 0);
            assertEquals(JobOutcome.PARTIAL, jobs.jobDetail(pids.iterator().next()).job().outcome());
            assertFalse(registry.scrape().contains("private work"));
            assertFalse(registry.scrape().contains("pid="));
        } finally {
            finish.countDown();
            scheduler.shutdownDispatcher();
            registry.close();
        }
    }

    @Test
    public void parentWaitsWithoutOccupyingItsWorkerAndPropagatesChildProgress() throws Exception {
        MutableClock clock = new MutableClock();
        Registry jobs = new Registry(clock);
        Router router = new Router(jobs);
        Fixture scheduler = new Fixture(jobs);
        router.register(scheduler);
        PrometheusMeterRegistry registry = metrics(jobs, router);
        CountDownLatch childWaiting = new CountDownLatch(1);
        CountDownLatch advance = new CountDownLatch(1);
        CountDownLatch childAdvanced = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);

        try {
            Router.Submission<Integer> parent = router.submitTracked(Fixture.class, "parent", "parent", "parent",
                JobPriority.NORMAL, job -> {
                    router.submit(Fixture.class, "child", "child", "child", JobPriority.BACKGROUND, child -> {
                        child.waitReason(JobWait.RATE_LIMIT);
                        childWaiting.countDown();
                        await(advance);
                        child.waitReason(JobWait.NONE);
                        child.setWorkProgress(ProgressScope.GLOBAL, ProgressUnit.GAMES, 10, 100L);
                        childAdvanced.countDown();
                        await(finish);
                        return 1;
                    });
                    return 2;
                });

            assertTrue(childWaiting.await(3, TimeUnit.SECONDS));
            ObservationTestServer.await(() -> jobs.jobDetail(parent.pid()).job().state() == JobState.WAITING_CHILDREN
                && scheduler.occupied() == 1);
            assertEquals(2, live(registry, "waiting"), 0);
            assertEquals(Long.valueOf(2), jobs.activeCounts().get(LiveState.WAITING));
            assertEquals(0, live(registry, "running"), 0);
            assertEquals(1, registry.get("beebot.workers.active").tag("scheduler", "other").gauge().value(), 0);
            clock.now.addAndGet(90_000);
            assertEquals(0, live(registry, "suspected_stall"), 0);
            advance.countDown();
            assertTrue(childAdvanced.await(3, TimeUnit.SECONDS));
            assertEquals(clock.millis(), jobs.jobDetail(parent.pid()).job().lastProgressAt());
            clock.now.addAndGet(60_000);
            assertEquals(1, live(registry, "suspected_stall"), 0);
            assertFalse(jobs.jobDetail(parent.pid()).job().suspectedStall());

            finish.countDown();
            assertEquals(Integer.valueOf(2), parent.future().get(3, TimeUnit.SECONDS));
            assertEquals(0, live(registry, "waiting"), 0);
        } finally {
            advance.countDown();
            finish.countDown();
            scheduler.shutdownDispatcher();
            registry.close();
        }
    }

    @Test
    public void cancelledQueuedWorkDoesNotExecuteAndParentCancellationRemainsTerminal() throws Exception {
        Registry jobs = new Registry(Clock.systemUTC());
        Router router = new Router(jobs);
        Fixture scheduler = new Fixture(jobs);
        router.register(scheduler);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger queuedExecuted = new AtomicInteger();

        try {
            Router.Submission<Integer> parent = router.submitTracked(Fixture.class, "same", "p", "p", JobPriority.NORMAL, job -> {
                router.submit(Fixture.class, "same", "c", "c", JobPriority.NORMAL, child -> queuedExecuted.incrementAndGet());
                started.countDown();
                await(release);
                return 1;
            });
            assertTrue(started.await(3, TimeUnit.SECONDS));
            assertEquals(1, scheduler.queued(JobPriority.NORMAL));
            jobs.shutdown("test shutdown");
            assertTrue(parent.future().isCancelled());
            assertEquals(JobState.CANCELLED, jobs.jobDetail(parent.pid()).job().state());
            release.countDown();
            ObservationTestServer.await(() -> scheduler.queued(JobPriority.NORMAL) == 0 && scheduler.occupied() == 0);
            assertEquals(0, queuedExecuted.get());
            assertEquals(0, jobs.activeJobs(40).size());
        } finally {
            release.countDown();
            scheduler.shutdownDispatcher();
        }
    }

    @Test
    public void reusesOneSchedulerSnapshotPerScrapeAndRefreshesItForTheNextScrape() {
        MutableClock clock = new MutableClock();
        Registry jobs = new Registry(clock);
        Job<Void> job = jobs.create(Fixture.class, "one", "metrics", "private", JobPriority.NORMAL, ignored -> null);
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try {
            JobMetrics metrics = new JobMetrics(registry, jobs, new Router(jobs));
            jobs.started(job);

            clock.reads.set(0);
            String running = metrics.scrape(() -> {
                job.waitReason(JobWait.RATE_LIMIT);
                return registry.scrape();
            });
            assertEquals(2, clock.reads.get()); // One collection and one wait transition.
            assertTrue(running.contains("beebot_jobs_active{scheduler=\"other\",state=\"running\"} 1.0"));
            assertTrue(running.contains("beebot_jobs_active{scheduler=\"other\",state=\"waiting\"} 0.0"));

            clock.reads.set(0);
            String waiting = metrics.scrape(registry::scrape);
            assertEquals(1, clock.reads.get());
            assertTrue(waiting.contains("beebot_jobs_active{scheduler=\"other\",state=\"running\"} 0.0"));
            assertTrue(waiting.contains("beebot_jobs_active{scheduler=\"other\",state=\"waiting\"} 1.0"));
        } finally {
            registry.close();
        }
    }

    @Test
    public void keepsScopedSnapshotsMonotoneAndBoundsCompletedScopes() throws Exception {
        MutableClock clock = new MutableClock();
        Registry jobs = new Registry(clock);
        Job<Void> job = jobs.create(Fixture.class, "one", "progress", "progress", JobPriority.NORMAL, task -> null);
        ProgressScope euw = new ProgressScope("SOLO", "EUW1", "GOLD", 1L, 3L);
        ProgressScope na = new ProgressScope("SOLO", "NA1", "GOLD", 1L, 3L);
        job.setWorkProgress(ProgressScope.GLOBAL, ProgressUnit.GAMES, 0, null);
        job.setWorkProgress(euw, ProgressUnit.GAMES, 0, 100L, WorkPhase.FETCHING);
        job.setWorkProgress(na, ProgressUnit.GAMES, 0, 50L);
        clock.now.addAndGet(1_000);

        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            workers.submit(() -> job.setWorkProgress(euw, ProgressUnit.GAMES, 10, 100L)).get();
            workers.submit(() -> job.setWorkProgress(na, ProgressUnit.GAMES, 20, 50L)).get();
            workers.submit(() -> job.setWorkProgress(ProgressScope.GLOBAL, ProgressUnit.GAMES, 30, null)).get();
        }
        job.addPhysicalWork(euw, ProgressUnit.GAMES, 20);
        WorkProgress beforeRetry = job.workProgress().get(new ProgressKey(euw, ProgressUnit.GAMES));
        job.setWorkProgress(euw, ProgressUnit.GAMES, 3, 100L);
        WorkProgress work = job.workProgress().get(new ProgressKey(euw, ProgressUnit.GAMES));
        assertSame(beforeRetry, work);
        assertEquals(10, work.current());
        assertEquals(20, work.physical());
        assertEquals(WorkPhase.FETCHING, work.phase());
        assertEquals(Double.valueOf(10), work.percent());
        assertEquals(Long.valueOf(9), work.etaSeconds(work.perSecond()));
        WorkProgress global = job.workProgress().get(new ProgressKey(ProgressScope.GLOBAL, ProgressUnit.GAMES));
        assertNull(global.total());
        assertNull(global.percent());
        assertNull(global.etaSeconds(global.perSecond()));

        ProgressScope queue = new ProgressScope("SOLO", null, null, null, null);
        ProgressScope group = new ProgressScope("SOLO", null, null, 2L, null);
        job.finishWorkProgress(ProgressScope.GLOBAL, ProgressUnit.GAMES);
        job.setWorkProgress(queue, ProgressUnit.GAMES, 150, 150L);
        job.finishWorkProgress(queue, ProgressUnit.GAMES);
        job.setWorkProgress(group, ProgressUnit.GAMES, 150, 150L);
        job.finishWorkProgress(group, ProgressUnit.GAMES);
        for (long batch = 0; batch < 150; batch++) {
            ProgressScope scope = new ProgressScope("SOLO", null, null, 2L, batch);
            job.setWorkProgress(scope, ProgressUnit.GAMES, 1, 1L);
            job.finishWorkProgress(scope, ProgressUnit.GAMES);
        }
        assertEquals(20, job.workProgress().size());
        assertEquals(20, job.workProgress().get(new ProgressKey(na, ProgressUnit.GAMES)).current());
        assertTrue(job.workProgress().get(new ProgressKey(ProgressScope.GLOBAL, ProgressUnit.GAMES)).finished());
        assertEquals(150, job.workProgress().get(new ProgressKey(queue, ProgressUnit.GAMES)).current());
        assertTrue(job.workProgress().get(new ProgressKey(group, ProgressUnit.GAMES)).finished());

        ProgressScope oldBatch = new ProgressScope("SOLO", null, null, 2L, 0L);
        long lastProgress = job.lastProgressAt();
        clock.now.addAndGet(1000);
        job.retry();
        job.setWorkProgress(oldBatch, ProgressUnit.GAMES, 1, 1L);
        job.addPhysicalWork(oldBatch, ProgressUnit.GAMES, 1);
        job.finishWorkProgress(oldBatch, ProgressUnit.GAMES);
        assertFalse(job.workProgress().containsKey(new ProgressKey(oldBatch, ProgressUnit.GAMES)));
        assertEquals(lastProgress, job.lastProgressAt());
        assertEquals(1, job.retries());
        Registry.JobDetail detail = jobs.jobDetail(job.pid());
        assertFalse(detail.progressTruncated());
        assertTrue(detail.progressDetailsEvicted());
    }

    @Test
    public void preservesCallbackFailureUntilTheBodyAndCallbackAreFinished() {
        Registry jobs = new Registry(Clock.systemUTC());
        jobs.observe(null, true);
        Job<Integer> job = jobs.create(Fixture.class, "one", "callback", "private",
            JobPriority.NORMAL, task -> {
                jobs.retain(task);
                assertThrows(IllegalStateException.class, () -> jobs.resume(task, () -> {
                    throw new IllegalStateException("private failure");
                }));
                return 1;
            });

        jobs.started(job);
        CompletableFuture<Integer> future = jobs.future(job);
        assertEquals(Integer.valueOf(1), jobs.execute(job));
        assertTrue(future.isCompletedExceptionally());
        assertEquals(JobState.FAILED, jobs.jobDetail(job.pid()).job().state());
        assertEquals(JobOutcome.FAILED, jobs.recentErrors(1).getFirst().outcome());
        assertNull(jobs.recentErrors(1).getFirst().name());
        jobs.released(job);
        assertEquals(Long.valueOf(0), jobs.activeCounts().get(LiveState.RUNNING));
        jobs.observe(null, false);
        assertNull(jobs.jobDetail(job.pid()));
    }

    private static double live(PrometheusMeterRegistry registry, String state) {
        return registry.get("beebot.jobs.active").tags("state", state, "scheduler", "other").gauge().value();
    }

    private static PrometheusMeterRegistry metrics(Registry jobs, Router router) {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        jobs.observe(new JobMetrics(registry, jobs, router), true);
        return registry;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS))
                throw new AssertionError("latch timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private static final class Fixture extends AbstractScheduler<String> {
        private Fixture(Registry jobs) {
            super("fixture", "fixture shutdown", jobs);
        }
        @Override protected String routeName(String route) { return route; }
        @Override protected String workerThreadName(String route) { return "fixture-" + route; }
        @Override protected String routeForJob(Object route) { return (String) route; }
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong now = new AtomicLong(100_000);
        private final AtomicInteger reads = new AtomicInteger();
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() {
            reads.incrementAndGet();
            return Instant.ofEpochMilli(now.get());
        }
    }
}
