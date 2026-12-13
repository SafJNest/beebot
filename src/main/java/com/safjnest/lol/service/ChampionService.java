package com.safjnest.lol.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.mongodb.MongoException;
import com.safjnest.config.Settings;
import com.safjnest.exception.Exception;
import com.safjnest.lol.queue.scheduler.ComputeScheduler.ChampionWork;
import com.safjnest.lol.queue.job.ProgressScope;
import com.safjnest.lol.queue.job.ProgressUnit;
import com.safjnest.lol.queue.job.WorkPhase;

import com.safjnest.database.nosql.AnalyticsRefresh;
import com.safjnest.database.nosql.MongoAnalytics;
import com.safjnest.database.nosql.MongoDB;
import com.safjnest.database.redis.RedisClient;
import com.safjnest.database.redis.RedisKey;
import com.safjnest.observability.metrics.CacheMetrics.Lookup;
import com.safjnest.lol.arena.ArenaItemCatalog;
import com.safjnest.lol.model.ApiResult;
import com.safjnest.lol.model.Build;
import com.safjnest.lol.model.ChampionBuildSnapshot;
import com.safjnest.lol.model.ChampionStatistics;
import com.safjnest.lol.model.ChampionTierList;
import com.safjnest.lol.model.ChampionTierManifest;
import com.safjnest.lol.model.ChampionFacets;
import com.safjnest.lol.model.match.MatchFacets.Option;
import com.safjnest.lol.model.ChampionView;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.model.ChampionIndexable;
import com.safjnest.lol.model.ResponseMetadata;
import com.safjnest.lol.model.statistics.ChampionStatsDocument;
import com.safjnest.lol.model.statistics.shared.ChampionLeafStats;
import com.safjnest.lol.model.statistics.shared.ChampionNode;
import com.safjnest.lol.model.statistics.shared.ChampionStatsScope;
import com.safjnest.lol.queue.scheduler.ComputeScheduler;
import com.safjnest.lol.queue.job.Job;
import com.safjnest.lol.utils.ChampionUtils;
import com.safjnest.lol.utils.GameQueueTypeUtils;
import com.safjnest.lol.utils.LaneTypeUtils;
import com.safjnest.lol.utils.LeagueShardUtils;
import com.safjnest.lol.utils.PatchUtils;
import com.safjnest.lol.utils.TierDivisionUtils;
import com.safjnest.utils.TimeConstant;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;
import no.stelar7.api.r4j.basic.constants.types.lol.TierType;
import no.stelar7.api.r4j.pojo.lol.staticdata.champion.StaticChampion;

public class ChampionService {

    private static final Logger LOG = LoggerFactory.getLogger(ChampionService.class);
    private static final Cache<String, List<ChampionIndexable>> INDEXABLES = Caffeine.newBuilder()
        .maximumSize(2).expireAfterWrite(Duration.ofMinutes(5)).build();

    public enum RefreshMode { ALL, STATS, BUILDS }

    public record TierRebuildResult(int updated, int skipped, int failed) {}
    public record MatrixRefreshResult(int combinations, int skipped, int generated, int empty, int persistedChampions) {}
    public record StoredStatistics(Map<Integer, ChampionStatistics> champions, long updatedAt) {}
    public record StoredBuilds(ChampionBuildSnapshot snapshot, Build arenaBuild, long updatedAt) {}

    public record ChampionData(ChampionStatistics stats, ChampionBuildSnapshot snapshot, Build arenaBuild) {
        public Build build() {
            return snapshot == null ? arenaBuild : snapshot.defaultBuild();
        }

        boolean hasBuild() {
            return snapshot != null || arenaBuild != null;
        }
    }

    private record BuildDiscovery(ChampionStatsScope scope, AnalyticsRefresh.Run run, List<Filter> filters) {}

    private record Availability(long statsUpdatedAt, long buildUpdatedAt) {
        boolean missingStats() { return statsUpdatedAt == 0; }
        boolean missingBuild() { return buildUpdatedAt == 0; }
        boolean missing() { return missingStats() || missingBuild(); }
        long lastUpdate() { return oldest(statsUpdatedAt, buildUpdatedAt); }
    }

    private record CachedPage(Availability availability, ChampionView page) {}

    public static Filter dataFilter(Filter filter) {
        return Filter.championBuild(filter.champion(), filter.patch(), filter.queue())
            .setRank(filter.rank()).setRankBehavior(filter.rankBehavior()).setRegion(filter.region())
            .setLane(GameQueueTypeUtils.hasLane(filter.queue()) ? filter.lane() : null);
    }

    public static Filter arenaFilterSnapshot(Filter filter) {
        if (filter == null || filter.champion() <= 0 || filter.queue() != GameQueueType.CHERRY
                || filter.patch() == null || !filter.patch().matches("[0-9]+\\.[0-9]+(?:\\.[0-9]+)*")
                || filter.lane() != null || filter.opponent() != 0 || filter.duo() != 0)
            throw new IllegalArgumentException("Champion/patch/CHERRY without role, opponent or duo required");
        return Filter.championBuild(filter.champion(), filter.patch(), GameQueueType.CHERRY)
            .setRank(filter.rank()).setRankBehavior(filter.rankBehavior()).setRegion(filter.region());
    }

    public static int championDeltaPageSize() {
        return ChampionBuildRefresh.DELTA_PAGE_SIZE;
    }

    public boolean refreshArena(Filter filter, ArenaItemCatalog catalog, Job<?> job) {
        Filter snapshot = arenaFilterSnapshot(filter);
        Objects.requireNonNull(job, "Arena job required");
        return refreshBuilds(List.of(snapshot), true, Objects.requireNonNull(catalog, "Patch catalog required"), job, false);
    }

    public Filter resolveFilter(int champion, String patch, TierType rank, LeagueShard region,
            GameQueueType queue, LaneType role) {
        String selectedPatch = patch == null ? PatchUtils.getPatch() : PatchUtils.patchMajor(patch);
        GameQueueType selectedQueue = queue == null ? GameQueueType.TEAM_BUILDER_RANKED_SOLO : queue;
        Filter filter = Filter.championBuild(champion, selectedPatch, selectedQueue).setRank(rank).setRegion(region);
        if (GameQueueTypeUtils.hasLane(selectedQueue)) {
            try {
                filter.setLane(role == null ? primaryRole(champion) : role);
            } catch (MongoException failure) {
                throw lookupFailure(filter, failure);
            }
        }
        return filter;
    }

