package com.safjnest.database.nosql;

import java.util.ArrayList;
import java.util.Collection;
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
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import com.mongodb.client.result.UpdateResult;
import com.safjnest.lol.model.ArenaBuildData;
import com.safjnest.lol.model.Build;
import com.safjnest.lol.model.ChampionBuildSnapshot;
import com.safjnest.lol.model.ChampionIndexable;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.model.statistics.ChampionStatsDocument;
import com.safjnest.lol.model.statistics.ProfileStatistics;
import com.safjnest.lol.model.statistics.shared.ChampionLeafStats;
import com.safjnest.lol.model.statistics.shared.ChampionNode;
import com.safjnest.lol.model.statistics.shared.ChampionStatsScope;
import com.safjnest.lol.utils.LaneTypeUtils;
import com.safjnest.utils.JsonCodec;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;

final class MongoAnalytics {

    static final String CHAMPION_MANIFEST = "champion_manifest";
    static final String CHAMPION_STATS = "champion_stats";
    static final String CHAMPION_BUILDS = "champion_builds";
    static final String PROFILE_MANIFEST = "profile_manifest";
    static final String PROFILE_ANALYTICS = "profile_analytics";

    private static final String STATISTICS = "statistics";
    private static final int BATCH_SIZE = 500;
    private static final int MAX_BSON_BYTES = 16 * 1024 * 1024 - 256 * 1024;
    private static final Logger LOG = LoggerFactory.getLogger(MongoAnalytics.class);

    enum ProfileType {
        STATISTICS("statistics"), ACTIVITY("activity"), MATCHUPS("matchups");

        final String field;

        ProfileType(String field) {
            this.field = field;
        }
    }

    private MongoAnalytics() {}

    static Document championManifest(ChampionStatsScope scope) {
        return collection(CHAMPION_MANIFEST).find(Filters.eq("_id", scope.toKey()))
            .projection(Projections.include(STATISTICS)).first();
    }

