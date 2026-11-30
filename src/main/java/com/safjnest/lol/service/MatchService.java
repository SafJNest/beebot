package com.safjnest.lol.service;

import static com.safjnest.utils.ValidationUtils.valid;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

import com.fasterxml.jackson.core.type.TypeReference;
import com.safjnest.database.nosql.MongoDB;
import com.safjnest.database.redis.RedisClient;
import com.safjnest.database.redis.RedisKey;
import com.safjnest.database.sql.QueryRecord;
import com.safjnest.lol.model.ApiResult;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.model.match.Match;
import com.safjnest.lol.model.match.MatchFacetQuery;
import com.safjnest.lol.model.match.MatchFacets;
import com.safjnest.lol.model.match.MatchOrder;
import com.safjnest.lol.model.match.MatchPage;
import com.safjnest.lol.model.match.Participant;
import com.safjnest.lol.model.match.RankHistory;
import com.safjnest.lol.model.match.RankHistoryMatch;
import com.safjnest.lol.model.match.RankHistoryMetadata;
import com.safjnest.lol.model.match.RankHistoryQuery;
import com.safjnest.lol.model.match.RankHistoryView;
import com.safjnest.lol.model.match.RankProgress;
import com.safjnest.lol.model.summoner.Rank;
import com.safjnest.lol.queue.QueueHandler;
import com.safjnest.lol.queue.job.Job;
import com.safjnest.lol.queue.job.JobPriority;
import com.safjnest.lol.queue.scheduler.RiotScheduler;
import com.safjnest.lol.queue.scheduler.SyncScheduler;
import com.safjnest.lol.tracker.Tracker;
import com.safjnest.lol.utils.LeagueShardUtils;
import com.safjnest.lol.utils.GameQueueTypeUtils;
import com.safjnest.lol.utils.MatchUtils;
import com.safjnest.lol.utils.RankProgressUtils;
import com.safjnest.lol.utils.SeasonUtils;
import com.safjnest.lol.utils.TierDivisionUtils;
import com.safjnest.utils.JsonCodec;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.api.regions.RegionShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.lol.MatchlistMatchType;
import no.stelar7.api.r4j.basic.constants.types.lol.TierDivisionType;
import no.stelar7.api.r4j.impl.lol.builders.matchv5.match.MatchListBuilder;
import no.stelar7.api.r4j.pojo.lol.match.v5.LOLMatch;
import no.stelar7.api.r4j.pojo.lol.match.v5.LOLTimeline;

public final class MatchService {

    static final int MATCH_LIST_BATCH_SIZE = 100;

    private static final Executor MATCH_READ_EXECUTOR = command -> Thread.ofVirtual()
        .name("lol-match-read")
        .start(command);
    private static final TypeReference<List<String>> MATCH_IDS_TYPE = new TypeReference<List<String>>() {};
    private static final TypeReference<List<RankHistoryMatch>> RANK_HISTORY_TYPE = new TypeReference<>() {};

    private static final no.stelar7.api.r4j.impl.R4J RIOT_API = com.safjnest.lol.LeagueHandler.getRiotApi();

    private MatchService() {
    }

    public static Match find(String gameId, LeagueShard shard) {
        return find(gameId, shard, true);
    }

    public static Match find(String gameId, LeagueShard shard, boolean includeEvents) {
        if (!valid(gameId, shard))
            return null;

        Match cached = RedisClient.get(RedisKey.MATCH_DETAIL.of(LeagueShardUtils.cacheRegion(shard), shard.name(), gameId), Match.class);
        if (cached != null) {
            if (includeEvents)
                cached.restoreEvents();
            return cached;
        }

        Match stored = MongoDB.findMatch(gameId, includeEvents);
        if (stored != null && includeEvents) {
            stored.restoreEvents();
            RedisClient.set(RedisKey.MATCH_DETAIL, stored, LeagueShardUtils.cacheRegion(shard), shard.name(), gameId);
        }
        return stored;
    }

