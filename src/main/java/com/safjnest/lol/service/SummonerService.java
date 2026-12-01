package com.safjnest.lol.service;

import static com.safjnest.utils.ValidationUtils.valid;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;   
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.core.type.TypeReference;
import com.safjnest.database.nosql.MongoDB;
import com.safjnest.database.redis.RedisClient;
import com.safjnest.database.redis.RedisKey;
import com.safjnest.lol.LeagueHandler;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.model.match.LiveGame;
import com.safjnest.lol.queue.QueueHandler;
import com.safjnest.lol.queue.job.JobPriority;
import com.safjnest.lol.queue.scheduler.ComputeScheduler;
import com.safjnest.lol.queue.scheduler.RiotScheduler;
import com.safjnest.lol.model.statistics.ProfileStatistics;

import com.safjnest.lol.model.summoner.Mastery;
import com.safjnest.lol.model.summoner.Rank;
import com.safjnest.lol.model.summoner.Summoner;
import com.safjnest.lol.model.summoner.SummonerView;
import com.safjnest.lol.utils.LeagueConstants;
import com.safjnest.lol.utils.LeagueShardUtils;
import com.safjnest.lol.utils.TierDivisionUtils;

import net.dv8tion.jda.api.interactions.commands.Command.Choice;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.pojo.lol.spectator.SpectatorGameInfo;
import no.stelar7.api.r4j.pojo.shared.RiotAccount;

public final class SummonerService {

    private static final ConcurrentMap<RefreshKey, RefreshWork> PROFILE_REFRESHES = new ConcurrentHashMap<>();
    private static final TypeReference<List<SummonerView>> SUMMONER_SEARCH_TYPE =
        new TypeReference<List<SummonerView>>() {};
    private static final TypeReference<List<SummonerAutocompleteChoice>> SUMMONER_AUTOCOMPLETE_TYPE =
        new TypeReference<>() {};

    private static final no.stelar7.api.r4j.impl.R4J RIOT_API = LeagueHandler.getRiotApi();

    private record SummonerAutocompleteChoice(String riotId, String puuid) {}

    private record RefreshKey(String puuid, LeagueShard shard) {}

    public record RefreshResult(
        no.stelar7.api.r4j.pojo.lol.summoner.Summoner summoner,
        boolean refreshed,
        CompletableFuture<Boolean> profileUpdate
    ) {
        private static RefreshResult ignored() {
            return new RefreshResult(null, false, CompletableFuture.completedFuture(false));
        }
    }

    private static final class RefreshWork {
        private final CompletableFuture<RefreshResult> source;
        private CompletableFuture<Boolean> profile;

        private RefreshWork(CompletableFuture<RefreshResult> source) {
            this.source = source;
        }

        private synchronized CompletableFuture<Boolean> completeProfile(RefreshKey key) {
            if (profile == null) {
                profile = source.thenComposeAsync(result -> {
                    if (!result.refreshed()) return result.profileUpdate();
                    ProfileService.markManuallySeen(key.puuid());
                    MatchService.queueMatchHistory(key.puuid(), key.shard(), false);
                    return result.profileUpdate();
                });
            }
            return profile;
        }
    }

    private SummonerService() {
    }

    public static Summoner find(String puuid, LeagueShard shard) {
        if (!valid(puuid, shard)) return null;

        Summoner cached = cache(puuid, shard);
        if (cached != null) return cached;

        Summoner stored = query(puuid, shard);
        if (stored != null) RedisClient.set(RedisKey.SUMMONER, stored, LeagueShardUtils.cacheRegion(shard), shard.name(), puuid);
        return stored;
    }

    public static Summoner findByRiotId(String name, String tag, LeagueShard shard) {
        return valid(name, tag, shard) ? MongoDB.findSummonerExact(name + "#" + tag, shard, false) : null;
    }

    public static CompletableFuture<Summoner> getAsync(String puuid, LeagueShard shard) {
        return getSummonerAsync(puuid, shard).thenCompose(SummonerService::hydrate);
    }

