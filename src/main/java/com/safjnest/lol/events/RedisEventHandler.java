package com.safjnest.lol.events;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.safjnest.database.nosql.AnalyticsRefresh.ProfileSection;
import com.safjnest.database.redis.RedisClient;
import com.safjnest.lol.events.LolCommandWorker.CommandContext;
import com.safjnest.lol.events.LolCommandWorker.RetryCommand;
import com.safjnest.lol.events.LolEvents.Entry;
import com.safjnest.lol.events.LolEvents.Error;
import com.safjnest.lol.events.LolEvents.Failure;
import com.safjnest.lol.events.LolEvents.Request;
import com.safjnest.lol.model.BraveryBuild;
import com.safjnest.lol.model.ChaosLevel;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.model.TrollSubmission;
import com.safjnest.lol.model.match.Match;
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
    private final Map<String, Function<JsonNode, CompletableFuture<?>>> handlers = new HashMap<>();
    private final Map<String, CompletableFuture<?>> lookups = new ConcurrentHashMap<>();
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
        enqueue(RedisEventKeys.PROFILE_ANALYTICS_ENSURE, data -> profiles.ensureAnalyticsFromRedis(
            LolEvents.required(data, "puuid"), shard(data), Filter.fromSummonerKey(LolEvents.required(data, "filterKey")),
            ProfileSection.valueOf(LolEvents.required(data, "section").toUpperCase(Locale.ROOT))));
        enqueue(RedisEventKeys.CHAMPION_ANALYTICS_ENSURE, data -> champions.ensureAnalyticsFromRedis(
            data.path("championId").asInt(0), LolEvents.required(data, "patch"),
            LolEvents.optionalEnum(data, "rank", TierType.class), LolEvents.optionalEnum(data, "shard", LeagueShard.class),
            GameQueueType.valueOf(LolEvents.required(data, "queue")), LolEvents.optionalEnum(data, "lane", LaneType.class),
            data.path("stats").asBoolean(), data.path("build").asBoolean()));
        enqueue(RedisEventKeys.LEADERBOARD_ENSURE_INDEX, RedisEventHandler::onRanking);

        commands.on(RedisEventKeys.PROFILE_REFRESH, RedisEventHandler::onRefreshProfile);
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

    /** {@code handler} completes with the result written in the request entry. */
    private void on(String event, Function<JsonNode, CompletableFuture<?>> handler) {
        handlers.put(event, handler);
    }

    /** For requests that only queue work: the entry is READY once the work is queued. */
    private void enqueue(String event, Consumer<JsonNode> handler) {
        on(event, data -> {
            handler.accept(data);
            return CompletableFuture.completedFuture(null);
        });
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

    /** Records every request under {@code registry:job:<requestId>} with the same body as the Stream jobs. */
    private void dispatch(Request request) {
        if (request == null)
            return;

        String key = RedisEventKeys.job(request.requestId());
        Entry running = Entry.running(request.requestId(), request.type(), request.payload(), null);
        running.store(key, RedisEventKeys.REQUEST_TTL_SECONDS);

        Function<JsonNode, CompletableFuture<?>> handler = handlers.get(request.type());
        if (handler == null) {
            running.failed(Error.of("UNKNOWN_REQUEST", "The request type is not supported.", null))
                .store(key, RedisEventKeys.REQUEST_TTL_SECONDS);
            return;
        }

        CompletableFuture<?> work;
        try {
            work = handler.apply(request.payload());
        } catch (RuntimeException failure) {
            work = CompletableFuture.failedFuture(failure);
        }
        work.whenComplete((result, failure) -> {
            Entry finished = failure == null ? running.ready(result) : running.failed(Error.from(failure));
            if (failure != null && "WORK_FAILED".equals(finished.error().code()))
                LOG.warn("Iodid Redis request {} failed ({})", request.requestId(), failure.getClass().getSimpleName());
            finished.store(key, RedisEventKeys.REQUEST_TTL_SECONDS);
        });
    }

    private CompletableFuture<?> onLiveGame(JsonNode data) {
        LeagueShard shard = shard(data);
        String puuid = LolEvents.required(data, "puuid");
        String key = RedisEventKeys.liveResult(shard, puuid);
        CompletableFuture<?> lookup = RedisClient.exists(key) ? CompletableFuture.completedFuture(null)
            : lookup(key, () -> SummonerService.getLiveGameFromRedis(puuid, shard).thenAccept(game -> publishLiveGame(key, game)));
        return lookup.thenApply(ignored -> Map.of("key", key));
    }

    private static void publishLiveGame(String key, LiveGame game) {
        String result = game == null ? "{\"status\":\"UNKNOWN\"}" : JsonCodec.toJson(game);
        if (RedisClient.setValue(key, result, RedisEventKeys.LIVE_TTL_SECONDS))
            RedisClient.publish(RedisEventKeys.LIVE_READY, key);
    }

    private CompletableFuture<?> onSummonerLookup(JsonNode data) {
        LeagueShard shard = shard(data);
        String puuid = LolEvents.text(data, "puuid");
        if (puuid != null) {
            String key = RedisEventKeys.lookupResult("summoner", shard, puuid);
            return record(key, RedisEventKeys.SUMMONER_RESOLVE, data,
                () -> SummonerService.resolveSummonerFromRedis(puuid, shard).thenApply(RedisEventHandler::summoner));
        }

        String name = LolEvents.required(data, "gameName");
        String tag = LolEvents.required(data, "tagLine");
        String identity = name.toLowerCase(Locale.ROOT) + "#" + tag.toLowerCase(Locale.ROOT);
        String key = RedisEventKeys.lookupResult("summoner-name", shard, identity);
        return record(key, RedisEventKeys.SUMMONER_RESOLVE, data,
            () -> SummonerService.resolveSummonerFromRedis(name, tag, shard).thenApply(RedisEventHandler::summoner));
    }

    private static Map<String, String> summoner(String outcome) {
        if (outcome == null)
            throw new Failure("PERSISTENCE_FAILED", "Riot answered but the profile could not be read back.");
        if ("NOT_FOUND".equals(outcome))
            throw new Failure("NOT_FOUND", "Riot has no summoner with this identity.");
        return Map.of("puuid", outcome);
    }

    private CompletableFuture<?> onHydrateProfile(JsonNode data) {
        LeagueShard shard = shard(data);
        String puuid = LolEvents.required(data, "puuid");
        return lookup("hydrate:" + shard.name() + ":" + puuid, () -> SummonerService.hydrateProfileFromRedis(puuid, shard))
            .thenApply(profile -> profile == null ? null : Map.of("puuid", puuid));
    }

    private CompletableFuture<?> onMatchLookup(JsonNode data) {
        String id = LolEvents.required(data, "gameId");
        int delimiter = id.indexOf('_');
        if (delimiter <= 0 || !id.substring(delimiter + 1).matches("[0-9]+"))
            throw new IllegalArgumentException("Invalid gameId");

        LeagueShard shard = LeagueShard.valueOf(id.substring(0, delimiter));
        String key = RedisEventKeys.lookupResult("match", shard, id);
        Entry known = JsonCodec.fromJson(RedisClient.get(key), Entry.class);
        if (known != null)
            return known.error() == null ? CompletableFuture.completedFuture(known.result())
                : CompletableFuture.failedFuture(new Failure(known.error()));

        return record(key, RedisEventKeys.MATCH_ENSURE, data,
            () -> MatchService.getDetailFromRedis(id, shard).thenApply(match -> match(key, id, match)));
    }

    /** MatchService records NOT_FOUND and EXCLUDED as soon as it knows; any other missing match is a failed import. */
    private static Map<String, String> match(String key, String id, Match match) {
        if (match != null)
            return Map.of("gameId", id);

        Entry marker = JsonCodec.fromJson(RedisClient.get(key), Entry.class);
        throw new Failure(marker != null && marker.error() != null ? marker.error()
            : Error.of("IMPORT_FAILED", "The match could not be imported.", null));
    }

    private static void onRanking(JsonNode data) {
        String scope = LolEvents.required(data, "scope");
        LeagueShard region = "GLOBAL".equals(scope) ? null : LeagueShard.valueOf(scope);
        GameQueueType queue = GameQueueType.valueOf(LolEvents.required(data, "queue"));
        TierDivisionType division = TierDivisionType.valueOf(LolEvents.required(data, "division"));
        LeaderboardService.ensureIndexFromRedis(queue, region, division);
    }

    private static Object onRefreshProfile(Request request, CommandContext context) throws InterruptedException, ExecutionException {
        JsonNode data = request.payload();
        String puuid = LolEvents.required(data, "puuid");
        ProfileRefreshResult result = SummonerService.refreshProfileFromRedis(puuid, shard(data)).get();
        if (result == null)
            throw new Failure("NOT_FOUND", "The summoner is not known.");

        context.progress().accept(result.live());
        return Map.of("puuid", puuid, "nextRefreshAt", result.nextRefreshAt());
    }

    private static Object onImportHistory(Request request, CommandContext context) throws InterruptedException {
        JsonNode data = request.payload();
        LeagueShard shard = shard(data);
        String puuid = LolEvents.required(data, "puuid");
        if (SummonerService.find(puuid, shard) == null)
            throw new Failure("NOT_FOUND", "The summoner is not known.");

        MatchHistoryStatus result = MatchService.importHistoryFromRedis(puuid, shard, context.progress()::accept);
        if (result == null)
            throw new Failure("IMPORT_STATUS_LOST", "The import status is no longer available.");

        context.progress().accept(result);
        if (result.state() != MatchHistoryStatus.State.COMPLETED)
            throw new Failure("IMPORT_FAILED", "The import stopped before the end of the history.");
        return result;
    }

    private static Object onGenerateBravery(BraveryService bravery, Request request, CommandContext context) {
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
        return Map.of("buildId", build.id());
    }

    private static Object onSubmitBravery(BraveryTrollService trolls, Request request) throws InterruptedException {
        TrollSubmission.Request submission = JsonCodec.fromJson(request.payload().toString(), TrollSubmission.Request.class);
        CompletableFuture<TrollSubmission.View> pending = trolls.submitFromRedis(submission, request.requestId().toString());
        try {
            TrollSubmission.View view = pending.get(30, TimeUnit.SECONDS);
            return Map.of("reviewId", view.reviewId());
        } catch (ExecutionException | TimeoutException failure) {
            throw new RetryCommand(Error.of("DISCORD_DELIVERY_FAILED",
                "The review " + request.requestId() + " could not be sent to Discord.", failure), failure);
        }
    }

    /** Shares one piece of work among the requests for the same key, each still getting its own entry. */
    @SuppressWarnings("unchecked")
    private <T> CompletableFuture<T> lookup(String key, Supplier<CompletableFuture<T>> start) {
        CompletableFuture<T> created = new CompletableFuture<>();
        CompletableFuture<?> running = lookups.putIfAbsent(key, created);
        if (running != null)
            return (CompletableFuture<T>) running;

        try {
            start.get().whenComplete((result, failure) -> {
                lookups.remove(key, created);
                if (failure == null)
                    created.complete(result);
                else
                    created.completeExceptionally(failure);
            });
        } catch (RuntimeException failure) {
            lookups.remove(key, created);
            created.completeExceptionally(failure);
        }
        return created;
    }

    /** Like {@link #lookup(String, Supplier)}, and also writes the outcome under the lookup key. */
    private <T> CompletableFuture<T> record(String key, String type, JsonNode payload, Supplier<CompletableFuture<T>> start) {
        return lookup(key, () -> {
            Entry running = Entry.running(null, type, payload, null);
            return start.get().whenComplete((result, failure) -> (failure == null ? running.ready(result)
                : running.failed(Error.from(failure))).store(key, RedisEventKeys.LOOKUP_TTL_SECONDS));
        });
    }

    private static LeagueShard shard(JsonNode data) {
        return LeagueShard.valueOf(LolEvents.required(data, "shard"));
    }
}
