package com.safjnest.lol.queue.scheduler;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.safjnest.exception.Exception.Type;
import com.safjnest.bot.Chronos;
import com.safjnest.bot.Chronos.ChronoTask;
import com.safjnest.config.Settings;
import com.safjnest.database.nosql.AnalyticsRefresh.ProfileSection;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.arena.ArenaItemCatalog;
import com.safjnest.lol.model.summoner.Summoner;
import com.safjnest.lol.queue.QueueHandler;
import com.safjnest.lol.queue.Router;
import com.safjnest.lol.queue.Router.Submission;
import com.safjnest.lol.queue.job.Job;
import com.safjnest.lol.queue.job.JobPriority;
import com.safjnest.lol.queue.job.ProgressScope;
import com.safjnest.lol.service.ChampionService;
import com.safjnest.lol.service.ChampionService.RefreshMode;
import com.safjnest.lol.service.ProfileService;
import com.safjnest.lol.service.ProfileRecordService;
import com.safjnest.lol.utils.PatchUtils;
import com.safjnest.status.log.BotLogger;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;

public final class ComputeScheduler extends AbstractScheduler<DatabaseWorkerType> {

    private static final ComputeScheduler INSTANCE = new ComputeScheduler();
    private static final ConcurrentMap<String, ChampionMatrixRequest> CHAMPION_MATRICES = new ConcurrentHashMap<>();
    private static final ProfileService PROFILE_SERVICE = new ProfileService();
    private static final ProfileRecordService PROFILE_RECORD_SERVICE = new ProfileRecordService();
    private static final ChampionService CHAMPION_SERVICE = new ChampionService();
    private static final Logger CHAMPION_LOG = LoggerFactory.getLogger("ChampionJob");
    private static final int CHAMPION_FAILURE_LIMIT = 128;
    private static final long CHAMPION_RETRY_MS = 30_000;
    private static final Map<String, ChampionFailure> CHAMPION_FAILURES = new LinkedHashMap<>();

    private static final CompletableFuture<Void> VOID = CompletableFuture.completedFuture(null);
    private static final CompletableFuture<Boolean> NOT_SCHEDULED = CompletableFuture.completedFuture(false);
    private static ScheduledFuture<?> championRefreshTimer;

    private ComputeScheduler() {
        super("compute", "Compute request cancelled during shutdown");
        registerRoutes(List.of(DatabaseWorkerType.PROFILE, DatabaseWorkerType.PROFILE_2, DatabaseWorkerType.CHAMPION, DatabaseWorkerType.MONGO));
    }

    public static AbstractScheduler<DatabaseWorkerType> scheduler() {
        return INSTANCE;
    }

    public static CompletableFuture<Boolean> startChampionArena(Filter filter, ArenaItemCatalog catalog) {
        return startChampionArena(filter, catalog, CHAMPION_SERVICE);
    }

    static CompletableFuture<Boolean> startChampionArena(Filter filter, ArenaItemCatalog catalog,
            ChampionService service) {
        Filter snapshot = ChampionService.arenaFilterSnapshot(filter);
        Objects.requireNonNull(catalog, "Detached catalog for the requested patch required");
        Objects.requireNonNull(service);
        String key = "champion-arena:" + snapshot.toKey();
        String name = "champion arena champion=" + snapshot.champion()
            + " patch=" + snapshot.patch() + " shard=" + (snapshot.region() == null ? "ALL" : snapshot.region().name());
        return submit(DatabaseWorkerType.CHAMPION, JobPriority.BACKGROUND, key, name,
            job -> {
                job.context(snapshot.patch(), progressScope(snapshot), snapshot.champion());
                return service.refreshArena(snapshot, catalog, job);
            });
    }

    public static CompletableFuture<Boolean> startProfileStatistics(Summoner summoner, Filter filter) {
        return startProfileStatistics(summoner, filter, false);
    }

    public static CompletableFuture<Boolean> startProfileStatistics(
        Summoner summoner,
        Filter filter,
        boolean rebuild
    ) {
        return startProfileStatistics(summoner, filter, rebuild, JobPriority.NORMAL);
    }

    public static CompletableFuture<Boolean> startStaleProfileStatistics(Summoner summoner, Filter filter) {
        return startProfileStatistics(summoner, filter, false, JobPriority.BACKGROUND);
    }

