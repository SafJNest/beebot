package com.safjnest.lol.service;

import static com.safjnest.utils.ValidationUtils.valid;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import com.fasterxml.jackson.core.type.TypeReference;
import com.safjnest.database.nosql.MongoDB;
import com.safjnest.database.redis.RedisClient;
import com.safjnest.database.redis.RedisKey;
import com.safjnest.lol.model.summoner.Rank;
import com.safjnest.lol.queue.QueueHandler;
import com.safjnest.lol.queue.job.Job;
import com.safjnest.lol.queue.job.JobOutcome;
import com.safjnest.lol.queue.job.JobPriority;
import com.safjnest.lol.queue.job.ProgressScope;
import com.safjnest.lol.queue.job.ProgressUnit;
import com.safjnest.lol.queue.job.WorkPhase;
import com.safjnest.lol.queue.scheduler.RiotScheduler;
import com.safjnest.lol.queue.scheduler.SyncScheduler;
import com.safjnest.lol.tracker.TrackerScheduler;
import com.safjnest.lol.utils.GameQueueTypeUtils;
import com.safjnest.lol.utils.LeagueShardUtils;
import com.safjnest.lol.utils.TierDivisionUtils;
import com.safjnest.status.log.BotLogger;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.lol.TierDivisionType;
import no.stelar7.api.r4j.pojo.lol.league.LeagueEntry;

public final class RankService {

    private static final int MAX_CONSECUTIVE_PAGE_ERRORS = 3;
    private static final long MISSING_SUMMONER_DELAY_MS = 350;
    private static final String RANK_ENTRY_CHECKPOINT_RUNNING = "RUNNING";
    private static final String RANK_ENTRY_CHECKPOINT_COMPLETED = "COMPLETED";
    private static final TypeReference<List<LeagueEntry>> LEAGUE_ENTRIES_TYPE =
        new TypeReference<List<LeagueEntry>>() {};
    private static final TypeReference<Map<GameQueueType, Rank>> RANKS_TYPE = new TypeReference<>() {};

    private static final no.stelar7.api.r4j.impl.R4J RIOT_API = com.safjnest.lol.LeagueHandler.getRiotApi();

    private RankService() {
    }

    public static Map<GameQueueType, Rank> find(String puuid, LeagueShard shard) {
        if (!valid(puuid, shard)) return null;

        Map<GameQueueType, Rank> cached = cache(puuid, shard);
        if (cached != null) return cached;

        Map<GameQueueType, Rank> stored = query(puuid, shard);
        if (stored != null) RedisClient.set(RedisKey.SUMMONER_RANKS, stored, LeagueShardUtils.cacheRegion(shard), shard.name(), puuid);
        return stored;
    }

    public static CompletableFuture<Map<GameQueueType, Rank>> getAsync(String puuid, LeagueShard shard) {
        Map<GameQueueType, Rank> saved = find(puuid, shard);
        return saved != null ? CompletableFuture.completedFuture(saved) : fetch(puuid, shard);
    }

    public static Map<GameQueueType, Rank> get(String puuid, LeagueShard shard) {
        try {
            return getAsync(puuid, shard).join();
        } catch (CompletionException exception) {
            return Map.of();
        }
    }

    public static Rank getByQueue(String puuid, LeagueShard shard, GameQueueType queue) {
        GameQueueType selectedQueue = GameQueueTypeUtils.canonicalQueue(GameQueueTypeUtils.defaultQueue(queue));
        Rank rank = get(puuid, shard).get(selectedQueue);
        return rank == null ? Rank.unranked() : rank;
    }

    public static List<LeagueEntry> getEntries(String puuid, LeagueShard shard) {
        try {
            return getEntriesAsync(puuid, shard).join();
        } catch (CompletionException exception) {
            return new ArrayList<>();
        }
    }

