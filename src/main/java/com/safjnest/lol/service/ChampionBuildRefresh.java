package com.safjnest.lol.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.safjnest.database.nosql.AnalyticsRefresh;
import com.safjnest.database.nosql.MongoAnalytics;
import com.safjnest.database.nosql.MongoDB.ChampionRawMatch;
import com.safjnest.lol.arena.ArenaItemCatalog;
import com.safjnest.lol.arena.ParsedArenaGame;
import com.safjnest.lol.champion.ChampionBuildData;
import com.safjnest.lol.champion.ChampionBuildProvider;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.queue.job.Job;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;

final class ChampionBuildRefresh implements AutoCloseable {

    static final int FILTER_BATCH_SIZE = 12;
    static final int DELTA_PAGE_SIZE = 500;
    private static final long FULL = -1;
    private static final Logger LOG = LoggerFactory.getLogger(ChampionBuildRefresh.class);

    private static final class BuildWork {
        private final Filter filter;
        private final AnalyticsRefresh.Run run;
        private final AnalyticsRefresh.Window window;
        private final ChampionBuildEngine standard;
        private final ArenaChampionAnalyzer.Accumulator arena;
        private boolean changed;
        private RuntimeException failure;

        private BuildWork(Filter filter, AnalyticsRefresh.Run run, AnalyticsRefresh.Window window,
                List<Document> state, ArenaItemCatalog catalog) {
            this.filter = filter;
            this.run = run;
            if (catalog == null) {
                ChampionBuildEngine restored = ChampionBuildEngine.restore(filter, state);
                standard = restored == null ? new ChampionBuildEngine(filter) : restored;
                arena = null;
                this.window = restored == null ? null : window;
            } else {
                ArenaChampionAnalyzer.Accumulator restored =
                    ArenaChampionAnalyzer.restore(filter.champion(), filter.patch(), catalog, state);
                arena = restored == null ? ArenaChampionAnalyzer.accumulator(filter.champion(), filter.patch(), catalog) : restored;
                standard = null;
                this.window = restored == null ? null : window;
            }
        }

        private boolean accepts(long sequence) {
            return failure == null && (window == null ? sequence == FULL : sequence > window.after());
        }

        private boolean shouldPublish() {
            return window == null || changed;
        }

        private boolean publish(BuildNaming naming, boolean keepState) {
            AnalyticsRefresh.Run publicationRun = keepState ? run : run.withoutCheckpoint();
            List<Document> state = publicationRun.through() == null ? List.of()
                : standard == null ? arena.state() : standard.state();
            AnalyticsRefresh.Publication publication = new AnalyticsRefresh.Publication(publicationRun, state);
            return standard == null
                ? MongoAnalytics.saveChampionArena(filter, BuildNaming.labelArena(arena.finish(), arena.catalog()), publication)
                : MongoAnalytics.saveChampionBuild(naming.label(standard.finish()), publication);
        }

        private void clear() {
            if (standard != null)
                standard.clear();
            else
                arena.clear();
        }
    }

    private final AnalyticsRefresh.Source input;
    private final Filter source;
    private final ChampionBuildProvider provider;
    private final boolean keepState;
    private final List<BuildWork> works = new ArrayList<>();
    private final Map<Integer, List<BuildWork>> byChampion = new HashMap<>();

    ChampionBuildRefresh(AnalyticsRefresh.Source input, Filter source, List<Filter> filters, boolean forceFull, ArenaItemCatalog catalog) {
        this.input = input;
        this.source = source;
        provider = new ChampionBuildProvider(source);
        // A caller-supplied Arena catalog may classify items differently from the scheduled catalog.
        keepState = catalog == null;
        if (filters.isEmpty())
            return;

        if (source.queue() == GameQueueType.CHERRY && catalog == null)
            catalog = ArenaItemCatalog.fromItems(StaticDataService.getItems(source.patch()));

        Map<String, AnalyticsRefresh.Run> runs = MongoAnalytics.beginChampionBuilds(filters, input.position());
        Map<AnalyticsRefresh.Position, AnalyticsRefresh.Window> windows = new HashMap<>();
        List<AnalyticsRefresh.Run> restorable = new ArrayList<>();
        if (!forceFull && keepState) {
            for (AnalyticsRefresh.Run run : runs.values()) {
                if (!run.resumable() || run.stateParts() <= 0)
                    continue;
                if (!windows.containsKey(run.previous()))
                    windows.put(run.previous(), run.delta(true, false));
                if (windows.get(run.previous()) != null)
                    restorable.add(run);
            }
        }
        Map<AnalyticsRefresh.Run, List<Document>> states = MongoAnalytics.restoreChampionBuilds(restorable);
        for (Filter filter : filters) {
            AnalyticsRefresh.Run run = runs.get(filter.toKey());
            BuildWork work = new BuildWork(filter, run, windows.get(run.previous()), states.get(run), catalog);
            works.add(work);
            byChampion.computeIfAbsent(filter.champion(), ignored -> new ArrayList<>()).add(work);
        }
    }

    void scan(AnalyticsRefresh.Run statsRun, AnalyticsRefresh.Window statsWindow, Consumer<ChampionRawMatch> stats, Job<?> job) {
        boolean fullStats = stats != null && statsWindow == null;
        List<BuildWork> fullBuilds = new ArrayList<>();
        AnalyticsRefresh.Run earliest = statsWindow == null ? null : statsRun;
        AnalyticsRefresh.Window window = statsWindow;
        for (BuildWork work : works) {
            if (work.window == null) {
                fullBuilds.add(work);
            } else if (window == null || work.window.after() < window.after()) {
                earliest = work.run;
                window = work.window;
            }
        }

        if (fullStats || !fullBuilds.isEmpty()) {
            read(fullStats, fullBuilds, null, job, match -> {
                if (!fullBuilds.isEmpty())
                    accept(match, FULL, job);
                if (fullStats)
                    stats.accept(match);
            });
        }
        if (window != null)
            readDelta(earliest, window, statsWindow, stats, job);
    }