    public static CompletableFuture<Match> getAsync(String gameId, LeagueShard shard) {
        Match saved = find(gameId, shard);
        return saved != null
            ? CompletableFuture.completedFuture(saved)
            : QueueHandler.immediate(
                SyncScheduler.class,
                shard,
                "match:" + gameId,
                "match analysis id=" + gameId,
                task -> fetchAndInsert(task, shard, gameId)
            );
    }

    public static Match get(String gameId, LeagueShard shard) {
        try {
            return getAsync(gameId, shard).join();
        } catch (CompletionException exception) {
            return null;
        }
    }

    public static LOLMatch fetch(String gameId, LeagueShard shard) {
        try {
            return fetchAsync(gameId, shard).join();
        } catch (CompletionException exception) {
            return null;
        }
    }

    public static CompletableFuture<LOLMatch> fetchAsync(String gameId, LeagueShard shard) {
        return fetchAsync(gameId, shard, JobPriority.IMMEDIATE);
    }

    public static CompletableFuture<LOLMatch> fetchAsync(String gameId, LeagueShard shard, JobPriority priority) {
        if (!valid(gameId, shard)) return CompletableFuture.completedFuture(null);

        LOLMatch cached = getCachedR4JMatch(gameId, shard);
        if (cached != null) return CompletableFuture.completedFuture(cached);

        RegionShard region = shard.toRegionShard();
        return QueueHandler.submit(RiotScheduler.class, shard, shard.name() + ":match:" + gameId,
            "match id=" + gameId, priority == null ? JobPriority.IMMEDIATE : priority, ignored -> {
                LOLMatch match = RIOT_API.getLoLAPI().getMatchAPI().getMatch(region, gameId);
                if (match != null) RedisClient.set(RedisKey.R4J_MATCH, match, region.name(), gameId);
                return match;
            });
    }

    public static Match insert(LOLMatch source) {
        return insert(source, JobPriority.IMMEDIATE);
    }

    public static Match insert(LOLMatch source, JobPriority priority) {
        if (source == null || source.getPlatform() == null) return null;
        String fullGameId = MatchUtils.fullGameId(source);
        cacheR4JMatch(source);
        if (MatchUtils.isRemake(source)) {
            invalidateR4JMatch(fullGameId, source.getPlatform());
            return null;
        }

        Match match = com.safjnest.lol.tracker.Tracker.fromR4J(
            source, priority == null ? JobPriority.IMMEDIATE : priority);
        if (match == null) return null;
        localRanking(match);
        boolean inserted = MongoDB.insertMatch(match);
        if (source.getParticipants() == null) return null;
        for (var participant : source.getParticipants()) {
            if (!MongoDB.upsertSummoner(participant, source.getPlatform())) return null;
        }
        if (inserted) invalidate(match.gameId, match.leagueShard);
        invalidateR4JMatch(fullGameId, source.getPlatform());
        return inserted ? match : find(fullGameId, source.getPlatform());
    }

    public static CompletableFuture<Match> insertAsync(LOLMatch source, JobPriority priority) {
        if (source == null || source.getPlatform() == null) return CompletableFuture.completedFuture(null);
        String gameId = MatchUtils.fullGameId(source);
        return switch (priority == null ? JobPriority.NORMAL : priority) {
            case IMMEDIATE -> QueueHandler.immediate(SyncScheduler.class, source.getPlatform(), "match:" + gameId,
                "match insert id=" + gameId, task -> insert(source, task.priority()));
            case NORMAL -> QueueHandler.normal(SyncScheduler.class, source.getPlatform(), "match:" + gameId,
                "match insert id=" + gameId, task -> insert(source, task.priority()));
            case BACKGROUND -> QueueHandler.background(SyncScheduler.class, source.getPlatform(), "match:" + gameId,
                "match insert id=" + gameId, task -> insert(source, task.priority()));
        };
    }