    public static LeagueEntry getEntry(String puuid, LeagueShard shard, String queueCommonName) {
        for (LeagueEntry entry : getEntries(puuid, shard)) {
            if (entry.getQueueType().commonName().equals(queueCommonName)) return entry;
        }
        return null;
    }

    public static List<LeagueEntry> getByTier(
            LeagueShard shard,
            GameQueueType queue,
            TierDivisionType tier,
            int page) {
        try {
            return fetchByTier(shard, queue, tier, page);
        } catch (CompletionException exception) {
            return List.of();
        }
    }

    public static CompletableFuture<Map<GameQueueType, Rank>> refreshAsync(String puuid, LeagueShard shard) {
        return refreshAsync(puuid, shard, JobPriority.IMMEDIATE);
    }

    public static CompletableFuture<Map<GameQueueType, Rank>> refreshBackgroundAsync(String puuid, LeagueShard shard) {
        return refreshAsync(puuid, shard, JobPriority.BACKGROUND);
    }

    public static Map<GameQueueType, Rank> refreshSync(String puuid, LeagueShard shard, JobPriority priority) {
        if (!valid(puuid, shard)) throw new IllegalArgumentException("A PUUID and shard are required for rank refresh");

        hardInvalidate(puuid, shard);
        List<LeagueEntry> entries = refreshEntriesFromRiotAsync(
            puuid, shard, priority == null ? JobPriority.IMMEDIATE : priority).join();
        Map<GameQueueType, Rank> ranks = toRanks(entries);
        saveEntries(puuid, shard, ranks);
        return ranks;
    }

