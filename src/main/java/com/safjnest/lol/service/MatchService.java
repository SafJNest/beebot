package com.safjnest.lol.service;

import static com.safjnest.utils.ValidationUtils.valid;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.fasterxml.jackson.core.type.TypeReference;
import com.safjnest.database.nosql.MongoDB;
import com.safjnest.database.redis.RedisClient;
import com.safjnest.database.redis.RedisKey;
import com.safjnest.lol.events.LolEvents;
import com.safjnest.lol.events.RedisEventKeys;
import com.safjnest.database.sql.QueryRecord;
import com.safjnest.lol.model.ApiResult;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.model.ResponseMetadata;
import com.safjnest.lol.model.match.Match;
import com.safjnest.lol.model.match.MatchFacetQuery;
import com.safjnest.lol.model.match.MatchFacets;
import com.safjnest.lol.model.match.MatchHistoryStatus;
import com.safjnest.lol.model.match.MatchHistoryStatus.State;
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
import com.safjnest.lol.tracker.TrackerScheduler;
import com.safjnest.lol.utils.LeagueShardUtils;
import com.safjnest.lol.utils.GameQueueTypeUtils;
import com.safjnest.lol.utils.MatchUtils;
import com.safjnest.lol.utils.RankProgressUtils;
import com.safjnest.lol.utils.SeasonUtils;
import com.safjnest.lol.utils.TierDivisionUtils;
import com.safjnest.status.log.BotLogger;
import com.safjnest.utils.JsonCodec;

import no.stelar7.api.r4j.basic.calling.DataCallBuilder;
import no.stelar7.api.r4j.basic.constants.api.URLEndpoint;
import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.api.regions.RegionShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.lol.MatchlistMatchType;
import no.stelar7.api.r4j.basic.constants.types.lol.TierDivisionType;
import no.stelar7.api.r4j.basic.utils.Pair;
import no.stelar7.api.r4j.pojo.lol.match.v5.LOLMatch;
import no.stelar7.api.r4j.pojo.lol.match.v5.LOLTimeline;
import no.stelar7.api.r4j.pojo.shared.GAMHSMatch;

public final class MatchService {

    static final int MATCH_LIST_BATCH_SIZE = 100;
    public static final int RECENT_MATCH_COUNT = 20;

    private static final int HISTORY_RESULT_RETENTION_MINUTES = 10;
    private static final long HISTORY_MIN_INTERVAL_MILLIS = 2_000;
    private static final long HISTORY_RATE_LIMIT_MARGIN_MILLIS = 500;
    private static final ExecutorService HISTORY_IMPORT_EXECUTOR = Executors.newSingleThreadExecutor(
        Thread.ofVirtual().name("lol-history-import").factory());
    private static final ConcurrentMap<HistoryKey, HistoryImport> HISTORY_IMPORTS = new ConcurrentHashMap<>();

    private static final Executor MATCH_READ_EXECUTOR = command -> Thread.ofVirtual()
        .name("lol-match-read")
        .start(command);
    private static final TypeReference<List<String>> MATCH_IDS_TYPE = new TypeReference<List<String>>() {};
    private static final TypeReference<List<RankHistoryMatch>> RANK_HISTORY_TYPE = new TypeReference<>() {};

    private static final no.stelar7.api.r4j.impl.R4J RIOT_API = com.safjnest.lol.LeagueHandler.getRiotApi();
    // Accessed only by the single history import worker, including across profile changes.
    private static long lastHistoryRequestFinishedAt;

    private record HistoryKey(String puuid, LeagueShard shard) {}

    private enum ImportOutcome { IMPORTED, SKIPPED, FAILED }

    private record MatchImport(Match match, ImportOutcome outcome) {}

    private static final class HistoryImport {
        private State state = State.DISCOVERING;
        private Integer total;
        private int imported;
        private int skipped;
        private int failed;
        private boolean pausedForTracker;
        private Long intervalMillis;
        private double averageMatchMillis;