    public ApiResult<ChampionView> get(
        String championValue,
        String patch,
        TierType rank,
        LeagueShard region,
        GameQueueType queue,
        LaneType role
    ) {
        StaticChampion champion = ChampionUtils.findChampion(championValue);
        if (champion == null) return ApiResult.notFound();
        Filter filter = resolveFilter(champion.getId(), patch, rank, region, queue, role);
        MongoDB.ChampionPublication publication = publication(filter);
        Availability availability = availability(publication);
        if (availability.missing()) {
            RedisClient.recordLookup(RedisKey.CHAMPION_PAGE, Lookup.BYPASS);
            return pending(filter, availability);
        }

        boolean statsStale = isStale(availability.statsUpdatedAt());
        boolean buildStale = isStale(availability.buildUpdatedAt());
        if (statsStale || buildStale) {
            try {
                schedule(filter, statsStale, buildStale);
            } catch (Exception failure) {
                LOG.warn("[ChampionRefresh] filter=" + filter.toKey() + " reason=" + failure.getMessage());
            }
        }

        String key = RedisKey.CHAMPION_PAGE.of(filter.champion(), filter.pageKey());
        boolean arena = filter.queue() == GameQueueType.CHERRY;
        CachedPage cached = RedisClient.getForValidation(RedisKey.CHAMPION_PAGE, key, CachedPage.class);
        ChampionView rawPage;
        boolean usable = cached != null && cached.page() != null && cached.page().stats() != null
            && (arena ? cached.page().build() != null : cached.page().builds() != null);
        boolean fresh = usable && availability.equals(cached.availability());
        if (cached != null) {
            Lookup outcome = !usable ? Lookup.INVALID : fresh ? Lookup.HIT : Lookup.STALE;
            RedisClient.recordLookup(RedisKey.CHAMPION_PAGE, outcome);
        }
        if (fresh) {
            rawPage = cached.page();
        } else {
            ChampionData data = readData(filter, publication);
            if (data.stats() == null || !data.hasBuild()) {
                Availability remaining = new Availability(data.stats() == null ? 0 : availability.statsUpdatedAt(),
                    data.hasBuild() ? availability.buildUpdatedAt() : 0);
                return pending(filter, remaining);
            }
            rawPage = new ChampionView(new ChampionView.Champion(champion.getId(), champion.getName(),
                ChampionUtils.getChampionProfilePic(champion.getId())), data.stats(), data.snapshot(), data.arenaBuild());
            RedisClient.set(RedisKey.CHAMPION_PAGE, new CachedPage(availability, rawPage), filter.champion(), filter.pageKey());
        }
        ChampionView page = rawPage.withStatistics(MatchupRankingAnalyzer.rank(rawPage.stats()),
            ResponseMetadata.of(availability.lastUpdate(), statsStale || buildStale, filter));
        return ApiResult.ready(page, page.metadata());
    }

    public void ensureAnalyticsFromRedis(int champion, String patch, TierType rank, LeagueShard region,
            GameQueueType queue, LaneType role, boolean statistics, boolean builds) {
        if (!patch.matches("[0-9]+\\.[0-9]+"))
            return;
        if (champion == 0) {
            ComputeScheduler.enqueueChampionStatsMatrix(patch, queue);
            return;
        }

        Filter filter = resolveFilter(champion, patch, rank, region, queue, role);
        Availability availability = availability(publication(filter));
        boolean stats = statistics && isStale(availability.statsUpdatedAt());
        boolean build = builds && isStale(availability.buildUpdatedAt());
        if (stats || build)
            schedule(filter, stats, build);
    }

    public CompletableFuture<ChampionData> getForDiscord(Filter filter) {
        Filter snapshot = dataFilter(filter);
        MongoDB.ChampionPublication publication = publication(snapshot);
        Availability availability = availability(publication);
        if (!availability.missing()) {
            ChampionData data = readData(snapshot, publication);
            if (data.stats() != null && data.hasBuild())
                return CompletableFuture.completedFuture(data);
            availability = new Availability(data.stats() == null ? 0 : availability.statsUpdatedAt(),
                data.hasBuild() ? availability.buildUpdatedAt() : 0);
        }
        return schedule(snapshot, availability.missingStats(), availability.missingBuild())
            .future().thenApplyAsync(ignored -> readRequiredData(snapshot));
    }

    public boolean buildFresh(Filter filter) {
        return !isStale(MongoDB.findChampionBuildLastUpdate(filter));
    }

    public Map<Integer, ChampionStatistics> getStatisticsAll(Filter filter) {
        if (filter == null) return Map.of();
        ChampionStatsDocument document = MongoDB.findChampionStatsDocument(ChampionStatsScope.from(filter));
        if (document == null || !document.ready) return Map.of();
        Map<Integer, ChampionStatistics> result = new LinkedHashMap<>();
        for (Map.Entry<Integer, ChampionNode> entry : document.champions.entrySet()) {
            ChampionLeafStats leaf = entry.getValue().lanes.get(filter.lane() == null ? null : filter.lane().name());
            if (leaf == null && filter.lane() == null) leaf = entry.getValue().overall();
            if (leaf != null && leaf.games > 0) {
                Filter championFilter = new Filter().setChampion(entry.getKey()).setLane(filter.lane()).setQueue(filter.queue()).setRank(filter.rank()).setRankBehavior(filter.rankBehavior()).setPatch(filter.patch()).setRegion(filter.region()).setPeriod(filter.timeStart(), filter.timeEnd());
                result.put(entry.getKey(), ChampionAnalyzer.toChampionStatistics(championFilter, document, entry.getValue(), leaf));
            }
        }
        return result;
    }

    public StoredStatistics findStatistics(Filter filter, Map<Integer, LaneType> champions) {
        ChampionStatsDocument document = MongoDB.findChampionStatsDocument(ChampionStatsScope.from(filter), champions.keySet());
        if (document == null || !document.ready)
            return null;
        Map<Integer, ChampionStatistics> result = new LinkedHashMap<>();
        for (Map.Entry<Integer, LaneType> entry : champions.entrySet()) {
            Filter selected = dataFilter(filter).setChampion(entry.getKey()).setLane(entry.getValue());
            ChampionStatistics stats = readStatistics(selected, document);
            if (stats != null)
                result.put(entry.getKey(), stats);
        }
        return new StoredStatistics(result, document.updatedAt);
    }