    public static void upsertRankProgress(List<Match> matches, LeagueShard shard) {
        if (matches == null || matches.isEmpty() || shard == null) return;
        Map<GameQueueType, Map<String, List<String>>> gameIdsByQueue = new java.util.LinkedHashMap<>();
        for (Match match : matches) {
            if (match == null || match.gameId == null || match.participants == null || match.queue == null) continue;
            GameQueueType queue = GameQueueTypeUtils.rankedCanonicalQueue(match.queue);
            Map<String, List<String>> gameIdsByPuuid = gameIdsByQueue.computeIfAbsent(queue, ignored -> new java.util.LinkedHashMap<>());
            for (Participant participant : match.participants) {
                if (participant == null || participant.puuid == null || participant.puuid.isBlank()) continue;
                gameIdsByPuuid.computeIfAbsent(participant.puuid, ignored -> new ArrayList<>()).add(match.gameId);
            }
        }
        for (Map.Entry<GameQueueType, Map<String, List<String>>> scope : gameIdsByQueue.entrySet()) {
            GameQueueType queue = scope.getKey();
            Map<String, List<String>> gameIdsByPuuid = scope.getValue();
            Map<String, Rank> ranks = MongoDB.findRanksByPuuid(new ArrayList<>(gameIdsByPuuid.keySet()), shard, queue);
            for (Map.Entry<String, List<String>> entry : gameIdsByPuuid.entrySet()) {
                String puuid = entry.getKey();
                Rank rank = ranks.get(puuid);
                if (rank == null) continue;
                upsertRankProgress(entry.getValue(), puuid, RankProgressUtils.snapshot(rank), shard);
            }
        }
    }

    public static void cacheR4JMatch(LOLMatch match) {
        if (match == null || match.getPlatform() == null) return;

        String gameId = match.getPlatform().name() + "_" + match.getGameId();
        RedisClient.set(RedisKey.R4J_MATCH, match, match.getPlatform().toRegionShard().name(), gameId);
    }

    public static LOLTimeline getTimeline(LOLMatch match) {
        return getTimeline(match, JobPriority.IMMEDIATE);
    }

    public static LOLTimeline getTimeline(LOLMatch match, JobPriority priority) {
        if (match == null || match.getPlatform() == null) return null;
        return getTimeline(MatchUtils.fullGameId(match), match.getPlatform(), priority);
    }

    public static LOLTimeline getTimeline(String gameId, LeagueShard shard) {
        return getTimeline(gameId, shard, JobPriority.IMMEDIATE);
    }

    public static LOLTimeline getTimeline(String gameId, LeagueShard shard, JobPriority priority) {
        if (!valid(gameId, shard)) return null;
        String region = shard.toRegionShard().name();
        LOLTimeline cached = RedisClient.get(RedisKey.R4J_TIMELINE.of(region, gameId), LOLTimeline.class);
        if (cached != null) return cached;

        return QueueHandler.<LOLTimeline>submit(RiotScheduler.class, shard, shard.name() + ":timeline:" + gameId,
            "timeline id=" + gameId, priority == null ? JobPriority.IMMEDIATE : priority, ignored -> {
                LOLTimeline timeline = RIOT_API.getLoLAPI().getMatchAPI().getTimeline(shard.toRegionShard(), gameId);
                if (timeline != null) RedisClient.set(RedisKey.R4J_TIMELINE, timeline, region, gameId);
                return timeline;
            }).join();
    }

    public static void clearTimelineCache(LOLMatch match) {
        if (match == null || match.getPlatform() == null) return;
        clearTimelineCache(MatchUtils.fullGameId(match), match.getPlatform());
    }

