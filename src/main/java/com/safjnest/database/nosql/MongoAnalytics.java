package com.safjnest.database.nosql;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.bson.BsonBinaryWriter;
import org.bson.Document;
import org.bson.codecs.EncoderContext;
import org.bson.conversions.Bson;
import org.bson.io.BasicOutputBuffer;
import org.bson.types.ObjectId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.mongodb.MongoClientSettings;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import com.mongodb.client.result.UpdateResult;
import com.safjnest.database.nosql.AnalyticsRefresh.ProfileSection;
import com.safjnest.lol.model.ArenaBuildData;
import com.safjnest.lol.model.Build;
import com.safjnest.lol.model.ChampionBuildSnapshot;
import com.safjnest.lol.model.ChampionIndexable;
import com.safjnest.lol.model.ChampionTierList;
import com.safjnest.lol.model.ChampionTierManifest;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.model.record.ProfileRecord;
import com.safjnest.lol.model.statistics.ProfileActivity;
import com.safjnest.lol.model.statistics.ProfileMatchups;
import com.safjnest.lol.model.statistics.ChampionStatsDocument;
import com.safjnest.lol.model.statistics.ProfileStatistics;
import com.safjnest.lol.model.statistics.shared.ChampionLeafStats;
import com.safjnest.lol.model.statistics.shared.ChampionNode;
import com.safjnest.lol.model.statistics.shared.ChampionStatsScope;
import com.safjnest.lol.utils.LaneTypeUtils;
import com.safjnest.lol.utils.PatchUtils;
import com.safjnest.utils.JsonCodec;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;
import no.stelar7.api.r4j.basic.constants.types.lol.TierType;

public final class MongoAnalytics {

    static final String CHAMPION_MANIFEST = "champion_manifest";
    static final String CHAMPION_STATS = "champion_stats";
    static final String CHAMPION_BUILDS = "champion_builds";
    static final String PROFILE_MANIFEST = "profile_manifest";
    static final String PROFILE_ANALYTICS = "profile_analytics";

    static final String STATISTICS = "statistics";
    static final String MATRIX = "matrix";
    static final String BUILD_DISCOVERY = "buildDiscovery";
    private static final int BATCH_SIZE = 500;
    private static final int MAX_BSON_BYTES = 16 * 1024 * 1024 - 256 * 1024;
    private static final Logger LOG = LoggerFactory.getLogger(MongoAnalytics.class);
    private static final Object STANDALONE_RECORD_PUBLICATION = new Object();

    public record ChampionDay(long games, String generation, int partCount) {}

    public record TierPublication(ChampionTierManifest manifest, ChampionStatsDocument statistics) {}

    private MongoAnalytics() {}

    public static AnalyticsRefresh.Run beginChampionMatrix(ChampionStatsScope scope, AnalyticsRefresh.Position through) {
        return beginChampion(scope, MATRIX, through);
    }

    public static AnalyticsRefresh.Run beginChampionBuildDiscovery(ChampionStatsScope scope, AnalyticsRefresh.Position through) {
        return beginChampion(scope, BUILD_DISCOVERY, through);
    }

    private static AnalyticsRefresh.Run beginChampion(ChampionStatsScope scope, String path, AnalyticsRefresh.Position through) {
        String id = scope.toKey();
        Document stored = collection(CHAMPION_MANIFEST).find(Filters.eq("_id", id)).projection(Projections.include(path)).first();
        return begin(CHAMPION_MANIFEST, id, path, "championScopes", championSource(scope.patch(), scope.queue()), null,
            through, atPath(stored, path));
    }

    public static Map<String, AnalyticsRefresh.Run> beginChampionStats(Collection<ChampionStatsScope> scopes, AnalyticsRefresh.Position through) {
        Map<String, Document> sections = new HashMap<>();
        List<String> keys = scopes.stream().map(ChampionStatsScope::toKey).toList();
        for (Document manifest : collection(CHAMPION_MANIFEST).find(Filters.in("_id", keys))
                .projection(Projections.include(STATISTICS + ".generation", STATISTICS + ".updatedAt", STATISTICS + ".invalid",
                    STATISTICS + ".statePartCount", STATISTICS + ".checkpoint", STATISTICS + ".matrixGeneration"))) {
            sections.put(manifest.getString("_id"), section(manifest, STATISTICS));
        }
        Map<String, AnalyticsRefresh.Run> result = new LinkedHashMap<>();
        for (ChampionStatsScope scope : scopes) {
            String key = scope.toKey();
            String sourceKey = championSource(scope.patch(), scope.queue());
            result.put(key, begin(CHAMPION_MANIFEST, key, STATISTICS, "championScopes", sourceKey, null, through, sections.get(key)));
        }
        return result;
    }

    public static Map<String, AnalyticsRefresh.Run> beginChampionBuilds(List<Filter> filters, AnalyticsRefresh.Position through) {
        if (filters.isEmpty())
            return Map.of();
        Map<String, Document> sections = new HashMap<>();
        Set<String> ids = new HashSet<>();
        List<String> paths = new ArrayList<>();
        for (Filter filter : filters) {
            ids.add(ChampionStatsScope.from(filter).toKey());
            String path = buildPath(filter);
            paths.add(path + ".generation");
            paths.add(path + ".updatedAt");
            paths.add(path + ".invalid");
            paths.add(path + ".checkpoint");
            paths.add(path + ".statePartCount");
            paths.add(path + ".partCount");
        }
        for (Document manifest : collection(CHAMPION_MANIFEST).find(Filters.in("_id", ids))
                .projection(Projections.include(paths))) {
            sections.put(manifest.getString("_id"), manifest);
        }
        Map<String, AnalyticsRefresh.Run> result = new LinkedHashMap<>();
        for (Filter filter : filters) {
            String id = ChampionStatsScope.from(filter).toKey();
            String path = buildPath(filter);
            String sourceKey = championSource(filter.patch(), filter.queue());
            result.put(filter.toKey(), begin(CHAMPION_MANIFEST, id, path, "championScopes", sourceKey, null,
                through, atPath(sections.get(id), path)));
        }
        return result;
    }

    public static Map<ProfileSection, AnalyticsRefresh.Run> beginProfile(String puuid, LeagueShard shard, Filter filter,
            Set<ProfileSection> sections) {
        String id = profileId(puuid, filter.toSummonerKey());
        String region = sourceShard(shard, filter).name();
        List<String> paths = sections.stream().map(section -> section.path).toList();
        Document stored = collection(PROFILE_MANIFEST).find(Filters.eq("_id", id)).projection(Projections.include(paths)).first();
        Map<ProfileSection, AnalyticsRefresh.Run> result = new EnumMap<>(ProfileSection.class);
        for (ProfileSection section : sections) {
            result.put(section, begin(PROFILE_MANIFEST, id, section.path, null, null, region,
                null, atPath(stored, section.path)));
        }
        return result;
    }

    private static String championSource(String patch, GameQueueType queue) {
        return PatchUtils.patchMajor(patch) + ":" + queue.name();
    }