    static CompletableFuture<Summoner> getSummonerAsync(String puuid, LeagueShard shard) {
        Summoner saved = find(puuid, shard);
        return saved != null
            ? CompletableFuture.completedFuture(saved)
            : getRiotSummonerAsync(puuid, shard).thenApply(ignored -> find(puuid, shard));
    }

    public static CompletableFuture<Summoner> getSummonerAsync(String name, String tag, LeagueShard shard) {
        return getPuuidByRiotIdAsync(name, tag, shard).thenCompose(puuid -> puuid == null
            ? CompletableFuture.completedFuture(null)
            : getSummonerAsync(puuid, shard));
    }

    static String findPuuid(String name, String tag, LeagueShard shard) {
        if (!valid(name, tag, shard)) return null;
        String stored = queryPuuid(name, tag, shard);
        if (stored != null) return stored;
        RiotAccount cached = RedisClient.get(RedisKey.R4J_ACCOUNT_BY_NAME.of(
            shard.name(), normalizeAccountPart(name), normalizeAccountPart(tag)), RiotAccount.class);
        return cached == null ? null : cached.getPUUID();
    }

    static boolean isMissing(String puuid, LeagueShard shard) {
        return valid(puuid, shard) && RedisClient.get(RedisKey.R4J_SUMMONER_NOT_FOUND.of(shard.name(), puuid)) != null;
    }

    static boolean isMissing(String name, String tag, LeagueShard shard) {
        return valid(name, tag, shard) && RedisClient.get(accountNotFoundKey(name, tag, shard)) != null;
    }

    public static Summoner get(String puuid, LeagueShard shard) {
        try {
            return getAsync(puuid, shard).join();
        } catch (CompletionException exception) {
            return null;
        }
    }

    public static RefreshResult refresh(String puuid, LeagueShard shard) {
        try {
            return refreshAsync(puuid, shard).join();
        } catch (CompletionException exception) {
            return RefreshResult.ignored();
        }
    }

    public static CompletableFuture<RefreshResult> refreshAsync(String puuid, LeagueShard shard) {
        if (!valid(puuid, shard)) return CompletableFuture.completedFuture(RefreshResult.ignored());
        return refreshWork(new RefreshKey(puuid, shard)).source;
    }

    public static CompletableFuture<Boolean> refreshProfileAsync(String puuid, LeagueShard shard) {
        if (!valid(puuid, shard)) return CompletableFuture.completedFuture(false);
        RefreshKey key = new RefreshKey(puuid, shard);
        return refreshWork(key).completeProfile(key);
    }

    public static no.stelar7.api.r4j.pojo.lol.summoner.Summoner getRiotSummoner(String puuid, LeagueShard shard) {
        return getRiotSummoner(puuid, shard, JobPriority.IMMEDIATE);
    }

    public static no.stelar7.api.r4j.pojo.lol.summoner.Summoner getRiotSummoner(
            String puuid,
            LeagueShard shard,
            JobPriority priority) {
        if (!valid(puuid, shard)) return null;

        no.stelar7.api.r4j.pojo.lol.summoner.Summoner cached = cacheRiotSummoner(puuid, shard);
        if (cached != null) return cached;

        try {
            return getRiotSummonerAsync(puuid, shard, priority).join();
        } catch (CompletionException exception) {
            return null;
        }
    }

    public static no.stelar7.api.r4j.pojo.lol.summoner.Summoner getRiotSummoner(
            String name,
            String tag,
            LeagueShard shard) {
        String puuid = getPuuidByRiotId(name, tag, shard);
        return puuid == null ? null : getRiotSummoner(puuid, shard);
    }

    public static CompletableFuture<no.stelar7.api.r4j.pojo.lol.summoner.Summoner> getRiotSummonerAsync(
            String puuid,
            LeagueShard shard) {
        return getRiotSummonerAsync(puuid, shard, JobPriority.IMMEDIATE);
    }