    public static boolean repairTimeline(String gameId, LeagueShard shard, LOLTimeline timeline) {
        if (!valid(gameId, shard)) {
            return false;
        }
        Tracker.RebuiltTimeline rebuilt = Tracker.rebuildTimeline(timeline);
        if (rebuilt == null) {
            return false;
        }
        if (!MongoDB.updateMatchSkillOrders(gameId, rebuilt.skillOrders())) {
            return false;
        }
        try {
            return MongoDB.updateMatchEvents(gameId, rebuilt.events());
        } finally {
            invalidate(gameId, shard);
        }
    }

    public static void clearTimelineCache(String gameId, LeagueShard shard) {
        if (!valid(gameId, shard)) return;
        CacheInvalidationService.clearRedis(
            RedisKey.R4J_TIMELINE, shard.toRegionShard().name(), gameId);
    }

    public static void invalidateR4JMatch(String gameId, LeagueShard shard) {
        if (!valid(gameId, shard)) return;
        CacheInvalidationService.clearRedis(RedisKey.R4J_MATCH, shard.toRegionShard().name(), gameId);
    }

    public static ApiResult<Match> getDetail(String gameId, LeagueShard shard) {
        Match match = find(gameId, shard);
        if (match != null) return ApiResult.ready(match);
        queue(shard, gameId);
        return ApiResult.pending();
    }

    public static void queue(LeagueShard shard, String gameId) {
        if (!valid(gameId, shard)) return;
        QueueHandler.background(SyncScheduler.class, shard, "match:" + gameId,
            "match fetch id=" + gameId, task -> fetchAndInsert(task, shard, gameId));
    }

    public static void queueMatchHistory(String puuid, LeagueShard shard, boolean all) {
        if (!valid(puuid, shard)) return;
        String key = "match-history:" + shard.name() + ':' + puuid + ':' + (all ? "all" : "recent");
        QueueHandler.background(SyncScheduler.class, shard, key, key, task -> {
            var summoner = SummonerService.getRiotSummoner(puuid, shard, task.priority());
            if (summoner == null) throw new IllegalStateException("Summoner unavailable: " + puuid);
            importHistory(summoner, null, task.priority(), all);
            return null;
        });
    }

    public static void importHistory(
            no.stelar7.api.r4j.pojo.lol.summoner.Summoner summoner,
            GameQueueType queue,
            JobPriority priority) {
        importHistory(summoner, queue, priority, true);
    }

    public static CompletableFuture<MatchPage> getPage(
            String puuid,
            Filter filter,
            int offset,
            int limit,
            MatchOrder order,
            MatchFacetQuery facetQuery) {
        if (filter == null || !valid(puuid, filter.region()) || offset < 0 || limit < 1 || order == null
                || facetQuery == null || facetQuery.shard() != filter.region()) {
            return CompletableFuture.completedFuture(new MatchPage(List.of(), limit, offset, 0, false));
        }

        CompletableFuture<StoredPage> page = CompletableFuture.supplyAsync(
            () -> findPage(puuid, filter, offset, limit, order),
            MATCH_READ_EXECUTOR
        );
        CompletableFuture<MatchFacets> facets = CompletableFuture.supplyAsync(
            () -> FacetsService.get(puuid, facetQuery),
            MATCH_READ_EXECUTOR
        );
        return page.thenCombine(facets, (stored, matchFacets) -> new MatchPage(
            stored.matches(), limit, offset, matchFacets.total(), stored.hasMore(), matchFacets.facets(), null));
    }

