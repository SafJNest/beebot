package com.safjnest.lol.service;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.safjnest.database.nosql.MongoDB;
import com.safjnest.database.redis.RedisClient;
import com.safjnest.database.redis.RedisKey;
import com.safjnest.lol.model.ApiResult;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.model.ResponseMetadata;
import com.safjnest.lol.model.competitive.CompetitiveEntry;
import com.safjnest.lol.model.leaderboard.LeaderboardDistribution;
import com.safjnest.lol.model.leaderboard.LeaderboardPage;
import com.safjnest.lol.model.statistics.ProfileStatistics;
import com.safjnest.lol.model.summoner.Mastery;
import com.safjnest.lol.model.summoner.Rank;
import com.safjnest.lol.model.summoner.Summoner;
import com.safjnest.lol.model.summoner.SummonerLeaderboard;
import com.safjnest.lol.model.summoner.SummonerView;
import com.safjnest.lol.queue.QueueHandler;
import com.safjnest.lol.queue.scheduler.DatabaseWorkerType;
import com.safjnest.lol.queue.scheduler.ComputeScheduler;
import com.safjnest.lol.utils.GameQueueTypeUtils;
import com.safjnest.lol.utils.LeagueConstants;
import com.safjnest.lol.utils.LeagueShardUtils;
import com.safjnest.lol.utils.TierDivisionUtils;
import com.safjnest.status.log.BotLogger;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;
import no.stelar7.api.r4j.basic.constants.types.lol.TierDivisionType;
import no.stelar7.api.r4j.basic.constants.types.lol.TierType;
import org.bson.types.Binary;

public class LeaderboardService {

    private final ProfileService profileService = new ProfileService();

    public record StoredPage(List<Summoner> summoners, boolean hasMore, Long total) {}

    public StoredPage findPage(TierType rank, GameQueueType queue, LeagueShard region, LaneType role,
            Integer otpChampionId, int page, int limit) {
        if (page < 1 || limit < 1 || limit >= 50)
            throw new IllegalArgumentException("Invalid stored leaderboard page");
        GameQueueType selectedQueue = GameQueueTypeUtils.canonicalQueue(GameQueueTypeUtils.defaultQueue(queue));
        String selectedRegion = LeagueShardUtils.defaultRegion(region);
        return readPage(rank, selectedQueue, selectedRegion, role, otpChampionId, page, limit, false);
    }

    public ApiResult<LeaderboardPage> getLeaderboard(
        TierType rank, GameQueueType queue, LeagueShard region, LaneType role, int page, int limit
    ) {
        return getLeaderboard(rank, queue, region, role, null, page, limit);
    }

    public ApiResult<LeaderboardPage> getLeaderboard(
        TierType rank, GameQueueType queue, LeagueShard region, LaneType role, Integer otpChampionId, int page, int limit
    ) {
        if (page < 1) throw new IllegalArgumentException("page must be greater than 0");
        if (limit < 1 || limit > 50) throw new IllegalArgumentException("limit must be between 1 and 50");

        GameQueueType selectedQueue = GameQueueTypeUtils.canonicalQueue(GameQueueTypeUtils.defaultQueue(queue));
        String selectedRegion = LeagueShardUtils.defaultRegion(region);
        String rankKey = rank == null ? LeagueConstants.ALL : rank.name();
        String roleKey = role == null ? LeagueConstants.ALL : role.name();
        String otpKey = otpChampionId == null ? LeagueConstants.ALL : otpChampionId.toString();
        String key = RedisKey.LEADERBOARD_PAGE.of(
            rankKey, selectedQueue.name(), selectedRegion, roleKey, otpKey, page, limit
        );
        LeaderboardPage cached = RedisClient.get(RedisKey.LEADERBOARD_PAGE, key, LeaderboardPage.class);
        if (cached != null) return ApiResult.ready(resolvePageRankings(cached));

        StoredPage stored = readPage(rank, selectedQueue, selectedRegion, role, otpChampionId, page, limit, true);
        return ApiResult.ready(buildPage(rank, selectedQueue, selectedRegion, role, otpChampionId,
            page, limit, stored.summoners(), stored.total(), true));
    }