    public static CompletableFuture<Boolean> startProfileRecords(
        String puuid,
        LeagueShard shard,
        Filter filter,
        boolean rebuild
    ) {
        if (puuid == null || puuid.isBlank() || shard == null || filter == null) return NOT_SCHEDULED;
        Filter requestFilter = Filter.fromStateKey(filter.toStateKey());
        String key = "profile-records:" + puuid + ":" + requestFilter.toSummonerKey() + (rebuild ? ":full" : "");
        String name = "profile records " + (rebuild ? "rebuild " : "") + "puuid=" + puuid;
        return submit(DatabaseWorkerType.PROFILE, JobPriority.NORMAL, key, name,
            ignored -> generateProfileRecords(puuid, shard, requestFilter, rebuild));
    }

    public static CompletableFuture<Boolean> startProfileMatchups(
        String puuid,
        LeagueShard shard,
        Filter filter
    ) {
        return startProfileMatchups(puuid, shard, filter, JobPriority.NORMAL);
    }

    public static CompletableFuture<Boolean> startStaleProfileMatchups(
        String puuid,
        LeagueShard shard,
        Filter filter
    ) {
        return startProfileMatchups(puuid, shard, filter, JobPriority.BACKGROUND);
    }

    public static CompletableFuture<Boolean> startProfileActivity(
        String puuid,
        LeagueShard shard,
        Filter filter
    ) {
        return startProfileActivity(puuid, shard, filter, JobPriority.NORMAL);
    }

    public static CompletableFuture<Boolean> startStaleProfileActivity(
        String puuid,
        LeagueShard shard,
        Filter filter
    ) {
        return startProfileActivity(puuid, shard, filter, JobPriority.BACKGROUND);
    }

    public static CompletableFuture<Boolean> refreshProfile(
        Summoner summoner,
        LeagueShard shard
    ) {
        if (summoner == null || summoner.puuid() == null || summoner.puuid().isBlank() || shard == null) {
            return NOT_SCHEDULED;
        }
        String puuid = summoner.puuid();
        String key = profileRefreshKey(puuid);
        String name = "profile refresh puuid=" + puuid;
        return submit(DatabaseWorkerType.PROFILE, JobPriority.IMMEDIATE, key, name,
            ignored -> refreshProfile(puuid, shard));
    }

    public record ChampionWork(List<Long> jobIds, CompletableFuture<?> future) {}

    public static ChampionWork startChampionData(Filter filter, boolean stats, boolean build) {
        Filter snapshot = ChampionService.dataFilter(filter);
        synchronized (INSTANCE.lifecycleLock()) {
            ChampionMatrixRequest existing = CHAMPION_MATRICES.get(championStatsMatrixKey(snapshot.patch(), snapshot.queue()));
            if (!stats) {
                Submission<?> submission = existing != null && existing.includesBuild(snapshot)
                    ? existing.submission() : startChampionBuild(snapshot);
                return work(submission);
            }
            if (existing != null && build && !existing.tryAddBuild(snapshot)) {
                Submission<?> matrix = existing.submission();
                Submission<?> standalone = startChampionBuild(snapshot);
                return new ChampionWork(List.of(matrix.pid(), standalone.pid()),
                    CompletableFuture.allOf(matrix.future(), standalone.future()));
            }
            return work(enqueueChampionStatsMatrix(snapshot.patch(), snapshot.queue(), build ? snapshot : null));
        }
    }

    private static ChampionWork work(Submission<?> submission) {
        return new ChampionWork(List.of(submission.pid()), submission.future());
    }

    public static CompletableFuture<Void> enqueueChampionDataRefresh() {
        return enqueueChampionNightly(new Filter().patch()).future();
    }

    public static CompletableFuture<Void> enqueueChampionDataRefresh(String patch) {
        return rebuildChampions(Filter.championBuild(0, patch, null), RefreshMode.ALL).future();
    }

    private static Submission<Void> enqueueChampionNightly(String patch) {
        return submitChampion("champion-data-refresh:" + patch, "champion data refresh patch=" + patch,
            JobPriority.BACKGROUND, job -> {
                job.context(patch, ProgressScope.GLOBAL);
                CHAMPION_SERVICE.refresh(patch, false, job);
                return null;
            });
    }