    public static RankHistory getRankHistory(String puuid, LeagueShard shard, RankHistoryQuery query) {
        if (!valid(puuid, shard) || query == null || !GameQueueTypeUtils.isRanked(query.queue()) || query.order() == null) {
            return new RankHistory(List.of(), 0, null);
        }
        RankHistoryPeriod period = rankHistoryPeriod(query);
        Filter filter = Filter.summoner(period.timeStart(), period.timeEnd()).setQueue(query.queue());
        RankHistoryMetadata metadata = new RankHistoryMetadata(
            query.view() == null ? null : query.view().value(),
            period.season() == null ? null : period.season().year(),
            query.patch(),
            query.timeStart() == 0 ? null : query.timeStart(),
            query.timeEnd() == 0 ? null : query.timeEnd(),
            filter
        );
        if (period.timeEnd() < period.timeStart()) return new RankHistory(List.of(), 0, metadata);

        List<RankHistoryMatch> source = rankHistorySource(puuid, shard, period.seasons());
        List<RankHistoryMatch> items = new ArrayList<>();
        for (RankHistoryMatch match : source) {
            if (matchesRankHistoryFilter(match, period.timeStart(), period.timeEnd(), query.queue(), query.patch())) items.add(match);
        }
        items.sort(rankHistoryOrder(query.order()));
        return new RankHistory(items, items.size(), metadata);
    }

    public record StoredPage(List<Match> matches, boolean hasMore) {}

    public static StoredPage findPage(String puuid, Filter filter, int offset, int limit, MatchOrder order) {
        if (filter == null || !valid(puuid, filter.region()) || offset < 0 || limit < 1 || order == null)
            throw new IllegalArgumentException("Invalid stored match page scope");
        List<Match> matches = MongoDB.findMatchPage(puuid, filter, offset, limit + 1, order.ascending());
        boolean hasMore = matches.size() > limit;
        return new StoredPage(hasMore ? List.copyOf(matches.subList(0, limit)) : matches, hasMore);
    }

    public static void invalidate(String gameId, LeagueShard shard) {
        if (!valid(gameId, shard)) return;
        CacheInvalidationService.clearRedis(
            RedisKey.MATCH_DETAIL, LeagueShardUtils.cacheRegion(shard), shard.name(), gameId);
    }

    public static void invalidate(Match match) {
        if (match == null || !valid(match.gameId, match.leagueShard)) return;
        invalidate(match.gameId, match.leagueShard);
        if (match.participants == null) return;
        for (Participant participant : match.participants) {
            if (participant == null || participant.puuid == null || participant.puuid.isBlank()) continue;
            CacheInvalidationService.clearRedis(
                RedisKey.SUMMONER_DATA,
                LeagueShardUtils.cacheRegion(match.leagueShard), match.leagueShard.name(), participant.puuid);
        }
    }

    public static List<String> getRecentIds(
            no.stelar7.api.r4j.pojo.lol.summoner.Summoner summoner,
            GameQueueType queue,
            int index) {
        if (summoner == null || index < 0) return List.of();

        int batchIndex = index / MATCH_LIST_BATCH_SIZE * MATCH_LIST_BATCH_SIZE;
        List<String> values = getMatchlist(summoner, queue, batchIndex, MATCH_LIST_BATCH_SIZE, 0, null);
        int batchOffset = index - batchIndex;
        return batchOffset >= values.size() ? List.of() : values.subList(batchOffset, values.size());
    }

    public static void invalidateMatchlist(
            no.stelar7.api.r4j.pojo.lol.summoner.Summoner summoner,
            GameQueueType queue,
            int index) {
        if (summoner == null || index < 0) return;

        int batchIndex = index / MATCH_LIST_BATCH_SIZE * MATCH_LIST_BATCH_SIZE;
        CacheInvalidationService.clearMatchHistory(summoner, queue, batchIndex, MATCH_LIST_BATCH_SIZE, 0, null);
    }

    public static List<String> getMatchlist(
            no.stelar7.api.r4j.pojo.lol.summoner.Summoner summoner,
            GameQueueType queue,
            int index,
            int count,
            long startTime,
            MatchlistMatchType type) {
        return getMatchlist(summoner, queue, index, count, startTime, type, JobPriority.IMMEDIATE);
    }