    private void readDelta(AnalyticsRefresh.Run run, AnalyticsRefresh.Window window,
            AnalyticsRefresh.Window statsWindow, Consumer<ChampionRawMatch> stats, Job<?> job) {
        while (window.after() < window.through().sequence()) {
            if (job != null)
                job.phase("READ_CHANGES");
            List<AnalyticsRefresh.MatchChange> changes = run.changes(window, DELTA_PAGE_SIZE);
            if (changes.isEmpty())
                break;

            Map<String, Long> sequences = new LinkedHashMap<>();
            for (AnalyticsRefresh.MatchChange change : changes)
                sequences.put(change.matchId(), change.sequence());
            long lastSequence = changes.getLast().sequence();
            boolean includeStats = statsWindow != null && lastSequence > statsWindow.after();
            List<BuildWork> buildWorks = new ArrayList<>();
            for (BuildWork work : works)
                if (work.window != null && work.accepts(lastSequence))
                    buildWorks.add(work);
            if (includeStats || !buildWorks.isEmpty()) {
                read(includeStats, buildWorks, List.copyOf(sequences.keySet()), job, match -> {
                    Long sequence = sequences.get(match.document().getString("_id"));
                    if (sequence == null)
                        throw new IllegalStateException("Champion match returned outside the selected delta");
                    if (!buildWorks.isEmpty())
                        accept(match, sequence, job);
                    if (includeStats && sequence > statsWindow.after())
                        stats.accept(match);
                });
            }
            if (changes.size() < DELTA_PAGE_SIZE)
                break;
            window = new AnalyticsRefresh.Window(lastSequence, window.through());
        }
    }

    private void read(boolean stats, List<BuildWork> buildWorks,
            List<String> ids, Job<?> job, Consumer<ChampionRawMatch> consumer) {
        Filter filter = !stats && buildWorks.size() == 1 ? buildWorks.getFirst().filter : source;
        List<Integer> champions = stats || filter.champion() != 0 ? List.of()
            : buildWorks.stream().map(work -> work.filter.champion()).distinct().toList();
        input.readChampions(filter, !buildWorks.isEmpty(), job, ids, champions, consumer);
    }

    private void accept(ChampionRawMatch match, long sequence, Job<?> job) {
        boolean arena = source.queue() == GameQueueType.CHERRY;
        if (!arena && !match.usableTimeline())
            return;
        if (job != null)
            job.phase("PROCESS_BUILD");
        IntOpenHashSet arenaChampions = arena ? new IntOpenHashSet() : null;
        for (Document participant : ChampionBuildProvider.participants(match)) {
            int champion = participant.getInteger("champion", 0);
            List<BuildWork> candidates = byChampion.get(champion);
            if (candidates == null || (arena && !arenaChampions.add(champion)))
                continue;
            ChampionBuildData.Game game = null;
            List<ParsedArenaGame> picks = null;
            boolean parsed = false;
            RuntimeException parseFailure = null;
            for (BuildWork work : candidates) {
                if (!work.accepts(sequence) || !ChampionBuildProvider.matches(work.filter, match, participant))
                    continue;
                if (!parsed) {
                    parsed = true;
                    try {
                        if (arena)
                            picks = work.arena.parseUnique(match);
                        else
                            game = provider.parse(match, participant);
                    } catch (RuntimeException failure) {
                        parseFailure = failure;
                    }
                }
                if (parseFailure != null) {
                    work.failure = parseFailure;
                    continue;
                }
                try {
                    boolean accepted = arena ? work.arena.accept(picks) : work.standard.accept(game);
                    work.changed |= accepted;
                } catch (RuntimeException failure) {
                    work.failure = failure;
                }
            }
        }
    }

    boolean publish(Job<?> job, boolean trackFilters) {
        if (works.isEmpty())
            return true;
        Map<String, List<BuildWork>> checked = new LinkedHashMap<>();
        for (BuildWork work : works)
            if (work.failure == null && !work.shouldPublish())
                checked.computeIfAbsent(work.run.id(), ignored -> new ArrayList<>()).add(work);
        for (List<BuildWork> group : checked.values()) {
            try {
                MongoAnalytics.checkChampionBuilds(group.stream().map(work -> work.run).toList(), System.currentTimeMillis());
            } catch (RuntimeException failure) {
                for (BuildWork work : group)
                    work.failure = failure;
            }
        }

        if (job != null)
            job.phase("PUBLISH_BUILD");
        BuildNaming naming = new BuildNaming(provider.loadedItems(), StaticDataService::getRuneName);
        boolean success = true;
        for (BuildWork work : works) {
            String key = work.filter.toKey();
            if (trackFilters && job != null)
                job.currentItem(key);
            try {
                if (work.failure != null)
                    throw work.failure;
                if (work.shouldPublish()) {
                    if (!work.publish(naming, keepState))
                        throw new IllegalStateException("Build publication did not complete");
                    ChampionService.invalidate(work.filter);
                }
                if (trackFilters && job != null)
                    job.done(key);
                LOG.debug("[ChampionBuild] filter={} mode={} changed={}", key, work.window == null ? "FULL" : "DELTA", work.changed);
            } catch (RuntimeException failure) {
                if (!trackFilters)
                    throw failure;
                if (job != null)
                    job.failed(key);
                LOG.warn("[ChampionBuild] filter={} outcome=FAILED", key, failure);
                success = false;
            }
        }
        return success;
    }

    @Override
    public void close() {
        for (BuildWork work : works)
            work.clear();
    }
}