    static Document championManifest(ChampionStatsScope scope, Filter filter) {
        return collection(CHAMPION_MANIFEST).find(Filters.eq("_id", scope.toKey()))
            .projection(Projections.include(STATISTICS, buildPath(filter))).first();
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
            Document roles = section(section(champions, id), "roles");
            if (roles == null)
                continue;
            int champion = Integer.parseInt(id);
            for (LaneType role : LaneTypeUtils.playables()) {
                Document entry = section(roles, role.name());
                if (entry == null)
                    continue;
                result.add(new ChampionIndexable(champion, role, (int) number(entry, "games"),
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
        return updatedAt(buildSection(manifest, filter));
    }

    static long findChampionBuildLastUpdate(Filter filter) {
        String path = buildPath(filter);
        Document manifest = collection(CHAMPION_MANIFEST).find(Filters.eq("_id", ChampionStatsScope.from(filter).toKey()))
            .projection(Projections.include(path + ".generation", path + ".updatedAt", path + ".invalid")).first();
        return buildUpdatedAt(filter, manifest);
    }

    static Set<String> findFreshChampionStatsKeys(Collection<String> keys, long cutoff) {
        Set<String> result = new HashSet<>();
        for (Document manifest : collection(CHAMPION_MANIFEST).find(Filters.and(Filters.in("_id", keys),
                Filters.gt(STATISTICS + ".updatedAt", cutoff),
                Filters.exists(STATISTICS + ".generation"),
                Filters.ne(STATISTICS + ".invalid", true)))
                .projection(Projections.include("_id"))) {
            result.add(manifest.getString("_id"));
        }
        return result;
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
        Document stats = section(manifest, STATISTICS);
        if (updatedAt(stats) == 0)
            return null;

        Document available = stats.get("champions", Document.class);
        if (available == null) {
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

        Map<String, Document> documents = readParts(CHAMPION_STATS, parts.values());
        if (documents.size() != parts.size()) {
            invalidate(CHAMPION_MANIFEST, scope.toKey(), STATISTICS, stats);
            return null;
        }

        ChampionStatsDocument result = new ChampionStatsDocument(scope, number(stats, "games"),
            number(stats, "banGames"), stats.getString("previousPatch"));
        result.updatedAt = updatedAt(stats);
        for (Map.Entry<Integer, String> part : parts.entrySet()) {
            Document entry = documents.get(part.getValue());
            Document info = available.get(part.getKey().toString(), Document.class);
            ChampionNode node = JsonCodec.fromDocument(new Document("bans", number(info, "bans"))
                .append("lanes", entry.get("lanes")), ChampionNode.class);
            if (node == null || entry.get("lanes") == null) {
                invalidate(CHAMPION_MANIFEST, scope.toKey(), STATISTICS, stats);
                return null;
            }
            result.champions.put(part.getKey(), node);
        }
        return result;
    }

    static boolean saveChampionStats(ChampionStatsDocument stats) {
        if (stats == null || stats.scope == null)
            return false;

        String key = stats.scope.toKey();
        String generation = new ObjectId().toHexString();
        List<Document> parts = new ArrayList<>(stats.champions.size());
        Document champions = new Document();
        for (Map.Entry<Integer, ChampionNode> entry : stats.champions.entrySet()) {
            int champion = entry.getKey();
            ChampionNode node = entry.getValue();
            String id = Integer.toString(champion);
            champions.put(id, new Document("bans", node.bans).append("lanes", new ArrayList<>(node.lanes.keySet())));
            parts.add(part(generation, id).append("filterKey", key).append("championId", champion)
                .append("lanes", JsonCodec.toDocument(node.lanes)));
        }

        Document header = new Document("games", stats.games).append("banGames", stats.banGames)
            .append("previousPatch", stats.previousPatch).append("champions", champions);
        long updatedAt = publish(CHAMPION_MANIFEST, scopeDocument(stats.scope), STATISTICS, CHAMPION_STATS,
            generation, (previous, time) -> {
                if (stats.scope.includesIndexables())
                    populateChampionIndexables(stats, champions, previous, time);
                return header;
            }, parts);
        stats._id = key;
        stats.updatedAt = updatedAt;
        stats.ready = true;
        return true;
    }

    static MongoDB.StoredChampionBuilds readChampionBuilds(Filter filter, Document manifest) {
        Document build = buildSection(manifest, filter);
        long updatedAt = updatedAt(build);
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

    static boolean saveChampionBuild(ChampionBuildSnapshot snapshot) {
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
            CHAMPION_BUILDS, generation, header, parts);
        return true;
    }

    static boolean saveChampionArena(Filter filter, ArenaBuildData arena) {
        String generation = new ObjectId().toHexString();
        List<Document> parts = new ArrayList<>(arena.coreBuilds().size() + 1);
        parts.add(part(generation, "0").append("data", JsonCodec.toDocument(arena.withCoreBuilds(List.of()))));
        for (ArenaBuildData.Core core : arena.coreBuilds()) {
            parts.add(part(generation, Integer.toString(parts.size())).append("data", JsonCodec.toDocument(core)));
        }
        publish(CHAMPION_MANIFEST, scopeDocument(ChampionStatsScope.from(filter)), buildPath(filter),
            CHAMPION_BUILDS, generation, new Document("filterKey", filter.toKey()), parts);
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

    static <T> T readProfile(String puuid, LeagueShard shard, Filter filter, ProfileType type, Class<T> target) {
        if (puuid == null || puuid.isBlank() || filter == null)
            return null;
        String id = profileId(puuid, filter.toSummonerKey());
        Document manifest = collection(PROFILE_MANIFEST).find(Filters.eq("_id", id))
            .projection(Projections.include(type.field)).first();
        Document section = section(manifest, type.field);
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
                    ProfileType.STATISTICS, ProfileStatistics.class);
                if (value != null) {
                    result.put(manifest.getString("puuid"), value);
                }
            }
        }
        return result;
    }

    static boolean saveProfile(String puuid, LeagueShard shard, Filter filter, ProfileType type, Object value) {
        if (puuid == null || puuid.isBlank() || shard == null || filter == null || value == null)
            return false;

        Document data = JsonCodec.toDocument(value);
        data.remove("metadata");
        String filterKey = filter.toSummonerKey();
        String generation = new ObjectId().toHexString();
        Document payload = part(generation, "0").append("puuid", puuid).append("filterKey", filterKey)
            .append("type", type.name()).append("data", data);
        publish(PROFILE_MANIFEST, profileDocument(puuid, filterKey), type.field, PROFILE_ANALYTICS,
            generation, new Document("region", sourceShard(shard, filter).name()), List.of(payload));
        return true;
    }

    static long profileEmptyRecordsUpdatedAt(String puuid, LeagueShard shard, Filter filter) {
        Document manifest = collection(PROFILE_MANIFEST).find(Filters.eq("_id", profileId(puuid, filter.toSummonerKey())))
            .projection(Projections.include("records")).first();
        Document records = section(manifest, "records");
        return availableForShard(records, sourceShard(shard, filter)) && Integer.valueOf(0).equals(records.get("count"))
            ? updatedAt(records) : 0;
    }

    static void publishProfileRecords(String puuid, LeagueShard shard, Filter filter, int count) {
        Document root = profileDocument(puuid, filter.toSummonerKey());
        Document records = new Document("generation", new ObjectId().toHexString())
            .append("region", sourceShard(shard, filter).name())
            .append("count", count).append("updatedAt", System.currentTimeMillis());
        UpdateResult result = collection(PROFILE_MANIFEST).updateOne(Filters.eq("_id", root.get("_id")),
            Updates.combine(Updates.setOnInsert("puuid", puuid), Updates.setOnInsert("filterKey", root.get("filterKey")),
                Updates.set("records", records)), new UpdateOptions().upsert(true));
        requireAcknowledged(result);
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

    private static <T> T readProfilePayload(String id, Document current, Document payload, ProfileType type, Class<T> target) {
        T result = payload != null && type.name().equals(payload.get("type"))
            ? JsonCodec.fromDocument(payload.get("data"), target)
            : null;
        if (result == null) {
            invalidate(PROFILE_MANIFEST, id, type.field, current);
        }
        return result;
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
            Document previousRoles = section(section(previousChampions, id), "roles");
            Document roles = new Document();
            for (LaneType role : LaneTypeUtils.playables()) {
                String name = role.name();
                ChampionLeafStats leaf = node.lane(name);
                long games = leaf == null ? 0 : leaf.games;
                boolean indexable = games > 0 && (double) games / totalGames >= 0.10D;
                Document old = section(previousRoles, name);
                long lastUpdate = updatedAt;
                if (old != null) {
                    long oldTime = number(old, "lastUpdate");
                    if (oldTime > 0 && old.getBoolean("indexable", false) == indexable)
                        lastUpdate = oldTime;
                    else if (oldTime < Long.MAX_VALUE)
                        lastUpdate = Math.max(updatedAt, oldTime + 1);
                }
                roles.put(name, new Document("games", games).append("indexable", indexable)
                    .append("lastUpdate", lastUpdate));
            }
            champions.get(id, Document.class).put("roles", roles);
        }
    }

    private static long publish(String manifestCollection, Document root, String path, String payloadCollection,
            String generation, Document header, List<Document> parts) {
        return publish(manifestCollection, root, path, payloadCollection, generation, (previous, time) -> header, parts);
    }

    private static long publish(String manifestCollection, Document root, String path, String payloadCollection,
            String generation, BiFunction<Document, Long, Document> prepareHeader, List<Document> parts) {
        MongoCollection<Document> manifests = collection(manifestCollection);
        String id = root.getString("_id");
        Bson identity = Filters.eq("_id", id);
        Document oldRoot = manifests.find(identity).projection(Projections.include(path)).first();
        Document previous = atPath(oldRoot, path);
        String previousGeneration = previous == null ? null : previous.getString("generation");

        List<String> ids = parts.stream().map(part -> part.getString("_id")).toList();
        long updatedAt = previous == null ? System.currentTimeMillis()
            : Math.max(System.currentTimeMillis(), number(previous, "updatedAt") + 1);
        Document next = prepareHeader.apply(previous, updatedAt).append("generation", generation)
            .append("updatedAt", updatedAt).append("partCount", ids.size());
        if (previousGeneration != null) {
            Document reference = new Document("generation", previousGeneration)
                .append("partCount", number(previous, "partCount"));
            if (previous.get("champions") instanceof Document champions)
                reference.append("championIds", new ArrayList<>(champions.keySet()));
            next.append("previous", reference);
        }
        requireBsonSize(next);
        for (Document part : parts) {
            requireBsonSize(part);
        }

        MongoCollection<Document> payloads = collection(payloadCollection);
        try {
            if (!parts.isEmpty() && !payloads.insertMany(parts).wasAcknowledged()) {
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
        UpdateResult result = manifests.updateOne(Filters.and(identity, expected), Updates.set(path, next));
        requireAcknowledged(result);
        if (result.getMatchedCount() != 1) {
            retire(payloads, ids);
            throw new IllegalStateException("Analytics publication was superseded for " + id + " section=" + path);
        }

        // The immediately previous generation remains available to concurrent readers.
        retire(payloads, partIds(section(previous, "previous")));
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
        if (ids.isEmpty())
            return Map.of();
        Map<String, Document> result = new HashMap<>();
        for (Document document : collection(collectionName).find(Filters.in("_id", ids))) {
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

    private static String profileId(String puuid, String filterKey) {
        return puuid + ":" + filterKey;
    }

    private static String buildPath(Filter filter) {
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
        if (reference.containsKey("championIds"))
            return reference.getList("championIds", String.class).stream().map(id -> generation + ":" + id).toList();

        int count = Math.toIntExact(number(reference, "partCount"));
        List<String> ids = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            ids.add(generation + ":" + index);
        }
        return ids;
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
