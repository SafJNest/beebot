package com.safjnest.lol.tracker;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;

import com.safjnest.App;
import com.safjnest.bot.Chronos.ChronoTask;
import com.safjnest.lol.service.RankService;
import com.safjnest.status.log.BotLogger;
import com.safjnest.lol.queue.job.Job;
import com.safjnest.lol.queue.job.JobWait;
import com.safjnest.utils.TimeConstant;

import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;

public final class TrackerScheduler {

    private static final long TRACKING_INTERVAL = TimeConstant.MINUTE * 10;

    private static volatile boolean started;
    private static volatile boolean cronScheduled;
    private static CompletableFuture<Void> tracking;

    private static volatile boolean trackingEnabled = !App.isTesting();

    private TrackerScheduler() {}

    public static synchronized void start() {
        if (started) return;
        started = true;
        scheduleIfEnabled();
    }

    public static synchronized boolean toggleTracking() {
        return trackingEnabled = !trackingEnabled;
    }

    public static synchronized void scheduleIfEnabled() {
        if (cronScheduled || !trackingEnabled) return;
        cronScheduled = true;

        ChronoTask track = TrackerScheduler::retrieveSummoners;
        track.scheduleAtFixedRate(0, TRACKING_INTERVAL, TimeUnit.MILLISECONDS);

        ChronoTask retrieveHighEloEntries = TrackerScheduler::retrieveHighEloEntries;
        retrieveHighEloEntries.scheduleAtFixedRate(TimeConstant.MINUTE * 5, TimeConstant.HOUR, TimeUnit.MILLISECONDS);
    }

    public static synchronized void retrieveSummoners() {
        long nextUpdate = System.currentTimeMillis() + TRACKING_INTERVAL;
        tracking = Tracker.retrieveSummoners();
        tracking.whenComplete((ignored, failure) -> {
            BotLogger.info("[LPTracker] Tracking finished. Next update at " + new java.util.Date(nextUpdate));
        });
    }

    public static void awaitTracking(Job<?> job) {
        JobWait previous = job.waitReason();
        try {
            submitWhenTrackingIdle(() -> {
                job.phase("WAITING_FOR_TRACKER");
                job.waitReason(JobWait.DEPENDENCY);
            }, () -> null);
        } finally {
            job.waitReason(previous);
        }
    }

    public static <T> T submitWhenTrackingIdle(Runnable onPause, Supplier<T> submit) {
        while (true) {
            CompletableFuture<Void> current;
            synchronized (TrackerScheduler.class) {
                current = tracking;
                if (current == null || current.isDone()) return submit.get();
            }
            onPause.run();
            try {
                current.get();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for the tracker", exception);
            } catch (ExecutionException | CancellationException ignored) {
            }
        }
    }

    public static void retrieveSampleGames(GameQueueType queue) {
        Tracker.retrieveSampleGames(queue);
    }

    public static void retrieveHighEloEntries() {
        RankService.enqueueRankEntries(true, false);
    }

    public static void retrieveAllEntries() {
        RankService.enqueueRankEntries(false, true);
    }
}