    public ApiResult<LeaderboardPage> getLeaderboardForSummoner(
            String identity, GameQueueType queue, LeagueShard region, int limit) {
        if (limit < 1 || limit > 50) throw new IllegalArgumentException("limit must be between 1 and 50");
        if (identity == null || identity.isBlank()) return ApiResult.notFound();

        GameQueueType selectedQueue = GameQueueTypeUtils.canonicalQueue(GameQueueTypeUtils.defaultQueue(queue));
        String selectedRegion = LeagueShardUtils.defaultRegion(region);
        Summoner targetSummoner = MongoDB.findSummonerExact(identity, region);
        if (targetSummoner == null || targetSummoner.region() == null) return ApiResult.notFound();
        Map<GameQueueType, Rank> storedRanks = targetSummoner.ranks();
        Rank targetRank = storedRanks == null ? null : storedRanks.get(selectedQueue);
        if (targetRank == null || targetRank.tier() == null || targetRank.tier() == TierDivisionType.UNRANKED)
            return ApiResult.notFound();
        TierType selectedRank = tier(targetRank.tier());
        if (selectedRank == null || selectedRank == TierType.UNRANKED) return ApiResult.notFound();

        CompetitiveEntry target = MongoDB.findCompetitive(targetSummoner.puuid(), selectedQueue);
        if (target == null || !targetSummoner.puuid().equals(target.puuid()) || target.queue() != selectedQueue
                || target.region() != targetSummoner.region()
                || TierDivisionUtils.getTierFromMmr(target.mmr()) != selectedRank
                || (!LeagueConstants.GLOBAL_REGION.equals(selectedRegion) && !selectedRegion.equals(target.region().name())))
            return ApiResult.notFound();

        long total = findLeaderboardCount(selectedRank, selectedQueue, selectedRegion, null, null);
        long before = redisPositionBefore(selectedQueue, selectedRegion, targetRank.tier(), target);
        List<Summoner> summoners = null;
        if (before >= 0) summoners = redisPage(selectedQueue, selectedRegion, selectedRank, before, limit);
        if (summoners != null) {
            boolean foundTarget = false;
            for (Summoner summoner : summoners) if (targetSummoner.puuid().equals(summoner.puuid())) foundTarget = true;
            if (!foundTarget) summoners = null;
        }
        if (summoners == null) {
            before = MongoDB.countLeaderboardEntriesBefore(selectedRank, selectedQueue, selectedRegion, target);
            summoners = MongoDB.findLeaderboardSeekPage(
                selectedRank, selectedQueue, selectedRegion, target, before % limit, limit);
        }
        int page = pageForPosition(before, limit);
        LeaderboardPage leaderboardPage = buildPage(selectedRank, selectedQueue, selectedRegion, null, null,
            page, limit, summoners, total, false);
        ResponseMetadata metadata = summonerMetadata(leaderboardPage, selectedQueue, selectedRank, region);
        return ApiResult.ready(leaderboardPage.withMetadata(metadata), metadata);
    }

    public LeaderboardDistribution getRankDistribution(GameQueueType queue, LeagueShard region) {
        GameQueueType selectedQueue = GameQueueTypeUtils.canonicalQueue(GameQueueTypeUtils.defaultQueue(queue));
        String selectedRegion = LeagueShardUtils.defaultRegion(region);
        return AggregateService.get(RedisKey.LEADERBOARD_RANK_DISTRIBUTION, LeaderboardDistribution.class,
            () -> new LeaderboardDistribution(MongoDB.findRankDistribution(selectedQueue, selectedRegion)),
            selectedQueue.name(), selectedRegion);
    }

    public LeaderboardDistribution getTopRegions(GameQueueType queue, TierType rank) {
        requireRank(rank);
        GameQueueType selectedQueue = GameQueueTypeUtils.canonicalQueue(GameQueueTypeUtils.defaultQueue(queue));
        return AggregateService.get(RedisKey.LEADERBOARD_TOP_REGIONS, LeaderboardDistribution.class,
            () -> new LeaderboardDistribution(MongoDB.findTopRegions(selectedQueue, rank)), selectedQueue.name(), rank.name());
    }

    public static Object calculateAggregate(RedisKey key, List<String> arguments) {
        GameQueueType queue = GameQueueTypeUtils.canonicalQueue(GameQueueType.valueOf(arguments.get(0)));
        return switch (key) {
            case LEADERBOARD_COUNT -> MongoDB.findLeaderboardCount(
                LeagueConstants.ALL.equals(arguments.get(2)) ? null : TierType.valueOf(arguments.get(2)),
                queue, arguments.get(1), LeagueConstants.ALL.equals(arguments.get(3)) ? null : LaneType.valueOf(arguments.get(3)),
                LeagueConstants.ALL.equals(arguments.get(4)) ? null : Integer.valueOf(arguments.get(4)));
            case LEADERBOARD_RANK_DISTRIBUTION -> new LeaderboardDistribution(MongoDB.findRankDistribution(queue, arguments.get(1)));
            case LEADERBOARD_TOP_REGIONS -> new LeaderboardDistribution(MongoDB.findTopRegions(queue, TierType.valueOf(arguments.get(1))));
            default -> throw new IllegalArgumentException("Unsupported leaderboard aggregate: " + key);
        };
    }

