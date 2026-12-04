package com.safjnest.lol.queue.scheduler;

import java.util.Map;
import java.util.concurrent.locks.Lock;

import com.safjnest.status.log.BotLogger;

import no.stelar7.api.r4j.basic.calling.DataCall;
import no.stelar7.api.r4j.basic.calling.DataCallBuilder;
import no.stelar7.api.r4j.basic.constants.api.URLEndpoint;
import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.api.regions.RegionShard;
import no.stelar7.api.r4j.basic.constants.types.ApiKeyType;
import no.stelar7.api.r4j.basic.ratelimiting.BurstRateLimiter;
import no.stelar7.api.r4j.basic.ratelimiting.RateLimit;
import no.stelar7.api.r4j.basic.ratelimiting.RateLimiter;

public final class RiotScheduler extends AbstractScheduler<LeagueShard> {

    private static final long DEFAULT_REQUEST_INTERVAL_MILLIS = 1_200;
    private static final RiotScheduler INSTANCE = new RiotScheduler();
    private static volatile boolean loggingEnabled;

    private RiotScheduler() {
        super("riot", "Riot request cancelled during shutdown");
    }

    public static AbstractScheduler<LeagueShard> scheduler() {
        return INSTANCE;
    }

    public static synchronized boolean toggleLogging() {
        loggingEnabled = !loggingEnabled;
        return loggingEnabled;
    }

    public static boolean isLoggingEnabled() {
        return loggingEnabled;
    }

    public static void shutdown() {
        log("Shutting down queue");
        INSTANCE.shutdownDispatcher();
    }

    public static com.safjnest.lol.model.status.SchedulerStatus status() {
        return INSTANCE.snapshot();
    }

    public static long minimumRequestSpacing(LeagueShard shard, URLEndpoint... endpoints) {
        RegionShard region = shard.toRegionShard();
        // R4J updates these limiters from Riot's response headers under this lock.
        Lock lock = DataCallBuilder.getGlobalLock();
        lock.lock();
        try {
            Map<?, RateLimiter> limits = DataCall.getLimiter(ApiKeyType.LOL).getOrDefault(region, Map.of());
            long application = requestSpacing(limits.get(region));
            if (application == 0) application = DEFAULT_REQUEST_INTERVAL_MILLIS;

            long spacing = application * endpoints.length;
            for (URLEndpoint endpoint : endpoints)
                spacing = Math.max(spacing, requestSpacing(limits.get(endpoint)));
            return spacing;
        } finally {
            lock.unlock();
        }
    }

    // ============================================================================

    @Override
    protected String routeName(LeagueShard shard) {
        return shard.name();
    }

    @Override
    protected String workerThreadName(LeagueShard shard) {
        return "r4j-" + shard.name().toLowerCase() + "-";
    }

    @Override
    protected LeagueShard routeForJob(Object route) {
        if (route instanceof LeagueShard shard && shard != LeagueShard.UNKNOWN) return shard;
        throw new IllegalArgumentException("Riot jobs require a LeagueShard");
    }

    @Override
    protected void onQueued(com.safjnest.lol.queue.job.Job<?> job) {
        log("Queued " + job.priority() + " request key=" + job.key());
    }

    @Override
    protected void onStarted(com.safjnest.lol.queue.job.Job<?> job) {
        log("Started " + job.priority() + " request key=" + job.key());
    }

    @Override
    protected void onBodyCompleted(com.safjnest.lol.queue.job.Job<?> job) {
        log("Released worker key=" + job.key());
    }

    @Override
    protected void onBodyFailed(com.safjnest.lol.queue.job.Job<?> job, Throwable failure) {
        log("Failed request key=" + job.key() + " error=" + failure.getClass().getSimpleName()
            + (failure.getMessage() == null ? "" : ": " + failure.getMessage()));
    }

    private static long requestSpacing(RateLimiter limiter) {
        if (!(limiter instanceof BurstRateLimiter observed)) return 0;
        long spacing = 0;
        for (RateLimit limit : observed.getLimits()) {
            if (limit.getPermits() > 0)
                spacing = Math.max(spacing, Math.ceilDiv(limit.getTimeframeInMS(), limit.getPermits()));
        }
        return spacing;
    }

    private static void log(String message) {
        if (loggingEnabled) BotLogger.info("[RiotScheduler] " + message);
    }
}