    public static StoredBuilds findBuilds(Filter filter) {
        MongoDB.StoredChampionBuilds stored = MongoDB.findStoredChampionBuilds(dataFilter(filter));
        return stored == null ? null : new StoredBuilds(stored.snapshot(), stored.arenaBuild(), stored.updatedAt());
    }

    public static Map<ChampionStatsScope, MongoDB.ChampionCoverage> findStatisticsCoverage(List<Filter> filters) {
        return MongoDB.findChampionStatisticsCoverage(filters.stream().map(ChampionStatsScope::from).toList());
    }

    public List<ChampionIndexable> getIndexables() {
        String patch = PatchUtils.getPatch();
        return patch == null ? List.of() : INDEXABLES.get(patch,
            key -> List.copyOf(MongoDB.findChampionIndexables(key)));
    }

    public boolean refreshBuild(Filter filter, Job<?> job) {
        return refreshBuild(filter, false, job);
    }

    private boolean refreshBuild(Filter filter, boolean forceFull, Job<?> job) {
        if (filter == null || filter.champion() <= 0 || filter.queue() == null
                || filter.patch() == null || filter.patch().isBlank())
            return false;
        return refreshBuilds(List.of(dataFilter(filter)), forceFull, null, job, false);
    }

    private static boolean refreshBuilds(List<Filter> filters, boolean forceFull, ArenaItemCatalog catalog,
            Job<?> job, boolean trackFilters) {
        Filter first = filters.getFirst();
        Filter source = Filter.championBuild(0, first.patch(), first.queue());
        try (AnalyticsRefresh.Source input = AnalyticsRefresh.open();
             ChampionBuildRefresh refresh = new ChampionBuildRefresh(input, source, filters, forceFull, catalog)) {
            refresh.scan(null, job);
            return refresh.publish(job, trackFilters);
        }
    }

    public ApiResult<ChampionTierList> getTierList(
        String patch,
        TierType rank,
        LeagueShard region,
        GameQueueType queue
    ) {
        return tierList(patch, rank, region, queue, true);
    }

    public ApiResult<ChampionTierList> findTierList(String patch, TierType rank, LeagueShard region, GameQueueType queue) {
        return tierList(patch, rank, region, queue, false);
    }

    private ApiResult<ChampionTierList> tierList(String patch, TierType rank, LeagueShard region, GameQueueType queue, boolean refreshMissing) {
        GameQueueType selectedQueue = queue != null ? queue : GameQueueType.TEAM_BUILDER_RANKED_SOLO;
        Filter base = new Filter().setChampion(0).setLane(null).setRank(rank).setRegion(region).setQueue(selectedQueue);
        boolean currentPatch = patch == null || Objects.equals(base.patch(), patch);
        if (patch != null) base.setPatch(patch);
        String key = tierListKey(base);
        ChampionTierList cached;
        try {
            cached = RedisClient.get(RedisKey.CHAMPION_TIER_LIST, key, ChampionTierList.class);
        } catch (RuntimeException exception) {
            CacheInvalidationService.clearRedis(
                RedisKey.CHAMPION_TIER_LIST, tierFilter(base, null).genericKey());
            cached = null;
        }
        if (cached != null) return ApiResult.ready(cached, cached.metadata());

        ChampionStatsScope baseScope = ChampionStatsScope.from(base);
        RedisClient.recordMongoFallback(RedisKey.CHAMPION_TIER_LIST);
        MongoAnalytics.TierPublication publication = MongoAnalytics.findChampionTierPublication(baseScope, true);
        long lastUpdate = publication == null ? 0 : publication.manifest().updatedAt();
        boolean refresh = publication == null || (currentPatch && isStale(lastUpdate));
        List<ChampionTierList.Role> roles = List.of();
        if (publication != null && (!refresh || !refreshMissing)) {
            ChampionTierManifest manifest = publication.manifest();
            roles = ChampionTierAnalyzer.analyze(publication.statistics(), true,
                manifest.tierFormulaVersion() == ChampionTierAnalyzer.FORMULA_VERSION ? manifest.ratings() : null);
        }
        ResponseMetadata metadata = ResponseMetadata.of(refresh && refreshMissing ? 0 : lastUpdate, refresh, base);
        ChampionTierList result = new ChampionTierList(roles, metadata);
        if (refresh) {
            if (!refreshMissing)
                return ApiResult.partial(result, metadata);
            try {
                ComputeScheduler.enqueueChampionStatsMatrix(base.patch(), base.queue());
            } catch (Exception failure) {
                LOG.warn("[ChampionRefresh] statsScope=" + baseScope.toKey() + " reason=" + failure.getMessage());
            }
            return ApiResult.partial(result, metadata);
        }
        RedisClient.set(RedisKey.CHAMPION_TIER_LIST, result, base.genericKey());
        return ApiResult.ready(result, metadata);
    }