    public static Map<String, Map<String, Long>> calculateDivisionCounts(String queue) {
        Map<String, Map<String, Long>> scopes = MongoDB.findCompetitiveRankCounts(
            GameQueueTypeUtils.canonicalQueue(GameQueueType.valueOf(queue)));
        for (LeagueShard shard : LeagueShardUtils.getActives()) scopes.putIfAbsent(shard.name(), new LinkedHashMap<>());
        scopes.putIfAbsent(LeagueConstants.GLOBAL_REGION, new LinkedHashMap<>());
        for (Map<String, Long> counts : scopes.values())
            for (TierDivisionType division : TierDivisionUtils.descendingRankedDivisions()) counts.putIfAbsent(division.name(), 0L);
        return scopes;
    }

    public void rebuildHighEloAndTrackedProfileStatistics() {
        Filter filter = Filter.canonical();
        Set<String> processedPuuids = new HashSet<>();

        for (LeagueShard shard : LeagueShardUtils.getActives()) {
            for (GameQueueType queue : GameQueueTypeUtils.profileRebuildQueues()) {
                for (TierType rank : TierDivisionUtils.profileRebuildTiers()) {
                    long offset = 0;
                    while (true) {
                        List<Summoner> page = MongoDB.findLeaderboardPage(
                            rank, queue, shard.name(), offset, 50
                        );
                        if (page.isEmpty()) break;

                        rebuildProfilePage(page, filter, processedPuuids);
                        offset += page.size();
                        if (page.size() < 50) break;
                    }
                }
            }
        }

        List<Summoner> tracked = MongoDB.findTrackedSummonerModels();
        rebuildProfilePage(tracked, filter, processedPuuids);

    }

    public static Map<GameQueueType, Rank> resolveRankings(
        String puuid,
        LeagueShard region,
        Map<GameQueueType, Rank> ranks
    ) {
        if (puuid == null || puuid.isBlank()) return ranks == null ? Map.of() : Map.copyOf(ranks);
        return resolveRankings(List.of(new RankedSummoner(puuid, region, ranks))).getOrDefault(puuid,
            ranks == null ? Map.of() : Map.copyOf(ranks));
    }

    public static Map<String, Map<GameQueueType, Rank>> resolveRankings(List<RankedSummoner> subjects) {
        Map<String, Map<GameQueueType, Rank>> result = new LinkedHashMap<>();
        List<String> keys = new ArrayList<>();
        List<byte[]> members = new ArrayList<>();
        List<RankTarget> targets = new ArrayList<>();
        Set<RankSegment> segments = new LinkedHashSet<>();
        Map<String, Map<TierDivisionType, Long>> counts = new HashMap<>();

        if (subjects == null) return result;
        for (RankedSummoner subject : subjects) {
            if (subject == null || subject.puuid() == null || subject.puuid().isBlank() || subject.ranks() == null) continue;
            Map<GameQueueType, Rank> enriched = new LinkedHashMap<>(subject.ranks());
            result.put(subject.puuid(), enriched);
            if (subject.region() == null) continue;
            for (Map.Entry<GameQueueType, Rank> entry : subject.ranks().entrySet()) {
                GameQueueType queue = entry.getKey() == null ? null : GameQueueTypeUtils.canonicalQueue(entry.getKey());
                Rank rank = entry.getValue();
                if (queue == null || rank == null || rank.tier() == null || rank.tier() == TierDivisionType.UNRANKED) continue;
                String globalSegment = RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT.of(queue.name(), LeagueShardUtils.leaderboardScope(null), rank.tier().name());
                String regionalSegment = RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT.of(queue.name(), LeagueShardUtils.leaderboardScope(subject.region()), rank.tier().name());
                segments.add(new RankSegment(queue, rank.tier(), null));
                segments.add(new RankSegment(queue, rank.tier(), subject.region()));
                Map<TierDivisionType, Long> globalCounts = counts.computeIfAbsent(
                    RedisKey.CONTEXTUAL_LEADERBOARD_COUNTS.of(queue.name(), LeagueShardUtils.leaderboardScope(null)),
                    ignored -> counts(queue, null));
                Map<TierDivisionType, Long> regionalCounts = counts.computeIfAbsent(
                    RedisKey.CONTEXTUAL_LEADERBOARD_COUNTS.of(queue.name(), LeagueShardUtils.leaderboardScope(subject.region())),
                    ignored -> counts(queue, subject.region()));
                targets.add(new RankTarget(subject.puuid(), queue, rank, globalCounts, regionalCounts));
                byte[] member = member(subject.puuid(), queue, (long) rank.wins() - rank.losses());
                keys.add(globalSegment); members.add(member);
                keys.add(regionalSegment); members.add(member);
            }
        }

        ensureIndexesAsync(segments);
        List<Long> positions = RedisClient.reverseRanks(RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT, keys, members);
        for (int index = 0; index + 1 < positions.size(); index += 2) {
            RankTarget target = targets.get(index / 2);
            Map<GameQueueType, Rank> enriched = result.get(target.puuid());
            if (enriched != null) enriched.put(target.queue(), target.rank().withRankings(
                absoluteRanking(target.globalCounts(), target.rank().tier(), positions.get(index)),
                absoluteRanking(target.regionalCounts(), target.rank().tier(), positions.get(index + 1))));
        }
        Map<String, Map<GameQueueType, Rank>> immutable = new LinkedHashMap<>();
        for (Map.Entry<String, Map<GameQueueType, Rank>> entry : result.entrySet()) immutable.put(entry.getKey(), Map.copyOf(entry.getValue()));
        return Map.copyOf(immutable);
    }