    private static AnalyticsRefresh.Run begin(String manifest, String id, String path, String sourceField, String sourceKey,
            String region, AnalyticsRefresh.Position through, Document current) {
        int stateParts = current != null && current.get("statePartCount") instanceof Integer count ? count : -1;
        long updatedAt = updatedAt(current);
        if (updatedAt > 0 && region != null && !region.equals(current.getString("region")))
            updatedAt = 0;
        Document checkpoint = updatedAt > 0 && stateParts >= 0 ? section(current, "checkpoint") : null;
        AnalyticsRefresh.Position previous = position(checkpoint);
        if (previous != null && through != null && previous.source().equals(through.source()) && previous.sequence() > through.sequence())
            throw new IllegalStateException("Analytics input snapshot precedes the published checkpoint for " + id);
        return new AnalyticsRefresh.Run(manifest, id, path, current == null ? null : current.getString("generation"),
            previous, through, Math.max(stateParts, 0), sourceField, sourceKey,
            updatedAt == 0 ? null : current.getString("matrixGeneration"), updatedAt,
            current != null && current.get("count") instanceof Integer count ? count : -1,
            current != null && current.get("partCount") instanceof Integer count ? count : -1);
    }

    public static Map<Long, ChampionDay> readChampionDays(AnalyticsRefresh.Run run) {
        if (!CHAMPION_MANIFEST.equals(run.manifest()) || !MATRIX.equals(run.path()))
            throw new IllegalArgumentException("Expected a champion matrix refresh");
        if (run.updatedAt() == 0)
            return null;
        Bson expected = Filters.and(Filters.eq("_id", run.id()), Filters.eq(MATRIX + ".generation", run.generation()));
        Document current = collection(CHAMPION_MANIFEST).find(expected)
            .projection(Projections.include(MATRIX + ".days")).first();
        Document days = section(section(current, MATRIX), "days");
        if (days == null)
            return null;
        Map<Long, ChampionDay> result = new LinkedHashMap<>();
        for (String key : days.keySet()) {
            Document day = section(days, key);
            String generation = day == null ? null : day.getString("generation");
            if (generation == null || number(day, "games") <= 0 || number(day, "partCount") <= 0)
                return null;
            result.put(Long.parseLong(key), new ChampionDay(number(day, "games"), generation,
                Math.toIntExact(number(day, "partCount"))));
        }
        return result;
    }

    public static List<Document> restoreChampionDay(long day, ChampionDay reference) {
        List<String> ids = championDayPartIds(day, reference.generation(), reference.partCount());
        return readState(ids, readParts(CHAMPION_STATS, ids));
    }

    private static List<Document> readState(List<String> ids, Map<String, Document> parts) {
        List<Document> state = new ArrayList<>(ids.size());
        for (String id : ids) {
            Document data = section(parts.get(id), "state");
            if (data == null)
                return null;
            state.add(data);
        }
        return state;
    }

    public static Map<AnalyticsRefresh.Run, List<Document>> restoreChampionBuilds(List<AnalyticsRefresh.Run> runs) {
        Map<AnalyticsRefresh.Run, List<String>> idsByRun = new LinkedHashMap<>();
        List<String> ids = new ArrayList<>();
        for (AnalyticsRefresh.Run run : runs) {
            if (!run.resumable() || run.stateParts() <= 0 || run.partCount() < 0)
                continue;
            List<String> parts = statePartIds(run.generation(), run.stateParts());
            for (int index = 0; index < run.partCount(); index++)
                parts.add(run.generation() + ":" + index);
            idsByRun.put(run, parts);
            ids.addAll(parts);
        }
        if (ids.isEmpty())
            return Map.of();

        Map<String, Document> documents = new HashMap<>();
        MongoCollection<Document> builds = collection(CHAMPION_BUILDS);
        for (int start = 0; start < ids.size(); start += BATCH_SIZE) {
            int end = Math.min(start + BATCH_SIZE, ids.size());
            for (Document document : builds.find(Filters.in("_id", ids.subList(start, end))).projection(Projections.include("state")))
                documents.put(document.getString("_id"), document);
        }
        Map<AnalyticsRefresh.Run, List<Document>> result = new HashMap<>();
        for (Map.Entry<AnalyticsRefresh.Run, List<String>> entry : idsByRun.entrySet()) {
            List<String> parts = entry.getValue();
            if (!documents.keySet().containsAll(parts))
                continue;
            List<Document> state = readState(parts.subList(0, entry.getKey().stateParts()), documents);
            if (state != null)
                result.put(entry.getKey(), state);
        }
        return result;
    }

    public static void checkChampionBuilds(List<AnalyticsRefresh.Run> runs, long checkedAt) {
        for (AnalyticsRefresh.Run run : runs) {
            if (!CHAMPION_MANIFEST.equals(run.manifest()) || !run.path().startsWith("builds."))
                throw new IllegalArgumentException("Expected a champion build refresh");
        }
        advanceCheckpoints(runs, checkedAt);
    }

    public static <T> T restoreProfile(AnalyticsRefresh.Run run, ProfileSection type, Class<T> target) {
        requireProfileRun(run, type.path);
        if (run.updatedAt() == 0)
            return null;
        Document payload = collection(PROFILE_ANALYTICS).find(Filters.eq("_id", run.generation() + ":0")).first();
        if (type == ProfileSection.ACTIVITY && (payload == null || !ProfileActivity.zone().equals(payload.get("zone"))))
            return null;
        return decodeProfilePayload(payload, type, target);
    }

    public static void checkProfiles(List<AnalyticsRefresh.Run> runs, long checkedAt) {
        for (AnalyticsRefresh.Run run : runs)
            requireProfileRun(run, run.path());
        advanceCheckpoints(runs, checkedAt);
    }

    public static void advanceChampionMatrix(AnalyticsRefresh.Run run) {
        if (!CHAMPION_MANIFEST.equals(run.manifest()) || !MATRIX.equals(run.path()))
            throw new IllegalArgumentException("Expected a champion matrix refresh");
        advanceCheckpoints(List.of(run), 0L);
    }

    private static void advanceCheckpoints(List<AnalyticsRefresh.Run> runs, long checkedAt) {
        if (runs.isEmpty())
            return;

        AnalyticsRefresh.Run first = runs.getFirst();
        AnalyticsRefresh.Position through = first.through();
        List<Bson> expected = new ArrayList<>();
        List<Bson> updates = new ArrayList<>();
        expected.add(Filters.eq("_id", first.id()));
        for (AnalyticsRefresh.Run run : runs) {
            if (!Objects.equals(through, run.through()) || !first.manifest().equals(run.manifest())
                    || !first.id().equals(run.id()) || (through != null && !run.resumable()))
                throw new IllegalArgumentException("Expected analytics delta checkpoints on the same manifest");

            String path = run.path();
            expected.add(Filters.eq(path + ".generation", run.generation()));
            expected.add(Filters.ne(path + ".invalid", true));
            if (checkedAt > 0)
                updates.add(Updates.max(path + ".checkedAt", checkedAt));
            if (through != null) {
                expected.add(Filters.eq(path + ".checkpoint", checkpoint(run.previous())));
                updates.add(Updates.set(path + ".checkpoint", checkpoint(through)));
            }
        }
        if (through != null)
            MongoDB.matchChanges().checkSource(through);
        UpdateResult result = collection(first.manifest()).updateOne(Filters.and(expected), Updates.combine(updates));
        requireAcknowledged(result);
        if (result.getMatchedCount() != 1)
            throw new IllegalStateException("Analytics publication was superseded for " + first.id());
    }

