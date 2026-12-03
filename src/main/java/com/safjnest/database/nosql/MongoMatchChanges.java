package com.safjnest.database.nosql;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;

import com.mongodb.MongoWriteException;
import com.mongodb.ClientSessionOptions;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import com.safjnest.lol.utils.PatchUtils;

final class MongoMatchChanges {

    static final String COLLECTION = "analytics_match_changes";
    private static final long CLOCK_ID = 0L;
    private static final int MAX_PAGE_SIZE = 1_000;
    private static final TransactionOptions TRANSACTION = TransactionOptions.builder()
        .readPreference(ReadPreference.primary()).readConcern(ReadConcern.SNAPSHOT)
        .writeConcern(WriteConcern.MAJORITY).build();

    private final MongoClient client;
    private final MongoCollection<Document> matches;
    private final MongoCollection<Document> changes;
    private final boolean supported;

    MongoMatchChanges(MongoClient client, MongoDatabase database) {
        this.client = client;
        matches = database.getCollection("match");
        changes = database.getCollection(COLLECTION).withReadPreference(ReadPreference.primary())
            .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY);
        Document hello = database.runCommand(new Document("hello", 1), ReadPreference.primary());
        supported = hello.containsKey("setName") || "isdbgrid".equals(hello.getString("msg"));
        if (supported)
            initializeClock();
    }

    AnalyticsRefresh.Position position() {
        return position(null);
    }

    ClientSession openSnapshot() {
        return supported ? client.startSession(ClientSessionOptions.builder().snapshot(true).build()) : null;
    }

    AnalyticsRefresh.Position position(ClientSession snapshot) {
        if (!supported)
            return null;
        Bson identity = Filters.eq("_id", CLOCK_ID);
        Document clock = snapshot == null ? changes.find(identity).first()
            : changes.withReadConcern(ReadConcern.SNAPSHOT).find(snapshot, identity).first();
        if (clock == null)
            throw new IllegalStateException("Missing analytics match clock");
        return new AnalyticsRefresh.Position(clock.getObjectId("source"), clock.getLong("sequence"));
    }

    List<AnalyticsRefresh.MatchChange> page(String field, String scope, AnalyticsRefresh.Window window, int limit) {
        checkSource(window.through());
        List<AnalyticsRefresh.MatchChange> result = new ArrayList<>();
        for (Document entry : changes.find(windowFilter(field, scope, window))
                .projection(Projections.include("matchId"))
                .sort(Sorts.ascending("_id")).limit(Math.clamp(limit, 1, MAX_PAGE_SIZE))) {
            result.add(new AnalyticsRefresh.MatchChange(entry.getLong("_id"), entry.getString("matchId")));
        }
        return result;
    }

    boolean hasCorrection(String field, String scope, AnalyticsRefresh.Window window) {
        checkSource(window.through());
        return changes.find(Filters.and(windowFilter(field, scope, window), Filters.eq("correction", true)))
            .projection(Projections.include("_id")).first() != null;
    }

    <T> T write(Collection<String> ids, Function<ClientSession, T> mutation, Predicate<T> changed) {
        return inTransaction(session -> {
            if (session == null)
                return mutation.apply(null);
            Map<String, Document> before = routing(session, ids);
            T result = mutation.apply(session);
            if (changed.test(result)) {
                Map<String, Document> after = routing(session, ids);
                append(session, before, after);
            }
            return result;
        });
    }

    <T> T inTransaction(Function<ClientSession, T> action) {
        if (!supported)
            return action.apply(null);
        try (ClientSession session = client.startSession()) {
            return session.withTransaction(() -> action.apply(session), TRANSACTION);
        }
    }

    private void initializeClock() {
        try {
            if (!changes.updateOne(Filters.eq("_id", CLOCK_ID), Updates.combine(
                    Updates.setOnInsert("source", new ObjectId()), Updates.setOnInsert("sequence", 0L)),
                    new UpdateOptions().upsert(true)).wasAcknowledged())
                throw new IllegalStateException("Analytics match clock initialization was not acknowledged");
        } catch (MongoWriteException failure) {
            if (failure.getError().getCode() != 11000)
                throw failure;
        }
    }

    void checkSource(AnalyticsRefresh.Position expected) {
        AnalyticsRefresh.Position current = position();
        if (current == null || !current.source().equals(expected.source()) || current.sequence() < expected.sequence())
            throw new IllegalStateException("Analytics match source changed");
    }

    private static Bson windowFilter(String field, String scope, AnalyticsRefresh.Window window) {
        return Filters.and(Filters.eq(field, scope), Filters.gt("_id", window.after()),
            Filters.lte("_id", window.through().sequence()));
    }

    private Map<String, Document> routing(ClientSession session, Collection<String> ids) {
        Map<String, Document> result = new HashMap<>();
        for (Document match : matches.find(session, Filters.in("_id", ids))
                .projection(Projections.include("patchMajor", "patch", "queue", "participants.puuid"))) {
            result.put(match.getString("_id"), match);
        }
        return result;
    }

    private void append(ClientSession session, Map<String, Document> before, Map<String, Document> after) {
        Set<String> ids = new HashSet<>(before.keySet());
        ids.addAll(after.keySet());
        if (ids.isEmpty())
            return;

        List<Document> entries = new ArrayList<>(ids.size());
        for (String id : ids) {
            Document oldMatch = before.get(id);
            Set<String> players = new HashSet<>();
            Set<String> championScopes = new HashSet<>();
            addRouting(oldMatch, players, championScopes);
            addRouting(after.get(id), players, championScopes);
            entries.add(new Document("matchId", id).append("correction", oldMatch != null)
                .append("players", new ArrayList<>(players)).append("championScopes", new ArrayList<>(championScopes)));
        }

        // The sequence and its entries become visible in the same commit.
        Document clock = changes.findOneAndUpdate(session, Filters.eq("_id", CLOCK_ID),
            Updates.inc("sequence", (long) entries.size()), new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
        if (clock == null)
            throw new IllegalStateException("Missing analytics match clock");
        long sequence = clock.getLong("sequence") - entries.size();
        for (Document entry : entries)
            entry.put("_id", ++sequence);
        if (!changes.insertMany(session, entries).wasAcknowledged())
            throw new IllegalStateException("Analytics match changes were not acknowledged");
    }

    private static void addRouting(Document match, Set<String> players, Set<String> championScopes) {
        if (match == null)
            return;
        String patch = match.getString("patchMajor");
        if (patch == null)
            patch = PatchUtils.patchMajor(match.getString("patch"));
        String queue = match.getString("queue");
        if (patch != null && queue != null)
            championScopes.add(patch + ":" + queue);
        if (match.get("participants") instanceof List<?> participants) {
            for (Object value : participants) {
                if (value instanceof Document player && player.get("puuid") instanceof String puuid && !puuid.isBlank())
                    players.add(puuid);
            }
        }
    }
}