    public static Submission<Void> rebuildChampions(Filter scope, RefreshMode mode) {
        Filter snapshot = mode == RefreshMode.STATS
            ? Filter.championBuild(0, scope.patch(), scope.queue()) : ChampionService.dataFilter(scope);
        String key = "champion-data-refresh:" + snapshot.patch() + ":full:" + mode.name() + ":" + snapshot.toKey();
        return submitChampion(key, "champion " + mode.name() + " FULL patch=" + snapshot.patch(),
            JobPriority.BACKGROUND, job -> {
                job.context(snapshot.patch(), progressScope(snapshot), snapshot.champion());
                CHAMPION_SERVICE.rebuild(snapshot, mode, job);
                return null;
            });
    }

    public static Submission<ChampionService.TierRebuildResult> rebuildChampionTiers(String patch) {
        String selection = patch == null ? "all" : patch;
        return submitChampion("champion-data-refresh:tiers:" + selection, "champion tier rebuild patch=" + selection,
            JobPriority.BACKGROUND, job -> {
                job.context(patch, ProgressScope.GLOBAL);
                return CHAMPION_SERVICE.rebuildTiers(patch, job);
            });
    }

    public static Submission<Boolean> rebuildProfile(String puuid, LeagueShard shard, ProfileSection section) {
        String selection = section == null ? "all" : section.name();
        QueueHandler.start();
        return Router.global().submitTracked(ComputeScheduler.class, DatabaseWorkerType.PROFILE,
            profileRefreshKey(puuid) + ":full:" + selection, "profile FULL " + selection + " puuid=" + puuid,
            JobPriority.BACKGROUND, job -> {
                job.phase("FULL_" + selection);
                job.currentItem(selection);
                try {
                    if (!PROFILE_SERVICE.rebuildProfile(shard, puuid, section)) {
                        job.missing(selection);
                        return false;
                    }
                    ProfileService.invalidate(puuid, shard);
                    job.done(selection);
                    return true;
                } catch (RuntimeException failure) {
                    job.failed(selection);
                    throw failure;
                }
            });
    }

    public static synchronized void startChampionRefresh(Settings.Runtime runtime) {
        Settings.ChampionRefresh settings = runtime.championRefresh();
        if (championRefreshTimer == null && settings.enabledIn(runtime.testing()))
            scheduleChampionRefresh(LocalTime.parse(settings.time()), ZoneId.of(settings.zone()));
    }

    private static void scheduleChampionRefresh(LocalTime time, ZoneId zone) {
        Instant now = Instant.now();
        Instant next = Chronos.nextDailyRun(now, time, zone);
        ChronoTask task = () -> {
            synchronized (ComputeScheduler.class) {
                if (championRefreshTimer == null)
                    return;
                scheduleChampionRefresh(time, zone);
            }
            try {
                enqueueChampionDataRefresh();
            } catch (RuntimeException failure) {
                CHAMPION_LOG.warn("Could not enqueue nightly champion refresh", failure);
            }
        };
        championRefreshTimer = task.schedule(Duration.between(now, next).toNanos(), TimeUnit.NANOSECONDS);
        CHAMPION_LOG.info("Next nightly champion refresh at {}", next.atZone(zone));
    }

    public static CompletableFuture<ChampionService.MatrixRefreshResult> enqueueChampionStatsMatrix(
        String patch,
        GameQueueType queue
    ) {
        if (patch == null || patch.isBlank() || queue == null)
            return CompletableFuture.completedFuture(new ChampionService.MatrixRefreshResult(0, 0, 0, 0, 0));
        return enqueueChampionStatsMatrix(patch, queue, null).future();
    }