    static void updateIndex(CompetitiveEntry previous, CompetitiveEntry next) {
        applyIndexChange(previous, -1);
        applyIndexChange(next, 1);
    }

    public static void warmupIndexAsync() {
        warmupIndex();
    }

    public static void warmupIndex() {
        if (!RedisClient.available()) return;
        Set<RankSegment> segments = new LinkedHashSet<>();
        for (GameQueueType queue : GameQueueTypeUtils.leaderboardQueues()) {
            counts(queue, null);
            for (TierDivisionType tier : TierDivisionUtils.descendingRankedDivisions()) if (TierDivisionUtils.isHighElo(tier)) {
                segments.add(new RankSegment(queue, tier, null));
                for (LeagueShard region : LeagueShardUtils.getActives()) segments.add(new RankSegment(queue, tier, region));
            }
        }
        ensureIndexesAsync(segments);
    }

    public static IndexStatus indexStatus() {
        List<SegmentStatus> segments = new ArrayList<>();
        long memory = 0;
        Set<String> builds = new HashSet<>();
        for (var job : QueueHandler.snapshot()) builds.add(job.key());
        Map<String, Long> accesses = RedisClient.getHashLongs(RedisKey.CONTEXTUAL_LEADERBOARD_ACCESS.of());
        for (String key : RedisClient.members(RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENTS.of())) {
            if (!RedisClient.sortedSetExists(RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT, key)) continue;
            Long usage = RedisClient.memoryUsage(key);
            long used = usage == null ? 0 : usage;
            memory += used;
            long ttl = RedisClient.ttl(RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT, key);
            segments.add(new SegmentStatus(key, RedisClient.sortedSetCardinality(RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT, key), used, ttl == -1, ttl,
                accesses.getOrDefault(key, 0L), builds.contains("leaderboard-index:" + key)));
        }
        return new IndexStatus(segments.size(), memory, List.copyOf(segments));
    }

    public record RankedSummoner(String puuid, LeagueShard region, Map<GameQueueType, Rank> ranks) {}
    public record SegmentStatus(String key, long cardinality, long memoryBytes, boolean permanent, long ttlSeconds, long lastAccess, boolean rebuilding) {}
    public record IndexStatus(long segments, long memoryBytes, List<SegmentStatus> values) {}

    // ============================================================================

    private static StoredPage readPage(TierType rank, GameQueueType queue, String region, LaneType role,
            Integer otpChampionId, int page, int limit, boolean countIfMissing) {
        long offset = (long) (page - 1) * limit;
        int queryLimit = countIfMissing ? limit : limit + 1;
        List<Summoner> rows = MongoDB.findLeaderboardPage(rank, queue, region, role, otpChampionId, offset, queryLimit);
        Long total = findLeaderboardCount(rank, queue, region, role, otpChampionId, countIfMissing);
        boolean extra = rows.size() > limit;
        boolean hasMore = total == null ? extra : offset + limit < total;
        return new StoredPage(extra ? List.copyOf(rows.subList(0, limit)) : rows, hasMore, total);
    }

