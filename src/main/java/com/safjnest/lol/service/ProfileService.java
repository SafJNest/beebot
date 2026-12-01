package com.safjnest.lol.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import com.safjnest.database.nosql.MongoDB;
import com.safjnest.database.redis.RedisClient;
import com.safjnest.database.redis.RedisKey;
import com.safjnest.lol.model.ActivityFilter;
import com.safjnest.lol.model.ApiResult;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.model.ProfileIndexable;
import com.safjnest.lol.model.ResponseMetadata;
import com.safjnest.lol.model.statistics.ProfileActivity;
import com.safjnest.lol.model.statistics.ProfileMatchups;
import com.safjnest.lol.model.statistics.ProfileStatistics;
import com.safjnest.lol.model.summoner.Mastery;
import com.safjnest.lol.model.summoner.Rank;
import com.safjnest.lol.model.summoner.Summoner;
import com.safjnest.lol.model.summoner.SummonerView;
import com.safjnest.lol.queue.scheduler.ComputeScheduler;
import com.safjnest.lol.utils.LeagueShardUtils;
import com.safjnest.lol.utils.MatchMemoryUtils;
import com.safjnest.lol.utils.SeasonUtils;
import com.safjnest.utils.TimeConstant;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;

public class ProfileService {

    private static final AtomicBoolean ALL_PROFILE_STATS_REFRESH_RUNNING = new AtomicBoolean(false);
    private static final long STALE_BASE_MILLIS = TimeConstant.DAY * 30L;
    private static final long STALE_JITTER_DAYS = 14;
    private static final long STALE_LAST_SEEN_MILLIS = TimeConstant.DAY * 60L;
    private final ProfileRecordService profileRecordService = new ProfileRecordService();

    public ApiResult<SummonerView> get(LeagueShard shard, String puuid) {
        return get(shard, puuid, Filter.canonical());
    }

    public SummonerView getFresh(LeagueShard shard, String puuid) {
        Summoner summoner = MongoDB.findSummoner(puuid, shard);
        if (summoner == null) return null;

        Filter filter = Filter.canonical();
        ProfileStatistics statistics = MongoDB.findProfileStatistics(puuid, filter);
        Map<GameQueueType, Rank> ranks = summoner.ranks();
        List<Mastery> masteries = summoner.masteries();
        if (!isCurrent(statistics) || ranks == null || masteries == null) return null;

        return profileView(summoner, shard, filter, statistics, ranks, masteries, null, false);
    }

    public ApiResult<SummonerView> get(LeagueShard shard, String puuid, Filter filter) {
        if (shard == null || puuid == null || puuid.isBlank() || filter == null) return ApiResult.notFound();
        String key = RedisKey.SUMMONER_OVERVIEW.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid);
        SummonerView cached = RedisClient.get(key, SummonerView.class);
        Summoner profile = cached == null ? null : cached.summoner();
        if (profile == null || profile.puuid() == null || profile.puuid().isBlank())
            profile = SummonerService.find(puuid, shard);
        if (profile != null) return profile(profile, shard, filter, cached);
        if (SummonerService.isMissing(puuid, shard)) return ApiResult.notFound();