    private static void requireProfileRun(AnalyticsRefresh.Run run, String path) {
        if (!PROFILE_MANIFEST.equals(run.manifest()) || !path.equals(run.path()))
            throw new IllegalArgumentException("Expected a profile refresh for " + path);
    }

    static Document championManifest(ChampionStatsScope scope) {
        return collection(CHAMPION_MANIFEST).find(Filters.eq("_id", scope.toKey()))
            .projection(Projections.include(STATISTICS)).first();
    }

    static Document championManifest(ChampionStatsScope scope, Filter filter) {
        return collection(CHAMPION_MANIFEST).find(Filters.eq("_id", scope.toKey()))
            .projection(Projections.include(STATISTICS, buildPath(filter))).first();
    }

    public static Map<ChampionStatsScope, ChampionTierManifest> findChampionTierManifests(Collection<ChampionStatsScope> scopes) {
        if (scopes.isEmpty())
            return Map.of();

        Map<String, ChampionStatsScope> keys = new HashMap<>();
        for (ChampionStatsScope scope : scopes)
            keys.put(scope.toKey(), scope);

        return readChampionTierManifests(Filters.in("_id", keys.keySet()), keys::get);
    }

    public static Map<ChampionStatsScope, ChampionTierManifest> findChampionFacetManifests(TierType rank, LeagueShard region) {
        Bson scope = Filters.and(Filters.eq("scope.rank", rank == null ? null : rank.name()),
            Filters.eq("scope.region", region == null ? null : region.name()),
            Filters.eq("scope.rankBehavior", Filter.RankBehavior.GREATER_OR_EQUAL.name()),
            Filters.ne("scope.queue", null), Filters.exists(STATISTICS + ".generation"),
            Filters.ne(STATISTICS + ".invalid", true));
        return readChampionTierManifests(scope, ChampionStatsScope::fromKey);
    }

    private static Map<ChampionStatsScope, ChampionTierManifest> readChampionTierManifests(Bson filter,
            Function<String, ChampionStatsScope> scopeFromId) {
        Map<ChampionStatsScope, ChampionTierManifest> result = new HashMap<>();
        for (Document document : collection(CHAMPION_MANIFEST).find(filter)
                .projection(Projections.include(STATISTICS + ".generation", STATISTICS + ".updatedAt",
                    STATISTICS + ".invalid", STATISTICS + ".games", STATISTICS + ".banGames",
                    STATISTICS + ".tierFormulaVersion", STATISTICS + ".champions"))) {
            ChampionTierManifest view = readChampionTierManifest(section(document, STATISTICS));
            if (view != null)
                result.put(scopeFromId.apply(document.getString("_id")), view);
        }
        return result;
    }

    public static TierPublication findChampionTierPublication(ChampionStatsScope scope, boolean withMatchups) {
        Document manifest = championManifest(scope);
        ChampionTierManifest view = readChampionTierManifest(section(manifest, STATISTICS));
        if (view == null)
            return null;

        ChampionStatsDocument stats = readChampionStats(scope, manifest, null, !withMatchups);
        return stats == null ? null : new TierPublication(view, stats);
    }

    public static List<String> findChampionTierScopeKeys() {
        List<String> result = new ArrayList<>();
        for (Document manifest : collection(CHAMPION_MANIFEST)
                .find(Filters.and(Filters.exists(STATISTICS + ".generation"), Filters.ne(STATISTICS + ".invalid", true)))
                .projection(Projections.include("_id")))
            result.add(manifest.getString("_id"));
        return result;
    }

    public static boolean updateChampionTiers(TierPublication publication, int version,
            Map<String, Map<Integer, ChampionTierList.Rating>> ratings) {
        ChampionStatsDocument stats = publication.statistics();
        ChampionTierManifest manifest = publication.manifest();
        Document previous = collection(CHAMPION_MANIFEST).find(Filters.and(Filters.eq("_id", stats.scope.toKey()),
                Filters.eq(STATISTICS + ".generation", manifest.generation()), Filters.ne(STATISTICS + ".invalid", true)))
            .projection(Projections.include(STATISTICS + ".champions", STATISTICS + ".tierFormulaVersion")).first();
        if (previous == null)
            return false;

        Document section = section(previous, STATISTICS);
        if (number(section, "tierFormulaVersion") > version)
            return false;

        Document champions = championTierNodes(stats, ratings);
        if (stats.scope.includesIndexables())
            populateChampionIndexables(stats, champions, section, manifest.updatedAt());

        UpdateResult result = collection(CHAMPION_MANIFEST).updateOne(
            Filters.and(Filters.eq("_id", stats.scope.toKey()), Filters.eq(STATISTICS + ".generation", manifest.generation()),
                Filters.ne(STATISTICS + ".invalid", true),
                Filters.eq(STATISTICS + ".tierFormulaVersion", section.get("tierFormulaVersion"))),
            Updates.combine(Updates.set(STATISTICS + ".champions", champions),
                Updates.set(STATISTICS + ".tierFormulaVersion", version)));
        requireAcknowledged(result);
        return result.getMatchedCount() == 1;
    }

    static ChampionTierManifest readChampionTierManifest(Document stats) {
        long time = updatedAt(stats);
        Document entries = section(stats, "champions");
        if (time == 0 || entries == null)
            return null;

        Map<Integer, ChampionTierManifest.Champion> champions = new LinkedHashMap<>();
        for (String id : entries.keySet()) {
            Document champion = section(entries, id);
            Map<String, ChampionTierManifest.Lane> lanes = new LinkedHashMap<>();
            if (champion.get("lanes") instanceof List<?> legacy) {
                for (Object lane : legacy) {
                    if (lane instanceof String name)
                        lanes.put(name, new ChampionTierManifest.Lane(null, 0, null));
                }
            } else {
                Document node = section(champion, "lanes");
                if (node != null) {
                    for (String name : node.keySet()) {
                        Document lane = section(node, name);
                        ChampionTierList.Rating rating = lane.get("tier") instanceof String tier
                                && lane.get("tierScore") instanceof Number score
                            ? new ChampionTierList.Rating(tier, score.doubleValue()) : null;
                        lanes.put(name, new ChampionTierManifest.Lane(number(lane, "picks"), number(lane, "wins"), rating));
                    }
                }
            }
            champions.put(Integer.parseInt(id), new ChampionTierManifest.Champion(number(champion, "bans"), lanes));
        }
        return new ChampionTierManifest(stats.getString("generation"), time, number(stats, "games"), number(stats, "banGames"),
            (int) number(stats, "tierFormulaVersion"), champions);
    }