    private LeaderboardPage buildPage(
            TierType rank, GameQueueType queue, String region, LaneType role, Integer otpChampionId,
            int page, int limit, List<Summoner> summoners, long total, boolean cachePage) {
        long offset = (long) (page - 1) * limit;
        long pages = total == 0 ? 0 : (total + limit - 1) / limit;
        Filter filter = Filter.canonical();
        Map<String, ProfileStatistics> statisticsBySummoner = new HashMap<>();
        Map<LeagueShard, List<String>> puuidsByShard = new HashMap<>();
        for (Summoner summoner : summoners) {
            LeagueShard shard = summoner.region();
            puuidsByShard.computeIfAbsent(shard, ignored -> new ArrayList<>()).add(summoner.puuid());
        }
        for (Map.Entry<LeagueShard, List<String>> entry : puuidsByShard.entrySet())
            statisticsBySummoner.putAll(profileService.getStatistics(entry.getValue(), entry.getKey(), filter));
        for (Summoner summoner : summoners) {
            if (statisticsBySummoner.containsKey(summoner.puuid())) continue;
            ComputeScheduler.startProfileStatistics(summoner, filter);
        }

        List<SummonerLeaderboard> leaderboardSummoners = new ArrayList<>(summoners.size());
        for (int index = 0; index < summoners.size(); index++) {
            Summoner summoner = summoners.get(index);
            Map<GameQueueType, Rank> stored = summoner.ranks();
            Rank rankValue = stored == null ? null : stored.get(queue);
            if (rankValue == null) rankValue = Rank.unranked();
            ProfileStatistics statistics = statisticsBySummoner.get(summoner.puuid());
            List<Mastery> masteries = summoner.masteries();
            SummonerView view = SummonerView.from(
                summoner,
                Map.of(queue, rankValue),
                statistics,
                statistics == null || masteries == null ? List.of() : masteries
            );
            leaderboardSummoners.add(new SummonerLeaderboard(offset + index + 1, view));
        }

        LeaderboardPage response = resolvePageRankings(new LeaderboardPage(page, limit, total, pages, leaderboardSummoners));
        String rankKey = rank == null ? LeagueConstants.ALL : rank.name();
        String roleKey = role == null ? LeagueConstants.ALL : role.name();
        String otpKey = otpChampionId == null ? LeagueConstants.ALL : otpChampionId.toString();
        if (cachePage && statisticsBySummoner.size() == summoners.size()) RedisClient.set(
            RedisKey.LEADERBOARD_PAGE,
            response,
            rankKey, queue.name(), region, roleKey, otpKey, page, limit
        );
        return response;
    }

    private static LeaderboardPage resolvePageRankings(LeaderboardPage page) {
        List<RankedSummoner> subjects = new ArrayList<>(page.summoners().size());
        for (SummonerLeaderboard row : page.summoners()) {
            SummonerView view = row.summoner();
            subjects.add(new RankedSummoner(view.summoner().puuid(), view.summoner().region(), view.ranks()));
        }
        Map<String, Map<GameQueueType, Rank>> rankings = resolveRankings(subjects);
        List<SummonerLeaderboard> rows = new ArrayList<>(page.summoners().size());
        for (SummonerLeaderboard row : page.summoners()) {
            SummonerView view = row.summoner();
            rows.add(new SummonerLeaderboard(row.position(), SummonerView.from(view.summoner(),
                rankings.getOrDefault(view.summoner().puuid(), view.ranks()), view.overview()).withMetadata(view.metadata())));
        }
        return new LeaderboardPage(page.page(), page.pageSize(), page.total(), page.pages(), rows, page.metadata());
    }

    static ResponseMetadata summonerMetadata(
            LeaderboardPage page, GameQueueType queue, TierType rank, LeagueShard region) {
        int offset = Math.toIntExact((long) (page.page() - 1) * page.pageSize());
        return new ResponseMetadata(
            new ResponseMetadata.Pagination(page.page(), page.pageSize(), page.pageSize(), offset,
                page.total(), page.pages(), page.page() < page.pages()),
            null, false, Filter.leaderboard(queue, rank, region)
        );
    }