    public static CompletableFuture<no.stelar7.api.r4j.pojo.lol.summoner.Summoner> getRiotSummonerAsync(
            String puuid,
            LeagueShard shard,
            JobPriority priority) {
        if (!valid(puuid, shard)) return CompletableFuture.completedFuture(null);

        no.stelar7.api.r4j.pojo.lol.summoner.Summoner cached = cacheRiotSummoner(puuid, shard);
        if (cached != null) return saveAsync(cached, priority).thenApply(ignored -> cached);
        if (isMissing(puuid, shard)) return CompletableFuture.completedFuture(null);

        CompletableFuture<no.stelar7.api.r4j.pojo.lol.summoner.Summoner> fetch = QueueHandler.submit(
            RiotScheduler.class, shard, shard.name() + ":summoner:" + puuid, "summoner puuid=" + puuid,
            priority == null ? JobPriority.IMMEDIATE : priority,
            ignored -> {
                no.stelar7.api.r4j.pojo.lol.summoner.Summoner summoner =
                    RIOT_API.getLoLAPI().getSummonerAPI().getSummonerByPUUID(shard, puuid);
                if (summoner == null) {
                    RedisClient.set(RedisKey.R4J_SUMMONER_NOT_FOUND, "1", shard.name(), puuid);
                } else {
                    RedisClient.set(RedisKey.R4J_SUMMONER, summoner, shard.name(), puuid);
                    RedisClient.delete(RedisKey.R4J_SUMMONER_NOT_FOUND.of(shard.name(), puuid));
                }
                return summoner;
            });
        return fetch.thenComposeAsync(summoner -> summoner == null
            ? CompletableFuture.completedFuture(null)
            : saveAsync(summoner, priority).thenApply(ignored -> summoner));
    }

    public static boolean upsert(no.stelar7.api.r4j.pojo.lol.summoner.Summoner summoner) {
        if (summoner == null || summoner.getPUUID() == null || summoner.getPlatform() == null) return false;

        String riotId = MongoDB.findSummonerName(summoner.getPUUID(), summoner.getPlatform());
        if (riotId == null || riotId.isBlank()) {
            RiotAccount account = getRiotAccount(summoner.getPUUID(), summoner.getPlatform());
            if (account != null) riotId = account.getName() + "#" + account.getTag();
        }
        return persist(summoner, riotId) != null;
    }

    public static String getUserId(String puuid, LeagueShard shard) {
        if (!valid(puuid, shard)) return null;

        String userId = RedisClient.get(RedisKey.R4J_USER_ID_BY_PUUID.of(shard.name(), puuid), String.class);
        if (userId != null) return userId;

        userId = MongoDB.findUserIdByPuuid(puuid, shard);
        if (userId != null) RedisClient.set(RedisKey.R4J_USER_ID_BY_PUUID, userId, shard.name(), puuid);
        return userId;
    }

    public static RiotAccount getRiotAccount(String puuid, LeagueShard shard) {
        try {
            return getRiotAccountAsync(puuid, shard).join();
        } catch (CompletionException exception) {
            return null;
        }
    }

    public static RiotAccount getRiotAccount(String name, String tag, LeagueShard shard) {
        try {
            return getRiotAccountAsync(name, tag, shard).join();
        } catch (CompletionException exception) {
            return null;
        }
    }

    public static CompletableFuture<RiotAccount> getRiotAccountAsync(String puuid, LeagueShard shard) {
        return getRiotAccountAsync(puuid, shard, JobPriority.IMMEDIATE);
    }

    public static CompletableFuture<RiotAccount> getRiotAccountAsync(
            String puuid,
            LeagueShard shard,
            JobPriority priority) {
        if (!valid(puuid, shard)) return CompletableFuture.completedFuture(null);

        RiotAccount cached = RedisClient.get(RedisKey.R4J_ACCOUNT.of(shard.name(), puuid), RiotAccount.class);
        if (cached != null) return CompletableFuture.completedFuture(cached);

        return QueueHandler.submit(RiotScheduler.class, shard, shard.name() + ":account:" + puuid,
            "account puuid=" + puuid, priority == null ? JobPriority.IMMEDIATE : priority,
            ignored -> {
                RiotAccount account = RIOT_API.getAccountAPI().getAccountByPUUID(
                    com.safjnest.lol.utils.LeagueShardUtils.getAccountRegion(shard), puuid);
                return account == null ? null : cacheAccount(account, account.getName(), account.getTag(), shard);
            });
    }