    public static void saveEntry(LeagueShard shard, LeagueEntry entry) {
        if (entry == null || !valid(entry.getPuuid(), shard)) return;
        if (SummonerService.find(entry.getPuuid(), shard) == null) {
            try {
                Thread.sleep(MISSING_SUMMONER_DELAY_MS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Rank entry import interrupted", exception);
            }
            var summoner = SummonerService.getRiotSummoner(entry.getPuuid(), shard);
            if (summoner == null) return;
            if (SummonerService.find(entry.getPuuid(), shard) == null && !SummonerService.upsert(summoner)) return;
        }
        GameQueueType queue = GameQueueTypeUtils.canonicalQueue(entry.getQueueType());
        Rank rank = toRank(entry);
        if (rank == null || !MongoDB.upsertRank(entry.getPuuid(), shard, queue, rank))
            throw new IllegalStateException("Rank entry update did not complete");

        List<LeagueEntry> entries = cacheEntries(entry.getPuuid(), shard);
        if (entries == null) entries = new ArrayList<>();
        boolean updated = false;
        for (int index = 0; index < entries.size(); index++) {
            if (GameQueueTypeUtils.canonicalQueue(entries.get(index).getQueueType()) == queue) {
                entries.set(index, entry);
                updated = true;
                break;
            }
        }
        if (!updated) entries.add(entry);
        RedisClient.set(RedisKey.R4J_LEAGUE_ENTRIES, entries, shard.name(), entry.getPuuid());
        publishRank(entry.getPuuid(), shard, queue, rank);
    }

    public static void enqueueRankEntries(boolean highElo, boolean allEntries) {
        List<TierDivisionType> highTiers = highElo ? highEloTiers() : List.of();
        List<TierDivisionType> allTiers = allEntries ? allEntryTiers() : List.of();
        if (allEntries) BotLogger.info("[LPTracker] Pushing all entries");
        QueueHandler.background(SyncScheduler.class, null, "rank-entries", "RANK_ENTRIES", root -> {
            boolean resumeExisting = allEntries && hasRunningRankEntryCheckpoint();
            List<LeagueShard> regions = highTiers.isEmpty() && allTiers.isEmpty()
                ? List.of() : List.copyOf(LeagueShardUtils.getActives());
            root.setWorkProgress(ProgressScope.GLOBAL, ProgressUnit.REGIONS, 0, (long) regions.size(), WorkPhase.FETCHING);
            if (regions.isEmpty())
                root.finishWorkProgress(ProgressScope.GLOBAL, ProgressUnit.REGIONS);
            for (LeagueShard shard : regions) {
                QueueHandler.background(SyncScheduler.class, shard, "rank-entries:" + shard.name(),
                    "rank entries region=" + shard.name(), regionTask -> {
                        boolean completed = false;
                        boolean failed = false;
                        for (TierDivisionType tier : highTiers) {
                            for (GameQueueType queue : List.of(GameQueueType.RANKED_SOLO_5X5, GameQueueType.RANKED_FLEX_SR)) {
                                boolean finished = processTier(shard, tier, queue, 0, regionTask);
                                completed |= finished;
                                failed |= !finished;
                            }
                        }
                        if (!allTiers.isEmpty()) {
                            boolean finished = processAllEntryTiers(shard, allTiers, regionTask, resumeExisting);
                            completed |= finished;
                            failed |= !finished;
                        }
                        if (failed)
                            regionTask.reportOutcome(completed ? JobOutcome.PARTIAL : JobOutcome.FAILED);
                        return regionTask.functionalOutcome() == JobOutcome.SUCCEEDED;
                    }).whenComplete((result, failure) -> {
                        if (Boolean.TRUE.equals(result)
                                && root.advanceWorkProgress(ProgressScope.GLOBAL, ProgressUnit.REGIONS, 1) == regions.size())
                            root.finishWorkProgress(ProgressScope.GLOBAL, ProgressUnit.REGIONS);
                    });
            }
            return null;
        });
    }

    public static void saveEntries(String puuid, LeagueShard shard, Map<GameQueueType, Rank> ranks) {
        if (!valid(puuid, shard) || ranks == null) return;
        if (!MongoDB.upsertRanks(puuid, shard, ranks))
            throw new IllegalStateException("Rank snapshot update did not complete");
        publishRanks(puuid, shard, ranks);
    }

    // ============================================================================

    private static void publishRanks(String puuid, LeagueShard shard, Map<GameQueueType, Rank> ranks) {
        if (ranks == null) ranks = Map.of();
        RedisClient.set(RedisKey.SUMMONER_RANKS, ranks, LeagueShardUtils.cacheRegion(shard), shard.name(), puuid);
        if (!CompetitiveService.updateFromRanks(puuid, shard, ranks))
            throw new IllegalStateException("Competitive rank update did not complete");
        ProfileService.invalidate(puuid, shard);
    }

    private static void publishRank(String puuid, LeagueShard shard, GameQueueType queue, Rank rank) {
        Map<GameQueueType, Rank> ranks = MongoDB.findRanks(puuid, shard);
        if (ranks == null) ranks = Map.of();
        RedisClient.set(RedisKey.SUMMONER_RANKS, ranks, LeagueShardUtils.cacheRegion(shard), shard.name(), puuid);
        if (!CompetitiveService.updateFromRank(puuid, shard, queue, rank))
            throw new IllegalStateException("Competitive rank update did not complete");
        ProfileService.invalidate(puuid, shard);
    }

    private static Map<GameQueueType, Rank> cache(String puuid, LeagueShard shard) {
        return RedisClient.get(RedisKey.SUMMONER_RANKS.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid), RANKS_TYPE);
    }

    private static Map<GameQueueType, Rank> query(String puuid, LeagueShard shard) {
        return MongoDB.findRanks(puuid, shard);
    }

    private static List<LeagueEntry> cacheEntries(String puuid, LeagueShard shard) {
        return RedisClient.get(RedisKey.R4J_LEAGUE_ENTRIES.of(shard.name(), puuid), LEAGUE_ENTRIES_TYPE);
    }