    static long statisticsUpdatedAt(Document manifest) {
        return updatedAt(section(manifest, STATISTICS));
    }

    static List<ChampionIndexable> findChampionIndexables(String patch) {
        if (patch == null || patch.isBlank())
            return List.of();

        Document stats = section(championManifest(ChampionStatsScope.indexables(patch)), STATISTICS);
        Document champions = section(stats, "champions");
        if (updatedAt(stats) == 0 || champions == null)
            return List.of();

        List<ChampionIndexable> result = new ArrayList<>();
        for (String id : champions.keySet()) {
            Document roles = indexableLanes(section(champions, id));
            if (roles == null)
                continue;
            int champion = Integer.parseInt(id);
            for (LaneType role : LaneTypeUtils.playables()) {
                Document entry = section(roles, role.name());
                if (entry == null || !entry.containsKey("indexable"))
                    continue;
                int games = (int) number(entry, entry.containsKey("picks") ? "picks" : "games");
                result.add(new ChampionIndexable(champion, role, games,
                    entry.getBoolean("indexable", false), number(entry, "lastUpdate")));
            }
        }
        result.sort((left, right) -> {
            int championOrder = Integer.compare(left.champion(), right.champion());
            if (championOrder != 0)
                return championOrder;
            int gamesOrder = Integer.compare(right.games(), left.games());
            return gamesOrder != 0 ? gamesOrder
                : Integer.compare(LaneTypeUtils.playableOrder(left.role()), LaneTypeUtils.playableOrder(right.role()));
        });
        return result;
    }

    static long buildUpdatedAt(Filter filter, Document manifest) {
        Document build = buildSection(manifest, filter);
        long updatedAt = updatedAt(build);
        return updatedAt == 0 ? 0 : Math.max(updatedAt, number(build, "checkedAt"));
    }

    static long findChampionBuildLastUpdate(Filter filter) {
        String path = buildPath(filter);
        Document manifest = collection(CHAMPION_MANIFEST).find(Filters.eq("_id", ChampionStatsScope.from(filter).toKey()))
            .projection(Projections.include(path + ".generation", path + ".updatedAt", path + ".invalid", path + ".checkedAt")).first();
        return buildUpdatedAt(filter, manifest);
    }

    static Map<ChampionStatsScope, MongoDB.ChampionCoverage> findChampionStatisticsCoverage(List<ChampionStatsScope> scopes) {
        Map<String, ChampionStatsScope> byKey = new HashMap<>();
        for (ChampionStatsScope scope : scopes) {
            byKey.put(scope.toKey(), scope);
        }
        Map<ChampionStatsScope, MongoDB.ChampionCoverage> result = new HashMap<>();
        for (Document manifest : collection(CHAMPION_MANIFEST).find(Filters.in("_id", byKey.keySet()))
                .projection(Projections.include(STATISTICS + ".updatedAt", STATISTICS + ".invalid",
                    STATISTICS + ".generation", STATISTICS + ".games", STATISTICS + ".banGames"))) {
            Document stats = section(manifest, STATISTICS);
            long updatedAt = updatedAt(stats);
            if (updatedAt > 0) {
                result.put(byKey.get(manifest.getString("_id")),
                    new MongoDB.ChampionCoverage(number(stats, "games"), number(stats, "banGames"), updatedAt));
            }
        }
        return result;
    }

    static ChampionStatsDocument readChampionStats(ChampionStatsScope scope, Document manifest, Collection<Integer> champions) {
        return readChampionStats(scope, manifest, champions, false);
    }

    private static ChampionStatsDocument readChampionStats(ChampionStatsScope scope, Document manifest,
            Collection<Integer> champions, boolean tierOnly) {
        Document stats = section(manifest, STATISTICS);
        if (updatedAt(stats) == 0)
            return null;

        Document available = stats.get("champions", Document.class);
        if (available == null) {
            if (!tierOnly)
                invalidate(CHAMPION_MANIFEST, scope.toKey(), STATISTICS, stats);
            return null;
        }

        Map<Integer, String> parts = new LinkedHashMap<>();
        String generation = stats.getString("generation");
        for (String id : available.keySet()) {
            int champion = Integer.parseInt(id);
            if (champions == null || champions.contains(champion)) {
                parts.put(champion, generation + ":" + id);
            }
        }

        Bson projection = null;
        if (tierOnly) {
            List<String> fields = new ArrayList<>();
            for (LaneType lane : LaneTypeUtils.playables()) {
                fields.add("lanes." + lane.name() + ".games");
                fields.add("lanes." + lane.name() + ".wins");
            }
            fields.add("lanes." + LaneType.NONE.name() + ".games");
            fields.add("lanes." + LaneType.NONE.name() + ".wins");
            projection = Projections.include(fields);
        }
        Map<String, Document> documents = readParts(CHAMPION_STATS, parts.values(), projection);
        if (documents.size() != parts.size()) {
            if (!tierOnly)
                invalidate(CHAMPION_MANIFEST, scope.toKey(), STATISTICS, stats);
            return null;
        }

        ChampionStatsDocument result = new ChampionStatsDocument(scope, number(stats, "games"),
            number(stats, "banGames"), stats.getString("previousPatch"));
        result.updatedAt = updatedAt(stats);
        for (Map.Entry<Integer, String> part : parts.entrySet()) {
            Document entry = documents.get(part.getValue());
            Document info = available.get(part.getKey().toString(), Document.class);
            ChampionNode node;
            if (tierOnly) {
                node = new ChampionNode(number(info, "bans"));
                Document lanes = section(entry, "lanes");
                if (lanes != null) {
                    for (String name : lanes.keySet()) {
                        Document counts = section(lanes, name);
                        ChampionLeafStats leaf = new ChampionLeafStats();
                        leaf.games = number(counts, "games");
                        leaf.wins = number(counts, "wins");
                        node.lanes.put(name, leaf);
                    }
                }
                result.champions.put(part.getKey(), node);
                continue;
            }

            node = JsonCodec.fromDocument(new Document("bans", number(info, "bans"))
                .append("lanes", entry.get("lanes")), ChampionNode.class);
            if (node == null || entry.get("lanes") == null) {
                if (!tierOnly)
                    invalidate(CHAMPION_MANIFEST, scope.toKey(), STATISTICS, stats);
                return null;
            }
            result.champions.put(part.getKey(), node);
        }
        return result;
    }