    private static TierType tier(TierDivisionType division) {
        if (division == null || division == TierDivisionType.UNRANKED || division.getTier() == null) return TierType.UNRANKED;
        try { return TierType.valueOf(division.getTier().toUpperCase(java.util.Locale.ROOT)); }
        catch (IllegalArgumentException ignored) { return TierType.UNRANKED; }
    }

    private static long redisPositionBefore(
            GameQueueType queue, String region, TierDivisionType division, CompetitiveEntry target) {
        LeagueShard shard = LeagueConstants.GLOBAL_REGION.equals(region) ? null : LeagueShard.valueOf(region);
        Map<TierDivisionType, Long> counts = counts(queue, shard);
        if (counts.isEmpty()) return -1;
        String key = RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT.of(
            queue.name(), LeagueShardUtils.leaderboardScope(shard), division.name());
        if (!RedisClient.sortedSetExists(RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT, key)) return -1;
        List<Long> ranks = RedisClient.reverseRanks(RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT, List.of(key), List.of(member(target.puuid(), queue, target.score())));
        if (ranks.size() != 1 || ranks.get(0) == null) return -1;
        long before = ranks.get(0);
        Map<TierDivisionType, Long> tierCounts = new HashMap<>();
        for (TierDivisionType candidate : TierDivisionUtils.descendingRankedDivisions()) {
            if (tier(candidate) == tier(division)) tierCounts.put(candidate, counts.getOrDefault(candidate, 0L));
        }
        return tierPositionBefore(tierCounts, division, before);
    }

    private static List<Summoner> redisPage(
            GameQueueType queue, String region, TierType rank, long before, int limit) {
        LeagueShard shard = LeagueConstants.GLOBAL_REGION.equals(region) ? null : LeagueShard.valueOf(region);
        String scope = LeagueShardUtils.leaderboardScope(shard);
        Map<TierDivisionType, Long> counts = counts(queue, shard);
        if (counts.isEmpty()) return null;
        long pageStart = before / limit * limit;
        long pageEnd = pageStart + limit - 1;
        long cursor = 0;
        List<Binary> ids = new ArrayList<>(limit);
        for (TierDivisionType division : TierDivisionUtils.descendingRankedDivisions()) {
            if (tier(division) != rank) continue;
            long cardinality = counts.getOrDefault(division, 0L);
            if (cardinality == 0) continue;
            String key = RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT.of(queue.name(), scope, division.name());
            if (!RedisClient.sortedSetExists(RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT, key)) return null;
            long localStart = Math.max(0, pageStart - cursor);
            long localEnd = Math.min(cardinality - 1, pageEnd - cursor);
            if (localStart <= localEnd) {
                List<byte[]> members = RedisClient.reverseRange(RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT, key, localStart, localEnd);
                if (members.size() != localEnd - localStart + 1) return null;
                for (byte[] member : members) {
                    if (member == null || member.length != Long.BYTES + 16) return null;
                    ids.add(new Binary(Arrays.copyOfRange(member, Long.BYTES, member.length)));
                }
            }
            cursor += cardinality;
            if (cursor > pageEnd) break;
        }
        if (ids.isEmpty()) return null;
        List<String> puuids = MongoDB.findCompetitivePuuids(ids);
        if (puuids.size() != ids.size()) return null;
        List<Summoner> summoners = MongoDB.findLeaderboardSummoners(puuids);
        return summoners.size() == ids.size() ? summoners : null;
    }

    static long tierPositionBefore(Map<TierDivisionType, Long> counts, TierDivisionType division, long withinDivision) {
        long result = withinDivision;
        for (TierDivisionType candidate : TierDivisionUtils.descendingRankedDivisions()) {
            if (candidate == division) break;
            if (tier(candidate) == tier(division)) result += counts.getOrDefault(candidate, 0L);
        }
        return result;
    }

    static int pageForPosition(long zeroBasedPosition, int limit) {
        return (int) (zeroBasedPosition / limit) + 1;
    }


    private static long findLeaderboardCount(
        TierType rank, GameQueueType queue, String region, LaneType role, Integer otpChampionId
    ) {
        return findLeaderboardCount(rank, queue, region, role, otpChampionId, true);
    }

