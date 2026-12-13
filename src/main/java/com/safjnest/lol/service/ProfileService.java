package com.safjnest.lol.service;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import com.safjnest.database.nosql.AnalyticsRefresh.ProfileSection;
import com.safjnest.database.nosql.MongoDB;
import com.safjnest.database.redis.RedisClient;
import com.safjnest.database.redis.RedisKey;
import com.safjnest.observability.metrics.CacheMetrics.Lookup;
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

    static SummonerView getFresh(LeagueShard shard, String puuid) {
        Summoner summoner = MongoDB.findSummoner(puuid, shard);
        if (summoner == null) return null;

        Filter filter = Filter.canonical();
        ProfileStatistics statistics = MongoDB.findProfileStatistics(puuid, shard, filter);
        Map<GameQueueType, Rank> ranks = summoner.ranks();
        List<Mastery> masteries = summoner.masteries();
        if (!isCurrent(statistics) || ranks == null || masteries == null) return null;

        return profileView(summoner, shard, filter, statistics, ranks, masteries, null, false);
    }

    public ApiResult<SummonerView> get(LeagueShard shard, String puuid, Filter filter) {
        if (shard == null || puuid == null || puuid.isBlank() || filter == null) return ApiResult.notFound();
        String key = RedisKey.SUMMONER_OVERVIEW.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid);
        SummonerView cached = RedisClient.get(RedisKey.SUMMONER_OVERVIEW, key, SummonerView.class);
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
        ProfileStatistics statistics = RedisClient.getForValidation(RedisKey.SUMMONER_STATISTICS,
            statisticsKey(puuid, shard, filter), ProfileStatistics.class);
        if (statistics != null) {
            boolean current = isCurrent(statistics);
            RedisClient.recordLookup(RedisKey.SUMMONER_STATISTICS, current ? Lookup.HIT : Lookup.STALE);
            if (current) return statistics;
        }
        RedisClient.recordMongoFallback(RedisKey.SUMMONER_STATISTICS);
        statistics = MongoDB.findProfileStatistics(puuid, shard, filter);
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
        Map<String, ProfileStatistics> cached = RedisClient.getForValidation(RedisKey.SUMMONER_STATISTICS,
            keys, ProfileStatistics.class);
        for (String key : keys) {
            ProfileStatistics statistics = cached.get(key);
            if (statistics == null) continue;
            boolean current = isCurrent(statistics);
            RedisClient.recordLookup(RedisKey.SUMMONER_STATISTICS, current ? Lookup.HIT : Lookup.STALE);
            String puuid = puuidsByKey.get(key);
            if (puuid != null && current) result.put(puuid, statistics);
        }
        for (String puuid : puuids) if (!result.containsKey(puuid)) missing.add(puuid);
        if (!missing.isEmpty()) {
            RedisClient.recordMongoFallback(RedisKey.SUMMONER_STATISTICS);
            Map<String, ProfileStatistics> stored = MongoDB.findProfileStatistics(missing, shard, filter);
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
        ProfileMatchups matchups = RedisClient.get(RedisKey.SUMMONER_MATCHUPS, matchupsKey(puuid, shard, filter), ProfileMatchups.class);
        if (matchups != null && matchups.hasLeafMatchups()) return matchups;
        RedisClient.recordMongoFallback(RedisKey.SUMMONER_MATCHUPS);
        matchups = MongoDB.findProfileMatchups(puuid, shard, filter);
        if (matchups == null || !matchups.hasLeafMatchups()) return null;
        cacheMatchups(puuid, shard, filter, matchups);
        return matchups;
    }

    public void ensureAnalyticsFromRedis(String puuid, LeagueShard shard, Filter filter, ProfileSection section) {
        Summoner summoner = SummonerService.find(puuid, shard);
        if (summoner == null)
            return;
        switch (section) {
            case STATISTICS -> getStatistics(summoner, shard, filter);
            case ACTIVITY -> getActivity(shard, puuid, filter);
            case MATCHUPS -> {
                ProfileMatchups saved = getMatchups(shard, puuid, filter);
                if (saved == null)
                    ComputeScheduler.startProfileMatchups(puuid, shard, filter);
                else if (isStale(puuid, saved.lastUpdate()))
                    ComputeScheduler.startStaleProfileMatchups(puuid, shard, filter);
            }
            case RECORDS -> profileRecordService.get(puuid, shard, filter);
        }
    }

    public List<ProfileIndexable> getIndexables() {
        return MongoDB.findProfileIndexables();
    }

    public boolean generateStatistics(String puuid, LeagueShard shard, Filter filter) {
        return generateStatistics(puuid, shard, filter, false);
    }

    public boolean generateStatistics(String puuid, LeagueShard shard, Filter filter, boolean forceFull) {
        EnumSet<ProfileSection> sections = EnumSet.of(ProfileSection.STATISTICS);
        if (filter != null && Filter.canonical().toSummonerKey().equals(filter.toSummonerKey()))
            sections.add(ProfileSection.RECORDS);
        return ProfileAnalyticsRefresh.run(puuid, shard, filter, sections, forceFull);
    }

    public boolean generateMatchups(String puuid, LeagueShard shard, Filter filter) {
        return ProfileAnalyticsRefresh.run(puuid, shard, filter, EnumSet.of(ProfileSection.MATCHUPS), false);
    }

    public boolean generateActivity(LeagueShard shard, String puuid, Filter filter) {
        return ProfileAnalyticsRefresh.run(puuid, shard, filter, EnumSet.of(ProfileSection.ACTIVITY), false);
    }

    public boolean refreshProfile(LeagueShard shard, String puuid) {
        return ProfileAnalyticsRefresh.run(puuid, shard, Filter.canonical(), EnumSet.allOf(ProfileSection.class), false);
    }

    public boolean rebuildProfile(LeagueShard shard, String puuid, ProfileSection section) {
        EnumSet<ProfileSection> selected = section == null ? EnumSet.allOf(ProfileSection.class) : EnumSet.of(section);
        return ProfileAnalyticsRefresh.run(puuid, shard, Filter.canonical(), selected, true);
    }

    public List<ProfileIndexable> refreshIndexables() {
        return MongoDB.refreshProfileIndexables();
    }

    public int refreshAll(LeagueShard shard) {
        SeasonUtils.SeasonRange season = SeasonUtils.getCurrentSeasonRange();
        if (season == null || !ALL_PROFILE_STATS_REFRESH_RUNNING.compareAndSet(false, true)) return -1;
        try {
            int refreshed = 0;
            for (String puuid : MatchService.getSeasonPuuids(shard, season.start(), season.end()))
                if (generateStatistics(puuid, shard, Filter.canonical(), true)) {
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
            if (profileRecordService.generate(puuid, shard, filter, true)) refreshed++;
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

    static void cacheStatistics(String puuid, LeagueShard shard, Filter filter, ProfileStatistics statistics) {
        RedisClient.set(RedisKey.SUMMONER_STATISTICS, statistics, LeagueShardUtils.cacheRegion(shard), shard.name(), puuid, filter.toSummonerKey());
    }

    static void cacheActivity(String puuid, LeagueShard shard, Filter filter, ProfileActivity activity) {
        RedisClient.set(RedisKey.SUMMONER_ACTIVITY, activity, LeagueShardUtils.cacheRegion(shard), shard.name(), puuid, filter.toSummonerKey());
    }

    private static ProfileActivity readActivity(LeagueShard shard, String puuid, Filter filter) {
        ProfileActivity activity = RedisClient.get(RedisKey.SUMMONER_ACTIVITY, activityKey(puuid, shard, filter), ProfileActivity.class);
        return activity == null ? MongoDB.findProfileActivity(puuid, shard, filter) : activity;
    }

    static void cacheMatchups(String puuid, LeagueShard shard, Filter filter, ProfileMatchups matchups) {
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