    public static CompletableFuture<RiotAccount> getRiotAccountAsync(String name, String tag, LeagueShard shard) {
        if (!valid(name, tag, shard)) return CompletableFuture.completedFuture(null);

        String gameName = normalizeAccountPart(name);
        String tagLine = normalizeAccountPart(tag);
        RiotAccount cached = RedisClient.get(RedisKey.R4J_ACCOUNT_BY_NAME.of(shard.name(), gameName, tagLine), RiotAccount.class);
        if (cached != null) return CompletableFuture.completedFuture(cached);
        if (isMissing(name, tag, shard)) return CompletableFuture.completedFuture(null);

        String riotId = gameName + "#" + tagLine;
        return QueueHandler.immediate(RiotScheduler.class, shard, shard.name() + ":account:" + riotId,
            "account riotId=" + riotId, ignored -> {
            RiotAccount account = RIOT_API.getAccountAPI().getAccountByTag(
                com.safjnest.lol.utils.LeagueShardUtils.getAccountRegion(shard), name.trim(), tag.trim());
            if (account == null) {
                RedisClient.set(RedisKey.R4J_ACCOUNT_BY_NAME_NOT_FOUND, "1", shard.name(), gameName, tagLine);
                return null;
            }
            return cacheAccount(account, name, tag, shard);
        });
    }

    public static String getPuuidByRiotId(String name, String tag, LeagueShard shard) {
        try {
            return getPuuidByRiotIdAsync(name, tag, shard).join();
        } catch (CompletionException exception) {
            return null;
        }
    }

    public static CompletableFuture<String> getPuuidByRiotIdAsync(String name, String tag, LeagueShard shard) {
        String stored = findPuuid(name, tag, shard);
        if (stored != null) return CompletableFuture.completedFuture(stored);

        return getRiotAccountAsync(name, tag, shard).thenApply(account -> account == null ? null : account.getPUUID());
    }

    public static RiotAccount getRiotAccountFromSummoner(no.stelar7.api.r4j.pojo.lol.summoner.Summoner summoner) {
        return summoner == null ? null : getRiotAccount(summoner.getPUUID(), summoner.getPlatform());
    }

    public static LiveGame getLiveGame(String puuid, LeagueShard shard) {
        SpectatorGameInfo game = getSpectatorGame(puuid, shard);
        if (game == null && get(puuid, shard) == null) return null;
        Map<String, LiveGame.ProfileOverview> profiles = profileOverviews(game, shard);
        queueSpectatorSummoners(game, shard);
        return LiveGame.fromR4J(game, profiles);
    }

    public static LiveGame getLiveGame(String name, String tag, LeagueShard shard) {
        String puuid = getPuuidByRiotId(name, tag, shard);
        return puuid == null ? null : getLiveGame(puuid, shard);
    }

    public static SpectatorGameInfo getSpectatorGame(String puuid, LeagueShard shard) {
        if (!valid(puuid, shard)) return null;

        SpectatorGameInfo cached = RedisClient.get(RedisKey.R4J_SPECTATOR_CURRENT.of(shard.name(), puuid), SpectatorGameInfo.class);
        if (cached != null) return cached;

        try {
            return QueueHandler.<SpectatorGameInfo>immediate(RiotScheduler.class, shard, shard.name() + ":spectator:" + puuid,
                "spectator puuid=" + puuid, ignored -> {
                SpectatorGameInfo game = RIOT_API.getLoLAPI().getSpectatorAPI().getCurrentGame(shard, puuid);
                if (game != null) RedisClient.set(RedisKey.R4J_SPECTATOR_CURRENT, game, shard.name(), puuid);
                return game;
            }).join();
        } catch (CompletionException exception) {
            return null;
        }
    }