    private static Long findLeaderboardCount(
        TierType rank, GameQueueType queue, String region, LaneType role, Integer otpChampionId, boolean createMissing
    ) {
        String rankKey = rank == null ? LeagueConstants.ALL : rank.name();
        String roleKey = role == null ? LeagueConstants.ALL : role.name();
        String otpKey = otpChampionId == null ? LeagueConstants.ALL : otpChampionId.toString();
        return AggregateService.get(RedisKey.LEADERBOARD_COUNT, Long.class,
            createMissing ? () -> MongoDB.findLeaderboardCount(rank, queue, region, role, otpChampionId) : null,
            queue.name(), region, rankKey, roleKey, otpKey);
    }

    private static void requireRank(TierType rank) {
        if (rank == null) throw new IllegalArgumentException("rank is required");
    }

    private int rebuildProfilePage(List<Summoner> summoners, Filter filter, Set<String> processedPuuids) {
        List<Summoner> selected = new ArrayList<>(summoners.size());
        for (Summoner summoner : summoners) {
            if (summoner != null && summoner.puuid() != null && processedPuuids.add(summoner.puuid()))
                selected.add(summoner);
        }

        List<CompletableFuture<Boolean>> refreshes = new ArrayList<>();
        for (Summoner summoner : selected) {
            refreshes.add(ComputeScheduler.startProfileStatistics(summoner, filter, true));
        }

        for (int index = 0; index < refreshes.size(); index++) {
            CompletableFuture<Boolean> refresh = refreshes.get(index);
            try {
                if (!refresh.join()) processedPuuids.remove(selected.get(index).puuid());
            } catch (RuntimeException exception) {
                processedPuuids.remove(selected.get(index).puuid());
                BotLogger.error("High elo/tracked profile statistics rebuild failed: " + exception.getMessage());
            }
        }
        return refreshes.size();
    }

    private static void applyIndexChange(CompetitiveEntry entry, long delta) {
        if (entry == null) return;
        TierDivisionType tier = TierDivisionUtils.getDivisionFromMmr(entry.mmr());
        if (tier == TierDivisionType.UNRANKED) return;
        GameQueueType queue = GameQueueTypeUtils.canonicalQueue(entry.queue());
        List<String> scopes = new ArrayList<>(2);
        scopes.add(LeagueShardUtils.leaderboardScope(null));
        if (entry.region() != null) scopes.add(LeagueShardUtils.leaderboardScope(entry.region()));
        for (String scope : scopes) {
            AggregateService.incrementHash(RedisKey.CONTEXTUAL_LEADERBOARD_COUNTS, tier.name(), delta, queue.name(), scope);
            String key = RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT.of(queue.name(), scope, tier.name());
            if (!RedisClient.sortedSetExists(RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT, key)) continue;
            if (delta > 0) RedisClient.addSortedSet(RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT, key, List.of(new RedisClient.SortedSetEntry(member(entry.puuid(), queue, entry.score()), entry.mmr())));
            else RedisClient.removeSortedSetMember(RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT, key, member(entry.puuid(), queue, entry.score()));
            RedisClient.expire(RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT, key, TierDivisionUtils.isHighElo(tier) ? 0 : RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT.ttlSeconds());
            RedisClient.setHashLong(RedisKey.CONTEXTUAL_LEADERBOARD_ACCESS.of(), key, System.currentTimeMillis());
        }
    }

    private static void ensureIndexesAsync(Set<RankSegment> segments) {
        if (segments.isEmpty() || !RedisClient.available()) return;
        Map<RankSegment, String> keys = new LinkedHashMap<>();
        for (RankSegment segment : segments) keys.put(segment, RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT.of(
            GameQueueTypeUtils.canonicalQueue(segment.queue()).name(), LeagueShardUtils.leaderboardScope(segment.region()), segment.tier().name()));
        Set<String> existing = RedisClient.existingSortedSets(RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT, new ArrayList<>(keys.values()));
        for (Map.Entry<RankSegment, String> entry : keys.entrySet()) {
            RankSegment segment = entry.getKey();
            String key = entry.getValue();
            if (existing.contains(key)) {
                RedisClient.expire(RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT, key, TierDivisionUtils.isHighElo(segment.tier()) ? 0 : RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT.ttlSeconds());
                RedisClient.setHashLong(RedisKey.CONTEXTUAL_LEADERBOARD_ACCESS.of(), key, System.currentTimeMillis());
                continue;
            }
            QueueHandler.background(ComputeScheduler.class, DatabaseWorkerType.PROFILE, "leaderboard-index:" + key,
                "leaderboard index " + key, job -> {
                    rebuildIndex(segment);
                    return null;
                });
        }
    }