    public ApiResult<ChampionTierList.Bulk> tierLists(ChampionFacets.Query query) {
        Map<ChampionStatsScope, ChampionTierManifest> manifests = tierManifests(query);
        List<ChampionTierList.Patch> patches = new ArrayList<>();
        String currentPatch = PatchUtils.getPatch();
        boolean partial = false;
        for (String patch : query.patches()) {
            Filter filter = Filter.championBuild(0, patch, query.queue()).setRank(query.rank()).setRegion(query.region());
            ChampionStatsScope scope = ChampionStatsScope.from(filter);
            ChampionTierManifest manifest = manifests.get(scope);
            long updatedAt = manifest == null ? 0 : manifest.updatedAt();
            boolean refresh = manifest == null || (Objects.equals(patch, currentPatch) && isStale(updatedAt));
            List<ChampionTierList.CompactRole> roles = List.of();
            if (!refresh && manifest.tierFormulaVersion() == ChampionTierAnalyzer.FORMULA_VERSION) {
                roles = compactTierRoles(filter, manifest, query);
            } else if (!refresh) {
                MongoAnalytics.TierPublication legacy = MongoAnalytics.findChampionTierPublication(scope, false);
                refresh = legacy == null;
                if (legacy != null) {
                    updatedAt = legacy.manifest().updatedAt();
                    roles = ChampionTierAnalyzer.analyze(legacy.statistics(), false, null).stream()
                        .filter(role -> query.lane() == null || role.role() == query.lane())
                        .map(role -> new ChampionTierList.CompactRole(role.role(), role.champions().stream()
                            .filter(champion -> query.champion() == null || champion.champion().id() == query.champion())
                            .map(champion -> new ChampionTierList.CompactChampion(champion.champion().id(),
                                champion.tier(), champion.tierScore(), champion.stats())).toList()))
                        .toList();
                }
            }
            partial |= refresh;
            patches.add(new ChampionTierList.Patch(patch, roles, ResponseMetadata.of(updatedAt, refresh, filter)));
        }
        ChampionTierList.Bulk result = new ChampionTierList.Bulk(patches, championFacets(query, manifests).facets());
        return partial ? ApiResult.partial(result) : ApiResult.ready(result);
    }

    public ApiResult<ChampionFacets> championFacets(ChampionFacets.Query query) {
        Map<ChampionStatsScope, ChampionTierManifest> manifests = query.patches().isEmpty()
            ? MongoAnalytics.findChampionFacetManifests(query.rank(), query.region()) : tierManifests(query);
        ChampionFacets result = championFacets(query, manifests);
        Set<String> published = new HashSet<>();
        for (ChampionStatsScope scope : manifests.keySet())
            published.add(scope.patch());

        boolean missing = published.isEmpty() || !published.containsAll(query.patches())
            || (query.selectedPatch() != null && !published.contains(query.selectedPatch()));
        return missing ? ApiResult.partial(result) : ApiResult.ready(result);
    }

    public TierRebuildResult rebuildTiers(String patch, Job<?> job) {
        List<String> keys = MongoAnalytics.findChampionTierScopeKeys().stream()
            .filter(key -> patch == null || patch.equals(ChampionStatsScope.fromKey(key).patch()))
            .toList();
        job.trackItems(keys);
        job.phase("rebuild tier ratings");
        int updated = 0;
        int skipped = 0;
        int failed = 0;
        Map<Integer, StaticChampion> catalog = keys.isEmpty() ? Map.of() : ChampionUtils.getChampions();
        for (String key : keys) {
            job.currentItem(key);
            try {
                ChampionStatsScope scope = ChampionStatsScope.fromKey(key);
                MongoAnalytics.TierPublication publication = MongoAnalytics.findChampionTierPublication(scope, false);
                if (publication == null) {
                    failed++;
                    job.failed(key);
                    continue;
                }

                boolean saved = MongoAnalytics.updateChampionTiers(publication, ChampionTierAnalyzer.FORMULA_VERSION,
                    ChampionTierAnalyzer.ratings(publication.statistics(), catalog));
                if (saved) {
                    invalidateTierList(scope.toFilter());
                    updated++;
                    job.done(key);
                } else {
                    skipped++;
                    job.missing(key);
                }
            } catch (RuntimeException failure) {
                failed++;
                job.failed(key);
                LOG.warn("Could not rebuild champion tiers for scope " + key, failure);
            }
        }
        TierRebuildResult result = new TierRebuildResult(updated, skipped, failed);
        LOG.info("Champion tier rebuild patch={} updated={} skipped={} failed={}", patch, updated, skipped, failed);
        return result;
    }

    public MatrixRefreshResult refreshStatisticsMatrix(String patch, GameQueueType queue, List<Filter> buildFilters,
            boolean forceFull, Job<?> job) {
        List<Filter> combinations = matrixFilters(patch, queue);
        if (job != null)
            job.phase("CHECK_AVAILABILITY");
        List<Filter> pendingBuilds = new ArrayList<>();
        for (Filter filter : buildFilters) {
            Filter snapshot = dataFilter(filter);
            if (forceFull || !buildFresh(snapshot))
                pendingBuilds.add(snapshot);
        }
        ChampionAnalyzer.MatrixResult result = refreshStatisticsMatrix(combinations, pendingBuilds, forceFull, false, job);
        return new MatrixRefreshResult(combinations.size(), combinations.size() - result.filters(),
            result.filters() - result.emptyFilters(), result.emptyFilters(), result.persistedChampions());
    }

    private ChampionAnalyzer.MatrixResult refreshStatisticsMatrix(List<Filter> combinations, List<Filter> builds,
            boolean forceFull, boolean nightly, Job<?> job) {
        return ChampionAnalyzer.recomputeMatrixCoalesced(combinations, builds,
            System.currentTimeMillis() - TimeConstant.WEEK, forceFull, nightly, job);
    }

    public void refresh(String patch, boolean forceFull, Job<?> job) {
        job.phase("PLAN_SCOPES");
        Set<GameQueueType> sources = sourceQueues(patch);
        if (sources.isEmpty()) {
            job.missing("matches:" + patch);
            return;
        }
        List<Filter> stored = MongoDB.findStoredChampionBuildFilters(patch);
        List<GameQueueType> queues = forceFull ? new ArrayList<>(sources) : refreshQueues(patch, sources, stored);
        for (GameQueueType queue : queues)
            job.trackItem(ComputeScheduler.championStatsMatrixKey(patch, queue));
        LOG.info("[refresh build]: starting patch=" + patch);
        int queueIndex = 0;
        job.setWorkProgress(ProgressScope.GLOBAL, ProgressUnit.QUEUES, 0, (long) queues.size(), WorkPhase.COMPUTING);
        for (GameQueueType queue : queues) {
            String key = ComputeScheduler.championStatsMatrixKey(patch, queue);
            job.currentItem(key);
            LOG.info("[refresh build]: generating stats | queue " + (++queueIndex) + "/" + queues.size()
                + " (" + GameQueueTypeUtils.prettyName(queue) + ")");
            job.phase("DISCOVER_BUILDS");
            BuildDiscovery discovery = discoverBuilds(patch, queue, stored, forceFull, true);
            boolean complete = refreshQueue(patch, queue, discovery.filters(), true, forceFull, job,
                nightlyMatrixFilters(patch, queue));
            AnalyticsRefresh.Run run = discovery.run();
            if (complete && !Objects.equals(run.previous(), run.through()))
                MongoAnalytics.saveChampionBuildDiscovery(discovery.scope(), run);
            job.setWorkProgress(ProgressScope.GLOBAL, ProgressUnit.QUEUES, queueIndex, (long) queues.size());
        }
        job.finishWorkProgress(ProgressScope.GLOBAL, ProgressUnit.QUEUES);
        LOG.info("[refresh build]: finished patch=" + patch);
    }