    private static CompletableFuture<Map<GameQueueType, Rank>> refreshAsync(
            String puuid,
            LeagueShard shard,
            JobPriority priority) {
        if (!valid(puuid, shard)) return CompletableFuture.completedFuture(Map.of());

        return refreshEntriesFromRiotAsync(puuid, shard, priority).thenApplyAsync(entries -> {
            Map<GameQueueType, Rank> ranks = toRanks(entries);
            saveEntries(puuid, shard, ranks);
            return ranks;
        });
    }

    private static CompletableFuture<Map<GameQueueType, Rank>> fetch(String puuid, LeagueShard shard) {
        if (!valid(puuid, shard)) return CompletableFuture.completedFuture(Map.of());

        return SummonerService.getSummonerAsync(puuid, shard).thenCompose(summoner -> {
            if (summoner == null) return CompletableFuture.failedFuture(
                new IllegalStateException("Summoner is not available for rank persistence"));
            return getEntriesAsync(puuid, shard).thenApplyAsync(entries -> {
                Map<GameQueueType, Rank> ranks = toRanks(entries);
                saveEntries(puuid, shard, ranks);
                return ranks;
            });
        });
    }

    private static boolean processAllEntryTiers(
            LeagueShard shard,
            List<TierDivisionType> tiers,
            Job<?> task,
            boolean resumeExisting) {
        MongoDB.RankEntryCheckpoint checkpoint = resumeExisting ? MongoDB.findRankEntryCheckpoint(shard) : null;
        if (checkpoint != null && RANK_ENTRY_CHECKPOINT_COMPLETED.equals(checkpoint.status())) {
            BotLogger.info("[LPTracker] Rank entry import already complete for region=" + shard);
            return true;
        }

        int firstTierIndex = 0;
        int firstPage = 1;
        if (checkpoint != null && RANK_ENTRY_CHECKPOINT_RUNNING.equals(checkpoint.status())) {
            try {
                String checkpointTier = checkpoint.tier();
                if (checkpointTier != null && checkpointTier.endsWith("_V")) {
                    checkpointTier = checkpointTier.substring(0, checkpointTier.length() - 2) + "_IV";
                }
                firstTierIndex = checkpointTier == null ? -1
                    : tiers.indexOf(TierDivisionType.valueOf(checkpointTier));
                if (firstTierIndex >= 0) firstPage = Math.max(1, checkpoint.page());
                else firstTierIndex = 0;
            } catch (IllegalArgumentException ignored) {
                firstTierIndex = 0;
            }
        }

        for (int tierIndex = firstTierIndex; tierIndex < tiers.size(); tierIndex++) {
            TierDivisionType tier = tiers.get(tierIndex);
            int startPage = tierIndex == firstTierIndex ? firstPage : 1;
            MongoDB.saveRankEntryCheckpoint(shard, tier.name(), startPage, RANK_ENTRY_CHECKPOINT_RUNNING);
            if (!processTier(shard, tier, GameQueueType.RANKED_SOLO_5X5, startPage, task, true)) {
                BotLogger.error("[LPTracker] Pausing rank entry import for region=" + shard
                    + " at tier=" + tier.name() + " page=" + startPage + "; checkpoint retained");
                return false;
            }
        }

        TierDivisionType lastTier = tiers.get(tiers.size() - 1);
        MongoDB.saveRankEntryCheckpoint(shard, lastTier.name(), 1, RANK_ENTRY_CHECKPOINT_COMPLETED);
        BotLogger.info("[LPTracker] Rank entry import completed for region=" + shard);
        return true;
    }

    private static boolean hasRunningRankEntryCheckpoint() {
        boolean foundCheckpoint = false;
        for (LeagueShard shard : LeagueShardUtils.getActives()) {
            MongoDB.RankEntryCheckpoint checkpoint = MongoDB.findRankEntryCheckpoint(shard);
            if (checkpoint == null) continue;
            foundCheckpoint = true;
            if (RANK_ENTRY_CHECKPOINT_RUNNING.equals(checkpoint.status())) return true;
        }
        if (!foundCheckpoint) return seedInitialRankEntryCheckpoints();
        return false;
    }