    private static void rebuildIndex(RankSegment segment) {
        String key = RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT.of(
            GameQueueTypeUtils.canonicalQueue(segment.queue()).name(), LeagueShardUtils.leaderboardScope(segment.region()), segment.tier().name());
        if (!RedisClient.available() || RedisClient.sortedSetExists(RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT, key)) return;
        boolean built = RedisClient.buildSortedSet(RedisKey.CONTEXTUAL_LEADERBOARD_BUILD, new Object[] { java.util.UUID.randomUUID() },
            RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT,
            new Object[] { GameQueueTypeUtils.canonicalQueue(segment.queue()).name(), LeagueShardUtils.leaderboardScope(segment.region()), segment.tier().name() },
            entries -> MongoDB.forEachCompetitiveRankingSegment(segment.queue(), segment.tier(), segment.region(), entry ->
                entries.accept(new RedisClient.SortedSetEntry(member(entry.puuid(), segment.queue(), entry.score()), entry.mmr()))));
        if (built) {
            if (TierDivisionUtils.isHighElo(segment.tier())) RedisClient.expire(RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT, key, 0);
            RedisClient.addPersistentMember(RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENTS.of(), key);
            RedisClient.setHashLong(RedisKey.CONTEXTUAL_LEADERBOARD_ACCESS.of(), key, System.currentTimeMillis());
        }
    }

    private static Map<TierDivisionType, Long> counts(GameQueueType queue, LeagueShard region) {
        String canonicalQueue = GameQueueTypeUtils.canonicalQueue(queue).name();
        String scope = LeagueShardUtils.leaderboardScope(region);
        Map<String, Long> stored = AggregateService.findHash(RedisKey.CONTEXTUAL_LEADERBOARD_COUNTS, canonicalQueue, scope);
        if (stored != null) return divisions(stored);
        QueueHandler.background(ComputeScheduler.class, DatabaseWorkerType.PROFILE, "leaderboard-counts:" + canonicalQueue,
            "leaderboard counts " + canonicalQueue, job -> {
                replaceCounts(canonicalQueue, scope);
                return null;
            });
        return Map.of();
    }

    private static void replaceCounts(String queue, String region) {
        if (AggregateService.findHash(RedisKey.CONTEXTUAL_LEADERBOARD_COUNTS, queue, region) != null) return;
        Map<String, Map<String, Long>> scopes = calculateDivisionCounts(queue);
        scopes.putIfAbsent(region, new LinkedHashMap<>());
        for (var scope : scopes.entrySet()) {
            for (TierDivisionType division : TierDivisionUtils.descendingRankedDivisions()) scope.getValue().putIfAbsent(division.name(), 0L);
            if (AggregateService.findHash(RedisKey.CONTEXTUAL_LEADERBOARD_COUNTS, queue, scope.getKey()) == null)
                AggregateService.put(RedisKey.CONTEXTUAL_LEADERBOARD_COUNTS, scope.getValue(), queue, scope.getKey());
        }
    }

    static Long absoluteRanking(Map<TierDivisionType, Long> counts, TierDivisionType tier, Long withinDivision) {
        if (counts == null || withinDivision == null || !counts.containsKey(tier)) return null;
        long higher = 0;
        for (TierDivisionType division : TierDivisionUtils.descendingRankedDivisions()) {
            if (division == tier) break;
            higher += counts.getOrDefault(division, 0L);
        }
        return higher + withinDivision + 1;
    }

    private static Map<TierDivisionType, Long> divisions(Map<String, Long> values) {
        Map<TierDivisionType, Long> result = new HashMap<>();
        for (Map.Entry<String, Long> entry : values.entrySet()) {
            try { result.put(TierDivisionType.valueOf(entry.getKey()), entry.getValue()); }
            catch (RuntimeException ignored) {}
        }
        return result;
    }

    static byte[] member(String puuid, GameQueueType queue, long score) {
        Binary id = MongoDB.competitiveId(puuid, GameQueueTypeUtils.canonicalQueue(queue).name());
        byte[] identity = id.getData();
        ByteBuffer member = ByteBuffer.allocate(Long.BYTES + identity.length);
        member.putLong(score ^ Long.MIN_VALUE);
        member.put(identity);
        return member.array();
    }

    private record RankTarget(
        String puuid,
        GameQueueType queue,
        Rank rank,
        Map<TierDivisionType, Long> globalCounts,
        Map<TierDivisionType, Long> regionalCounts
    ) {}

    private record RankSegment(GameQueueType queue, TierDivisionType tier, LeagueShard region) {}
}