    public static boolean saveChampionStats(ChampionStatsDocument stats, AnalyticsRefresh.Publication publication,
            int version, Map<String, Map<Integer, ChampionTierList.Rating>> ratings) {
        if (stats == null || stats.scope == null)
            return false;

        String key = stats.scope.toKey();
        String generation = new ObjectId().toHexString();
        List<Document> parts = new ArrayList<>(stats.champions.size());
        Document champions = championTierNodes(stats, ratings);
        for (Map.Entry<Integer, ChampionNode> entry : stats.champions.entrySet()) {
            int champion = entry.getKey();
            ChampionNode node = entry.getValue();
            String id = Integer.toString(champion);
            parts.add(part(generation, id).append("filterKey", key).append("championId", champion)
                .append("lanes", JsonCodec.toDocument(node.lanes)));
        }

        Document header = new Document("games", stats.games).append("banGames", stats.banGames)
            .append("previousPatch", stats.previousPatch).append("champions", champions)
            .append("tierFormulaVersion", version);
        if (publication != null && publication.matrixGeneration() != null)
            header.append("matrixGeneration", publication.matrixGeneration());
        long updatedAt = publish(CHAMPION_MANIFEST, scopeDocument(stats.scope), STATISTICS, CHAMPION_STATS,
            generation, (previous, time) -> {
                if (stats.scope.includesIndexables())
                    populateChampionIndexables(stats, champions, previous, time);
                return header;
            }, parts, publication);
        stats._id = key;
        stats.updatedAt = updatedAt;
        stats.ready = true;
        return true;
    }

    public static String saveChampionMatrix(ChampionStatsScope scope, AnalyticsRefresh.Run run,
            Map<Long, Long> coverage, Map<Long, ChampionDay> previousDays, Map<Long, List<Document>> replacements) {
        String generation = new ObjectId().toHexString();
        Document days = new Document();
        List<Document> parts = new ArrayList<>();
        for (Map.Entry<Long, Long> entry : coverage.entrySet()) {
            long day = entry.getKey();
            List<Document> state = replacements.get(day);
            ChampionDay previous = previousDays.get(day);
            if (state != null) {
                List<String> ids = championDayPartIds(day, generation, state.size());
                for (int index = 0; index < ids.size(); index++)
                    parts.add(new Document("_id", ids.get(index)).append("state", state.get(index)));
                days.append(Long.toString(day), new Document("games", entry.getValue())
                    .append("generation", generation).append("partCount", state.size()));
            } else {
                days.append(Long.toString(day), new Document("games", entry.getValue())
                    .append("generation", previous.generation()).append("partCount", previous.partCount()));
            }
        }
        publish(CHAMPION_MANIFEST, scopeDocument(scope), MATRIX, CHAMPION_STATS, generation,
            (previous, time) -> new Document("days", days), parts, new AnalyticsRefresh.Publication(run, List.of()));
        return generation;
    }

    static MongoDB.StoredChampionBuilds readChampionBuilds(Filter filter, Document manifest) {
        Document build = buildSection(manifest, filter);
        long updatedAt = buildUpdatedAt(filter, manifest);
        if (updatedAt == 0)
            return null;

        List<String> ids = partIds(build);
        Map<String, Document> documents = readParts(CHAMPION_BUILDS, ids);
        if (documents.size() == ids.size()) {
            MongoDB.StoredChampionBuilds result = filter.queue() == GameQueueType.CHERRY
                ? readArenaBuild(filter, ids, documents, updatedAt)
                : readStandardBuilds(filter, build, ids, documents, updatedAt);
            if (result != null)
                return result;
        }
        invalidate(CHAMPION_MANIFEST, ChampionStatsScope.from(filter).toKey(), buildPath(filter), build);
        return null;
    }

    public static void saveChampionBuildDiscovery(ChampionStatsScope scope, AnalyticsRefresh.Run run) {
        publish(CHAMPION_MANIFEST, scopeDocument(scope), BUILD_DISCOVERY, CHAMPION_BUILDS,
            new ObjectId().toHexString(), (previous, time) -> new Document(), List.of(),
            new AnalyticsRefresh.Publication(run, List.of()));
    }

    public static boolean saveChampionBuild(ChampionBuildSnapshot snapshot, AnalyticsRefresh.Publication publication) {
        if (snapshot == null)
            return false;

        Filter filter = snapshot.filter();
        if (filter.queue() == GameQueueType.CHERRY) {
            throw new IllegalArgumentException("Arena requires its dedicated build writer");
        }
        String generation = new ObjectId().toHexString();
        List<Document> parts = new ArrayList<>(snapshot.builds().size());
        for (Build build : snapshot.builds()) {
            parts.add(part(generation, Integer.toString(parts.size())).append("data", JsonCodec.toDocument(build)));
        }
        Document header = new Document("filterKey", filter.toKey())
            .append("defaultBuildId", snapshot.defaultBuildId())
            .append("bestAdjustedWinrateBuildId", snapshot.bestAdjustedWinrateBuildId());
        publish(CHAMPION_MANIFEST, scopeDocument(ChampionStatsScope.from(filter)), buildPath(filter),
            CHAMPION_BUILDS, generation, (previous, time) -> header, parts, publication);
        return true;
    }

    public static boolean saveChampionArena(Filter filter, ArenaBuildData arena, AnalyticsRefresh.Publication publication) {
        String generation = new ObjectId().toHexString();
        List<Document> parts = new ArrayList<>(arena.coreBuilds().size() + 1);
        parts.add(part(generation, "0").append("data", JsonCodec.toDocument(arena.withCoreBuilds(List.of()))));
        for (ArenaBuildData.Core core : arena.coreBuilds()) {
            parts.add(part(generation, Integer.toString(parts.size())).append("data", JsonCodec.toDocument(core)));
        }
        publish(CHAMPION_MANIFEST, scopeDocument(ChampionStatsScope.from(filter)), buildPath(filter),
            CHAMPION_BUILDS, generation, (previous, time) -> new Document("filterKey", filter.toKey()), parts, publication);
        return true;
    }

    static List<Filter> findStoredChampionBuildFilters(String patch) {
        List<Filter> result = new ArrayList<>();
        for (Document manifest : collection(CHAMPION_MANIFEST)
                .find(Filters.and(Filters.eq("scope.patch", patch), Filters.exists("builds")))
                .projection(Projections.include("builds"))) {
            for (String filterKey : manifest.get("builds", Document.class).keySet()) {
                result.add(Filter.fromKey(filterKey));
            }
        }
        return result;
    }

    static <T> T readProfile(String puuid, LeagueShard shard, Filter filter, ProfileSection type, Class<T> target) {
        if (puuid == null || puuid.isBlank() || filter == null)
            return null;
        String id = profileId(puuid, filter.toSummonerKey());
        Document manifest = collection(PROFILE_MANIFEST).find(Filters.eq("_id", id))
            .projection(Projections.include(type.path)).first();
        Document section = section(manifest, type.path);
        if (!availableForShard(section, sourceShard(shard, filter)))
            return null;

        Document payload = collection(PROFILE_ANALYTICS)
            .find(Filters.eq("_id", section.getString("generation") + ":0")).first();
        return readProfilePayload(id, section, payload, type, target);
    }