    public static List<SummonerView> search(String query, LeagueShard shard) {
        String normalizedQuery = normalizeSearch(query);
        String cacheRegion = shard == null ? LeagueConstants.GLOBAL_REGION : LeagueShardUtils.cacheRegion(shard);
        String searchScope = LeagueShardUtils.defaultRegion(shard);
        String key = RedisKey.SUMMONER_SEARCH.of(cacheRegion, searchScope, normalizedQuery);
        List<SummonerView> cached = RedisClient.get(key, SUMMONER_SEARCH_TYPE);
        if (cached != null) return cached;

        List<MongoDB.SummonerSearchResult> rows = new ArrayList<>(querySearch(normalizedQuery, shard));
        sortSearchResults(rows);

        List<SummonerView> summoners = new ArrayList<>();
        for (MongoDB.SummonerSearchResult row : rows) {
            Rank rank = row.soloRank() != null ? row.soloRank() : Rank.unranked();
            summoners.add(SummonerView.from(row.summoner(), Map.of(GameQueueType.RANKED_SOLO_5X5, rank), new ProfileStatistics(), List.of()));
        }
        RedisClient.set(RedisKey.SUMMONER_SEARCH, summoners, cacheRegion, searchScope, normalizedQuery);
        return summoners;
    }

    public static List<Choice> autocomplete(String query, LeagueShard shard) {
        if (query == null || query.isBlank()) return new ArrayList<>();

        String normalizedQuery = normalizeSearch(query);
        if (normalizedQuery.isEmpty()) return new ArrayList<>();

        String key = RedisKey.SUMMONER_AUTOCOMPLETE.of(LeagueShardUtils.cacheRegion(shard), shard.name(), normalizedQuery);
        List<SummonerAutocompleteChoice> cached = RedisClient.get(key, SUMMONER_AUTOCOMPLETE_TYPE);
        if (cached != null) return toChoices(cached);

        List<SummonerAutocompleteChoice> choices = new ArrayList<>();
        for (MongoDB.SummonerSearchResult row : querySearch(normalizedQuery, shard)) {
            choices.add(new SummonerAutocompleteChoice(row.summoner().riotId(), row.summoner().puuid()));
        }
        RedisClient.set(RedisKey.SUMMONER_AUTOCOMPLETE, choices, LeagueShardUtils.cacheRegion(shard), shard.name(), normalizedQuery);
        return toChoices(choices);
    }

    public static String normalizeSearch(String query) {
        if (query == null) return "";

        String lowerCaseQuery = query.toLowerCase(Locale.ROOT);
        StringBuilder normalizedQuery = new StringBuilder();
        for (int index = 0; index < lowerCaseQuery.length(); index++) {
            char character = lowerCaseQuery.charAt(index);
            if (!Character.isWhitespace(character) && character != '-' && character != '#') normalizedQuery.append(character);
        }
        return normalizedQuery.toString();
    }