    public void rebuild(Filter scope, RefreshMode mode, Job<?> job) {
        String patch = scope.patch();
        boolean restrictBuilds = scope.champion() != 0 || scope.region() != null || scope.rank() != null || scope.lane() != null;
        if (mode == RefreshMode.ALL && scope.queue() == null && !restrictBuilds) {
            refresh(patch, true, job);
            return;
        }

        job.phase("PLAN_SCOPES");
        List<Filter> stored = mode == RefreshMode.STATS || scope.champion() > 0
            ? List.of() : MongoDB.findStoredChampionBuildFilters(patch);
        Set<GameQueueType> sources = sourceQueues(patch);
        if (sources.isEmpty() || (scope.queue() != null && !sources.contains(scope.queue()))) {
            job.missing("matches:" + patch + (scope.queue() == null ? "" : ":" + scope.queue().name()));
            return;
        }
        List<GameQueueType> queues = scope.queue() == null ? new ArrayList<>(sources) : List.of(scope.queue());
        for (GameQueueType queue : queues) {
            List<Filter> builds = List.of();
            if (mode != RefreshMode.STATS && (scope.lane() == null || GameQueueTypeUtils.hasLane(queue))) {
                job.phase("DISCOVER_BUILDS");
                if (scope.champion() > 0) {
                    Filter filter = Filter.championBuild(scope.champion(), patch, queue).setRegion(scope.region())
                        .setRank(scope.rank()).setRankBehavior(scope.rankBehavior()).setLane(scope.lane());
                    builds = List.of(dataFilter(filter));
                } else {
                    BuildDiscovery discovery = discoverBuilds(patch, queue, stored, true, false);
                    builds = discovery.filters().stream()
                        .filter(filter -> scope.region() == null || scope.region() == filter.region())
                        .filter(filter -> scope.rank() == null || scope.rank() == filter.rank())
                        .filter(filter -> scope.lane() == null || scope.lane() == filter.lane())
                        .toList();
                }
            }
            if (mode == RefreshMode.BUILDS && builds.isEmpty()) {
                job.missing("builds:" + patch + ":" + queue.name());
                continue;
            }
            refreshQueue(patch, queue, builds, mode != RefreshMode.BUILDS, true, job);
        }
    }

    private boolean refreshQueue(String patch, GameQueueType queue, List<Filter> builds,
            boolean stats, boolean forceFull, Job<?> job) {
        return refreshQueue(patch, queue, builds, stats, forceFull, job,
            stats ? matrixFilters(patch, queue) : List.of());
    }

    private boolean refreshQueue(String patch, GameQueueType queue, List<Filter> builds,
            boolean stats, boolean forceFull, Job<?> job, List<Filter> combinations) {
        for (Filter filter : builds)
            job.trackItem(filter.toKey());
        int batchSize = Settings.get().runtime().championRefresh().filterBatchSize();
        int batchCount = (builds.size() + batchSize - 1) / batchSize;
        ProgressScope queueScope = new ProgressScope(queue.name(), null, null, null, null);
        job.setWorkProgress(queueScope, ProgressUnit.BATCHES, 0, (long) batchCount, WorkPhase.COMPUTING);
        int firstBatch = 0;
        boolean complete = true;
        if (stats) {
            String key = ComputeScheduler.championStatsMatrixKey(patch, queue);
            job.trackItem(key);
            job.currentItem(key);
            firstBatch = Math.min(batchSize, builds.size());
            if (firstBatch > 0)
                logBuildBatch(job, builds.getFirst(), 1, batchCount, firstBatch);
            try {
                complete = refreshStatisticsMatrix(combinations, builds.subList(0, firstBatch), forceFull, true, job)
                    .buildsSucceeded();
            } catch (RuntimeException failure) {
                if (firstBatch == 0) {
                    job.failed(key);
                    throw failure;
                }
                // Retry the matrix independently when a shared input cannot be processed.
                job.retry();
                LOG.warn("[ChampionRefresh] pid={} queue={} outcome=RETRY_STATS", job.pid(), queue, failure);
                try {
                    refreshStatisticsMatrix(combinations, List.of(), forceFull, true, job);
                    firstBatch = 0;
                } catch (RuntimeException retryFailure) {
                    job.failed(key);
                    throw retryFailure;
                }
            }
            job.done(key);
            if (firstBatch > 0)
                job.setWorkProgress(queueScope, ProgressUnit.BATCHES, 1, (long) batchCount);
        }
        for (int start = firstBatch; start < builds.size(); start += batchSize) {
            int end = Math.min(builds.size(), start + batchSize);
            Filter first = builds.get(start);
            job.currentItem(first.toKey());
            logBuildBatch(job, first, start / batchSize + 1, batchCount, end - start);
            complete = refreshBuildBatch(builds.subList(start, end), forceFull, job) && complete;
            job.setWorkProgress(queueScope, ProgressUnit.BATCHES, start / batchSize + 1L, (long) batchCount);
        }
        job.finishWorkProgress(queueScope, ProgressUnit.BATCHES);
        return complete;
    }

    private static void logBuildBatch(Job<?> job, Filter first, int index, int count, int size) {
        LOG.info("[ChampionRefresh] pid={} patch={} queue={} filterBatchIndex={} filterBatchCount={} filterCount={} firstFilter={}",
            job.pid(), first.patch(), first.queue(), index, count, size, first.toKey());
    }