    public static CompletableFuture<Void> enqueueRecentChampionStatsMatrices(GameQueueType queue) {
        if (queue == null) return VOID;
        List<String> patches = PatchUtils.getRecentPatches(3);
        if (patches.isEmpty()) return VOID;
        List<CompletableFuture<ChampionService.MatrixRefreshResult>> futures = new ArrayList<>();
        for (int index = 0; index < patches.size(); index++) {
            CompletableFuture<ChampionService.MatrixRefreshResult> future = enqueueChampionStatsMatrix(patches.get(index), queue);
            futures.add(future);
        }
        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));
    }

    public static void shutdown() {
        synchronized (ComputeScheduler.class) {
            if (championRefreshTimer != null) {
                championRefreshTimer.cancel(false);
                championRefreshTimer = null;
            }
        }
        INSTANCE.shutdownDispatcher();
    }

    public static com.safjnest.lol.model.status.SchedulerStatus status() {
        return INSTANCE.snapshot();
    }

    // ============================================================================

    @Override
    protected String routeName(DatabaseWorkerType route) {
        return switch (route) {
            case PROFILE -> "profile";
            case PROFILE_2 -> "profile-2";
            case CHAMPION -> "champion";
            case MONGO -> "mongo";
        };
    }

    @Override
    protected String workerThreadName(DatabaseWorkerType route) {
        return switch (route) {
            case PROFILE -> "lol-db-profile-worker-";
            case PROFILE_2 -> "lol-db-profile-2-worker-";
            case CHAMPION -> "lol-db-champion-worker-";
            case MONGO -> "lol-db-mongo-worker-";
        };
    }

    @Override
    protected DatabaseWorkerType routeForJob(Object route) {
        if (route instanceof DatabaseWorkerType workerType) return workerType;
        throw new IllegalArgumentException("Compute jobs require a DatabaseWorkerType");
    }

    @Override
    protected DatabaseWorkerType queueFor(DatabaseWorkerType route) {
        if (route == DatabaseWorkerType.CHAMPION) return DatabaseWorkerType.CHAMPION;
        if (route == DatabaseWorkerType.MONGO) return DatabaseWorkerType.MONGO;
        if (route == DatabaseWorkerType.PROFILE_2) return DatabaseWorkerType.PROFILE_2;
        return profileQueue(
            load(DatabaseWorkerType.PROFILE),
            load(DatabaseWorkerType.PROFILE_2),
            load(DatabaseWorkerType.CHAMPION),
            load(DatabaseWorkerType.MONGO),
            championReserved()
        );
    }

    @Override
    protected void onBodyFailed(com.safjnest.lol.queue.job.Job<?> job, Throwable failure) {
        try {
            BotLogger.error("Database task failed for key=" + job.key()
                + " message=" + failure.getMessage());
        } catch (Throwable ignored) {
        }
    }

    private static CompletableFuture<Boolean> startProfileStatistics(
        Summoner summoner,
        Filter filter,
        boolean rebuild,
        JobPriority priority
    ) {
        if (summoner == null || summoner.puuid() == null || summoner.puuid().isBlank() || filter == null)
            return NOT_SCHEDULED;

        Filter requestFilter = Filter.fromStateKey(filter.toStateKey());
        String puuid = summoner.puuid();
        LeagueShard shard = summoner.region();
        String key = "profile-statistics:" + puuid + ":" + requestFilter.toSummonerKey() + (rebuild ? ":full" : "");
        String name = "profile statistics " + (rebuild ? "rebuild " : "") + "puuid=" + puuid;
        return submit(DatabaseWorkerType.PROFILE, priority, key, name,
            ignored -> generateProfileStatistics(puuid, shard, requestFilter, rebuild));
    }

    private static CompletableFuture<Boolean> startProfileMatchups(
        String puuid,
        LeagueShard shard,
        Filter filter,
        JobPriority priority
    ) {
        if (puuid == null || puuid.isBlank() || shard == null || filter == null)
            return NOT_SCHEDULED;

        Filter requestFilter = Filter.fromStateKey(filter.toStateKey());
        String key = "profile-matchups:" + puuid + ":" + requestFilter.toSummonerKey();
        String name = "profile matchups puuid=" + puuid;
        return submit(DatabaseWorkerType.PROFILE, priority, key, name,
            ignored -> generateProfileMatchups(puuid, shard, requestFilter));
    }

    private static CompletableFuture<Boolean> startProfileActivity(
        String puuid,
        LeagueShard shard,
        Filter filter,
        JobPriority priority
    ) {
        if (puuid == null || puuid.isBlank() || shard == null || filter == null)
            return NOT_SCHEDULED;
        Filter requestFilter = Filter.fromStateKey(filter.toStateKey());
        String key = "profile-activity:" + puuid + ":" + requestFilter.toSummonerKey();
        String name = "profile activity puuid=" + puuid;
        return submit(DatabaseWorkerType.PROFILE, priority, key, name,
            ignored -> generateProfileActivity(puuid, shard, requestFilter));
    }

    private static Submission<ChampionService.MatrixRefreshResult> enqueueChampionStatsMatrix(
        String patch, GameQueueType queue, Filter buildFilter
    ) {
        String key = championStatsMatrixKey(patch, queue);
        synchronized (INSTANCE.lifecycleLock()) {
            ChampionMatrixRequest existing = CHAMPION_MATRICES.get(key);
            if (existing != null) {
                existing.tryAddBuild(buildFilter);
                return existing.submission();
            }

            ChampionMatrixRequest request = new ChampionMatrixRequest();
            request.tryAddBuild(buildFilter);
            Submission<ChampionService.MatrixRefreshResult> submission = submitChampion(key,
                "champion stats matrix patch=" + patch + " queue=" + queue.name(), job -> {
                    job.context(patch, new ProgressScope(queue.name(), null, null, null, null));
                    return CHAMPION_SERVICE.refreshStatisticsMatrix(patch, queue, request.startAndGetBuildFilters(), false, job);
                });
            request.setSubmission(submission);
            CHAMPION_MATRICES.put(key, request);
            submission.future().whenComplete((result, failure) -> CHAMPION_MATRICES.remove(key, request));
            return submission;
        }
    }

    public static String championStatsMatrixKey(String patch, GameQueueType queue) {
        return "champion-stats-matrix:" + patch + ":" + queue.name();
    }

    public static String profileRefreshKey(String puuid) {
        return "profile-refresh:" + puuid;
    }

    static DatabaseWorkerType profileQueue(int profileLoad, int profile2Load, int championLoad, int mongoLoad, boolean championReserved) {
        if (championReserved) {
            return profile2Load < profileLoad ? DatabaseWorkerType.PROFILE_2 : DatabaseWorkerType.PROFILE;
        }
        int minProfile = Math.min(profileLoad, profile2Load);
        int minAll = Math.min(Math.min(minProfile, championLoad), mongoLoad);
        if (minAll == mongoLoad) return DatabaseWorkerType.MONGO;
        if (minAll == championLoad) return DatabaseWorkerType.CHAMPION;
        return profile2Load < profileLoad ? DatabaseWorkerType.PROFILE_2 : DatabaseWorkerType.PROFILE;
    }

    static DatabaseWorkerType profileQueue(int profileLoad, int championLoad, boolean championReserved) {
        return profileQueue(profileLoad, 0, championLoad, 0, championReserved);
    }

    static boolean isHeavyChampionTaskKey(String key) {
        return key != null && (key.startsWith("champion-stats-matrix:")
            || key.startsWith("champion-build:")
            || key.startsWith("champion-arena:")
            || key.startsWith("champion-data-refresh:"));
    }

    private static Submission<Boolean> startChampionBuild(Filter filter) {
        String key = (filter.queue() == GameQueueType.CHERRY ? "champion-arena:" : "champion-build:") + filter.toKey();
        return submitChampion(key, "champion build filter=" + filter.toKey(), job -> {
            job.context(filter.patch(), progressScope(filter), filter.champion());
            if (CHAMPION_SERVICE.buildFresh(filter))
                return true;
            return CHAMPION_SERVICE.refreshBuild(filter, job);
        });
    }

    private static ProgressScope progressScope(Filter filter) {
        return new ProgressScope(filter.queue() == null ? null : filter.queue().name(),
            filter.region() == null ? null : filter.region().name(),
            filter.rank() == null ? null : filter.rank().name(), null, null);
    }

    private static <T> Submission<T> submitChampion(String key, String name, Function<Job<T>, T> work) {
        return submitChampion(key, name, JobPriority.NORMAL, work);
    }

    private static <T> Submission<T> submitChampion(String key, String name, JobPriority priority, Function<Job<T>, T> work) {
        if (priority == JobPriority.NORMAL) {
            synchronized (CHAMPION_FAILURES) {
                ChampionFailure previous = CHAMPION_FAILURES.get(key);
                if (previous != null) {
                    long retryIn = CHAMPION_RETRY_MS - (System.currentTimeMillis() - previous.at());
                    if (retryIn > 0)
                        throw new com.safjnest.exception.Exception(Type.UNAVAILABLE, "champion_job_failed",
                            "Champion job " + previous.pid() + " failed in " + previous.phase(), retryIn / 1_000D);
                }
                CHAMPION_FAILURES.remove(key);
            }
        }
        QueueHandler.start();
        return Router.global().submitTracked(ComputeScheduler.class, DatabaseWorkerType.CHAMPION, key, name,
            priority, job -> {
                long started = System.nanoTime();
                job.phase("CHECK_AVAILABILITY");
                job.currentItem(key);
                CHAMPION_LOG.info("pid={} key={} outcome=STARTED", job.pid(), key);
                try {
                    T result = work.apply(job);
                    Map<String, String> items = job.items();
                    String outcome = items.containsValue("FAILED") || items.containsValue("MISSING") ? "PARTIAL" : "DONE";
                    CHAMPION_LOG.info("pid={} key={} outcome={} elapsedMs={}",
                        job.pid(), key, outcome, (System.nanoTime() - started) / 1_000_000);
                    return result;
                } catch (RuntimeException | Error failure) {
                    synchronized (CHAMPION_FAILURES) {
                        if (CHAMPION_FAILURES.size() >= CHAMPION_FAILURE_LIMIT)
                            CHAMPION_FAILURES.remove(CHAMPION_FAILURES.keySet().iterator().next());
                        CHAMPION_FAILURES.put(key, new ChampionFailure(job.pid(), job.phase(), System.currentTimeMillis()));
                    }
                    CHAMPION_LOG.warn("pid={} key={} outcome=FAILED phase={} cause={}",
                        job.pid(), key, job.phase(), failure.toString());
                    throw failure;
                }
            });
    }

    private record ChampionFailure(long pid, String phase, long at) {}

    private boolean championReserved() {
        return hasIncompleteTask(DatabaseWorkerType.CHAMPION,
            task -> isHeavyChampionTaskKey(task.key()));
    }

    private static <T> CompletableFuture<T> submit(DatabaseWorkerType route, JobPriority priority,
        String key, String name, Function<Job<T>, T> work) {
        return switch (priority) {
            case IMMEDIATE -> QueueHandler.immediate(ComputeScheduler.class, route, key, name, work);
            case NORMAL -> QueueHandler.normal(ComputeScheduler.class, route, key, name, work);
            case BACKGROUND -> QueueHandler.background(ComputeScheduler.class, route, key, name, work);
        };
    }

    private static boolean generateProfileStatistics(
        String puuid,
        LeagueShard shard,
        Filter filter,
        boolean rebuild
    ) {
        try {
            if (!PROFILE_SERVICE.generateStatistics(puuid, shard, filter, rebuild)) {
                BotLogger.error("Profile statistics refresh failed for summoner=" + puuid);
                return false;
            }

            ProfileService.invalidate(puuid, shard);
            return true;
        } catch (Exception exception) {
            BotLogger.error("Profile statistics refresh failed for summoner=" + puuid
                + " message=" + exception.getMessage());
            throw new IllegalStateException(exception);
        }
    }

    private static boolean generateProfileRecords(String puuid, LeagueShard shard, Filter filter, boolean rebuild) {
        try {
            if (!PROFILE_RECORD_SERVICE.generate(puuid, shard, filter, rebuild)) {
                BotLogger.error("Profile records refresh failed for summoner=" + puuid);
                return false;
            }
            return true;
        } catch (Exception exception) {
            BotLogger.error("Profile records refresh failed for summoner=" + puuid
                + " message=" + exception.getMessage());
            throw new IllegalStateException(exception);
        }
    }

    private static boolean generateProfileMatchups(String puuid, LeagueShard shard, Filter filter) {
        try {
            if (!PROFILE_SERVICE.generateMatchups(puuid, shard, filter)) {
                BotLogger.error("Profile matchups refresh failed for puuid=" + puuid);
                return false;
            }
            return true;
        } catch (Exception exception) {
            BotLogger.error("Profile matchups refresh failed for puuid=" + puuid
                + " message=" + exception.getMessage());
            throw new IllegalStateException(exception);
        }
    }

    private static boolean generateProfileActivity(String puuid, LeagueShard shard, Filter filter) {
        try {
            if (!PROFILE_SERVICE.generateActivity(shard, puuid, filter)) {
                BotLogger.error("Profile activity refresh failed for puuid=" + puuid);
                return false;
            }
            return true;
        } catch (Exception exception) {
            BotLogger.error("Profile activity refresh failed for puuid=" + puuid
                + " message=" + exception.getMessage());
            throw new IllegalStateException(exception);
        }
    }

    private static boolean refreshProfile(String puuid, LeagueShard shard) {
        try {
            if (!PROFILE_SERVICE.refreshProfile(shard, puuid)) {
                BotLogger.error("Profile aggregate refresh failed for puuid=" + puuid);
                return false;
            }
            ProfileService.invalidate(puuid, shard);
            return true;
        } catch (Exception exception) {
            BotLogger.error("Profile aggregate refresh failed for puuid=" + puuid
                + " message=" + exception.getMessage());
            throw new IllegalStateException(exception);
        }
    }



}