    private static boolean seedInitialRankEntryCheckpoints() {
        for (LeagueShard shard : LeagueShardUtils.getActives()) {
            MongoDB.RankEntryCheckpoint checkpoint = initialRankEntryCheckpoint(shard);
            MongoDB.saveRankEntryCheckpoint(shard, checkpoint.tier(), checkpoint.page(), checkpoint.status());
        }
        return true;
    }

    private static MongoDB.RankEntryCheckpoint initialRankEntryCheckpoint(LeagueShard shard) {
        return switch (shard) {
            case BR1 -> new MongoDB.RankEntryCheckpoint("SILVER_III", 37, RANK_ENTRY_CHECKPOINT_RUNNING);
            case EUN1 -> new MongoDB.RankEntryCheckpoint("SILVER_IV", 178, RANK_ENTRY_CHECKPOINT_RUNNING);
            case EUW1 -> new MongoDB.RankEntryCheckpoint("BRONZE_IV", 658, RANK_ENTRY_CHECKPOINT_RUNNING);
            case KR -> new MongoDB.RankEntryCheckpoint("BRONZE_I", 36, RANK_ENTRY_CHECKPOINT_RUNNING);
            case LA1 -> new MongoDB.RankEntryCheckpoint("SILVER_I", 96, RANK_ENTRY_CHECKPOINT_RUNNING);
            case LA2 -> new MongoDB.RankEntryCheckpoint("DIAMOND_I", 29, RANK_ENTRY_CHECKPOINT_COMPLETED);
            case NA1 -> new MongoDB.RankEntryCheckpoint("BRONZE_I", 92, RANK_ENTRY_CHECKPOINT_RUNNING);
            case TR1 -> new MongoDB.RankEntryCheckpoint("DIAMOND_I", 28, RANK_ENTRY_CHECKPOINT_COMPLETED);
            case TW2 -> new MongoDB.RankEntryCheckpoint("DIAMOND_I", 1, RANK_ENTRY_CHECKPOINT_COMPLETED);
            case VN2 -> new MongoDB.RankEntryCheckpoint("DIAMOND_I", 39, RANK_ENTRY_CHECKPOINT_COMPLETED);
            default -> new MongoDB.RankEntryCheckpoint("DIAMOND_I", 1, RANK_ENTRY_CHECKPOINT_COMPLETED);
        };
    }

    private static boolean processTier(LeagueShard shard, TierDivisionType tier, GameQueueType queue,
            int firstPage, Job<?> task) {
        return processTier(shard, tier, queue, firstPage, task, false);
    }

