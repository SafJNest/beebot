package com.safjnest.database.nosql;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

import org.bson.Document;
import org.bson.types.ObjectId;

import com.mongodb.client.ClientSession;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.model.match.Match;
import com.safjnest.lol.queue.job.Job;
import com.safjnest.lol.utils.MatchMemoryUtils;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;

public final class AnalyticsRefresh {

    public enum ProfileSection {
        STATISTICS("statistics"), ACTIVITY("activity"), MATCHUPS("matchups"), RECORDS("records");

        final String path;

        ProfileSection(String path) {
            this.path = path;
        }
    }

    public record Position(ObjectId source, long sequence) {
        public Position {
            Objects.requireNonNull(source);
            if (sequence < 0)
                throw new IllegalArgumentException("Negative analytics source sequence");
        }
    }

    public record Window(long after, Position through) {
        public Window {
            Objects.requireNonNull(through);
            if (after < 0 || after > through.sequence())
                throw new IllegalArgumentException("Invalid analytics match window");
        }
    }

    public record MatchChange(long sequence, String matchId) {}

    public record Run(String manifest, String id, String path, String generation, Position previous, Position through,
            int stateParts, String sourceField, String sourceKey, String matrixGeneration, long updatedAt, int recordCount,
            int partCount) {
        public boolean resumable() {
            return previous != null && through != null && previous.source().equals(through.source())
                && previous.sequence() <= through.sequence();
        }

        /** A null window selects the full read for this scope. */
        public Window delta(boolean hasState, boolean forceFull) {
            if (!hasState || forceFull || !resumable())
                return null;
            Window window = new Window(previous.sequence(), through);
            return window.after() < through.sequence() && MongoDB.matchChanges().hasCorrection(sourceField, sourceKey, window)
                ? null : window;
        }

        public Run withoutCheckpoint() {
            return new Run(manifest, id, path, generation, previous, null, stateParts,
                sourceField, sourceKey, matrixGeneration, updatedAt, recordCount, partCount);
        }

        public List<MatchChange> changes(Window window, int limit) {
            if (!Objects.equals(through, window.through()))
                throw new IllegalArgumentException("Analytics match window does not belong to this refresh");
            return MongoDB.matchChanges().page(sourceField, sourceKey, window, limit);
        }
    }

    public record Publication(Run run, List<Document> state, String matrixGeneration) {
        public Publication(Run run, List<Document> state) {
            this(run, state, null);
        }

        public Publication {
            Objects.requireNonNull(run);
            state = List.copyOf(state);
        }
    }

    public static final class Source implements AutoCloseable {

        private final ClientSession snapshot;
        private final Position through;

        private Source(MongoMatchChanges changes, boolean useJournal) {
            snapshot = changes.openSnapshot();
            try {
                through = useJournal ? changes.position(snapshot) : null;
            } catch (RuntimeException | Error failure) {
                close();
                throw failure;
            }
        }

        public Position position() {
            return through;
        }

        public List<Filter> discoverChampionBuilds(Filter scope, List<String> matchIds) {
            return MongoDB.findChampionBuildRefreshFilters(snapshot, scope, matchIds);
        }

        public long countProfileThrough(String puuid, LeagueShard shard, Filter filter, long lastStart) {
            return MongoDB.countProfileMatchesThrough(snapshot, puuid, shard, filter, lastStart);
        }

        public void readProfile(String puuid, LeagueShard shard, Filter filter, long fromStart, boolean withEvents,
                Consumer<Match> consumer) {
            if (withEvents) {
                MongoDB.forEachProfileStatisticsMatchWithEvents(snapshot, puuid, shard, filter, fromStart, 0, consumer);
                return;
            }
            MongoDB.forEachProfileStatisticsMatchWhile(snapshot, puuid, shard, filter, fromStart, 0, false, match -> {
                try {
                    consumer.accept(match);
                    return true;
                } finally {
                    MatchMemoryUtils.release(match);
                }
            });
        }

        /** A null match ID list reads the full scope. An empty list reads nothing. */
        public void readChampions(Filter source, List<Filter> buildFilters, Job<?> job, List<String> matchIds,
                Consumer<MongoDB.ChampionRawMatch> builds, Consumer<MongoDB.ChampionRawMatch> stats) {
            MongoDB.forEachChampionRawMatchEventBatch(snapshot, source, buildFilters, job, matchIds, List.of(), builds, stats);
        }

        public Map<Long, Long> countChampionDays(Filter filter) {
            return MongoDB.countChampionDays(snapshot, filter);
        }

        public void readChampionDays(Filter filter, List<Long> days, Job<?> job, Consumer<MongoDB.ChampionRawMatch> consumer) {
            if (!days.isEmpty())
                MongoDB.forEachChampionRawMatchEventBatch(snapshot, filter, List.of(), job, null, days, null, consumer);
        }

        @Override
        public void close() {
            if (snapshot != null)
                snapshot.close();
        }
    }

    private AnalyticsRefresh() {}

    public static Source open() {
        return new Source(MongoDB.matchChanges(), true);
    }

    public static Source openProfile() {
        return new Source(MongoDB.matchChanges(), false);
    }
}
