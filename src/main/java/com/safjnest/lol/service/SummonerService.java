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
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.core.type.TypeReference;
import com.safjnest.database.nosql.MongoDB;
import com.safjnest.database.redis.RedisClient;
import com.safjnest.database.redis.RedisKey;
import com.safjnest.lol.events.RedisEventKeys;
import com.safjnest.lol.LeagueHandler;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.model.match.LiveGame;
import com.safjnest.lol.model.match.MatchPage;
import com.safjnest.lol.queue.QueueHandler;
import com.safjnest.lol.queue.job.JobPriority;
import com.safjnest.lol.queue.scheduler.ComputeScheduler;
import com.safjnest.lol.queue.scheduler.RiotScheduler;
import com.safjnest.lol.model.statistics.ProfileStatistics;

import com.safjnest.lol.model.summoner.Mastery;
import com.safjnest.lol.model.summoner.ProfileRefreshResult;
import com.safjnest.lol.model.summoner.Rank;
import com.safjnest.lol.model.summoner.Summoner;
import com.safjnest.lol.model.summoner.SummonerView;
import com.safjnest.lol.utils.LeagueConstants;
import com.safjnest.lol.utils.LeagueShardUtils;
import com.safjnest.lol.utils.MatchUtils;
import com.safjnest.lol.utils.TierDivisionUtils;
import com.safjnest.status.log.BotLogger;

import net.dv8tion.jda.api.interactions.commands.Command.Choice;

import no.stelar7.api.r4j.basic.calling.DataCall;
import no.stelar7.api.r4j.basic.calling.DataCallBuilder;
import no.stelar7.api.r4j.basic.constants.api.URLEndpoint;
import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.ApiKeyType;
import no.stelar7.api.r4j.basic.utils.Pair;
import no.stelar7.api.r4j.basic.utils.Utils;
import no.stelar7.api.r4j.pojo.lol.spectator.SpectatorGameInfo;
import no.stelar7.api.r4j.pojo.shared.RiotAccount;

public final class SummonerService {

    private static final ConcurrentMap<RefreshKey, CompletableFuture<ProfileRefreshResult>> PROFILE_REFRESHES = new ConcurrentHashMap<>();
    private static final int REFRESH_FAILURE_RETENTION_SECONDS = 10;
    private static final TypeReference<List<SummonerView>> SUMMONER_SEARCH_TYPE =
        new TypeReference<List<SummonerView>>() {};
    private static final TypeReference<List<SummonerAutocompleteChoice>> SUMMONER_AUTOCOMPLETE_TYPE =
        new TypeReference<>() {};

    private static final no.stelar7.api.r4j.impl.R4J RIOT_API = LeagueHandler.getRiotApi();

    private record SummonerAutocompleteChoice(String riotId, String puuid) {}

    private record RefreshKey(String puuid, LeagueShard shard) {}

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

    public static CompletableFuture<String> resolveSummonerFromRedis(String puuid, LeagueShard shard) {
        return getAsync(puuid, shard).thenApply(profile -> {
            if (profile != null)
                return profile.puuid();
            return isMissing(puuid, shard) ? "NOT_FOUND" : null;
        });
    }

    public static CompletableFuture<String> resolveSummonerFromRedis(String name, String tag, LeagueShard shard) {
        return getPuuidByRiotIdAsync(name, tag, shard).thenCompose(puuid -> {
            if (puuid == null)
                return CompletableFuture.completedFuture(isMissing(name, tag, shard) ? "NOT_FOUND" : null);

            return getAsync(puuid, shard).thenApply(profile -> {
                if (profile != null)
                    return profile.puuid();
                return isMissing(puuid, shard) ? "NOT_FOUND" : null;
            });
        });
    }

    public static CompletableFuture<Summoner> hydrateProfileFromRedis(String puuid, LeagueShard shard) {
        Summoner profile = find(puuid, shard);
        return profile == null ? CompletableFuture.completedFuture(null) : hydrate(profile);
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
        return valid(puuid, shard) && RedisClient.hasNegativeEntry(RedisKey.R4J_SUMMONER_NOT_FOUND, shard.name(), puuid);
    }