    public static void invalidate(String puuid, LeagueShard shard) {
        if (!valid(puuid, shard)) return;

        CacheInvalidationService.clearRedis(List.of(
            RedisKey.R4J_SUMMONER.of(shard.name(), puuid),
            RedisKey.R4J_ACCOUNT.of(shard.name(), puuid),
            RedisKey.R4J_USER_ID_BY_PUUID.of(shard.name(), puuid),
            RedisKey.R4J_LEAGUE_ENTRIES.of(shard.name(), puuid),
            RedisKey.R4J_CHAMPION_MASTERIES.of(shard.name(), puuid),
            RedisKey.SUMMONER_RANK.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid),
            RedisKey.SUMMONER_RANKS.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid),
            RedisKey.SUMMONER_MASTERIES.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid),
            RedisKey.R4J_SPECTATOR_CURRENT.of(shard.name(), puuid),
            RedisKey.R4J_MATCH_LIST.of(shard.name(), puuid, "null", 0),
            RedisKey.SUMMONER.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid)
        ));
        ProfileService.invalidate(puuid, shard);
    }

    // ============================================================================

    private static RefreshWork refreshWork(RefreshKey key) {
        return PROFILE_REFRESHES.computeIfAbsent(key, request -> {
            RefreshWork work = new RefreshWork(startRefresh(request.puuid(), request.shard()));
            // Keep the outcome for POST retries, even when the work outlasts the Redis cooldown.
            work.source.thenCompose(RefreshResult::profileUpdate).whenCompleteAsync(
                (ready, failure) -> PROFILE_REFRESHES.remove(request, work),
                CompletableFuture.delayedExecutor(RedisKey.R4J_SUMMONER_REFRESH_COOLDOWN.ttlSeconds(), TimeUnit.SECONDS));
            return work;
        });
    }

    private static CompletableFuture<RefreshResult> startRefresh(String puuid, LeagueShard shard) {
        if (!RedisClient.claim(RedisKey.R4J_SUMMONER_REFRESH_COOLDOWN, "1", shard.name(), puuid)) {
            return CompletableFuture.completedFuture(RefreshResult.ignored());
        }

        invalidateRefreshSourceCaches(puuid, shard);
        return refreshRiotAccountAsync(puuid, shard).thenCompose(account -> refreshRiotSummonerAsync(puuid, shard)
            .thenComposeAsync(source -> refreshProfile(source, account)))
            .exceptionally(exception -> {
                System.err.println("Summoner refresh failed puuid=" + puuid + " shard=" + shard + " " + exception.getMessage());
                return RefreshResult.ignored();
            });
    }

    private static String normalizeAccountPart(String value) {
        return value.trim().toLowerCase(Locale.ROOT);
    }

    private static String accountNotFoundKey(String name, String tag, LeagueShard shard) {
        return RedisKey.R4J_ACCOUNT_BY_NAME_NOT_FOUND.of(shard.name(), normalizeAccountPart(name), normalizeAccountPart(tag));
    }

    private static RiotAccount cacheAccount(RiotAccount account, String name, String tag, LeagueShard shard) {
        RedisClient.set(RedisKey.R4J_ACCOUNT, account, shard.name(), account.getPUUID());
        if (valid(name, tag, shard)) {
            RedisClient.set(RedisKey.R4J_ACCOUNT_BY_NAME, account, shard.name(), normalizeAccountPart(name), normalizeAccountPart(tag));
            RedisClient.delete(accountNotFoundKey(name, tag, shard));
        }
        return account;
    }

    private static Summoner cache(String puuid, LeagueShard shard) {
        return RedisClient.get(RedisKey.SUMMONER.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid), Summoner.class);
    }

    private static no.stelar7.api.r4j.pojo.lol.summoner.Summoner cacheRiotSummoner(String puuid, LeagueShard shard) {
        return RedisClient.get(RedisKey.R4J_SUMMONER.of(shard.name(), puuid), no.stelar7.api.r4j.pojo.lol.summoner.Summoner.class);
    }

    private static Summoner query(String puuid, LeagueShard shard) {
        return MongoDB.findSummoner(puuid, shard);
    }

    private static String queryPuuid(String name, String tag, LeagueShard shard) {
        if (!valid(name, tag, shard)) return null;
        return MongoDB.findPuuid(name + "#" + tag, shard);
    }

    private static List<MongoDB.SummonerSearchResult> querySearch(String normalizedQuery, LeagueShard shard) {
        return MongoDB.findSummonerSearch(normalizedQuery, shard, 25);
    }

    static void sortSearchResults(List<MongoDB.SummonerSearchResult> rows) {
        rows.sort(Comparator
            .comparingInt(SummonerService::searchMmr)
            .reversed()
            .thenComparing(row -> row.summoner().riotId(), Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
            .thenComparing(row -> row.summoner().puuid()));
    }

    private static int searchMmr(MongoDB.SummonerSearchResult row) {
        Rank rank = row.soloRank();
        return rank == null ? -1 : TierDivisionUtils.getMmr(rank.tier(), rank.lp());
    }

    private static CompletableFuture<RiotAccount> refreshRiotAccountAsync(String puuid, LeagueShard shard) {
        return QueueHandler.immediate(RiotScheduler.class, shard, shard.name() + ":account-refresh:" + puuid,
            "account refresh puuid=" + puuid, ignored -> {
            RiotAccount account = RIOT_API.getAccountAPI().getAccountByPUUID(
                com.safjnest.lol.utils.LeagueShardUtils.getAccountRegion(shard), puuid);
            return account == null ? null : cacheAccount(account, account.getName(), account.getTag(), shard);
        });
    }

    private static CompletableFuture<no.stelar7.api.r4j.pojo.lol.summoner.Summoner> refreshRiotSummonerAsync(
        String puuid,
        LeagueShard shard
    ) {
        return QueueHandler.immediate(RiotScheduler.class, shard, shard.name() + ":summoner-refresh:" + puuid,
            "summoner refresh puuid=" + puuid, ignored -> {
            no.stelar7.api.r4j.pojo.lol.summoner.Summoner summoner =
                RIOT_API.getLoLAPI().getSummonerAPI().getSummonerByPUUID(shard, puuid);
            if (summoner != null) RedisClient.set(RedisKey.R4J_SUMMONER, summoner, shard.name(), puuid);
            return summoner;
        });
    }

    private static CompletableFuture<RefreshResult> refreshProfile(
        no.stelar7.api.r4j.pojo.lol.summoner.Summoner source,
        RiotAccount account
    ) {
        if (source == null || source.getPUUID() == null || source.getPlatform() == null) {
            return CompletableFuture.completedFuture(RefreshResult.ignored());
        }

        String riotId = account == null ? null : account.getName() + "#" + account.getTag();
        Summoner profile = store(persist(source, riotId), source.getPlatform());
        if (profile == null) return CompletableFuture.completedFuture(RefreshResult.ignored());

        LeagueShard sourceShard = source.getPlatform();
        return RankService.refreshAsync(source.getPUUID(), sourceShard)
            .thenCompose(ignored -> MasteryService.refreshAsync(source.getPUUID(), sourceShard))
            .thenApply(ignored -> new RefreshResult(source, true, ComputeScheduler.refreshProfile(profile, sourceShard)));
    }

    private static void invalidateRefreshSourceCaches(String puuid, LeagueShard shard) {
        CacheInvalidationService.clearRedis(List.of(
            RedisKey.R4J_SUMMONER.of(shard.name(), puuid),
            RedisKey.R4J_ACCOUNT.of(shard.name(), puuid),
            RedisKey.R4J_LEAGUE_ENTRIES.of(shard.name(), puuid),
            RedisKey.R4J_CHAMPION_MASTERIES.of(shard.name(), puuid),
            RedisKey.R4J_SPECTATOR_CURRENT.of(shard.name(), puuid),
            RedisKey.R4J_MATCH_LIST.of(shard.name(), puuid, "null", 0),
            RedisKey.SUMMONER.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid),
            RedisKey.SUMMONER_RANK.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid),
            RedisKey.SUMMONER_RANKS.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid),
            RedisKey.SUMMONER_MASTERIES.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid)
        ));
        ProfileService.invalidate(puuid, shard);
    }

    private static Map<String, LiveGame.ProfileOverview> profileOverviews(
        SpectatorGameInfo game,
        LeagueShard shard
    ) {
        if (game == null || game.getParticipants() == null || game.getParticipants().isEmpty()) return Map.of();

        Map<String, Integer> championIds = new LinkedHashMap<>();
        for (var participant : game.getParticipants()) {
            if (participant != null && participant.getPuuid() != null && !participant.getPuuid().isBlank())
                championIds.put(participant.getPuuid(), participant.getChampionId());
        }
        if (championIds.isEmpty()) return Map.of();

        ProfileService profileService = new ProfileService();
        Map<String, LiveGame.ProfileOverview> result = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : championIds.entrySet()) {
            String puuid = entry.getKey();
            Summoner summoner = find(puuid, shard);
            if (summoner == null) continue;

            Map<GameQueueType, com.safjnest.lol.model.summoner.Rank> ranks = RankService.find(puuid, shard);
            List<Mastery> masteries = MasteryService.find(puuid, shard);
            Map<Integer, com.safjnest.lol.model.statistics.shared.ProfileLeafStats> championStats = championStats(
                profileService.getStatistics(summoner, shard, Filter.canonical()), entry.getValue());
            result.put(puuid, new LiveGame.ProfileOverview(summoner, ranks, masteries, championStats));
        }
        return result;
    }

    private static Map<Integer, com.safjnest.lol.model.statistics.shared.ProfileLeafStats> championStats(ProfileStatistics statistics, Integer championId) {
        if (statistics == null) return Map.of();
        Map<Integer, com.safjnest.lol.model.statistics.shared.ProfileLeafStats> available = statistics.championStats();
        List<Integer> ids = new ArrayList<>(available.keySet());
        ids.sort(Comparator.comparingLong((Integer id) -> available.get(id).games).reversed().thenComparingInt(Integer::intValue));
        Map<Integer, com.safjnest.lol.model.statistics.shared.ProfileLeafStats> result = new LinkedHashMap<>();
        if (championId != null && available.containsKey(championId)) result.put(championId, available.get(championId));
        for (Integer id : ids) {
            if (result.size() == 3) break;
            result.putIfAbsent(id, available.get(id));
        }
        return Map.copyOf(result);
    }

    private static void queueSpectatorSummoners(SpectatorGameInfo game, LeagueShard shard) {
        if (game == null || shard == null || game.getParticipants() == null || game.getParticipants().isEmpty()) return;

        for (var participant : game.getParticipants()) {
            if (participant == null || participant.getPuuid() == null || participant.getPuuid().isBlank()) continue;
            if (!MongoDB.upsertSummoner(participant, shard)) continue;
            RankService.refreshBackgroundAsync(participant.getPuuid(), shard);
        }
    }

    private static CompletableFuture<Summoner> hydrate(Summoner identity) {
        if (identity == null || identity.puuid() == null || identity.puuid().isBlank() || identity.region() == null)
            return CompletableFuture.completedFuture(null);
        String puuid = identity.puuid();
        LeagueShard shard = identity.region();
        Map<GameQueueType, Rank> foundRanks = RankService.find(puuid, shard);
        List<Mastery> foundMasteries = MasteryService.find(puuid, shard);
        CompletableFuture<Map<GameQueueType, Rank>> ranksFuture = foundRanks != null
            ? CompletableFuture.completedFuture(foundRanks)
            : RankService.getAsync(puuid, shard);
        CompletableFuture<List<Mastery>> masteriesFuture = foundMasteries != null
            ? CompletableFuture.completedFuture(foundMasteries)
            : MasteryService.getAsync(puuid, shard);
        return ranksFuture.thenCombine(masteriesFuture, (ranks, masteries) -> {
            if (foundRanks == null && ranks != null) {
                for (Map.Entry<GameQueueType, Rank> entry : ranks.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) identity.setRank(entry.getKey(), entry.getValue());
                }
            }
            if (foundMasteries == null && masteries != null) identity.setMasteries(masteries);
            return store(identity, shard);
        }).exceptionally(ignored -> identity);
    }

    private static CompletableFuture<Summoner> saveAsync(
            no.stelar7.api.r4j.pojo.lol.summoner.Summoner source,
            JobPriority priority) {
        String riotId = MongoDB.findSummonerName(source.getPUUID(), source.getPlatform());
        if (riotId != null && !riotId.isBlank()) return CompletableFuture.completedFuture(store(
            persist(source, riotId), source.getPlatform()));

        return getRiotAccountAsync(source.getPUUID(), source.getPlatform(), priority).thenApply(account -> store(
            persist(source, account == null ? null : account.getName() + "#" + account.getTag()),
            source.getPlatform()
        ));
    }

    private static Summoner persist(
            no.stelar7.api.r4j.pojo.lol.summoner.Summoner source,
            String riotId) {
        Summoner result = new Summoner(
            source.getPUUID(),
            riotId,
            source.getPlatform(),
            source.getSummonerLevel(),
            source.getProfileIconId()
        );
        if (!MongoDB.upsertSummoner(result)) return null;
        RedisClient.delete(RedisKey.R4J_SUMMONER_NOT_FOUND.of(result.region().name(), result.puuid()));
        if (valid(result.name(), result.tag(), result.region()))
            RedisClient.delete(accountNotFoundKey(result.name(), result.tag(), result.region()));
        return result;
    }

    private static Summoner store(Summoner summoner, LeagueShard shard) {
        if (summoner != null) RedisClient.set(RedisKey.SUMMONER, summoner, LeagueShardUtils.cacheRegion(shard), shard.name(), summoner.puuid());
        return summoner;
    }

    private static List<Choice> toChoices(List<SummonerAutocompleteChoice> autocompleteChoices) {
        List<Choice> choices = new ArrayList<>();
        for (SummonerAutocompleteChoice choice : autocompleteChoices) choices.add(new Choice(choice.riotId(), choice.puuid()));
        return choices;
    }

}
