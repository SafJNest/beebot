package com.safjnest.lol.events;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.safjnest.database.nosql.AnalyticsRefresh.ProfileSection;
import com.safjnest.database.redis.RedisClient;
import com.safjnest.lol.events.LolCommandWorker.CommandContext;
import com.safjnest.lol.events.LolCommandWorker.RetryCommand;
import com.safjnest.lol.events.LolEvents.JobStatus;
import com.safjnest.lol.events.LolEvents.Request;
import com.safjnest.lol.model.BraveryBuild;
import com.safjnest.lol.model.ChaosLevel;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.model.TrollSubmission;
import com.safjnest.lol.model.match.LiveGame;
import com.safjnest.lol.model.match.MatchHistoryStatus;
import com.safjnest.lol.model.summoner.ProfileRefreshResult;
import com.safjnest.lol.service.BraveryService;
import com.safjnest.lol.service.BraveryTrollService;
import com.safjnest.lol.service.ChampionService;
import com.safjnest.lol.service.LeaderboardService;
import com.safjnest.lol.service.MatchService;
import com.safjnest.lol.service.ProfileService;
import com.safjnest.lol.service.SummonerService;
import com.safjnest.lol.utils.PatchUtils;
import com.safjnest.utils.JsonCodec;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;
import no.stelar7.api.r4j.basic.constants.types.lol.TierDivisionType;
import no.stelar7.api.r4j.basic.constants.types.lol.TierType;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPubSub;