    static boolean isMissing(String name, String tag, LeagueShard shard) {
        return valid(name, tag, shard) && RedisClient.hasNegativeEntry(RedisKey.R4J_ACCOUNT_BY_NAME_NOT_FOUND,
            shard.name(), normalizeAccountPart(name), normalizeAccountPart(tag));
    }

    public static Summoner get(String puuid, LeagueShard shard) {
        try {
            return getAsync(puuid, shard).join();
        } catch (CompletionException exception) {
            return null;
        }
    }

    public static CompletableFuture<Boolean> refreshProfileAsync(String puuid, LeagueShard shard) {
        if (!valid(puuid, shard))
            return CompletableFuture.completedFuture(false);
        return refreshProfileResultAsync(puuid, shard).handle((result, failure) -> failure == null);
    }

    public static CompletableFuture<ProfileRefreshResult> refreshProfileFromRedis(String puuid, LeagueShard shard) {
        return find(puuid, shard) == null ? CompletableFuture.completedFuture(null) : refreshProfileResultAsync(puuid, shard);
    }

    public static CompletableFuture<ProfileRefreshResult> refreshProfileResultAsync(String puuid, LeagueShard shard) {
        if (!valid(puuid, shard))
            return CompletableFuture.failedFuture(new IllegalArgumentException("PUUID and shard are required"));

        return PROFILE_REFRESHES.compute(new RefreshKey(puuid, shard), (request, active) -> {
            if (active != null) {
                ProfileRefreshResult result = active.state() == Future.State.SUCCESS ? active.resultNow() : null;
                if (result == null || result.nextRefreshAt() > System.currentTimeMillis()) return active;
            }

            ProfileRefreshResult cached = RedisClient.get(RedisKey.PROFILE_REFRESH_RESULT.of(shard.name(), puuid), ProfileRefreshResult.class);
            CompletableFuture<ProfileRefreshResult> refresh = cached != null && cached.nextRefreshAt() > System.currentTimeMillis()
                ? CompletableFuture.completedFuture(cached) : startRefresh(puuid, shard);
            refresh.whenComplete((result, failure) -> {
                long retention = failure == null ? result.nextRefreshAt() - System.currentTimeMillis()
                    : TimeUnit.SECONDS.toMillis(REFRESH_FAILURE_RETENTION_SECONDS);
                if (failure != null)
                    BotLogger.error("Summoner refresh failed for " + shard + " puuid=" + puuid);
                CompletableFuture.delayedExecutor(Math.max(1, retention), TimeUnit.MILLISECONDS)
                    .execute(() -> PROFILE_REFRESHES.remove(request, refresh));
            });
            return refresh;
        });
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
                Object response = new DataCallBuilder().withEndpoint(URLEndpoint.V4_SUMMONER_BY_PUUID)
                    .withPlatform(shard).withURLParameter("{PUUID}", puuid).build();
                if (response instanceof no.stelar7.api.r4j.pojo.lol.summoner.Summoner summoner) {
                    RedisClient.set(RedisKey.R4J_SUMMONER, summoner, shard.name(), puuid);
                    RedisClient.delete(RedisKey.R4J_SUMMONER_NOT_FOUND.of(shard.name(), puuid));
                    return summoner;
                }
                if (response instanceof Pair<?, ?> error && Integer.valueOf(404).equals(error.getKey())) {
                    RedisClient.set(RedisKey.R4J_SUMMONER_NOT_FOUND, "1", shard.name(), puuid);
                    return null;
                }
                throw new IllegalStateException("Riot summoner lookup failed");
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
            Object response = new DataCallBuilder().withEndpoint(URLEndpoint.V1_SHARED_ACCOUNT_BY_TAG)
                .withPlatform(LeagueShardUtils.getAccountRegion(shard))
                .withURLParameter("{gameName}", Utils.normalizeString(name.trim()))
                .withURLParameter("{tagLine}", Utils.normalizeString(tag.trim()))
                .withHeader("X-Riot-Token", DataCall.getCredentials().getKey(ApiKeyType.VAL))
                .build();
            if (response instanceof RiotAccount account)
                return cacheAccount(account, name, tag, shard);
            if (response instanceof Pair<?, ?> error && Integer.valueOf(404).equals(error.getKey())) {
                RedisClient.set(RedisKey.R4J_ACCOUNT_BY_NAME_NOT_FOUND, "1", shard.name(), gameName, tagLine);
                return null;
            }
            throw new IllegalStateException("Riot account lookup failed");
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
        return liveGame(game, shard);
    }