    static Map<String, ProfileStatistics> readProfileStatistics(List<String> puuids, Filter filter,
            Function<String, LeagueShard> shardByPuuid) {
        if (puuids == null || puuids.isEmpty() || filter == null)
            return Map.of();

        String filterKey = filter.toSummonerKey();
        Map<String, ProfileStatistics> result = new HashMap<>();
        for (int start = 0; start < puuids.size(); start += BATCH_SIZE) {
            List<String> ids = puuids.subList(start, Math.min(puuids.size(), start + BATCH_SIZE)).stream()
                .filter(puuid -> puuid != null && !puuid.isBlank()).map(puuid -> profileId(puuid, filterKey)).toList();
            if (ids.isEmpty())
                continue;
            List<Document> manifests = collection(PROFILE_MANIFEST).find(Filters.in("_id", ids))
                .projection(Projections.include("puuid", STATISTICS)).into(new ArrayList<>());
            manifests.removeIf(manifest -> !availableForShard(section(manifest, STATISTICS),
                sourceShard(shardByPuuid.apply(manifest.getString("puuid")), filter)));
            List<String> partIds = new ArrayList<>(manifests.size());
            for (Document manifest : manifests) {
                Document stats = section(manifest, STATISTICS);
                partIds.add(stats.getString("generation") + ":0");
            }

            Map<String, Document> payloads = readParts(PROFILE_ANALYTICS, partIds);
            for (Document manifest : manifests) {
                Document stats = section(manifest, STATISTICS);
                Document payload = payloads.get(stats.getString("generation") + ":0");
                ProfileStatistics value = readProfilePayload(manifest.getString("_id"), stats, payload,
                    ProfileSection.STATISTICS, ProfileStatistics.class);
                if (value != null) {
                    result.put(manifest.getString("puuid"), value);
                }
            }
        }
        return result;
    }

    public static boolean saveProfile(String puuid, LeagueShard shard, Filter filter, ProfileSection type, Object value,
            AnalyticsRefresh.Publication publication) {
        if (type == ProfileSection.RECORDS)
            throw new IllegalArgumentException("Records require the indexed record writer");
        if (puuid == null || puuid.isBlank() || shard == null || filter == null || value == null)
            return false;

        Document data = JsonCodec.toDocument(value);
        data.remove("metadata");
        String filterKey = filter.toSummonerKey();
        String generation = new ObjectId().toHexString();
        Document payload = part(generation, "0").append("puuid", puuid).append("filterKey", filterKey)
            .append("type", type.name()).append("data", data);
        if (type == ProfileSection.ACTIVITY)
            payload.append("zone", ProfileActivity.zone());
        publish(PROFILE_MANIFEST, profileDocument(puuid, filterKey), type.path, PROFILE_ANALYTICS,
            generation, (previous, time) -> new Document("region", sourceShard(shard, filter).name()), List.of(payload), publication);
        return true;
    }

    static long profileRecordsUpdatedAt(String puuid, LeagueShard shard, Filter filter, int count) {
        Document manifest = collection(PROFILE_MANIFEST).find(Filters.eq("_id", profileId(puuid, filter.toSummonerKey())))
            .projection(Projections.include("records")).first();
        Document records = section(manifest, "records");
        return availableForShard(records, sourceShard(shard, filter)) && Integer.valueOf(count).equals(records.get("count"))
            ? Math.max(updatedAt(records), number(records, "checkedAt")) : 0;
    }

    public static void publishProfileRecords(String puuid, LeagueShard shard, Filter filter, AnalyticsRefresh.Run run,
            List<ProfileRecord> winners, List<ProfileRecord> changes, boolean full, List<String> counts) {
        requireProfileRun(run, "records");
        String filterKey = filter.toSummonerKey();
        Document root = profileDocument(puuid, filterKey);
        if (!run.id().equals(root.getString("_id")))
            throw new IllegalArgumentException("Profile record publication scope changed");

        Document records = new Document("generation", new ObjectId().toHexString())
            .append("region", sourceShard(shard, filter).name())
            .append("count", winners.size()).append("updatedAt", Math.max(System.currentTimeMillis(), run.updatedAt() + 1));
        Set<String> keep = full ? new HashSet<>() : null;
        if (keep != null) {
            for (ProfileRecord winner : winners)
                keep.add(winner.metric.name());
        }
        MongoDB.matchChanges().inTransaction(session -> {
            if (session == null) {
                synchronized (STANDALONE_RECORD_PUBLICATION) {
                    writeProfileRecords(null, root, run, puuid, filterKey, records, changes, keep);
                }
            } else {
                writeProfileRecords(session, root, run, puuid, filterKey, records, changes, keep);
                MongoDB.deleteAggregates(session, counts);
            }
            return null;
        });
    }

    private static void writeProfileRecords(ClientSession session, Document root, AnalyticsRefresh.Run run,
            String puuid, String filterKey, Document records, List<ProfileRecord> changes, Set<String> keep) {
        MongoCollection<Document> manifests = collection(PROFILE_MANIFEST);
        Bson identity = Filters.eq("_id", run.id());
        Bson expected = Filters.and(identity, Filters.eq("records.generation", run.generation()));
        if (run.previous() != null)
            expected = Filters.and(expected, Filters.eq("records.checkpoint", checkpoint(run.previous())));
        Bson initialize = new Document("$setOnInsert", root);
        UpdateOptions upsert = new UpdateOptions().upsert(true);
        Bson update = Updates.set("records", records);
        UpdateResult result;
        if (session == null) {
            requireAcknowledged(manifests.updateOne(identity, initialize, upsert));
            if (manifests.find(expected).projection(Projections.include("_id")).first() == null)
                throw new IllegalStateException("Profile records publication was superseded for " + run.id());
            MongoDB.writeProfileRecords(null, puuid, filterKey, changes, keep);
            result = manifests.updateOne(expected, update);
        } else {
            requireAcknowledged(manifests.updateOne(session, identity, initialize, upsert));
            result = manifests.updateOne(session, expected, update);
            if (result.wasAcknowledged() && result.getMatchedCount() == 1)
                MongoDB.writeProfileRecords(session, puuid, filterKey, changes, keep);
        }
        requireAcknowledged(result);
        if (result.getMatchedCount() != 1)
            throw new IllegalStateException("Profile records publication was superseded for " + run.id());
    }

    // ============================================================================

    private static MongoDB.StoredChampionBuilds readStandardBuilds(Filter filter, Document header, List<String> ids,
            Map<String, Document> documents, long updatedAt) {
        List<Build> builds = new ArrayList<>(ids.size());
        for (String id : ids) {
            Build build = JsonCodec.fromDocument(documents.get(id).get("data"), Build.class);
            if (build == null || build.filter() == null || !filter.toKey().equals(build.filter().toKey()))
                return null;
            builds.add(build);
        }
        try {
            return new MongoDB.StoredChampionBuilds(new ChampionBuildSnapshot(filter, builds,
                header.getString("defaultBuildId"), header.getString("bestAdjustedWinrateBuildId")), null, updatedAt);
        } catch (IllegalArgumentException | NullPointerException failure) {
            return null;
        }
    }