    public static List<String> getMatchlist(
            no.stelar7.api.r4j.pojo.lol.summoner.Summoner summoner,
            GameQueueType queue,
            int index,
            int count,
            long startTime,
            MatchlistMatchType type,
            JobPriority priority) {
        if (summoner == null || index < 0 || count < 0 || startTime < 0) return List.of();

        int requestedCount = count == 0 ? MATCH_LIST_BATCH_SIZE : count;
        String requestKey = matchListRequestKey(queue, requestedCount, startTime, type);
        String cacheKey = RedisKey.R4J_MATCH_LIST.of(summoner.getPlatform().name(), summoner.getPUUID(), requestKey, index);
        List<String> cached = RedisClient.get(cacheKey, MATCH_IDS_TYPE);
        if (cached != null) return cached;

        try {
            return getMatchlistAsync(summoner, queue, index, count, startTime, type, priority).join();
        } catch (CompletionException exception) {
            return List.of();
        }
    }

    public static CompletableFuture<List<String>> getMatchlistAsync(
            no.stelar7.api.r4j.pojo.lol.summoner.Summoner summoner,
            GameQueueType queue,
            int index,
            int count,
            long startTime,
            MatchlistMatchType type) {
        return getMatchlistAsync(summoner, queue, index, count, startTime, type, JobPriority.IMMEDIATE);
    }

    public static CompletableFuture<List<String>> getMatchlistAsync(
            no.stelar7.api.r4j.pojo.lol.summoner.Summoner summoner,
            GameQueueType queue,
            int index,
            int count,
            long startTime,
            MatchlistMatchType type,
            JobPriority priority) {
        if (summoner == null || index < 0 || count < 0 || startTime < 0) return CompletableFuture.completedFuture(List.of());

        int requestedCount = count == 0 ? MATCH_LIST_BATCH_SIZE : count;
        String requestKey = matchListRequestKey(queue, requestedCount, startTime, type);
        String cacheKey = RedisKey.R4J_MATCH_LIST.of(summoner.getPlatform().name(), summoner.getPUUID(), requestKey, index);
        List<String> cached = RedisClient.get(cacheKey, MATCH_IDS_TYPE);
        if (cached != null) return CompletableFuture.completedFuture(cached);

        String id = summoner.getPUUID() + ":" + requestKey + ":" + index;
        return QueueHandler.submit(RiotScheduler.class, summoner.getPlatform(),
            summoner.getPlatform().name() + ":match-list:" + id, "match list puuid=" + summoner.getPUUID(),
            priority == null ? JobPriority.IMMEDIATE : priority, ignored -> {
                MatchListBuilder builder = matchListBuilder(summoner, queue, index, requestedCount, startTime, type);
                List<String> values = builder.get();
                if (values == null) return List.of();
                RedisClient.set(RedisKey.R4J_MATCH_LIST, values,
                    summoner.getPlatform().name(), summoner.getPUUID(), requestKey, index);
                return values;
            });
    }

    public static List<String> getSeasonPuuids(LeagueShard shard, long seasonStart, long seasonEnd) {
        return MongoDB.findSeasonSummonerPuuids(shard, seasonStart, seasonEnd);
    }

    public static List<QueryRecord> getSummonerData(String puuid, LeagueShard shard) {
        String key = RedisKey.SUMMONER_DATA.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid);
        List<QueryRecord> cached = RedisClient.get(key, new TypeReference<List<QueryRecord>>() {});
        if (cached != null) return cached;