        synchronized MatchHistoryStatus status() {
            int processed = imported + skipped + failed;
            Long etaSeconds = switch (state) {
                case COMPLETED -> 0L;
                case RUNNING -> pausedForTracker || intervalMillis == null ? null
                    : (long) Math.ceil((total - processed) * (intervalMillis + averageMatchMillis) / 1000);
                default -> null;
            };
            return new MatchHistoryStatus(state, total, processed, imported, skipped, failed, pausedForTracker,
                intervalMillis, etaSeconds);
        }

        synchronized boolean finished() {
            return state == State.COMPLETED || state == State.FAILED;
        }

        synchronized void start(int count) {
            total = count;
            state = State.RUNNING;
        }

        synchronized void record(ImportOutcome outcome, long elapsedMillis) {
            int processed = imported + skipped + failed;
            averageMatchMillis = (averageMatchMillis * processed + elapsedMillis) / (processed + 1);
            switch (outcome) {
                case IMPORTED -> imported++;
                case SKIPPED -> skipped++;
                case FAILED -> failed++;
            }
        }

        synchronized void finish(State terminal) {
            pausedForTracker = false;
            state = terminal;
        }

        synchronized void interval(long millis) {
            intervalMillis = millis;
        }

        synchronized void pause(boolean paused) {
            pausedForTracker = paused;
        }
    }

    private MatchService() {
    }

    public static Match find(String gameId, LeagueShard shard) {
        return find(gameId, shard, true);
    }