    private static MongoDB.StoredChampionBuilds readArenaBuild(Filter filter, List<String> ids,
            Map<String, Document> documents, long updatedAt) {
        if (ids.isEmpty())
            return null;

        ArenaBuildData arena = JsonCodec.fromDocument(documents.get(ids.getFirst()).get("data"), ArenaBuildData.class);
        if (arena == null)
            return null;

        List<ArenaBuildData.Core> cores = new ArrayList<>(ids.size() - 1);
        for (String id : ids.subList(1, ids.size())) {
            ArenaBuildData.Core core = JsonCodec.fromDocument(documents.get(id).get("data"), ArenaBuildData.Core.class);
            if (core == null)
                return null;
            cores.add(core);
        }
        return new MongoDB.StoredChampionBuilds(null, Build.fromArena(filter, arena.withCoreBuilds(cores)), updatedAt);
    }

    private static <T> T readProfilePayload(String id, Document current, Document payload, ProfileSection type, Class<T> target) {
        T result = decodeProfilePayload(payload, type, target);
        if (result == null) {
            invalidate(PROFILE_MANIFEST, id, type.path, current);
        }
        long checkedAt = number(current, "checkedAt");
        if (result instanceof ProfileStatistics statistics)
            statistics.lastUpdate = Math.max(statistics.lastUpdate, checkedAt);
        if (result instanceof ProfileActivity activity && activity.coverage() != null && checkedAt > activity.coverage().calculatedAt())
            return target.cast(activity.withCalculatedAt(checkedAt));
        if (result instanceof ProfileMatchups matchups && checkedAt > matchups.lastUpdate())
            return target.cast(matchups.withLastUpdate(checkedAt));
        return result;
    }

    private static <T> T decodeProfilePayload(Document payload, ProfileSection type, Class<T> target) {
        return payload != null && type.name().equals(payload.get("type"))
            ? JsonCodec.fromDocument(payload.get("data"), target) : null;
    }

    static Document championTierNodes(ChampionStatsDocument stats,
            Map<String, Map<Integer, ChampionTierList.Rating>> ratings) {
        Document champions = new Document();
        stats.champions.forEach((id, node) -> {
            Document lanes = new Document();
            node.lanes.forEach((name, data) -> {
                Document lane = new Document("picks", data.games).append("wins", data.wins);
                ChampionTierList.Rating rating = ratings.getOrDefault(name, Map.of()).get(id);
                if (rating != null)
                    lane.append("tier", rating.tier()).append("tierScore", rating.tierScore());
                lanes.put(name, lane);
            });
            champions.put(id.toString(), new Document("bans", node.bans).append("lanes", lanes));
        });
        return champions;
    }

    private static Document indexableLanes(Document champion) {
        Document legacy = section(champion, "roles");
        return legacy == null && champion != null && champion.get("lanes") instanceof Document lanes ? lanes : legacy;
    }

    private static void populateChampionIndexables(ChampionStatsDocument stats, Document champions,
            Document previous, long updatedAt) {
        if (previous == null && stats.previousPatch != null && !stats.previousPatch.isBlank()
                && !stats.previousPatch.equals(stats.scope.patch())) {
            Document previousManifest = championManifest(ChampionStatsScope.indexables(stats.previousPatch));
            previous = section(previousManifest, STATISTICS);
        }
        Document previousChampions = section(previous, "champions");
        for (Map.Entry<Integer, ChampionNode> entry : stats.champions.entrySet()) {
            if (entry.getKey() == 0)
                continue;
            ChampionNode node = entry.getValue();
            long totalGames = 0;
            for (LaneType role : LaneTypeUtils.playables()) {
                ChampionLeafStats leaf = node.lane(role.name());
                if (leaf != null)
                    totalGames += leaf.games;
            }
            if (totalGames == 0)
                continue;

            String id = entry.getKey().toString();
            Document previousRoles = indexableLanes(section(previousChampions, id));
            Document lanes = section(section(champions, id), "lanes");
            for (LaneType role : LaneTypeUtils.playables()) {
                String name = role.name();
                ChampionLeafStats leaf = node.lane(name);
                long games = leaf == null ? 0 : leaf.games;
                boolean indexable = games > 0 && (double) games / totalGames >= 0.10D;
                Document old = section(previousRoles, name);
                long lastUpdate = updatedAt;
                if (old != null && old.containsKey("indexable")) {
                    long oldTime = number(old, "lastUpdate");
                    if (oldTime > 0 && old.getBoolean("indexable", false) == indexable)
                        lastUpdate = oldTime;
                    else if (oldTime < Long.MAX_VALUE)
                        lastUpdate = Math.max(updatedAt, oldTime + 1);
                }
                Document laneData = section(lanes, name);
                if (laneData == null) {
                    laneData = new Document("picks", games).append("wins", 0L);
                    lanes.put(name, laneData);
                }
                laneData.append("indexable", indexable).append("lastUpdate", lastUpdate);
            }
        }
    }

    private static long publish(String manifestCollection, Document root, String path, String payloadCollection,
            String generation, BiFunction<Document, Long, Document> prepareHeader, List<Document> parts,
            AnalyticsRefresh.Publication publication) {
        MongoCollection<Document> manifests = collection(manifestCollection);
        String id = root.getString("_id");
        Bson identity = Filters.eq("_id", id);
        Document oldRoot = manifests.find(identity).projection(Projections.include(path)).first();
        Document previous = atPath(oldRoot, path);
        String previousGeneration = previous == null ? null : previous.getString("generation");
        Document previousCheckpoint = section(previous, "checkpoint");
        if (publication != null) {
            AnalyticsRefresh.Run run = publication.run();
            if (!manifestCollection.equals(run.manifest()) || !id.equals(run.id()) || !path.equals(run.path()))
                throw new IllegalArgumentException("Analytics refresh scope does not match publication");
            if (!Objects.equals(previousGeneration, run.generation()) || (run.previous() != null
                    && !run.previous().equals(position(previousCheckpoint))))
                throw new IllegalStateException("Analytics publication was superseded for " + id + " section=" + path);
        }

        long updatedAt = previous == null ? System.currentTimeMillis()
            : Math.max(System.currentTimeMillis(), Math.max(number(previous, "updatedAt"), number(previous, "checkedAt")) + 1);
        Document next = prepareHeader.apply(previous, updatedAt).append("generation", generation)
            .append("updatedAt", updatedAt).append("partCount", parts.size());
        List<Document> documents = parts;
        if (publication != null && publication.run().through() != null) {
            AnalyticsRefresh.Position through = publication.run().through();
            MongoDB.matchChanges().checkSource(through);
            List<Document> state = publication.state();
            next.append("statePartCount", state.size()).append("checkpoint", checkpoint(through));
            documents = new ArrayList<>(parts);
            for (int index = 0; index < state.size(); index++)
                documents.add(part(generation, "state:" + index).append("state", state.get(index)));
        }
        List<String> ids = documents.stream().map(part -> part.getString("_id")).toList();
        if (previousGeneration != null) {
            Document reference = new Document("generation", previousGeneration)
                .append("partCount", number(previous, "partCount"))
                .append("statePartCount", number(previous, "statePartCount"));
            if (previous.get("champions") instanceof Document champions)
                reference.append("championIds", new ArrayList<>(champions.keySet()));
            if (previous.get("days") instanceof Document days)
                reference.append("days", days);
            next.append("previous", reference);
        }
        requireBsonSize(next);
        for (Document part : documents) {
            requireBsonSize(part);
        }

        MongoCollection<Document> payloads = collection(payloadCollection);
        try {
            if (!documents.isEmpty() && !payloads.insertMany(documents).wasAcknowledged()) {
                throw new IllegalStateException("Analytics payload insert was not acknowledged");
            }
        } catch (RuntimeException failure) {
            retire(payloads, ids);
            throw failure;
        }

        // If publication throws after committing, its payloads must remain available.
        if (oldRoot == null)
            requireAcknowledged(manifests.updateOne(identity, new Document("$setOnInsert", root), new UpdateOptions().upsert(true)));
        Bson expected = Filters.eq(path + ".generation", previousGeneration);
        if (publication != null)
            expected = Filters.and(expected, Filters.eq(path + ".checkpoint", previousCheckpoint));
        UpdateResult result = manifests.updateOne(Filters.and(identity, expected), Updates.set(path, next));
        requireAcknowledged(result);
        if (result.getMatchedCount() != 1) {
            retire(payloads, ids);
            throw new IllegalStateException("Analytics publication was superseded for " + id + " section=" + path);
        }

        // The immediately previous generation remains available to concurrent readers.
        Document retired = section(previous, "previous");
        if (retired != null) {
            List<String> retiredIds = new ArrayList<>(partIds(retired));
            retiredIds.addAll(statePartIds(retired.getString("generation"), Math.toIntExact(number(retired, "statePartCount"))));
            if (retired.containsKey("days"))
                retiredIds.removeAll(new HashSet<>(partIds(previous)));
            retire(payloads, retiredIds);
        }
        return updatedAt;
    }