    private List<GameQueueType> refreshQueues(String patch, Set<GameQueueType> sources, List<Filter> stored) {
        Set<GameQueueType> active = new LinkedHashSet<>(sources);
        List<ChampionStatsScope> previouslyPublished = new ArrayList<>();
        for (GameQueueType queue : GameQueueTypeUtils.championBuildQueues()) {
            if (!active.contains(queue))
                previouslyPublished.add(ChampionStatsScope.from(Filter.championBuild(0, patch, queue)));
        }
        for (ChampionStatsScope scope : MongoDB.findChampionStatisticsCoverage(previouslyPublished).keySet())
            active.add(scope.queue());
        for (Filter filter : stored)
            if (filter.queue() != null && GameQueueTypeUtils.championBuildQueues().contains(filter.queue()))
                active.add(filter.queue());
        return new ArrayList<>(active);
    }

    private boolean refreshBuildBatch(List<Filter> filters, boolean forceFull, Job<?> job) {
        try {
            return refreshBuilds(filters, forceFull, null, job, true);
        } catch (RuntimeException failure) {
            job.retry();
            LOG.warn("[ChampionRefresh] pid={} phase={} outcome=RETRY_BUILDS", job.pid(), job.phase(), failure);
        }
        // Isolate a failing source so other filters can still publish.
        boolean complete = true;
        for (Filter filter : filters) {
            String key = filter.toKey();
            job.currentItem(key);
            try {
                if (refreshBuild(filter, forceFull, job)) {
                    job.done(key);
                } else {
                    job.missing(key);
                    complete = false;
                }
            } catch (RuntimeException failure) {
                job.failed(key);
                LOG.warn("[ChampionRefresh] pid={} filter={} phase={} outcome=FAILED", job.pid(), key, job.phase(), failure);
                complete = false;
            }
        }
        return complete;
    }

    private static BuildDiscovery discoverBuilds(String patch, GameQueueType queue, List<Filter> stored,
            boolean forceFull, boolean globalAndRegionalOnly) {
        Filter source = Filter.championBuild(0, patch, queue);
        ChampionStatsScope scope = ChampionStatsScope.from(source);
        Map<String, Filter> filters = new LinkedHashMap<>();
        for (Filter filter : stored)
            if (filter.queue() == queue && patch.equals(filter.patch()))
                addDiscoveredBuildFilters(filters, filter, globalAndRegionalOnly);

        try (AnalyticsRefresh.Source input = AnalyticsRefresh.open()) {
            AnalyticsRefresh.Run run = MongoAnalytics.beginChampionBuildDiscovery(scope, input.position());
            if (forceFull || !run.resumable()) {
                for (Filter filter : input.discoverChampionBuilds(source, null))
                    addDiscoveredBuildFilters(filters, filter, globalAndRegionalOnly);
            } else {
                // A correction can introduce a filter, while previously published filters remain in the plan.
                AnalyticsRefresh.Window window = new AnalyticsRefresh.Window(run.previous().sequence(), run.through());
                while (window.after() < window.through().sequence()) {
                    List<AnalyticsRefresh.MatchChange> changes = run.changes(window, ChampionBuildRefresh.DELTA_PAGE_SIZE);
                    if (changes.isEmpty())
                        break;
                    List<String> ids = changes.stream().map(AnalyticsRefresh.MatchChange::matchId).distinct().toList();
                    for (Filter filter : input.discoverChampionBuilds(source, ids))
                        addDiscoveredBuildFilters(filters, filter, globalAndRegionalOnly);
                    if (changes.size() < ChampionBuildRefresh.DELTA_PAGE_SIZE)
                        break;
                    window = new AnalyticsRefresh.Window(changes.getLast().sequence(), window.through());
                }
            }
            List<Filter> discovered = globalAndRegionalOnly
                ? orderGlobalAndRegionalBuilds(filters.values()) : new ArrayList<>(filters.values());
            return new BuildDiscovery(scope, run, discovered);
        }
    }

    private static void addDiscoveredBuildFilters(Map<String, Filter> filters, Filter filter,
            boolean globalAndRegionalOnly) {
        if (!globalAndRegionalOnly) {
            addBuildFilter(filters, filter);
            return;
        }

        addBuildFilter(filters, nightlyBuildFilter(filter, null));
        if (filter.region() != null)
            addBuildFilter(filters, nightlyBuildFilter(filter, filter.region()));
    }

    private static Filter nightlyBuildFilter(Filter filter, LeagueShard region) {
        return Filter.championBuild(filter.champion(), filter.patch(), filter.queue())
            .setRegion(region)
            .setLane(filter.lane());
    }

    private static List<Filter> orderGlobalAndRegionalBuilds(Collection<Filter> filters) {
        return filters.stream()
            .sorted(Comparator.comparing((Filter filter) -> filter.region() != null)
                .thenComparing(filter -> filter.region() == null ? "" : filter.region().name())
                .thenComparingInt(Filter::champion)
                .thenComparing(filter -> filter.lane() == null ? "" : filter.lane().name()))
            .toList();
    }

    private static void addBuildFilter(Map<String, Filter> filters, Filter filter) {
        Filter snapshot = dataFilter(filter);
        filters.putIfAbsent(snapshot.toKey(), snapshot);
    }

    public static List<Filter> matrixFilters(String patch, GameQueueType queue) {
        if (patch == null || patch.isBlank() || queue == null) return List.of();
        List<Filter> filters = new ArrayList<>();
        List<LeagueShard> regions = new ArrayList<>();
        regions.add(null);
        regions.addAll(LeagueShardUtils.getActives());
        List<TierType> ranks = new ArrayList<>();
        ranks.add(null);
        ranks.addAll(TierDivisionUtils.getHigherTiers(TierType.IRON));
        for (LeagueShard region : regions) for (TierType rank : ranks)
            filters.add(Filter.championBuild(0, patch, queue).setRank(rank).setRegion(region));
        return filters;
    }

    private static List<Filter> nightlyMatrixFilters(String patch, GameQueueType queue) {
        if (patch == null || patch.isBlank() || queue == null) return List.of();
        List<Filter> filters = new ArrayList<>();
        filters.add(Filter.championBuild(0, patch, queue).setRank(null).setRegion(null));
        for (LeagueShard region : LeagueShardUtils.getActives())
            filters.add(Filter.championBuild(0, patch, queue).setRank(null).setRegion(region));
        return filters;
    }