        loadProfile(SummonerService.getSummonerAsync(puuid, shard), shard, filter);
        return ApiResult.pending(ResponseMetadata.of(0, true, filter));
    }

    public ApiResult<SummonerView> get(LeagueShard shard, String gameName, String tagLine) {
        return get(shard, gameName, tagLine, Filter.canonical());
    }

    public ApiResult<SummonerView> get(LeagueShard shard, String gameName, String tagLine, Filter filter) {
        if (shard == null || gameName == null || gameName.isBlank() || tagLine == null || tagLine.isBlank() || filter == null) {
            return ApiResult.notFound();
        }
        String puuid = SummonerService.findPuuid(gameName, tagLine, shard);
        if (puuid != null) return get(shard, puuid, filter);
        if (SummonerService.isMissing(gameName, tagLine, shard)) return ApiResult.notFound();

        loadProfile(SummonerService.getSummonerAsync(gameName, tagLine, shard), shard, filter);
        return ApiResult.pending(ResponseMetadata.of(0, true, filter));
    }

    public ProfileStatistics getStatistics(String puuid, LeagueShard shard, Filter filter) {
        if (puuid == null || shard == null || filter == null) return null;
        ProfileStatistics statistics = RedisClient.get(statisticsKey(puuid, shard, filter), ProfileStatistics.class);
        if (isCurrent(statistics)) return statistics;
        statistics = MongoDB.findProfileStatistics(puuid, filter);
        if (!isCurrent(statistics)) return null;
        cacheStatistics(puuid, shard, filter, statistics);
        return statistics;
    }

    public ProfileStatistics getStatistics(Summoner summoner, LeagueShard shard, Filter filter) {
        if (summoner == null || summoner.puuid() == null || summoner.puuid().isBlank() || shard == null) return null;
        ProfileStatistics statistics = getStatistics(summoner.puuid(), shard, filter);
        if (statistics == null) ComputeScheduler.startProfileStatistics(summoner, filter);
        else if (isStale(summoner.puuid(), statistics.lastUpdate)) ComputeScheduler.startStaleProfileStatistics(summoner, filter);
        return statistics;
    }

    public Map<String, ProfileStatistics> getStatistics(List<String> puuids, LeagueShard shard, Filter filter) {
        Map<String, ProfileStatistics> result = new HashMap<>();
        if (shard == null || filter == null || puuids == null || puuids.isEmpty()) return result;
        List<String> missing = new ArrayList<>();
        List<String> keys = new ArrayList<>(puuids.size());
        Map<String, String> puuidsByKey = new HashMap<>();
        for (String puuid : puuids) {
            String key = statisticsKey(puuid, shard, filter);
            keys.add(key);
            puuidsByKey.put(key, puuid);
        }
        for (Map.Entry<String, ProfileStatistics> entry : RedisClient.get(keys, ProfileStatistics.class).entrySet()) {
            String puuid = puuidsByKey.get(entry.getKey());
            if (puuid != null && isCurrent(entry.getValue())) result.put(puuid, entry.getValue());
        }
        for (String puuid : puuids) if (!result.containsKey(puuid)) missing.add(puuid);
        if (!missing.isEmpty()) {
            Map<String, ProfileStatistics> stored = MongoDB.findProfileStatistics(missing, filter);
            for (Map.Entry<String, ProfileStatistics> entry : stored.entrySet()) {
                if (!isCurrent(entry.getValue())) continue;
                result.put(entry.getKey(), entry.getValue());
                cacheStatistics(entry.getKey(), shard, filter, entry.getValue());
            }
        }
        return result;
    }

    public ApiResult<ProfileActivity> getActivity(LeagueShard shard, String puuid, Filter filter) {
        if (shard == null || puuid == null || puuid.isBlank() || filter == null) return ApiResult.notFound();
        ProfileActivity activity = readActivity(shard, puuid, filter);
        if (activity != null && !isStale(puuid, activityLastUpdate(activity))) {
            cacheActivity(puuid, shard, filter, activity);
            ProfileActivity response = activity.withMetadata(ResponseMetadata.of(activityLastUpdate(activity), false, filter));
            return ApiResult.ready(response, response.metadata());
        }

        long lastUpdate = activityLastUpdate(activity);
        if (activity != null) {
            ComputeScheduler.startStaleProfileActivity(puuid, shard, filter);
            ProfileActivity response = activity.withMetadata(ResponseMetadata.of(lastUpdate, true, filter));
            return ApiResult.partial(response, response.metadata());
        }
        ComputeScheduler.startProfileActivity(puuid, shard, filter);
        return ApiResult.pending(ResponseMetadata.of(0, true, filter));
    }

    public ProfileActivity findActivity(LeagueShard shard, String puuid, Filter filter) {
        if (shard == null || puuid == null || puuid.isBlank() || filter == null)
            return null;
        ProfileActivity activity = readActivity(shard, puuid, filter);
        if (activity != null)
            cacheActivity(puuid, shard, filter, activity);
        return activity;
    }

    public ApiResult<ProfileMatchups> getMatchups(LeagueShard shard, String puuid, ActivityFilter requestFilter) {
        if (shard == null || puuid == null || puuid.isBlank() || requestFilter == null) return ApiResult.notFound();
        Filter filter = requestFilter.aggregationFilter();
        ProfileMatchups matchups = getMatchups(shard, puuid, filter);
        if (matchups != null && !matchups.hasLeafMatchups()) matchups = null;
        long lastUpdate = matchups == null ? 0 : matchups.lastUpdate();
        if (matchups != null && isStale(puuid, lastUpdate)) {
            ComputeScheduler.startStaleProfileMatchups(puuid, shard, filter);
            ProfileMatchups response = MatchupRankingAnalyzer.rank(
                matchups.withMinGames(requestFilter.minGames()))
                .withMetadata(ResponseMetadata.of(lastUpdate, true, filter));
            return ApiResult.partial(response, response.metadata());
        }
        if (matchups != null) {
            ProfileMatchups response = MatchupRankingAnalyzer.rank(
                matchups.withMinGames(requestFilter.minGames()))
                .withMetadata(ResponseMetadata.of(lastUpdate, false, filter));
            return ApiResult.ready(response, response.metadata());
        }
        CompletableFuture<Summoner> profileFuture = SummonerService.getAsync(puuid, shard);
        if (!isReadyFuture(profileFuture)) return ApiResult.pending(ResponseMetadata.of(0, true, filter));
        Summoner profile = completed(profileFuture);
        if (profile == null || profile.puuid() == null || profile.puuid().isBlank()) return ApiResult.notFound();
        ComputeScheduler.startProfileMatchups(puuid, shard, filter);
        return ApiResult.pending(ResponseMetadata.of(0, true, filter));
    }

    public ProfileMatchups getMatchups(LeagueShard shard, String puuid, Filter filter) {
        if (shard == null || puuid == null || puuid.isBlank() || filter == null) return null;
        ProfileMatchups matchups = RedisClient.get(matchupsKey(puuid, shard, filter), ProfileMatchups.class);
        if (matchups != null && matchups.hasLeafMatchups()) return matchups;
        matchups = MongoDB.findProfileMatchups(puuid, filter);
        if (matchups == null || !matchups.hasLeafMatchups()) return null;
        cacheMatchups(puuid, shard, filter, matchups);
        return matchups;
    }

    public List<ProfileIndexable> getIndexables() {
        return MongoDB.findProfileIndexables();
    }

    public boolean generateStatistics(String puuid, LeagueShard shard, Filter filter, boolean rebuild) {
        if (puuid == null || shard == null || filter == null) return false;
        ProfileStatistics statistics = rebuild ? null : getStatistics(puuid, shard, filter);
        long afterTime = rebuild || statistics == null || statistics.timeEnd == filter.timeStart() ? 0 : statistics.timeEnd + 1;
        ProfileStatistics result = statistics == null ? new ProfileStatistics(filter.timeStart()) : statistics;
        MongoDB.forEachProfileStatisticsMatch(puuid, shard, filter, afterTime, currentEnd(filter), match -> {
            try {
                result.accumulate(match, puuid, filter);
            } finally {
                MatchMemoryUtils.release(match);
            }
        });
        result.finish();
        statistics = result;
        statistics.lastUpdate = System.currentTimeMillis();
        boolean saved = MongoDB.upsertProfileStatistics(puuid, filter, statistics);
        if (saved) {
            cacheStatistics(puuid, shard, filter, statistics);
            if (Filter.canonical().toSummonerKey().equals(filter.toSummonerKey())) {
                saved = profileRecordService.generate(puuid, shard, filter);
            }
        }
        return saved;
    }

    public boolean generateMatchups(String puuid, LeagueShard shard, Filter filter) {
        if (puuid == null || puuid.isBlank() || shard == null || filter == null) return false;
        ProfileAnalyzer.MatchupsAccumulator accumulator = ProfileAnalyzer.matchupsAccumulator(puuid, filter);
        MongoDB.forEachProfileStatisticsMatchWithEvents(puuid, shard, filter, 0, 0, match -> {
            try {
                accumulator.accept(match);
            } finally {
                MatchMemoryUtils.release(match);
            }
        });
        ProfileMatchups matchups = accumulator.finish();
        boolean saved = MongoDB.upsertProfileMatchups(puuid, filter, matchups);
        if (saved) cacheMatchups(puuid, shard, filter, matchups);
        return saved;
    }

    public boolean generateActivity(LeagueShard shard, String puuid, Filter filter) {
        if (shard == null || puuid == null || puuid.isBlank() || filter == null)
            return false;
        ProfileActivity.Accumulator accumulator = ProfileActivity.accumulator(puuid, filter);
        MongoDB.forEachProfileStatisticsMatch(puuid, shard, filter, 0, 0, match -> {
            try {
                accumulator.accept(match);
            } finally {
                MatchMemoryUtils.release(match);
            }
        });
        ProfileActivity activity = accumulator.finish();
        boolean saved = MongoDB.upsertProfileActivity(puuid, filter, activity);
        if (saved) cacheActivity(puuid, shard, filter, activity);
        return saved;
    }

    public boolean refreshProfile(LeagueShard shard, String puuid) {
        if (shard == null || puuid == null || puuid.isBlank()) return false;
        Filter filter = Filter.canonical();
        ProfileAnalyzer.ProfileRefreshAccumulator accumulator = ProfileAnalyzer.refreshAccumulator(
            puuid, filter, filter, filter);
        MongoDB.forEachProfileStatisticsMatchWithEvents(puuid, shard, filter, 0, 0, match -> {
            try {
                accumulator.accept(match);
            } finally {
                MatchMemoryUtils.release(match);
            }
        });
        ProfileAnalyzer.ProfileRefresh refresh = accumulator.finish();
        refresh.statistics().lastUpdate = System.currentTimeMillis();
        boolean statisticsSaved = MongoDB.upsertProfileStatistics(puuid, filter, refresh.statistics());
        boolean activitySaved = MongoDB.upsertProfileActivity(puuid, filter, refresh.activity());
        boolean matchupsSaved = MongoDB.upsertProfileMatchups(puuid, filter, refresh.matchups());
        boolean recordsSaved = profileRecordService.generate(puuid, shard, filter);
        if (!statisticsSaved || !activitySaved || !matchupsSaved || !recordsSaved) return false;
        cacheStatistics(puuid, shard, filter, refresh.statistics());
        cacheActivity(puuid, shard, filter, refresh.activity());
        cacheMatchups(puuid, shard, filter, refresh.matchups());
        return true;
    }

    public List<ProfileIndexable> refreshIndexables() {
        return MongoDB.refreshProfileIndexables();
    }

    public int refreshAll(LeagueShard shard, boolean rebuild) {
        SeasonUtils.SeasonRange season = SeasonUtils.getCurrentSeasonRange();
        if (season == null || !ALL_PROFILE_STATS_REFRESH_RUNNING.compareAndSet(false, true)) return -1;
        try {
            int refreshed = 0;
            for (String puuid : MatchService.getSeasonPuuids(shard, season.start(), season.end()))
                if (generateStatistics(puuid, shard, Filter.canonical(), rebuild)) {
                    invalidate(puuid, shard);
                    refreshed++;
                }
            return refreshed;
        } finally {
            ALL_PROFILE_STATS_REFRESH_RUNNING.set(false);
        }
    }

    public int refreshAllRecords(LeagueShard shard) {
        SeasonUtils.SeasonRange season = SeasonUtils.getCurrentSeasonRange();
        if (shard == null || season == null) return 0;
        int refreshed = 0;
        Filter filter = Filter.canonical();
        for (String puuid : MatchService.getSeasonPuuids(shard, season.start(), season.end()))
            if (profileRecordService.generate(puuid, shard, filter)) refreshed++;
        return refreshed;
    }

    public static void invalidate(String puuid, LeagueShard shard) {
        if (shard == null || puuid == null || puuid.isBlank()) return;
        CacheInvalidationService.clearRedis(
            RedisKey.SUMMONER_OVERVIEW, LeagueShardUtils.cacheRegion(shard), shard.name(), puuid);
    }

    public static void markManuallySeen(String puuid) {
        MongoDB.touchSummonerLastSeen(puuid);
    }

    // ============================================================================

    private ApiResult<SummonerView> profile(Summoner summoner, LeagueShard shard, Filter filter, SummonerView cached) {
        String puuid = summoner.puuid();
        ProfileStatistics statistics = getStatistics(summoner, shard, filter);
        Map<GameQueueType, Rank> ranks = RankService.find(puuid, shard);
        List<Mastery> masteries = MasteryService.find(puuid, shard);
        boolean refresh = ranks == null || masteries == null || statistics == null
            || isStale(puuid, statistics.lastUpdate);
        if (ranks == null || masteries == null) SummonerService.getAsync(puuid, shard);

        if (cached != null) {
            if (ranks == null) ranks = cached.ranks();
            if (masteries == null && cached.overview() != null) masteries = cached.overview().masteries();
        }
        SummonerView page = profileView(summoner, shard, filter, statistics, ranks, masteries, cached, refresh);
        if (!refresh) RedisClient.set(RedisKey.SUMMONER_OVERVIEW, page,
            LeagueShardUtils.cacheRegion(shard), shard.name(), puuid);
        return refresh ? ApiResult.partial(page, page.metadata()) : ApiResult.ready(page, page.metadata());
    }

    private static SummonerView profileView(Summoner summoner, LeagueShard shard, Filter filter,
            ProfileStatistics statistics, Map<GameQueueType, Rank> ranks, List<Mastery> masteries,
            SummonerView cached, boolean refresh) {
        return SummonerView.from(summoner, LeaderboardService.resolveRankings(summoner.puuid(), shard, ranks),
            statistics, masteries, cached == null || cached.overview() == null ? null : cached.overview().champions())
            .withMetadata(ResponseMetadata.of(statistics == null ? 0 : statistics.lastUpdate, refresh, filter));
    }

    private void loadProfile(CompletableFuture<Summoner> future, LeagueShard shard, Filter filter) {
        future.thenAccept(summoner -> {
            if (summoner == null) return;
            SummonerService.getAsync(summoner.puuid(), shard);
            getStatistics(summoner, shard, filter);
        });
    }

    private static void cacheStatistics(String puuid, LeagueShard shard, Filter filter, ProfileStatistics statistics) {
        RedisClient.set(RedisKey.SUMMONER_STATISTICS, statistics, LeagueShardUtils.cacheRegion(shard), shard.name(), puuid, filter.toSummonerKey());
    }

    private static void cacheActivity(String puuid, LeagueShard shard, Filter filter, ProfileActivity activity) {
        RedisClient.set(RedisKey.SUMMONER_ACTIVITY, activity, LeagueShardUtils.cacheRegion(shard), shard.name(), puuid, filter.toSummonerKey());
    }

    private static ProfileActivity readActivity(LeagueShard shard, String puuid, Filter filter) {
        ProfileActivity activity = RedisClient.get(activityKey(puuid, shard, filter), ProfileActivity.class);
        return activity == null ? MongoDB.findProfileActivity(puuid, filter) : activity;
    }

    private static void cacheMatchups(String puuid, LeagueShard shard, Filter filter, ProfileMatchups matchups) {
        RedisClient.set(RedisKey.SUMMONER_MATCHUPS, matchups, LeagueShardUtils.cacheRegion(shard), shard.name(), puuid, filter.toSummonerKey());
    }

    private static boolean isCurrent(ProfileStatistics statistics) {
        return statistics != null && statistics.hasLeafStatistics() && statistics.hasSpellCastBreakdowns();
    }

    static boolean isStale(String puuid, long lastUpdate) {
        return isStale(puuid, lastUpdate, MongoDB.findSummonerLastSeen(puuid), System.currentTimeMillis());
    }

    static boolean isStale(String puuid, long lastUpdate, long lastSeenAt, long now) {
        if (puuid == null || puuid.isBlank()) return true;
        if (lastSeenAt <= 0 || now - lastSeenAt > STALE_LAST_SEEN_MILLIS) return false;
        if (lastUpdate <= 0) return true;
        long jitter = Math.floorMod(puuid.hashCode(), (int) (STALE_JITTER_DAYS + 1)) * TimeConstant.DAY;
        return now - lastUpdate >= STALE_BASE_MILLIS + jitter;
    }

    private static long activityLastUpdate(ProfileActivity activity) {
        return activity == null || activity.coverage() == null ? 0 : activity.coverage().calculatedAt();
    }

    private static long currentEnd(Filter filter) {
        return filter.timeEnd() == 0 ? System.currentTimeMillis() : Math.min(System.currentTimeMillis(), filter.timeEnd());
    }

    private static String statisticsKey(String puuid, LeagueShard shard, Filter filter) {
        return RedisKey.SUMMONER_STATISTICS.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid, filter.toSummonerKey());
    }

    private static String activityKey(String puuid, LeagueShard shard, Filter filter) {
        return RedisKey.SUMMONER_ACTIVITY.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid, filter.toSummonerKey());
    }

    private static String matchupsKey(String puuid, LeagueShard shard, Filter filter) {
        return RedisKey.SUMMONER_MATCHUPS.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid, filter.toSummonerKey());
    }

    private static boolean isReadyFuture(CompletableFuture<?> future) {
        return future != null && future.isDone() && !future.isCompletedExceptionally();
    }

    private static <T> T completed(CompletableFuture<T> future) {
        return future.join();
    }
}