    private static boolean processTier(LeagueShard shard, TierDivisionType tier, GameQueueType queue,
            int firstPage, Job<?> task, boolean saveCheckpoint) {
        ProgressScope scope = new ProgressScope(queue.name(), shard.name(), tier.name(), null, null);
        long processed = 0;
        int consecutiveErrors = 0;
        if (saveCheckpoint)
            task.setWorkProgress(scope, ProgressUnit.PAGES, firstPage - 1L, null, WorkPhase.FETCHING);
        for (int page = firstPage; ; page++) {
            if (firstPage > 0) TrackerScheduler.awaitTracking(task);
            task.phase("FETCHING");
            task.context(null, new ProgressScope(queue.name(), shard.name(), tier.name(), null, firstPage == 0 ? null : (long) page));
            task.setWorkProgress(scope, ProgressUnit.ENTRIES, processed, null, WorkPhase.FETCHING);
            task.currentItem("tier=" + tier.name() + " queue=" + queue.name() + " page=" + page);
            List<LeagueEntry> entries;
            try {
                entries = fetchByTier(shard, queue, tier, page);
            } catch (RuntimeException failure) {
                BotLogger.error("[LPTracker] Failed to fetch page " + page + " of " + tier.name()
                    + " queue=" + queue.name() + " for region " + shard + " | " + failure);
                if (firstPage == 0 || ++consecutiveErrors >= MAX_CONSECUTIVE_PAGE_ERRORS) return false;
                task.retry();
                page--;
                continue;
            }
            consecutiveErrors = 0;
            if (firstPage > 0) BotLogger.info("[LPTracker] Start analyzing page " + page
                + " of " + tier.name() + " for region " + shard + " | Entries: " + entries.size());
            Long total = firstPage == 0 ? (long) entries.size() : null;
            if (entries.isEmpty()) {
                task.setWorkProgress(scope, ProgressUnit.ENTRIES, processed, total);
                task.finishWorkProgress(scope, ProgressUnit.ENTRIES);
                if (saveCheckpoint)
                    task.finishWorkProgress(scope, ProgressUnit.PAGES);
                return true;
            }
            task.phase("PERSISTING");
            task.setWorkProgress(scope, ProgressUnit.ENTRIES, processed, total, WorkPhase.PERSISTING);
            boolean pageFailed = false;
            int attempts = 0;
            for (LeagueEntry entry : entries) {
                if (firstPage > 0) {
                    TrackerScheduler.awaitTracking(task);
                    task.phase("PERSISTING");
                }
                String puuid = entry.getPuuid();
                String item = puuid == null || puuid.isBlank() ? null
                    : tier.name() + ':' + queue.name() + ':' + puuid;
                if (firstPage == 0) task.trackItem(item);
                try {
                    saveEntry(shard, entry);
                    if (firstPage == 0) task.done(item);
                } catch (Exception exception) {
                    if (firstPage == 0) task.failed(item);
                    else pageFailed = true;
                }
                attempts++;
                if (firstPage == 0 && attempts % 32 == 0)
                    task.setWorkProgress(scope, ProgressUnit.ENTRIES, attempts, total);
            }
            task.addPhysicalWork(scope, ProgressUnit.ENTRIES, attempts);
            if (firstPage == 0) {
                task.setWorkProgress(scope, ProgressUnit.ENTRIES, attempts, total);
                task.finishWorkProgress(scope, ProgressUnit.ENTRIES);
                return true;
            }
            if (pageFailed) {
                BotLogger.error("[LPTracker] Keeping checkpoint at page " + page + " of " + tier.name()
                    + " for region " + shard + " because one or more entries failed");
                return false;
            }
            if (saveCheckpoint) {
                MongoDB.saveRankEntryCheckpoint(shard, tier.name(), page + 1, RANK_ENTRY_CHECKPOINT_RUNNING);
                task.setWorkProgress(scope, ProgressUnit.PAGES, page, null, WorkPhase.PERSISTING);
            }
            processed += attempts;
            task.setWorkProgress(scope, ProgressUnit.ENTRIES, processed, null);
        }
    }

    private static List<LeagueEntry> fetchByTier(
            LeagueShard shard,
            GameQueueType queue,
            TierDivisionType tier,
            int page) {
        if (shard == null || queue == null || tier == null || page < 0) return List.of();
        String id = queue.name() + ":" + tier.name() + ":" + page;
        return QueueHandler.<List<LeagueEntry>>immediate(RiotScheduler.class, shard, shard.name() + ":league-tier:" + id,
            "league tier " + id, ignored -> {
            List<LeagueEntry> entries = RIOT_API.getLoLAPI().getLeagueAPI()
                .getLeagueByTierDivision(shard, queue, tier, page);
            return entries == null ? List.of() : entries;
        }).join();
    }

    private static List<TierDivisionType> highEloTiers() {
        List<TierDivisionType> result = new ArrayList<>();
        for (TierDivisionType tier : TierDivisionType.values()) if (TierDivisionUtils.isHighElo(tier)) result.add(tier);
        return result;
    }