    public static List<Filter> missingMatrixFilters(List<Filter> combinations, Set<String> readyKeys) {
        if (combinations == null || combinations.isEmpty()) return List.of();
        List<Filter> missing = new ArrayList<>();
        for (Filter filter : combinations) {
            String key = filter == null ? null : ChampionStatsScope.from(filter).toKey();
            if (filter != null && (readyKeys == null || !readyKeys.contains(key))) missing.add(filter);
        }
        return missing;
    }

    public static void invalidate(Filter filter) {
        if (filter != null) CacheInvalidationService.clearRedis(RedisKey.CHAMPION_PAGE, filter.champion(), filter.pageKey());
    }

    static void invalidateIndexables(String patch) {
        INDEXABLES.invalidate(patch);
    }

    public static void invalidateTierList(Filter filter) {
        if (filter != null) CacheInvalidationService.clearRedis(
            RedisKey.CHAMPION_TIER_LIST, tierFilter(filter, null).genericKey());
    }

    // ============================================================================

    private LaneType primaryRole(int champion) {
        // Indexables are ordered by champion, then by games descending.
        for (ChampionIndexable entry : getIndexables()) {
            if (entry.champion() == champion && entry.games() > 0) {
                return entry.role();
            }
        }
        return null;
    }

    private static ChampionWork schedule(Filter filter, boolean stats, boolean build) {
        ChampionWork work = ComputeScheduler.startChampionData(filter, stats, build);
        if (!work.future().isCompletedExceptionally())
            return work;
        try {
            work.future().join();
            return work;
        } catch (CompletionException | CancellationException failure) {
            throw new Exception(Exception.Type.UNAVAILABLE, "champion_job_unavailable",
                "Champion jobs " + work.jobIds() + " could not complete. See the job logs.", failure, null);
        }
    }

    private static ApiResult<ChampionView> pending(Filter filter, Availability availability) {
        ChampionWork work = schedule(filter, availability.missingStats(), availability.missingBuild());
        List<String> missing = availability.missingStats()
            ? (availability.missingBuild() ? List.of("stats", "build") : List.of("stats"))
            : List.of("build");
        return ApiResult.pending(ResponseMetadata.championPending(availability.lastUpdate(), filter, missing, work.jobIds()));
    }

    private static MongoDB.ChampionPublication publication(Filter filter) {
        try {
            return MongoDB.findChampionPublication(dataFilter(filter));
        } catch (MongoException failure) {
            throw lookupFailure(filter, failure);
        }
    }

    private static Availability availability(MongoDB.ChampionPublication publication) {
        return new Availability(publication.statisticsUpdatedAt(), publication.buildUpdatedAt());
    }

    private static ChampionData readData(Filter filter, MongoDB.ChampionPublication publication) {
        try {
            ChampionStatsDocument document = publication.statistics();
            MongoDB.StoredChampionBuilds builds = publication.builds();
            ChampionStatistics stats = readStatistics(filter, document);
            if (stats == null && document != null)
                stats = ChampionAnalyzer.empty(filter);
            return new ChampionData(stats, builds == null ? null : builds.snapshot(), builds == null ? null : builds.arenaBuild());
        } catch (MongoException failure) {
            throw lookupFailure(filter, failure);
        } catch (Exception failure) {
            LOG.warn("[ChampionLookup] filter=" + filter.toKey()
                + " code=" + failure.getCode() + " cause=" + failure.getMessage());
            throw failure;
        }
    }

    private static ChampionStatistics readStatistics(Filter filter, ChampionStatsDocument document) {
        if (document == null)
            return null;
        ChampionNode node = document.champions.get(filter.champion());
        if (node == null)
            return null;
        ChampionLeafStats leaf = filter.lane() == null ? node.overall() : node.lanes.get(filter.lane().name());
        return leaf == null || leaf.games == 0 ? null : ChampionAnalyzer.toChampionStatistics(filter, document, node, leaf);
    }

    private static ChampionData readRequiredData(Filter filter) {
        ChampionData data = readData(filter, publication(filter));
        if (data.stats() == null || !data.hasBuild()) {
            throw new Exception(Exception.Type.UNAVAILABLE, "champion_data_changed",
                "Champion snapshot is no longer available for " + filter.toKey());
        }
        return data;
    }

    private static Exception lookupFailure(Filter filter, MongoException failure) {
        LOG.warn("[ChampionLookup] filter=" + filter.toKey() + " statsScope="
            + ChampionStatsScope.from(filter).toKey() + " cause=" + failure);
        return new Exception(Exception.Type.UNAVAILABLE, "champion_lookup_failed",
            "Unable to read champion data for " + filter.toKey(), failure, null);
    }

    private static Set<GameQueueType> sourceQueues(String patch) {
        Set<GameQueueType> queues = new LinkedHashSet<>();
        List<GameQueueType> supported = GameQueueTypeUtils.championBuildQueues();
        for (GameQueueType queue : MongoDB.findChampionQueues(patch)) {
            if (supported.contains(queue))
                queues.add(queue);
        }
        return queues;
    }

    private static Map<ChampionStatsScope, ChampionTierManifest> tierManifests(ChampionFacets.Query query) {
        Set<GameQueueType> queues = new LinkedHashSet<>(GameQueueTypeUtils.championBuildQueues());
        if (query.queue() != null)
            queues.add(query.queue());

        List<ChampionStatsScope> scopes = new ArrayList<>();
        for (String patch : query.patches()) {
            for (GameQueueType queue : queues) {
                scopes.add(new ChampionStatsScope(queue, query.rank(), Filter.RankBehavior.GREATER_OR_EQUAL,
                    patch, query.region()));
            }
        }
        return MongoAnalytics.findChampionTierManifests(scopes);
    }