public final class RedisEventHandler implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(RedisEventHandler.class);

    private final ThreadPoolExecutor requests = new ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(128), Thread.ofVirtual().name("iodid-events-work-", 0).factory(),
        new ThreadPoolExecutor.DiscardPolicy());
    private final Map<String, Consumer<JsonNode>> handlers = new HashMap<>();
    private final Set<String> lookups = ConcurrentHashMap.newKeySet();
    private final LolCommandWorker commands = new LolCommandWorker();
    private final Thread subscriber = Thread.ofVirtual().name("iodid-events").unstarted(this::subscribe);
    private volatile JedisPubSub subscription;
    private volatile boolean closed;

    public RedisEventHandler() {
        ProfileService profiles = new ProfileService();
        ChampionService champions = new ChampionService();
        BraveryService bravery = new BraveryService();
        BraveryTrollService trolls = new BraveryTrollService();

        on(RedisEventKeys.LIVE_GAME_LOOKUP, this::onLiveGame);
        on(RedisEventKeys.SUMMONER_RESOLVE, this::onSummonerLookup);
        on(RedisEventKeys.PROFILE_HYDRATE, this::onHydrateProfile);
        on(RedisEventKeys.MATCH_ENSURE, this::onMatchLookup);
        on(RedisEventKeys.PROFILE_ANALYTICS_ENSURE, data -> profiles.ensureAnalyticsFromRedis(
            LolEvents.required(data, "puuid"), shard(data), Filter.fromSummonerKey(LolEvents.required(data, "filterKey")),
            ProfileSection.valueOf(LolEvents.required(data, "section").toUpperCase(Locale.ROOT))));
        on(RedisEventKeys.CHAMPION_ANALYTICS_ENSURE, data -> champions.ensureAnalyticsFromRedis(
            data.path("championId").asInt(0), LolEvents.required(data, "patch"),
            LolEvents.optionalEnum(data, "rank", TierType.class), LolEvents.optionalEnum(data, "shard", LeagueShard.class),
            GameQueueType.valueOf(LolEvents.required(data, "queue")), LolEvents.optionalEnum(data, "lane", LaneType.class),
            data.path("stats").asBoolean(), data.path("build").asBoolean()));
        on(RedisEventKeys.LEADERBOARD_ENSURE_INDEX, RedisEventHandler::onRanking);

        commands.on(RedisEventKeys.PROFILE_REFRESH, (request, context) -> onRefreshProfile(request));
        commands.on(RedisEventKeys.MATCH_HISTORY_IMPORT, RedisEventHandler::onImportHistory);
        commands.on(RedisEventKeys.BRAVERY_GENERATE, (request, context) -> onGenerateBravery(bravery, request, context));
        commands.on(RedisEventKeys.BRAVERY_SUBMIT, (request, context) -> onSubmitBravery(trolls, request));
    }

    public void start() {
        subscriber.start();
        commands.start();
    }

    @Override
    public void close() {
        closed = true;
        JedisPubSub current = subscription;
        if (current != null && current.isSubscribed()) {
            try {
                current.unsubscribe();
            } catch (RuntimeException failure) {
                LOG.debug("Iodid Redis subscriber disconnected during shutdown");
            }
        }
        subscriber.interrupt();
        requests.shutdownNow();
        commands.close();
    }

    private void on(String event, Consumer<JsonNode> handler) {
        handlers.put(event, handler);
    }

    private void subscribe() {
        while (!closed) {
            try (Jedis client = RedisClient.openListenerConnection()) {
                JedisPubSub current = new JedisPubSub() {
                    @Override
                    public void onMessage(String channel, String message) {
                        if (message.length() <= 4_096)
                            requests.execute(() -> dispatch(JsonCodec.fromJson(message, Request.class)));
                    }
                };
                subscription = current;
                if (!closed)
                    client.subscribe(current, RedisEventKeys.REQUEST);
            } catch (RuntimeException failure) {
                if (!closed)
                    LOG.warn("Iodid Redis subscriber disconnected ({})", failure.getClass().getSimpleName());
            } finally {
                subscription = null;
            }
            if (!closed) {
                try {
                    Thread.sleep(2_000);
                } catch (InterruptedException stopped) {
                    return;
                }
            }
        }
    }

    private void dispatch(Request request) {
        if (request == null)
            return;
        Consumer<JsonNode> handler = handlers.get(request.type());
        if (handler == null)
            return;
        try {
            handler.accept(request.payload());
        } catch (RuntimeException failure) {
            LOG.warn("Iodid Redis request {} failed ({})", request.requestId(), failure.getClass().getSimpleName());
        }
    }

    private void onLiveGame(JsonNode data) {
        LeagueShard shard = shard(data);
        String puuid = LolEvents.required(data, "puuid");
        String key = RedisEventKeys.liveResult(shard, puuid);
        if (!RedisClient.exists(key))
            lookup(key, () -> SummonerService.getLiveGameFromRedis(puuid, shard).thenAccept(game -> publishLiveGame(key, game)));
    }

    private static void publishLiveGame(String key, LiveGame game) {
        String result = game == null ? "{\"status\":\"UNKNOWN\"}" : JsonCodec.toJson(game);
        if (RedisClient.setValue(key, result, RedisEventKeys.LIVE_TTL_SECONDS))
            RedisClient.publish(RedisEventKeys.LIVE_READY, key);
    }

    private void onSummonerLookup(JsonNode data) {
        LeagueShard shard = shard(data);
        String puuid = LolEvents.text(data, "puuid");
        if (puuid != null) {
            String key = RedisEventKeys.lookupResult("summoner", shard, puuid);
            lookup(key, () -> SummonerService.resolveSummonerFromRedis(puuid, shard).thenAccept(value -> publishLookup(key, value)));
            return;
        }

        String name = LolEvents.required(data, "gameName");
        String tag = LolEvents.required(data, "tagLine");
        String identity = name.toLowerCase(Locale.ROOT) + "#" + tag.toLowerCase(Locale.ROOT);
        String key = RedisEventKeys.lookupResult("summoner-name", shard, identity);
        lookup(key, () -> SummonerService.resolveSummonerFromRedis(name, tag, shard).thenAccept(value -> publishLookup(key, value)));
    }

    private static void publishLookup(String key, String value) {
        if (value != null)
            RedisClient.setValue(key, value, RedisEventKeys.LOOKUP_TTL_SECONDS);
    }

    private void onHydrateProfile(JsonNode data) {
        LeagueShard shard = shard(data);
        String puuid = LolEvents.required(data, "puuid");
        lookup("hydrate:" + shard.name() + ":" + puuid, () -> SummonerService.hydrateProfileFromRedis(puuid, shard));
    }

    private void onMatchLookup(JsonNode data) {
        String id = LolEvents.required(data, "gameId");
        int delimiter = id.indexOf('_');
        if (delimiter <= 0 || !id.substring(delimiter + 1).matches("[0-9]+"))
            return;

        LeagueShard shard = LeagueShard.valueOf(id.substring(0, delimiter));
        String key = RedisEventKeys.lookupResult("match", shard, id);
        if (!RedisClient.exists(key))
            lookup(key, () -> MatchService.getDetailFromRedis(id, shard));
    }

    private static void onRanking(JsonNode data) {
        String scope = LolEvents.required(data, "scope");
        LeagueShard region = "GLOBAL".equals(scope) ? null : LeagueShard.valueOf(scope);
        GameQueueType queue = GameQueueType.valueOf(LolEvents.required(data, "queue"));
        TierDivisionType division = TierDivisionType.valueOf(LolEvents.required(data, "division"));
        LeaderboardService.ensureIndexFromRedis(queue, region, division);
    }

    private static JobStatus onRefreshProfile(Request request) throws InterruptedException, ExecutionException {
        JsonNode data = request.payload();
        String puuid = LolEvents.required(data, "puuid");
        ProfileRefreshResult result = SummonerService.refreshProfileFromRedis(puuid, shard(data)).get();
        return result == null ? JobStatus.failed(request, "NOT_FOUND")
            : new JobStatus(request.requestId(), "READY", puuid, result.nextRefreshAt(), result.live(), null);
    }

    private static JobStatus onImportHistory(Request request, CommandContext context) throws InterruptedException {
        JsonNode data = request.payload();
        LeagueShard shard = shard(data);
        String puuid = LolEvents.required(data, "puuid");
        if (SummonerService.find(puuid, shard) == null)
            return JobStatus.failed(request, "NOT_FOUND");

        MatchHistoryStatus result = MatchService.importHistoryFromRedis(puuid, shard, progress ->
            context.progress().accept(new JobStatus(request.requestId(), "RUNNING", puuid, null, progress, null)));
        if (result == null)
            return JobStatus.failed(request, "IMPORT_STATUS_LOST");
        return result.state() == MatchHistoryStatus.State.COMPLETED
            ? new JobStatus(request.requestId(), "READY", puuid, null, result, null)
            : new JobStatus(request.requestId(), "FAILED", puuid, null, result, "IMPORT_FAILED");
    }

    private static JobStatus onGenerateBravery(BraveryService bravery, Request request, CommandContext context) {
        JsonNode data = request.payload();
        String patch = LolEvents.text(data, "patch");
        if (patch == null)
            patch = context.pinPatch().apply(PatchUtils.getPatch());

        ChaosLevel chaos = LolEvents.optionalEnum(data, "chaos", ChaosLevel.class);
        LaneType role = LolEvents.optionalEnum(data, "role", LaneType.class);
        Integer champion = data.hasNonNull("championId") ? data.get("championId").intValue() : null;
        long seed = data.hasNonNull("seed") ? data.get("seed").longValue()
            : request.requestId().getLeastSignificantBits() & BraveryService.MAX_SEED;
        BraveryBuild build = bravery.generateFromRedis(champion, role, chaos, seed, patch);
        return new JobStatus(request.requestId(), "READY", build.id(), null, null, null);
    }

    private static JobStatus onSubmitBravery(BraveryTrollService trolls, Request request) throws InterruptedException {
        TrollSubmission.Request submission = JsonCodec.fromJson(request.payload().toString(), TrollSubmission.Request.class);
        CompletableFuture<TrollSubmission.View> pending = trolls.submitFromRedis(submission, request.requestId().toString());
        try {
            TrollSubmission.View view = pending.get(30, TimeUnit.SECONDS);
            return new JobStatus(request.requestId(), "READY", view.reviewId(), null, null, null);
        } catch (ExecutionException | TimeoutException failure) {
            throw new RetryCommand(request.requestId().toString(), "DISCORD_DELIVERY_FAILED", failure);
        }
    }

    private void lookup(String key, Supplier<CompletableFuture<?>> start) {
        if (!lookups.add(key))
            return;
        try {
            start.get().whenComplete((result, failure) -> {
                lookups.remove(key);
                if (failure != null)
                    LOG.debug("Iodid Redis lookup failed ({})", failure.getClass().getSimpleName());
            });
        } catch (RuntimeException failure) {
            lookups.remove(key);
            throw failure;
        }
    }

    private static LeagueShard shard(JsonNode data) {
        return LeagueShard.valueOf(LolEvents.required(data, "shard"));
    }
}