    private static List<TierDivisionType> allEntryTiers() {
        List<TierDivisionType> result = new ArrayList<>(List.of(TierDivisionType.values()));
        Collections.reverse(result);
        result.remove(0);
        result.removeIf(tier -> TierDivisionUtils.isHighElo(tier) || tier == TierDivisionType.UNRANKED
            || tier.name().endsWith("_V"));
        return result;
    }

    private static CompletableFuture<List<LeagueEntry>> getEntriesAsync(String puuid, LeagueShard shard) {
        if (!valid(puuid, shard)) return CompletableFuture.completedFuture(List.of());

        List<LeagueEntry> cached = cacheEntries(puuid, shard);
        if (cached != null) return CompletableFuture.completedFuture(cached);

        return getEntriesFromRiotAsync(puuid, shard);
    }

    private static CompletableFuture<List<LeagueEntry>> getEntriesFromRiotAsync(String puuid, LeagueShard shard) {
        return fetchEntriesFromRiotAsync(puuid, shard, "league-entries");
    }

    private static CompletableFuture<List<LeagueEntry>> refreshEntriesFromRiotAsync(
            String puuid,
            LeagueShard shard,
            JobPriority priority) {
        return fetchEntriesFromRiotAsync(puuid, shard, "league-entries-refresh", priority);
    }

    private static CompletableFuture<List<LeagueEntry>> fetchEntriesFromRiotAsync(
        String puuid,
        LeagueShard shard,
        String operation
    ) {
        return fetchEntriesFromRiotAsync(puuid, shard, operation, JobPriority.IMMEDIATE);
    }

    private static CompletableFuture<List<LeagueEntry>> fetchEntriesFromRiotAsync(
        String puuid,
        LeagueShard shard,
        String operation,
        JobPriority priority
    ) {
        return switch (priority) {
            case IMMEDIATE -> QueueHandler.immediate(RiotScheduler.class, shard, shard.name() + ':' + operation + ':' + puuid,
                operation + " puuid=" + puuid, ignored -> fetchEntries(shard, puuid));
            case NORMAL -> QueueHandler.normal(RiotScheduler.class, shard, shard.name() + ':' + operation + ':' + puuid,
                operation + " puuid=" + puuid, ignored -> fetchEntries(shard, puuid));
            case BACKGROUND -> QueueHandler.background(RiotScheduler.class, shard, shard.name() + ':' + operation + ':' + puuid,
                operation + " puuid=" + puuid, ignored -> fetchEntries(shard, puuid));
        };
    }

    private static List<LeagueEntry> fetchEntries(LeagueShard shard, String puuid) {
            List<LeagueEntry> entries = RIOT_API.getLoLAPI().getLeagueAPI().getLeagueEntriesByPUUID(shard, puuid);
            if (entries == null) throw new IllegalStateException("Riot returned no rank result");
            RedisClient.set(RedisKey.R4J_LEAGUE_ENTRIES, entries, shard.name(), puuid);
            return entries;
    }

    private static void hardInvalidate(String puuid, LeagueShard shard) {
        CacheInvalidationService.clearRedis(List.of(
            RedisKey.R4J_LEAGUE_ENTRIES.of(shard.name(), puuid),
            RedisKey.SUMMONER_RANK.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid),
            RedisKey.SUMMONER_RANKS.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid)
        ));
    }

    private static Map<GameQueueType, Rank> toRanks(List<LeagueEntry> entries) {
        Map<GameQueueType, Rank> ranks = new LinkedHashMap<>();
        if (entries == null) return ranks;

        for (LeagueEntry entry : entries) {
            Rank rank = toRank(entry);
            if (rank != null) ranks.put(GameQueueTypeUtils.canonicalQueue(entry.getQueueType()), rank);
        }
        return ranks;
    }

    private static Rank toRank(LeagueEntry entry) {
        if (entry == null || entry.getQueueType() == null) return null;
        return new Rank(
            entry.getTierDivisionType(),
            entry.getLeaguePoints(),
            entry.getWins(),
            entry.getLosses()
        );
    }

}