    static ChampionFacets championFacets(ChampionFacets.Query query, Map<ChampionStatsScope, ChampionTierManifest> manifests) {
        Map<String, Long> patchCounts = new LinkedHashMap<>();
        Map<GameQueueType, Long> queueCounts = new LinkedHashMap<>();
        Map<String, Long> laneCounts = new LinkedHashMap<>();
        Map<Integer, Long> championCounts = new LinkedHashMap<>();
        Map<String, Map<GameQueueType, Map<String, List<Integer>>>> groups =
            new TreeMap<>(PatchUtils::comparePatches);

        for (Map.Entry<ChampionStatsScope, ChampionTierManifest> entry : manifests.entrySet()) {
            ChampionStatsScope scope = entry.getKey();
            String patch = scope.patch();
            GameQueueType queue = scope.queue();
            boolean patchMatches = query.selectedPatch() == null || query.selectedPatch().equals(patch);
            boolean queueMatches = query.queue() == null || query.queue() == queue;
            Map<String, List<Integer>> lanes = new TreeMap<>();
            for (Map.Entry<Integer, ChampionTierManifest.Champion> champion : entry.getValue().champions().entrySet()) {
                int id = champion.getKey();
                if (id <= 0)
                    continue;

                boolean championMatches = query.champion() == null || query.champion() == id;
                for (Map.Entry<String, ChampionTierManifest.Lane> laneEntry : champion.getValue().lanes().entrySet()) {
                    String lane = laneEntry.getKey();
                    Long picks = laneEntry.getValue().picks();
                    if (picks != null && picks <= 0)
                        continue;
                    if (LaneType.NONE.name().equals(lane)) {
                        if (GameQueueTypeUtils.hasLane(queue))
                            continue;
                        lane = "ALL";
                    }
                    boolean laneMatches = query.lane() == null || query.lane().name().equals(lane);
                    if (patchMatches && queueMatches && laneMatches && championMatches)
                        lanes.computeIfAbsent(lane, ignored -> new ArrayList<>()).add(id);
                    if (queueMatches && laneMatches && championMatches)
                        patchCounts.merge(patch, 1L, Long::sum);
                    if (patchMatches && laneMatches && championMatches)
                        queueCounts.merge(queue, 1L, Long::sum);
                    if (patchMatches && queueMatches && championMatches)
                        laneCounts.merge(lane, 1L, Long::sum);
                    if (patchMatches && queueMatches && laneMatches)
                        championCounts.merge(id, 1L, Long::sum);
                }
            }
            if (!lanes.isEmpty()) {
                lanes.values().forEach(ids -> ids.sort(Integer::compare));
                groups.computeIfAbsent(patch, ignored -> new TreeMap<>()).put(queue, lanes);
            }
        }

        List<ChampionFacets.Patch> patches = groups.entrySet().stream()
            .map(entry -> new ChampionFacets.Patch(entry.getKey(), entry.getValue())).toList();
        ChampionFacets.Facets facets = new ChampionFacets.Facets(
            facetOptions(patchCounts, query.selectedPatch(), PatchUtils::comparePatches),
            facetOptions(queueCounts, query.queue(), Comparator.naturalOrder()),
            facetOptions(laneCounts, query.lane() == null ? null : query.lane().name(), Comparator.naturalOrder()),
            facetOptions(championCounts, query.champion(), Comparator.naturalOrder()));
        return new ChampionFacets(patches, facets);
    }

    private static <T> List<Option<T>> facetOptions(Map<T, Long> counts, T selected, Comparator<T> order) {
        if (selected != null)
            counts.putIfAbsent(selected, 0L);
        return counts.entrySet().stream().sorted(Map.Entry.comparingByKey(order))
            .map(entry -> new Option<>(entry.getKey(), entry.getValue(), Objects.equals(entry.getKey(), selected))).toList();
    }

    private static List<ChampionTierList.CompactRole> compactTierRoles(Filter scope, ChampionTierManifest manifest,
            ChampionFacets.Query query) {
        List<ChampionTierList.CompactRole> roles = new ArrayList<>();
        for (Filter role : tierFilters(scope)) {
            if (query.lane() != null && query.lane() != role.lane())
                continue;
            String name = ChampionTierAnalyzer.laneKey(role.lane());
            List<ChampionTierList.CompactChampion> champions = new ArrayList<>();
            for (Map.Entry<Integer, ChampionTierManifest.Champion> entry : manifest.champions().entrySet()) {
                if (query.champion() != null && !query.champion().equals(entry.getKey()))
                    continue;
                ChampionTierManifest.Champion champion = entry.getValue();
                ChampionTierManifest.Lane lane = champion.lanes().get(name);
                if (lane == null || lane.rating() == null || lane.picks() == null || lane.picks() <= 0)
                    continue;

                champions.add(new ChampionTierList.CompactChampion(entry.getKey(), lane.rating().tier(), lane.rating().tierScore(),
                    ChampionTierList.Statistics.of(manifest.games(), manifest.banGames(), champion.bans(), lane.picks(), lane.wins())));
            }
            champions.sort(Comparator.comparingDouble(ChampionTierList.CompactChampion::tierScore).reversed()
                .thenComparingInt(ChampionTierList.CompactChampion::championId));
            roles.add(new ChampionTierList.CompactRole(role.lane(), champions));
        }
        return roles;
    }

    static List<Filter> tierFilters(Filter base) {
        if (base == null || base.queue() == null) return List.of();
        List<Filter> result = new ArrayList<>();
        List<LaneType> lanes = GameQueueTypeUtils.hasLane(base.queue())
            ? LaneTypeUtils.playables() : Collections.singletonList(null);
        for (LaneType lane : lanes) {
            result.add(Filter.championBuild(0, base.patch(), base.queue()).setRank(base.rank())
                .setRankBehavior(base.rankBehavior()).setRegion(base.region()).setLane(lane));
        }
        return result;
    }

    private static Filter tierFilter(Filter source, LaneType lane) {
        return new Filter().setChampion(0).setPatch(source.patch()).setQueue(source.queue()).setRank(source.rank())
            .setRegion(source.region()).setLane(lane);
    }

    private static String tierListKey(Filter filter) {
        return RedisKey.CHAMPION_TIER_LIST.of(tierFilter(filter, null).genericKey());
    }

    static void invalidateTierLists(List<Filter> filters) {
        if (filters == null || filters.isEmpty()) return;
        Set<String> keys = new HashSet<>();
        for (Filter filter : filters) if (filter != null) keys.add(tierListKey(filter));
        CacheInvalidationService.clearRedis(new ArrayList<>(keys));
    }

    private static boolean isStale(long lastUpdate) {
        return lastUpdate <= 0 || System.currentTimeMillis() - lastUpdate >= TimeConstant.WEEK;
    }

    private static long oldest(long first, long second) {
        if (first <= 0) return second;
        if (second <= 0) return first;
        return Math.min(first, second);
    }
}