    private static void invalidate(String manifestCollection, String id, String path, Document section) {
        collection(manifestCollection).updateOne(Filters.and(Filters.eq("_id", id),
            Filters.eq(path + ".generation", section.getString("generation"))), Updates.set(path + ".invalid", true));
    }

    private static void retire(MongoCollection<Document> payloads, List<String> ids) {
        if (ids.isEmpty())
            return;
        try {
            payloads.deleteMany(Filters.in("_id", ids));
        } catch (RuntimeException failure) {
            LOG.warn("Could not retire {} analytics documents in {}", ids.size(), payloads.getNamespace(), failure);
        }
    }

    private static Map<String, Document> readParts(String collectionName, Collection<String> ids) {
        return readParts(collectionName, ids, null);
    }

    private static Map<String, Document> readParts(String collectionName, Collection<String> ids, Bson projection) {
        if (ids.isEmpty())
            return Map.of();
        Map<String, Document> result = new HashMap<>();
        for (Document document : collection(collectionName).find(Filters.in("_id", ids)).projection(projection)) {
            result.put(document.getString("_id"), document);
        }
        return result;
    }

    private static Document part(String generation, String key) {
        return new Document("_id", generation + ":" + key).append("generation", generation);
    }

    private static Document scopeDocument(ChampionStatsScope scope) {
        return new Document("_id", scope.toKey()).append("scope", JsonCodec.toDocument(scope));
    }

    private static Document profileDocument(String puuid, String filterKey) {
        return new Document("_id", profileId(puuid, filterKey)).append("puuid", puuid).append("filterKey", filterKey);
    }

    static String profileId(String puuid, String filterKey) {
        return puuid + ":" + filterKey;
    }

    static String buildPath(Filter filter) {
        return "builds." + filter.toKey();
    }

    private static Document buildSection(Document manifest, Filter filter) {
        return section(section(manifest, "builds"), filter.toKey());
    }

    private static Document atPath(Document root, String path) {
        int separator = path.indexOf('.');
        return separator < 0 ? section(root, path)
            : section(section(root, path.substring(0, separator)), path.substring(separator + 1));
    }

    private static Document section(Document manifest, String field) {
        return manifest == null ? null : manifest.get(field, Document.class);
    }

    private static List<String> partIds(Document reference) {
        if (reference == null)
            return List.of();
        String generation = reference.getString("generation");
        if (reference.get("days") instanceof Document days) {
            List<String> ids = new ArrayList<>();
            for (String key : days.keySet()) {
                Document day = section(days, key);
                ids.addAll(championDayPartIds(Long.parseLong(key), day.getString("generation"),
                    Math.toIntExact(number(day, "partCount"))));
            }
            return ids;
        }
        if (reference.containsKey("championIds"))
            return reference.getList("championIds", String.class).stream().map(id -> generation + ":" + id).toList();

        int count = Math.toIntExact(number(reference, "partCount"));
        List<String> ids = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            ids.add(generation + ":" + index);
        }
        return ids;
    }

    private static List<String> statePartIds(String generation, int count) {
        List<String> ids = new ArrayList<>(count);
        for (int index = 0; index < count; index++)
            ids.add(generation + ":state:" + index);
        return ids;
    }

    private static List<String> championDayPartIds(long day, String generation, int count) {
        List<String> ids = new ArrayList<>(count);
        for (int index = 0; index < count; index++)
            ids.add(generation + ":day:" + day + ":" + index);
        return ids;
    }

    private static Document checkpoint(AnalyticsRefresh.Position position) {
        return new Document("source", position.source()).append("sequence", position.sequence());
    }

    private static AnalyticsRefresh.Position position(Document checkpoint) {
        return checkpoint != null && checkpoint.get("source") instanceof ObjectId source
                && checkpoint.get("sequence") instanceof Number sequence && sequence.longValue() >= 0
            ? new AnalyticsRefresh.Position(source, sequence.longValue()) : null;
    }

    private static LeagueShard sourceShard(LeagueShard shard, Filter filter) {
        return filter.region() == null ? shard : filter.region();
    }

    private static boolean availableForShard(Document section, LeagueShard shard) {
        return updatedAt(section) > 0 && (shard == null || Objects.equals(shard.name(), section.getString("region")));
    }

    private static long updatedAt(Document section) {
        if (section == null || section.getString("generation") == null || Boolean.TRUE.equals(section.get("invalid")))
            return 0;
        return number(section, "updatedAt");
    }

    private static long number(Document document, String field) {
        return document.get(field) instanceof Number number ? number.longValue() : 0;
    }

    private static MongoCollection<Document> collection(String name) {
        return MongoDB.database().getCollection(name);
    }

    private static void requireAcknowledged(UpdateResult result) {
        if (!result.wasAcknowledged()) {
            throw new IllegalStateException("Analytics manifest write was not acknowledged");
        }
    }

    private static void requireBsonSize(Document document) {
        try (BasicOutputBuffer output = new BasicOutputBuffer(); BsonBinaryWriter writer = new BsonBinaryWriter(output)) {
            MongoClientSettings.getDefaultCodecRegistry().get(Document.class).encode(writer, document,
                EncoderContext.builder().build());
            if (output.getSize() > MAX_BSON_BYTES) {
                throw new IllegalArgumentException("Analytics document exceeds safe BSON size: " + output.getSize());
            }
        }
    }
}