    public static CompletableFuture<LiveGame> getLiveGameFromRedis(String puuid, LeagueShard shard) {
        SpectatorGameInfo cached = RedisClient.get(RedisKey.R4J_SPECTATOR_CURRENT.of(shard.name(), puuid), SpectatorGameInfo.class);
        CompletableFuture<SpectatorGameInfo> source = cached == null
            ? fetchSpectatorGameAsync(puuid, shard) : CompletableFuture.completedFuture(cached);
        return source.thenComposeAsync(game -> {
            if (game == null)
                return getSummonerAsync(puuid, shard).thenApply(profile -> profile == null ? null : LiveGame.empty());

            return CompletableFuture.completedFuture(liveGame(game, shard));
        });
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
            return fetchSpectatorGameAsync(puuid, shard).join();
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
            RedisEventKeys.liveResult(shard, puuid),
            RedisKey.SUMMONER_PROJECTION.of(puuid),
            RedisKey.R4J_MATCH_LIST.of(shard.name(), puuid,
                MatchService.matchListRequestKey(null, MatchService.MATCH_LIST_BATCH_SIZE, 0, null), 0),
            RedisKey.SUMMONER.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid)
        ));
        ProfileService.invalidate(puuid, shard);
    }

    // ============================================================================

    private static CompletableFuture<ProfileRefreshResult> startRefresh(String puuid, LeagueShard shard) {
        invalidateRefreshSourceCaches(puuid, shard);
        CompletableFuture<List<String>> recentIds = MatchService.refreshRecentIds(puuid, shard);
        CompletableFuture<ProfileRefreshResult.Live> live = fetchSpectatorGameAsync(puuid, shard).handle((game, failure) -> {
            if (failure != null) return new ProfileRefreshResult.Live(null, null);
            return new ProfileRefreshResult.Live(game != null, game == null ? null : game.getGameId());
        });

        return refreshRiotAccountAsync(puuid, shard).thenCompose(account -> refreshRiotSummonerAsync(puuid, shard)
            .thenComposeAsync(source -> refreshProfile(source, account, recentIds)))
            .thenCombineAsync(live, (ready, game) -> {
                SummonerView profile = ready ? ProfileService.getFresh(shard, puuid) : null;
                if (profile == null) throw new IllegalStateException("Refreshed profile is unavailable");
                MatchPage matches = MatchService.getFreshFirstPage(puuid, shard);
                long completedAt = System.currentTimeMillis();
                long cooldown = TimeUnit.SECONDS.toMillis(RedisKey.PROFILE_REFRESH_RESULT.ttlSeconds());
                ProfileRefreshResult result = new ProfileRefreshResult(profile, matches, game, completedAt, completedAt + cooldown);
                CacheInvalidationService.clearRedis(List.of(
                    RedisEventKeys.liveResult(shard, puuid), RedisKey.SUMMONER_PROJECTION.of(puuid)));
                RedisClient.set(RedisKey.PROFILE_REFRESH_RESULT, result, shard.name(), puuid);
                return result;
            });
    }

    private static CompletableFuture<SpectatorGameInfo> fetchSpectatorGameAsync(String puuid, LeagueShard shard) {
        return QueueHandler.immediate(RiotScheduler.class, shard, shard.name() + ":spectator:" + puuid,
            "spectator puuid=" + puuid, ignored -> {
                Object response = new DataCallBuilder().withEndpoint(URLEndpoint.V5_SPECTATOR_CURRENT)
                    .withPlatform(shard).withURLParameter("{PUUID}", puuid).build();
                if (response instanceof SpectatorGameInfo game) {
                    RedisClient.set(RedisKey.R4J_SPECTATOR_CURRENT, game, shard.name(), puuid);
                    return game;
                }
                if (response instanceof Pair<?, ?> error && Integer.valueOf(404).equals(error.getKey())) {
                    RedisClient.delete(RedisKey.R4J_SPECTATOR_CURRENT.of(shard.name(), puuid));
                    return null;
                }
                throw new IllegalStateException("Riot returned no spectator result");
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

    private static CompletableFuture<Boolean> refreshProfile(
        no.stelar7.api.r4j.pojo.lol.summoner.Summoner source,
        RiotAccount account,
        CompletableFuture<List<String>> recentIds
    ) {
        if (source == null || source.getPUUID() == null || source.getPlatform() == null) {
            return CompletableFuture.completedFuture(false);
        }

        String riotId = account == null ? null : account.getName() + "#" + account.getTag();
        Summoner profile = store(persist(source, riotId), source.getPlatform());
        if (profile == null)
            return CompletableFuture.completedFuture(false);

        LeagueShard sourceShard = source.getPlatform();
        String puuid = source.getPUUID();
        return RankService.refreshAsync(puuid, sourceShard)
            .thenCompose(ignored -> MasteryService.refreshAsync(puuid, sourceShard))
            .thenCombine(recentIds, (ignored, ids) -> ids)
            .thenComposeAsync(ids -> {
                ProfileService.markManuallySeen(puuid);
                return MatchService.importRecentMatches(puuid, ids, sourceShard);
            })
            .thenComposeAsync(ignored -> ComputeScheduler.refreshProfile(profile, sourceShard));
    }

    private static void invalidateRefreshSourceCaches(String puuid, LeagueShard shard) {
        CacheInvalidationService.clearRedis(List.of(
            RedisKey.R4J_SUMMONER.of(shard.name(), puuid),
            RedisKey.R4J_ACCOUNT.of(shard.name(), puuid),
            RedisKey.R4J_LEAGUE_ENTRIES.of(shard.name(), puuid),
            RedisKey.R4J_CHAMPION_MASTERIES.of(shard.name(), puuid),
            RedisKey.R4J_SPECTATOR_CURRENT.of(shard.name(), puuid),
            RedisEventKeys.liveResult(shard, puuid),
            RedisKey.SUMMONER_PROJECTION.of(puuid),
            RedisKey.SUMMONER.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid),
            RedisKey.SUMMONER_RANK.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid),
            RedisKey.SUMMONER_RANKS.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid),
            RedisKey.SUMMONER_MASTERIES.of(LeagueShardUtils.cacheRegion(shard), shard.name(), puuid)
        ));
        ProfileService.invalidate(puuid, shard);
    }

    private static LiveGame liveGame(SpectatorGameInfo game, LeagueShard shard) {
        Map<String, LiveGame.ProfileOverview> profiles = profileOverviews(game, shard);
        queueSpectatorSummoners(game, shard);
        return LiveGame.fromR4J(game, profiles);
    }

    private static Map<String, LiveGame.ProfileOverview> profileOverviews(
        SpectatorGameInfo game,
        LeagueShard shard
    ) {
        if (game == null || game.getParticipants() == null || game.getParticipants().isEmpty()) return Map.of();

        Map<String, Integer> championIds = new LinkedHashMap<>();
        for (var participant : game.getParticipants()) {
            if (participant != null && MatchUtils.isPlayerPuuid(participant.getPuuid()))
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
            if (participant == null || !MatchUtils.isPlayerPuuid(participant.getPuuid()))
                continue;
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