        List<QueryRecord> result = MongoDB.findSummonerData(
            puuid,
            shard,
            0,
            Long.MAX_VALUE,
            GameQueueType.TEAM_BUILDER_RANKED_SOLO
        );
        RedisClient.set(RedisKey.SUMMONER_DATA, result, LeagueShardUtils.cacheRegion(shard), shard.name(), puuid);
        return result;
    }

    public static String matchListRequestKey(
            GameQueueType queue,
            int count,
            long startTime,
            MatchlistMatchType type) {
        return "queue=" + (queue == null ? "null" : queue.name())
            + ":count=" + count
            + ":startTime=" + startTime
            + ":type=" + (type == null ? "null" : type.name());
    }

    // ============================================================================

    private static void localRanking(Match match) {
        if (match == null || match.rank != null || match.leagueShard == null || match.participants == null || match.queue == null) return;
        GameQueueType queue = GameQueueTypeUtils.rankedCanonicalQueue(match.queue);
        List<TierDivisionType> tiers = new ArrayList<>();
        for (Participant participant : match.participants) {
            if (participant == null || participant.puuid == null || participant.puuid.isBlank()) continue;
            Map<GameQueueType, Rank> ranks = MongoDB.findRanks(participant.puuid, match.leagueShard);
            if (ranks == null) continue;
            Rank rank = ranks.get(queue);
            if (rank == null) rank = Rank.unranked();
            participant.rankProgress = RankProgressUtils.snapshot(rank);
            if (rank.tier() != null) tiers.add(rank.tier());
        }
        if (!tiers.isEmpty()) match.setRank(TierDivisionUtils.getAverageRank(tiers));
    }

    private static void upsertRankProgress(List<String> gameIds, String puuid, RankProgress progress, LeagueShard shard) {
        if (!RankProgressUtils.hasCurrentSnapshot(progress) || gameIds == null) return;
        for (String gameId : gameIds) {
            if (MongoDB.updateUntrackedParticipantRankProgress(gameId, puuid, progress)) invalidate(gameId, shard);
        }
    }

    private static Match fetchAndInsert(Job<?> task, LeagueShard shard, String gameId) {
        task.phase("FETCH");
        task.trackItem(gameId);
        Match existing = find(gameId, shard);
        if (existing != null) {
            task.done(gameId);
            return existing;
        }
        Match match = insert(fetchAsync(gameId, shard, task.priority()).join(), task.priority());
        if (match != null) task.done(gameId);
        else task.missing(gameId);
        return match;
    }

    private static void importHistory(no.stelar7.api.r4j.pojo.lol.summoner.Summoner summoner,
            GameQueueType queue, JobPriority priority, boolean all) {
        if (summoner == null || summoner.getPlatform() == null) throw new IllegalArgumentException("Summoner unavailable");
        LeagueShard shard = summoner.getPlatform();
        java.util.Set<String> ids = new java.util.LinkedHashSet<>();
        int index = 0;
        List<String> page;
        do {
            int offset = index;
            String key = shard.name() + ":match-list:" + summoner.getPUUID() + ':'
                + matchListRequestKey(queue, MATCH_LIST_BATCH_SIZE, 0, null) + ':' + offset;
            page = QueueHandler.<List<String>>submit(RiotScheduler.class, shard, key, "match list puuid=" + summoner.getPUUID(),
                priority, task -> {
                    List<String> result = matchListBuilder(summoner, queue, offset, MATCH_LIST_BATCH_SIZE, 0, null).get();
                    if (result == null) throw new IllegalStateException("Riot returned no match list");
                    return result;
                }).join();
            ids.addAll(page);
            index += page.size();
        } while (all && page.size() == MATCH_LIST_BATCH_SIZE);
        for (String id : ids) if (!MongoDB.hasMatch(id)) queue(MatchUtils.matchShard(id, shard), id);
    }

    private static List<RankHistoryMatch> rankHistorySource(
            String puuid,
            LeagueShard shard,
            List<SeasonUtils.SeasonRange> seasons) {
        List<RankHistoryMatch> result = new ArrayList<>();
        for (SeasonUtils.SeasonRange season : seasons) result.addAll(rankHistorySource(puuid, shard, season));
        return result;
    }

    private static List<RankHistoryMatch> rankHistorySource(
            String puuid,
            LeagueShard shard,
            SeasonUtils.SeasonRange season) {
        String cacheRegion = LeagueShardUtils.cacheRegion(shard);
        String key = RedisKey.SUMMONER_RANK_HISTORY.of(cacheRegion, shard.name(), puuid, season.season());
        List<RankHistoryMatch> cached = RedisClient.get(key, RANK_HISTORY_TYPE);
        if (cached != null) return cached;

        List<RankHistoryMatch> source = MongoDB.findRankHistoryMatches(puuid, shard, season.start(), season.end());
        RedisClient.setCached(RedisKey.SUMMONER_RANK_HISTORY, JsonCodec.toJson(source),
            cacheRegion, shard.name(), puuid, season.season());
        return source;
    }

    private static boolean matchesRankHistoryFilter(
            RankHistoryMatch match,
            long timeStart,
            long timeEnd,
            GameQueueType queue,
            String patch) {
        return match != null && GameQueueTypeUtils.canonicalQueue(queue) == GameQueueTypeUtils.canonicalQueue(match.queue())
            && match.timeStart() >= timeStart && match.timeStart() <= timeEnd
            && (patch == null || patch.equals(match.patch()));
    }

    private static Comparator<RankHistoryMatch> rankHistoryOrder(MatchOrder order) {
        Comparator<RankHistoryMatch> comparator = Comparator.comparingLong(RankHistoryMatch::timeStart)
            .thenComparing(RankHistoryMatch::gameId);
        return order.ascending() ? comparator : comparator.reversed();
    }

    private static RankHistoryPeriod rankHistoryPeriod(RankHistoryQuery query) {
        SeasonUtils.SeasonRange selected = rankHistorySeason(query);
        long now = System.currentTimeMillis();
        long start = selected.start();
        long end = selected.end();
        if (query.view() == RankHistoryView.PROFILE) {
            start = now - java.time.Duration.ofDays(10).toMillis();
            end = now;
            selected = null;
        } else if (query.timeStart() != 0) {
            start = Math.max(start, query.timeStart());
        } else if (query.timeEnd() != 0) {
            end = Math.min(end, query.timeEnd());
        }
        List<SeasonUtils.SeasonRange> seasons = selected == null
            ? SeasonUtils.getSeasonRanges(start, end)
            : List.of(selected);
        return new RankHistoryPeriod(selected, seasons, start, end);
    }

    private static SeasonUtils.SeasonRange rankHistorySeason(RankHistoryQuery query) {
        if (query.season() != null) return SeasonUtils.getSeasonRange(query.season());
        if (query.patch() != null) {
            int separator = query.patch().indexOf('.');
            int year = 2010 + Integer.parseInt(query.patch().substring(0, separator));
            SeasonUtils.SeasonRange season = SeasonUtils.getSeasonRange(year);
            if (season == null) throw new IllegalArgumentException("No configured season matches patch " + query.patch());
            return season;
        }
        SeasonUtils.SeasonRange season = SeasonUtils.getCurrentSeasonRange();
        if (season == null) throw new IllegalStateException("Current season range is unavailable");
        return season;
    }

    private record RankHistoryPeriod(
        SeasonUtils.SeasonRange season,
        List<SeasonUtils.SeasonRange> seasons,
        long timeStart,
        long timeEnd
    ) {}

    private static MatchListBuilder matchListBuilder(
            no.stelar7.api.r4j.pojo.lol.summoner.Summoner summoner,
            GameQueueType queue,
            int index,
            int count,
            long startTime,
            MatchlistMatchType type) {
        MatchListBuilder builder = summoner.getLeagueGames().withBeginIndex(index);
        if (count > 0) builder = builder.withCount(count);
        if (startTime > 0) builder = builder.withStartTime(startTime);
        if (type != null) builder = builder.withType(type);
        return queue == null ? builder : builder.withQueue(queue);
    }

    private static LOLMatch getCachedR4JMatch(String gameId, LeagueShard shard) {
        return RedisClient.get(
            RedisKey.R4J_MATCH.of(shard.toRegionShard().name(), gameId),
            LOLMatch.class
        );
    }
}