    public static Match find(String gameId, LeagueShard shard, boolean includeEvents) {
        if (!valid(gameId, shard))
            return null;

        Match cached = RedisClient.get(RedisKey.MATCH_DETAIL, Match.class, LeagueShardUtils.cacheRegion(shard), shard.name(), gameId);
        if (cached != null) {
            if (includeEvents)
                cached.restoreEvents();
            return cached;
        }

        RedisClient.recordMongoFallback(RedisKey.MATCH_DETAIL);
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
            : queue(shard, gameId, JobPriority.IMMEDIATE);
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
                Object response = new DataCallBuilder().withEndpoint(URLEndpoint.V5_MATCH)
                    .withPlatform(region).withURLParameter("{matchId}", gameId).build();
                if (response instanceof GAMHSMatch raw) {
                    LOLMatch match = raw.asLOLMatch();
                    RedisClient.set(RedisKey.R4J_MATCH, match, region.name(), gameId);
                    return match;
                }
                if (response instanceof Pair<?, ?> error && Integer.valueOf(404).equals(error.getKey())) {
                    lookupFailed(shard, gameId, "NOT_FOUND", "Riot has no match with this ID.");
                    return null;
                }
                throw new IllegalStateException("Riot match lookup failed");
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
            if (participant == null || !MatchUtils.isPlayerPuuid(participant.getPuuid()))
                continue;
            if (!MongoDB.upsertSummoner(participant, source.getPlatform())) return null;
        }
        if (inserted) invalidate(match.gameId, match.leagueShard);
        invalidateR4JMatch(fullGameId, source.getPlatform());
        return inserted ? match : find(fullGameId, source.getPlatform());
    }

    public static CompletableFuture<Match> insertAsync(LOLMatch source, JobPriority priority) {
        if (source == null || source.getPlatform() == null) return CompletableFuture.completedFuture(null);
        String gameId = MatchUtils.fullGameId(source);
        return QueueHandler.<MatchImport>submit(SyncScheduler.class, source.getPlatform(), "match:" + gameId,
            "match insert id=" + gameId, priority == null ? JobPriority.NORMAL : priority,
            task -> insertForImport(source, task.priority())).thenApply(MatchImport::match);
    }

    public static void upsertRankProgress(List<Match> matches, LeagueShard shard) {
        if (matches == null || matches.isEmpty() || shard == null) return;
        Map<GameQueueType, Map<String, List<String>>> gameIdsByQueue = new java.util.LinkedHashMap<>();
        for (Match match : matches) {
            if (match == null || match.gameId == null || match.participants == null || match.queue == null) continue;
            GameQueueType queue = GameQueueTypeUtils.rankedCanonicalQueue(match.queue);
            Map<String, List<String>> gameIdsByPuuid = gameIdsByQueue.computeIfAbsent(queue, ignored -> new java.util.LinkedHashMap<>());
            for (Participant participant : match.participants) {
                if (participant == null || !MatchUtils.isPlayerPuuid(participant.puuid))
                    continue;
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
        LOLTimeline cached = RedisClient.get(RedisKey.R4J_TIMELINE, LOLTimeline.class, region, gameId);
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
        try {
            return MongoDB.replaceMatchTimeline(gameId, rebuilt.skillOrders(), rebuilt.events());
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
        queue(shard, gameId, JobPriority.BACKGROUND);
        return ApiResult.pending();
    }

    public static CompletableFuture<Match> getDetailFromRedis(String gameId, LeagueShard shard) {
        return queue(shard, gameId, JobPriority.BACKGROUND);
    }

    public static CompletableFuture<Match> queue(LeagueShard shard, String gameId, JobPriority priority) {
        if (!valid(gameId, shard))
            return CompletableFuture.completedFuture(null);
        return queueImport(shard, gameId, priority).thenApply(MatchImport::match);
    }

    public static MatchHistoryStatus queueMatchHistory(String puuid, LeagueShard shard) {
        HistoryKey scope = new HistoryKey(puuid, shard);
        return HISTORY_IMPORTS.compute(scope, (key, current) ->
            current == null || current.finished() ? startHistoryImport(key) : current).status();
    }

    public static MatchHistoryStatus importHistoryFromRedis(String puuid, LeagueShard shard, Consumer<MatchHistoryStatus> progress)
            throws InterruptedException {
        MatchHistoryStatus current = queueMatchHistory(puuid, shard);
        while (current != null) {
            if (current.state() == State.COMPLETED || current.state() == State.FAILED)
                return current;
            progress.accept(current);
            Thread.sleep(2_000);
            current = historyStatus(puuid, shard);
        }
        return null;
    }

    public static MatchHistoryStatus historyStatus(String puuid, LeagueShard shard) {
        HistoryImport history = HISTORY_IMPORTS.get(new HistoryKey(puuid, shard));
        return history == null ? null : history.status();
    }

    public static void shutdownHistoryImports() {
        HISTORY_IMPORT_EXECUTOR.shutdownNow();
    }

    public static void importHistory(
            no.stelar7.api.r4j.pojo.lol.summoner.Summoner summoner,
            GameQueueType queue,
            JobPriority priority) {
        if (summoner == null || summoner.getPlatform() == null)
            throw new IllegalArgumentException("Summoner unavailable");
        List<String> ids = historyIds(summoner.getPUUID(), summoner.getPlatform(), queue, priority, null);
        Set<String> existing = MongoDB.findExistingIds("match", ids);
        for (String id : ids)
            if (!existing.contains(id)) queue(MatchUtils.matchShard(id, summoner.getPlatform()), id, JobPriority.BACKGROUND);
    }

    static CompletableFuture<List<String>> refreshRecentIds(String puuid, LeagueShard shard) {
        return fetchMatchlist(puuid, shard, null, 0, MATCH_LIST_BATCH_SIZE, 0, 0, null, JobPriority.IMMEDIATE)
            .thenApply(ids -> List.copyOf(ids.subList(0, Math.min(RECENT_MATCH_COUNT, ids.size()))));
    }

    static CompletableFuture<Void> importRecentMatches(String puuid, List<String> ids, LeagueShard shard) {
        List<CompletableFuture<Void>> imports = new ArrayList<>();
        for (String id : missingMatchIds(puuid, ids)) {
            imports.add(syncHistoryMatch(shard, id, JobPriority.IMMEDIATE).thenAccept(outcome -> {
                if (outcome == ImportOutcome.FAILED)
                    throw new IllegalStateException("Match import failed for " + id);
            }));
        }
        return CompletableFuture.allOf(imports.toArray(CompletableFuture<?>[]::new));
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
        return page.thenCombine(facets, (stored, matchFacets) -> matchPage(stored, matchFacets, filter, limit, offset));
    }

    static MatchPage getFreshFirstPage(String puuid, LeagueShard shard) {
        Filter filter = Filter.summoner(0, 0).setRegion(shard);
        SeasonUtils.SeasonRange current = SeasonUtils.getCurrentSeasonRange();
        SeasonUtils.SeasonRange previous = SeasonUtils.getPreviousSeasonRange(current);
        MatchFacetQuery facetQuery = new MatchFacetQuery(shard, List.of(), List.of(), List.of(), List.of(),
            0, 0, "all", MatchFacetQuery.seasonOptions(current, previous));
        StoredPage page = findPage(puuid, filter, 0, RECENT_MATCH_COUNT, MatchOrder.DESC);
        MatchFacets facets = MongoDB.searchFacets(puuid, facetQuery);
        return matchPage(page, facets, filter, RECENT_MATCH_COUNT, 0);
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
        CacheInvalidationService.clearRedis(List.of(
            RedisKey.MATCH_DETAIL.of(LeagueShardUtils.cacheRegion(shard), shard.name(), gameId),
            RedisKey.MATCH_PROJECTION.of(gameId)));
    }

    public static void invalidate(Match match) {
        if (match == null || !valid(match.gameId, match.leagueShard)) return;
        invalidate(match.gameId, match.leagueShard);
        if (match.participants == null) return;
        for (Participant participant : match.participants) {
            if (participant == null || !MatchUtils.isPlayerPuuid(participant.puuid))
                continue;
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
        List<String> cached = RedisClient.get(RedisKey.R4J_MATCH_LIST, cacheKey, MATCH_IDS_TYPE);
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
        List<String> cached = RedisClient.get(RedisKey.R4J_MATCH_LIST, cacheKey, MATCH_IDS_TYPE);
        if (cached != null) return CompletableFuture.completedFuture(cached);

        return fetchMatchlist(summoner.getPUUID(), summoner.getPlatform(), queue, index, requestedCount, startTime, 0, type,
            priority == null ? JobPriority.IMMEDIATE : priority);
    }

    public static List<String> getSeasonPuuids(LeagueShard shard, long seasonStart, long seasonEnd) {
        return MongoDB.findSeasonSummonerPuuids(shard, seasonStart, seasonEnd);
    }

    public static List<QueryRecord> getSummonerData(String puuid, LeagueShard shard) {
        String key = RedisKey.SUMMONER_DATA.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid);
        List<QueryRecord> cached = RedisClient.get(RedisKey.SUMMONER_DATA, key, new TypeReference<List<QueryRecord>>() {});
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
            if (participant == null || !MatchUtils.isPlayerPuuid(participant.puuid))
                continue;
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

    private static CompletableFuture<MatchImport> queueImport(LeagueShard shard, String gameId, JobPriority priority) {
        return QueueHandler.submit(SyncScheduler.class, shard, "match:" + gameId,
            "match fetch id=" + gameId, priority, task -> fetchAndInsert(task, shard, gameId));
    }

    private static MatchImport fetchAndInsert(Job<?> task, LeagueShard shard, String gameId) {
        task.phase("FETCH");
        task.trackItem(gameId);
        Match existing = find(gameId, shard);
        if (existing != null) {
            task.done(gameId);
            return new MatchImport(existing, ImportOutcome.SKIPPED);
        }
        LOLMatch source = fetchAsync(gameId, shard, task.priority()).join();
        MatchImport result = insertForImport(source, task.priority());
        if (result.outcome() == ImportOutcome.SKIPPED && source != null && MatchUtils.isRemake(source))
            lookupFailed(shard, gameId, "EXCLUDED", "Remakes are not stored.");
        recordImport(task, gameId, result.outcome());
        return result;
    }

    private static void lookupFailed(LeagueShard shard, String gameId, String code, String message) {
        LolEvents.Entry.running(null, RedisEventKeys.MATCH_ENSURE, Map.of("gameId", gameId), null)
            .failed(LolEvents.Error.of(code, message, null))
            .store(RedisEventKeys.lookupResult("match", shard, gameId), RedisEventKeys.LOOKUP_TTL_SECONDS);
    }

    private static MatchImport insertForImport(LOLMatch source, JobPriority priority) {
        Match match = insert(source, priority);
        if (match != null) return new MatchImport(match, ImportOutcome.IMPORTED);
        if (source != null && MatchUtils.isRemake(source)) return new MatchImport(null, ImportOutcome.SKIPPED);
        return new MatchImport(null, ImportOutcome.FAILED);
    }

    private static HistoryImport startHistoryImport(HistoryKey scope) {
        HistoryImport history = new HistoryImport();
        CompletableFuture.runAsync(() -> {
            List<String> ids = historyIds(scope.puuid(), scope.shard(), null, JobPriority.BACKGROUND, history);
            List<String> missing = missingMatchIds(scope.puuid(), ids);
            history.start(missing.size());

            for (String id : missing) {
                LeagueShard matchShard = MatchUtils.matchShard(id, scope.shard());
                runHistoryRequest(history, matchShard, () -> {
                    long started = System.nanoTime();
                    return syncHistoryMatch(matchShard, id, JobPriority.BACKGROUND).handle((result, failure) -> {
                        history.record(failure == null ? result : ImportOutcome.FAILED,
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                        return null;
                    });
                }, URLEndpoint.V5_MATCH, URLEndpoint.V5_TIMELINE);
            }
        }, HISTORY_IMPORT_EXECUTOR).whenComplete((result, failure) -> {
            if (failure != null)
                BotLogger.error("Match history import failed for " + scope.shard() + " puuid=" + scope.puuid());
            history.finish(failure == null ? State.COMPLETED : State.FAILED);
            CompletableFuture.delayedExecutor(HISTORY_RESULT_RETENTION_MINUTES, TimeUnit.MINUTES)
                .execute(() -> HISTORY_IMPORTS.remove(scope, history));
        });
        return history;
    }

    private static <T> T runHistoryRequest(HistoryImport history, LeagueShard shard,
            Supplier<CompletableFuture<T>> submit, URLEndpoint... endpoints) {
        long interval = Math.max(HISTORY_MIN_INTERVAL_MILLIS,
            RiotScheduler.minimumRequestSpacing(shard, endpoints) + HISTORY_RATE_LIMIT_MARGIN_MILLIS);
        history.interval(interval);
        if (lastHistoryRequestFinishedAt != 0) {
            long remainingWait = TimeUnit.MILLISECONDS.toNanos(interval) - (System.nanoTime() - lastHistoryRequestFinishedAt);
            if (remainingWait > 0) {
                try {
                    Thread.sleep(Duration.ofNanos(remainingWait));
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Match history import interrupted", exception);
                }
            }
        }

        CompletableFuture<T> request = TrackerScheduler.submitWhenTrackingIdle(() -> history.pause(true), () -> {
            history.pause(false);
            return submit.get();
        });
        try {
            return request.join();
        } finally {
            lastHistoryRequestFinishedAt = System.nanoTime();
        }
    }

    private static void recordImport(Job<?> task, String id, ImportOutcome outcome) {
        switch (outcome) {
            case IMPORTED -> task.done(id);
            case SKIPPED -> task.missing(id);
            case FAILED -> task.failed(id);
        }
    }

    private static List<String> historyIds(String puuid, LeagueShard shard, GameQueueType queue, JobPriority priority,
            HistoryImport history) {
        Set<String> ids = new LinkedHashSet<>();
        long endTime = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis());
        int index = 0;
        List<String> page;
        do {
            int offset = index;
            Supplier<CompletableFuture<List<String>>> fetch = () ->
                fetchMatchlist(puuid, shard, queue, offset, MATCH_LIST_BATCH_SIZE, 0, endTime, null, priority);
            page = history == null ? fetch.get().join() : runHistoryRequest(history, shard, fetch, URLEndpoint.V5_MATCHLIST);
            ids.addAll(page);
            index += page.size();
        } while (page.size() == MATCH_LIST_BATCH_SIZE);
        return List.copyOf(ids);
    }

    private static List<String> missingMatchIds(String puuid, List<String> ids) {
        Set<String> existing = MongoDB.findExistingIds("match", ids);
        Set<String> indexed = MongoDB.findIndexedMatchIds(puuid, List.copyOf(existing));
        return ids.stream().filter(id -> !indexed.contains(id)).toList();
    }

    private static CompletableFuture<ImportOutcome> syncHistoryMatch(LeagueShard shard, String id, JobPriority priority) {
        return queueImport(MatchUtils.matchShard(id, shard), id, priority).thenApplyAsync(result -> {
            if (result.outcome() != ImportOutcome.SKIPPED || result.match() == null) return result.outcome();

            // A previous attempt can have saved the match before its index rows were written.
            MongoDB.upsertMatchIndex(result.match());
            return ImportOutcome.IMPORTED;
        }, MATCH_READ_EXECUTOR);
    }

    private static MatchPage matchPage(StoredPage stored, MatchFacets facets, Filter filter, int limit, int offset) {
        ResponseMetadata metadata = new ResponseMetadata(
            new ResponseMetadata.Pagination(null, null, limit, offset, facets.total(), null, stored.hasMore()),
            null, false, filter);
        return new MatchPage(stored.matches(), limit, offset, facets.total(), stored.hasMore(), facets.facets(), metadata);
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
        List<RankHistoryMatch> cached = RedisClient.get(RedisKey.SUMMONER_RANK_HISTORY, key, RANK_HISTORY_TYPE);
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

    private static CompletableFuture<List<String>> fetchMatchlist(
            String puuid,
            LeagueShard shard,
            GameQueueType queue,
            int index,
            int count,
            long startTime,
            long endTime,
            MatchlistMatchType type,
            JobPriority priority) {
        String requestKey = matchListRequestKey(queue, count, startTime, type);
        String key = shard.name() + ":match-list:" + puuid + ':' + requestKey + ':' + index;
        if (endTime > 0) key += ":endTime=" + endTime;
        return QueueHandler.submit(RiotScheduler.class, shard, key, "match list puuid=" + puuid, priority, ignored -> {
            DataCallBuilder request = new DataCallBuilder().withEndpoint(URLEndpoint.V5_MATCHLIST)
                .withPlatform(shard.toRegionShard()).withURLParameter("{PUUID}", puuid)
                .withQueryParameter("start", Integer.toString(index)).withQueryParameter("count", Integer.toString(count));
            if (queue != null) request.withQueryParameter("queue", queue.getValues()[0].toString());
            if (startTime > 0) request.withQueryParameter("startTime", Long.toString(startTime));
            if (endTime > 0) request.withQueryParameter("endTime", Long.toString(endTime));
            if (type != null) request.withQueryParameter("type", type.getValue());

            // MatchListBuilder turns Riot errors into an empty page, which would end an import early.
            if (!(request.build() instanceof List<?> response))
                throw new IllegalStateException("Riot returned no match list");
            List<String> values = new ArrayList<>(response.size());
            for (Object value : response) values.add((String) value);
            if (endTime == 0) RedisClient.set(RedisKey.R4J_MATCH_LIST, values, shard.name(), puuid, requestKey, index);
            return values;
        });
    }

    private static LOLMatch getCachedR4JMatch(String gameId, LeagueShard shard) {
        return RedisClient.get(RedisKey.R4J_MATCH, LOLMatch.class, shard.toRegionShard().name(), gameId);
    }
}
