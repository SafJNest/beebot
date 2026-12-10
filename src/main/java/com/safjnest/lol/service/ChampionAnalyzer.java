package com.safjnest.lol.service;

import com.safjnest.database.nosql.AnalyticsRefresh;
import com.safjnest.database.nosql.MongoAnalytics;
import com.safjnest.database.nosql.MongoAnalytics.ChampionDay;
import com.safjnest.database.nosql.MongoDB;
import com.safjnest.lol.champion.ChampionStatsData;
import com.safjnest.lol.champion.ChampionStatsProvider;
import com.safjnest.lol.queue.job.Job;
import com.safjnest.lol.model.ChampionStatistics;
import com.safjnest.lol.model.ChampionStatistics.ArenaAllySynergy;
import com.safjnest.lol.model.ChampionStatistics.LaneSynergy;
import com.safjnest.lol.model.ChampionStatistics.Overview;
import com.safjnest.lol.model.ChampionStatistics.PowerCurvePoint;
import com.safjnest.lol.model.ChampionStatistics.Trend;
import com.safjnest.lol.model.Filter;
import no.stelar7.api.r4j.pojo.lol.staticdata.champion.StaticChampion;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import com.safjnest.lol.model.statistics.ChampionStatsDocument;
import com.safjnest.lol.model.statistics.shared.ChampionLeafStats;
import com.safjnest.lol.model.statistics.shared.ChampionNode;
import com.safjnest.lol.model.statistics.shared.ChampionStatsScope;
import com.safjnest.lol.model.statistics.shared.MatchupStats;
import com.safjnest.lol.model.statistics.shared.TrendStats;
import com.safjnest.lol.model.statistics.shared.WinLossStats;
import com.safjnest.lol.utils.ChampionUtils;
import com.safjnest.lol.utils.KdaUtils;
import com.safjnest.lol.utils.BuildUtils;
import com.safjnest.lol.utils.LaneTypeUtils;
import com.safjnest.lol.utils.GameQueueTypeUtils;
import com.safjnest.lol.utils.PatchUtils;
import com.safjnest.lol.utils.MatchMemoryUtils;
import com.safjnest.utils.TimeConstant;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;
import no.stelar7.api.r4j.basic.constants.types.lol.TeamType;
import no.stelar7.api.r4j.basic.constants.types.lol.TierType;

import org.bson.Document;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import it.unimi.dsi.fastutil.ints.Int2IntMap;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.LongUnaryOperator;

public final class ChampionAnalyzer {

    private static final Logger LOG = LoggerFactory.getLogger(ChampionAnalyzer.class);
    private static final long AT_15_MS = 15 * 60 * 1000L;
    private static final List<String> POWER_BUCKETS = List.of("0-15", "15-25", "25-35", "35-45", "45+");

    private static final int MATCHES = 0;
    private static final int WINS = 1;
    private static final int METRIC_GAMES = 2;
    private static final int GOLD_DIFF_SUM = 3;
    private static final int GOLD_DIFF_GAMES = 4;
    private static final int CS_DIFF_SUM = 5;
    private static final int CS_DIFF_GAMES = 6;
    private static final int SOLO_KILLS = 7;
    private static final int KILLS = 8;
    private static final int KILL_PARTICIPATION_SUM = 9;
    private static final int KILL_PARTICIPATION_GAMES = 10;
    private static final int KDA_SUM = 11;
    private static final int MATCHUP_KDA_GAMES = 12;
    private static final int MATCHUP_GOLD_PER_MINUTE_SUM = 13;
    private static final int MATCHUP_GOLD_PER_MINUTE_GAMES = 14;
    private static final int DEATH_SHARE_SUM = 15;
    private static final int DEATH_SHARE_GAMES = 16;
    private static final int XP_DIFF_SUM = 17;
    private static final int XP_DIFF_GAMES = 18;
    private static final int KILL_DIFF_SUM = 19;
    private static final int KILL_DIFF_GAMES = 20;
    private static final int LEVEL_DIFF_SUM = 21;
    private static final int LEVEL_DIFF_GAMES = 22;
    private static final int PLATE_DIFF_SUM = 23;
    private static final int PLATE_DIFF_GAMES = 24;
    private static final int MATCHUP_VALUE_SIZE = 25;

    private static final int KDA_KILLS = 0;
    private static final int KDA_DEATHS = 1;
    private static final int KDA_ASSISTS = 2;
    private static final int KDA_GAMES = 3;
    private static final int EVENT_GAMES = 4;
    private static final int CS_PER_MINUTE_SUM = 5;
    private static final int CS_PER_MINUTE_GAMES = 6;
    private static final int GOLD_PER_MINUTE_SUM = 7;
    private static final int GOLD_PER_MINUTE_GAMES = 8;
    private static final int METRIC_VALUE_SIZE = 9;

    private ChampionAnalyzer() {}

    // ============================================================================

    static ChampionStatistics empty(Filter filter) {
        if (filter != null && filter.queue() == GameQueueType.CHERRY)
            return arenaStatistics(filter, new Overview(0, 0, 0, 0, 0, 0, null, null, null, null, null),
                new ChampionLeafStats(), List.of(), null);
        return new ChampionStatistics(
            filter,
            new ChampionStatistics.Overview(0, 0, 0, 0, 0, 0, null, null, null, null, null),
            List.of(),
            Map.of(),
            List.of(),
            List.of(),
            null
        );
    }

    static ChampionStatistics toChampionStatistics(Filter filter, com.safjnest.lol.model.statistics.ChampionStatsDocument doc, com.safjnest.lol.model.statistics.shared.ChampionNode node, ChampionLeafStats leaf) {
        // Derive overview from leaf + doc totals
        int picks = (int) leaf.games;
        int wins = (int) leaf.wins;
        int bans = (int) node.bans;
        int totalGames = (int) doc.games;
        int banGames = (int) doc.banGames;
        double winrate = leaf.winrate();
        double pickrate = totalGames == 0 ? 0 : (double) picks / totalGames;
        Double banrate = banGames == 0 ? null : (double) bans / banGames;
        if (filter.queue() == GameQueueType.CHERRY) {
            List<PowerCurvePoint> curve = new ArrayList<>();
            for (String bucket : POWER_BUCKETS) {
                WinLossStats value = leaf.powerCurve.get(bucket);
                if (value != null && value.games > 0)
                    curve.add(new PowerCurvePoint(bucket, (int) value.games, (int) value.wins, value.winrate()));
            }
            Trend trend = leaf.trend == null || leaf.trend.games == 0 ? null
                : new Trend(doc.previousPatch, (int) leaf.trend.games, leaf.trend.winrate(), winrate - leaf.trend.winrate());
            return arenaStatistics(filter, new Overview(totalGames, picks, bans, wins, winrate, pickrate, banrate,
                leaf.kda(), leaf.csPerMinute(), leaf.goldPerMinute(), null), leaf, curve, trend);
        }
        // Convert matchups: leaf.matchups is opp -> MatchupStats, key is opponent champion id
        Map<Integer, ChampionStatistics.Matchup> matchups = new java.util.LinkedHashMap<>();
        for (Map.Entry<Integer, com.safjnest.lol.model.statistics.shared.MatchupStats> e : leaf.matchups.entrySet()) {
            com.safjnest.lol.model.statistics.shared.MatchupStats m = e.getValue();
            double mWinrate = m.winrate();
            ChampionNode opponent = doc.champions.get(e.getKey());
            Double opponentBanRate = opponent == null || banGames == 0 ? null : (double) opponent.bans / banGames;
            matchups.put(e.getKey(), new ChampionStatistics.Matchup((int)m.games, (int)m.wins, mWinrate,
                mWinrate - winrate, m.goldDiffAt15() == null ? null : m.goldDiffAt15().intValue(),
                m.csDiffAt15(), m.soloKillRate(), m.killParticipation(), opponentBanRate,
                (int)m.metricGames, m.kda(), m.goldPerMinute(), m.deathShare(), m.xpDiffAt15(),
                m.killDiffAt15(), m.levelDiffAt15(), m.plateDiffAt15(), null, null, null, null, null,
                m.goldDiffGames, m.csDiffGames, m.xpDiffGames, m.killDiffGames, m.levelDiffGames, m.plateDiffGames));
        }
        // laneStats: single entry for requested lane or all lanes if lane==null
        java.util.List<ChampionStatistics.LaneStat> laneStats = new java.util.ArrayList<>();
        if (filter.lane() != null) laneStats.add(new ChampionStatistics.LaneStat(filter.lane(), picks, winrate));
        else for (Map.Entry<String, ChampionLeafStats> e : node.lanes.entrySet()) {
            try { LaneType l = LaneType.valueOf(e.getKey()); laneStats.add(new ChampionStatistics.LaneStat(l, (int)e.getValue().games, e.getValue().winrate())); } catch (Exception ignored) {}
        }
        List<LaneSynergy> synergies = new ArrayList<>();
        for (Map.Entry<String, Map<Integer, MatchupStats>> lane : leaf.synergies.entrySet()) {
            LaneType allyLane;
            try { allyLane = LaneType.valueOf(lane.getKey()); } catch (IllegalArgumentException ignored) { continue; }
            for (Map.Entry<Integer, MatchupStats> ally : lane.getValue().entrySet()) {
                MatchupStats value = ally.getValue();
                if (value != null && value.games > 0)
                    synergies.add(new LaneSynergy(ally.getKey(), allyLane, (int)value.games, (int)value.wins,
                        value.winrate(), (double)value.games / picks, value.goldDiffAt15(), value.csDiffAt15(),
                        value.kda(), value.goldPerMinute(), value.killParticipation(), value.deathShare(),
                        value.xpDiffAt15(), value.killDiffAt15(), value.levelDiffAt15(), value.plateDiffAt15(),
                        null, null, null, null, null, value.goldDiffGames, value.csDiffGames,
                        value.xpDiffGames, value.killDiffGames, value.levelDiffGames, value.plateDiffGames));
            }
        }
        List<PowerCurvePoint> powerCurve = new ArrayList<>();
        for (String bucket : POWER_BUCKETS) {
            WinLossStats value = leaf.powerCurve.get(bucket);
            if (value != null && value.games > 0)
                powerCurve.add(new PowerCurvePoint(bucket, (int)value.games, (int)value.wins, value.winrate()));
        }
        Trend trend = leaf.trend == null || leaf.trend.games == 0 ? null
            : new Trend(doc.previousPatch, (int)leaf.trend.games, leaf.trend.winrate(), winrate - leaf.trend.winrate());
        return new ChampionStatistics(filter, new Overview(totalGames, picks, bans, wins, winrate, pickrate, banrate, leaf.kda(), leaf.csPerMinute(), leaf.goldPerMinute(), null), laneStats, matchups, synergies, powerCurve, trend);
    }

    private static void copyArenaCounts(Map<String, WinLossStats> target, Map<String, int[]> source) {
        if (source == null) return;
        for (var entry : source.entrySet())
            target.put(entry.getKey(), new WinLossStats(entry.getValue()[0], entry.getValue()[1]));
    }

    private static void copyArenaPlacements(Map<String, Long> target, Map<String, Integer> source) {
        if (source == null) return;
        for (var entry : source.entrySet()) target.put(entry.getKey(), entry.getValue().longValue());
    }

    private static ChampionStatistics arenaStatistics(Filter filter, Overview overview, ChampionLeafStats leaf,
            List<PowerCurvePoint> powerCurve, Trend trend) {
        List<ChampionStatistics.ArenaSynergy> synergies = new ArrayList<>();
        for (var entry : leaf.arenaSynergies.entrySet()) {
            WinLossStats value = entry.getValue();
            synergies.add(new ChampionStatistics.ArenaSynergy(BuildUtils.parseDashList(entry.getKey()),
                value.games, value.wins, value.winrate()));
        }
        synergies.sort(Comparator.comparingDouble(ChampionStatistics.ArenaSynergy::winrate).reversed()
            .thenComparing(Comparator.comparingLong(ChampionStatistics.ArenaSynergy::matches).reversed())
            .thenComparing(value -> BuildUtils.joinInts(value.allyChampions())));
        Map<String, ChampionStatistics.ArenaSubteam> subteams = new LinkedHashMap<>();
        for (String size : List.of("2", "3")) {
            WinLossStats value = leaf.arenaSubteams.getOrDefault(size, new WinLossStats());
            subteams.put(size, new ChampionStatistics.ArenaSubteam(value.games, value.wins, value.winrate()));
        }
        Map<String, ChampionStatistics.ArenaSubteam> subteamsById = new LinkedHashMap<>();
        for (String subteamId : ChampionStatsDocument.ARENA_SUBTEAM_IDS) {
            WinLossStats value = leaf.arenaSubteamIds.getOrDefault(subteamId, new WinLossStats());
            subteamsById.put(subteamId, new ChampionStatistics.ArenaSubteam(value.games, value.wins, value.winrate()));
        }
        Map<String, Long> placements = new LinkedHashMap<>();
        long placementGames = 0;
        long placementTotal = 0;
        for (String placement : ChampionStatsDocument.ARENA_PLACEMENTS) {
            long count = leaf.arenaPlacements.getOrDefault(placement, 0L);
            if (count <= 0) continue;
            placements.put(placement, count);
            placementGames += count;
            placementTotal += Long.parseLong(placement) * count;
        }
        Double averagePlacement = placementGames == 0 ? null : (double) placementTotal / placementGames;
        Overview arenaOverview = new Overview(overview.games(), overview.picks(), overview.bans(), overview.wins(),
            overview.winrate(), overview.pickrate(), overview.banrate(), overview.kda(), overview.csPerMinute(),
            overview.goldPerMinute(), overview.damageProfile(), averagePlacement, placements);
        return new ChampionStatistics(filter, arenaOverview, List.of(), Map.of(), List.of(), powerCurve, trend,
            synergies, subteams, subteamsById, arenaAllySynergies(synergies, overview.picks()));
    }

    static List<ArenaAllySynergy> arenaAllySynergies(List<ChampionStatistics.ArenaSynergy> synergies, int picks) {
        if (synergies == null || synergies.isEmpty()) {
            return List.of();
        }
        Int2ObjectOpenHashMap<long[]> counts = new Int2ObjectOpenHashMap<>();
        for (ChampionStatistics.ArenaSynergy synergy : synergies) {
            List<Integer> allies = synergy.allyChampions();
            for (int index = 0; index < allies.size(); index++) {
                Integer ally = allies.get(index);
                if (allies.indexOf(ally) != index) {
                    continue;
                }
                long[] count = counts.computeIfAbsent(ally.intValue(), ignored -> new long[2]);
                count[0] += synergy.matches();
                count[1] += synergy.wins();
            }
        }

        List<ArenaAllySynergy> values = new ArrayList<>(counts.size());
        for (var entry : counts.int2ObjectEntrySet()) {
            long matches = entry.getValue()[0];
            long wins = entry.getValue()[1];
            values.add(new ArenaAllySynergy(entry.getIntKey(), matches, wins,
                matches == 0 ? 0 : (double) wins / matches, picks == 0 ? 0 : (double) matches / picks));
        }
        values.sort(Comparator.comparingLong(ArenaAllySynergy::matches).reversed()
            .thenComparingInt(ArenaAllySynergy::allyChampion));
        return values;
    }

    static MatrixResult recomputeMatrixCoalesced(List<Filter> filters, List<Filter> buildFilters,
            long freshnessCutoff, boolean forceFull, boolean nightly, Job<?> job) {
        Map<String, ChampionStatsScope> scopes = new LinkedHashMap<>();
        for (Filter filter : filters) {
            ChampionStatsScope scope = ChampionStatsScope.from(filter);
            scopes.putIfAbsent(scope.toKey(), scope);
        }
        if (scopes.isEmpty())
            return new MatrixResult(0, 0, 0, true);

        ChampionStatsScope first = scopes.values().iterator().next();
        Filter source = Filter.championBuild(0, first.patch(), first.queue());
        ChampionStatsScope matrixScope = ChampionStatsScope.from(source);
        try (AnalyticsRefresh.Source input = AnalyticsRefresh.open();
             ChampionBuildRefresh builds = new ChampionBuildRefresh(input, source, buildFilters, forceFull, null)) {
            AnalyticsRefresh.Run matrix = MongoAnalytics.beginChampionMatrix(matrixScope, input.position());
            Map<String, AnalyticsRefresh.Run> views = MongoAnalytics.beginChampionStats(scopes.values(), input.position());
            if (matrix.through() == null && !forceFull && !nightly) {
                scopes.keySet().removeIf(key -> views.get(key).updatedAt() > freshnessCutoff);
                if (scopes.isEmpty()) {
                    builds.scan(null, job);
                    builds.publish(job, false);
                    return new MatrixResult(0, 0, 0, true);
                }
            }

            Map<Long, Long> coverage = new TreeMap<>(input.countChampionDays(source));
            Map<Long, ChampionDay> stored = MongoAnalytics.readChampionDays(matrix);
            boolean full = forceFull || stored == null || (matrix.through() != null && matrix.delta(true, false) == null);
            Map<Long, ChampionDay> previous = stored == null ? Map.of() : stored;
            if (!forceFull) {
                for (Map.Entry<Long, ChampionDay> day : previous.entrySet()) {
                    if (coverage.getOrDefault(day.getKey(), 0L) < day.getValue().games())
                        throw new IllegalStateException("Champion source coverage decreased on UTC day " + day.getKey());
                }
            }
            List<Long> changed = coverage.keySet().stream()
                .filter(day -> full || !previous.containsKey(day) || previous.get(day).games() != coverage.get(day)).toList();
            if (!full && changed.isEmpty()) {
                scopes.keySet().removeIf(key -> views.get(key).updatedAt() > freshnessCutoff
                    && Objects.equals(views.get(key).matrixGeneration(), matrix.generation()));
                if (scopes.isEmpty()) {
                    builds.scan(null, job);
                    if (matrix.resumable() && !Objects.equals(matrix.through(), matrix.previous()))
                        MongoAnalytics.advanceChampionMatrix(matrix);
                    return new MatrixResult(0, 0, 0, builds.publish(job, nightly));
                }
            }

            Map<Long, RawMatrix> rebuilt = new HashMap<>();
            Map<Long, Long> seen = new HashMap<>();
            Consumer<MongoDB.ChampionRawMatch> collect = match -> {
                long time = ((Number) match.document().get("timeStart")).longValue();
                long day = Math.floorDiv(time, TimeConstant.DAY) * TimeConstant.DAY;
                seen.merge(day, 1L, Long::sum);
                accumulateMatrix(rebuilt.computeIfAbsent(day, ignored -> new RawMatrix()), ChampionStatsProvider.read(match), job);
            };
            if (full) {
                builds.scan(collect, job);
            } else {
                input.readChampionDays(source, changed, job, collect);
                builds.scan(null, job);
            }

            RawMatrix raw = new RawMatrix();
            Map<Long, List<Document>> replacements = new LinkedHashMap<>();
            for (Map.Entry<Long, Long> entry : coverage.entrySet()) {
                long day = entry.getKey();
                RawMatrix daily = rebuilt.remove(day);
                if (daily == null && !changed.contains(day)) {
                    daily = RawMatrix.restore(MongoAnalytics.restoreChampionDay(day, previous.get(day)));
                    if (daily == null) {
                        input.readChampionDays(source, List.of(day), job, collect);
                        daily = rebuilt.remove(day);
                    } else {
                        raw.merge(daily);
                        daily.clear();
                        continue;
                    }
                }
                if (daily == null || !entry.getValue().equals(seen.get(day)))
                    throw new IllegalStateException("Champion source changed during refresh on UTC day " + day);
                raw.merge(daily);
                replacements.put(day, daily.snapshot());
                daily.clear();
            }
            if (!rebuilt.isEmpty())
                throw new IllegalStateException("Unexpected champion input days " + rebuilt.keySet());

            long publishStarted = System.nanoTime();
            String matrixGeneration = matrix.generation();
            if (full || !replacements.isEmpty()) {
                if (job != null)
                    job.phase("PUBLISH_MATRIX");
                matrixGeneration = MongoAnalytics.saveChampionMatrix(matrixScope, matrix, coverage, previous, replacements);
                for (Filter filter : filters) {
                    ChampionStatsScope scope = ChampionStatsScope.from(filter);
                    scopes.putIfAbsent(scope.toKey(), scope);
                }
            } else if (matrix.resumable() && !Objects.equals(matrix.through(), matrix.previous())) {
                MongoAnalytics.advanceChampionMatrix(matrix);
            }

            LOG.info("[ChampionMatrix] patch={} queue={} days={} rebuiltDays={} games={}",
                matrixScope.patch(), matrixScope.queue(), coverage.size(), replacements.size(), raw.totalGames());
            MatrixResult result = publishMatrixViews(matrixScope, matrixGeneration, raw, scopes, views, job);
            LOG.info("[ChampionMatrix] pid={} patch={} queue={} publishMs={}",
                job == null ? 0 : job.pid(), matrixScope.patch(), matrixScope.queue(),
                (System.nanoTime() - publishStarted) / 1_000_000);
            return new MatrixResult(result.filters(), result.emptyFilters(), result.persistedChampions(),
                builds.publish(job, nightly));
        }
    }

    private static MatrixResult publishMatrixViews(ChampionStatsScope matrixScope, String matrixGeneration,
            RawMatrix raw, Map<String, ChampionStatsScope> scopes, Map<String, AnalyticsRefresh.Run> views, Job<?> job) {
        int persistedChampions = 0;
        int emptyScopes = 0;
        List<Filter> refreshed = new ArrayList<>();
        try {
            if (job != null)
                job.phase("PUBLISH_STATS");
            String previousPatch = previousPatch(matrixScope.patch());
            Map<Integer, StaticChampion> catalog = ChampionUtils.getChampions();
            for (ChampionStatsScope scope : scopes.values()) {
                ChampionStatsDocument doc = new ChampionStatsDocument(scope, 0, 0, previousPatch);
                try {
                    // global totals
                    RawProjection global = raw.project(scope.toFilter().setLane(null));
                    doc.games = global.totalGames();
                    doc.banGames = global.banGames();
                    for (Map.Entry<Integer, int[]> e : global.banCount().entrySet()) {
                        ChampionNode node = doc.champions.computeIfAbsent(e.getKey(), k -> new ChampionNode());
                        node.bans = e.getValue()[0];
                    }
                    for (LaneType lane : persistedLanes(scope)) {
                        Filter laneFilter = scope.toFilter().setLane(lane);
                        RawProjection proj = raw.project(laneFilter);
                        if (proj.pickWin().isEmpty() && proj.banCount().isEmpty() && proj.metricsRaw().isEmpty()) continue;
                        for (Map.Entry<Integer, int[]> e : proj.pickWin().entrySet()) {
                            int champ = e.getKey();
                            ChampionNode node = doc.champions.computeIfAbsent(champ, k -> new ChampionNode());
                            ChampionLeafStats leaf = node.lanes.computeIfAbsent(lane.name(), k -> new ChampionLeafStats());
                            leaf.games = e.getValue()[0];
                            leaf.wins = e.getValue()[1];
                        }
                        for (Map.Entry<Integer, double[]> e : proj.metricsRaw().entrySet()) {
                            int champ = e.getKey();
                            double[] v = e.getValue();
                            ChampionNode node = doc.champions.get(champ);
                            if (node == null) continue;
                            ChampionLeafStats leaf = node.lanes.get(lane.name());
                            if (leaf == null) leaf = node.lanes.computeIfAbsent(lane.name(), k -> new ChampionLeafStats());
                            leaf.kills = (long) v[KDA_KILLS];
                            leaf.deaths = (long) v[KDA_DEATHS];
                            leaf.assists = (long) v[KDA_ASSISTS];
                            leaf.csm = v[CS_PER_MINUTE_SUM];
                            leaf.csmGames = (long) v[CS_PER_MINUTE_GAMES];
                            leaf.gpm = v[GOLD_PER_MINUTE_SUM];
                            leaf.gpmGames = (long) v[GOLD_PER_MINUTE_GAMES];
                        }
                        for (Map.Entry<Integer, Map<Integer, double[]>> e : proj.matchupRaw().entrySet()) {
                            int champ = e.getKey();
                            ChampionNode node = doc.champions.get(champ);
                            if (node == null) continue;
                            ChampionLeafStats leaf = node.lanes.get(lane.name());
                            if (leaf == null) continue;
                            for (Map.Entry<Integer, double[]> me : e.getValue().entrySet()) {
                                int opp = me.getKey();
                                double[] v = me.getValue();
                                MatchupStats ms = leaf.matchups.computeIfAbsent(opp, k -> new MatchupStats());
                                setRelationValues(ms, v);
                            }
                        }
                        for (Map.Entry<Integer, Map<ChampionStatsData.SynergyKey, double[]>> e : proj.synergyRaw().entrySet()) {
                            ChampionNode node = doc.champions.get(e.getKey());
                            if (node == null) continue;
                            ChampionLeafStats leaf = node.lanes.get(lane.name());
                            if (leaf == null) continue;
                            for (Map.Entry<ChampionStatsData.SynergyKey, double[]> synergy : e.getValue().entrySet()) {
                                ChampionStatsData.SynergyKey key = synergy.getKey();
                                double[] value = synergy.getValue();
                                Map<Integer, MatchupStats> byAlly = leaf.synergies.computeIfAbsent(key.lane().name(), k -> new LinkedHashMap<>());
                                MatchupStats synergyStats = byAlly.computeIfAbsent(key.champion(), k -> new MatchupStats());
                                setRelationValues(synergyStats, value);
                            }
                        }
                        for (Map.Entry<Integer, Map<String, int[]>> e : proj.powerCurveRaw().entrySet()) {
                            ChampionNode node = doc.champions.get(e.getKey());
                            if (node == null) continue;
                            ChampionLeafStats leaf = node.lanes.get(lane.name());
                            if (leaf == null) continue;
                            for (Map.Entry<String, int[]> powerCurve : e.getValue().entrySet()) {
                                WinLossStats w = leaf.powerCurve.computeIfAbsent(powerCurve.getKey(), k -> new WinLossStats());
                                w.games = powerCurve.getValue()[0];
                                w.wins = powerCurve.getValue()[1];
                            }
                        }
                    }
                    if (scope.queue() == GameQueueType.CHERRY) {
                        for (var champion : doc.champions.entrySet()) {
                            ChampionLeafStats leaf = champion.getValue().lanes.get(LaneType.NONE.name());
                            if (leaf == null) continue;
                            copyArenaCounts(leaf.arenaSynergies, global.arenaSynergies().get(champion.getKey()));
                            copyArenaCounts(leaf.arenaSubteams, global.arenaSubteams().get(champion.getKey()));
                            copyArenaCounts(leaf.arenaSubteamIds, global.arenaSubteamIds().get(champion.getKey()));
                            copyArenaPlacements(leaf.arenaPlacements, global.arenaPlacements().get(champion.getKey()));
                            for (String subteamId : ChampionStatsDocument.ARENA_SUBTEAM_IDS)
                                leaf.arenaSubteamIds.computeIfAbsent(subteamId, ignored -> new WinLossStats());
                            for (String placement : ChampionStatsDocument.ARENA_PLACEMENTS)
                                leaf.arenaPlacements.putIfAbsent(placement, 0L);
                        }
                    }
                    addPreviousTrend(doc);
                    AnalyticsRefresh.Publication publication = new AnalyticsRefresh.Publication(
                        views.get(scope.toKey()), List.of(), matrixGeneration);
                    if (MongoAnalytics.saveChampionStats(doc, publication, ChampionTierAnalyzer.FORMULA_VERSION,
                            ChampionTierAnalyzer.ratings(doc, catalog))) {
                        refreshed.add(scope.toFilter());
                        if (scope.includesIndexables())
                            ChampionService.invalidateIndexables(scope.patch());
                    }
                    if (doc.games == 0)
                        emptyScopes++;
                    persistedChampions += doc.champions.size();
                } finally {
                    MatchMemoryUtils.release(doc.champions);
                }
            }
            return new MatrixResult(refreshed.size(), emptyScopes, persistedChampions, true);
        } finally {
            raw.clear();
            ChampionService.invalidateTierLists(refreshed);
        }
    }

    private static String previousPatch(String patch) {
        try {
            List<String> patches = PatchUtils.getPatches();
            int index = patches.indexOf(patch);
            if (index >= 0 && index + 1 < patches.size())
                return patches.get(index + 1);
        } catch (Exception ignored) {}
        return null;
    }

    private static void accumulateMatrix(RawMatrix raw, ChampionStatsData.RawMatch match, Job<?> job) {
        if (job != null)
            job.phase("PROCESS_STATS");
        ChampionStatsData.Game game = parse(match);
        if (game != null) {
            raw.addBase(game, match.metadata());
            raw.addEvents(game, match.metadata());
        }
    }

    private static List<LaneType> persistedLanes(ChampionStatsScope scope) {
        if (scope.queue() == null || !GameQueueTypeUtils.hasLane(scope.queue())) return List.of(LaneType.NONE);
        List<LaneType> result = new ArrayList<>(LaneTypeUtils.playables());
        result.add(LaneType.NONE);
        return result;
    }

    private static void addPreviousTrend(ChampionStatsDocument document) {
        if (document.scope == null || document.previousPatch == null || document.previousPatch.isBlank()) return;
        ChampionStatsScope scope = document.scope;
        ChampionStatsScope previousScope = new ChampionStatsScope(scope.queue(), scope.rank(), scope.rankBehavior(),
            document.previousPatch, scope.region());
        ChampionStatsDocument previous = MongoDB.findChampionStatsDocument(previousScope);
        if (previous == null || !previous.ready) return;
        for (Map.Entry<Integer, ChampionNode> champion : document.champions.entrySet()) {
            ChampionNode previousNode = previous.champions.get(champion.getKey());
            if (previousNode == null) continue;
            for (Map.Entry<String, ChampionLeafStats> lane : champion.getValue().lanes.entrySet()) {
                ChampionLeafStats previousLeaf = previousNode.lanes.get(lane.getKey());
                if (previousLeaf != null) lane.getValue().trend = new TrendStats(previousLeaf.games, previousLeaf.wins);
            }
        }
    }

    static ChampionStatsData.Game parse(ChampionStatsData.RawMatch rawMatch) {
        if (rawMatch == null || rawMatch.metadata() == null || rawMatch.participants() == null
                || rawMatch.participants().isEmpty()
                || !(rawMatch.metadata().events() instanceof JSONObject events)) return null;

        ChampionStatsData.MatchMeta metadata = rawMatch.metadata();
        List<ChampionStatsData.Player> players = new ArrayList<>(rawMatch.participants().size());
        for (ChampionStatsData.RawParticipant participant : rawMatch.participants()) {
            LaneType lane = metadata.queue() == GameQueueType.CHERRY ? LaneType.NONE : participant.lane();
            players.add(new ChampionStatsData.Player(participant.champion(), lane, participant.win(),
                participant.team(), participant.matchId(), metadata.timeStart(), metadata.timeEnd(), participant.kda(),
                participant.cs(), participant.gold(), participant.puuid(), participant.subTeam(),
                participant.subTeamPlacement()));
        }
        return new ChampionStatsData.Game(rawMatch.matchId(), metadata.bans(), metadata.timeStart(), metadata.timeEnd(),
            List.copyOf(players), parseEventData(players, events));
    }

    static ChampionStatsData.MatchData parseEventData(
            List<ChampionStatsData.Player> players,
            JSONObject events) {
        JSONObject participantRefs = events.optJSONObject("participants");
        Map<String, ChampionStatsData.Player> byPuuid = new HashMap<>();
        for (ChampionStatsData.Player player : players)
            if (player.puuid() != null) byPuuid.put(player.puuid(), player);

        Map<String, EventCounter> counters = new HashMap<>();
        Map<TeamType, Integer> teamKills = new HashMap<>();
        JSONArray kills = events.optJSONArray("champion_kills");
        boolean available = kills != null;
        if (kills != null) {
            for (int i = 0; i < kills.length(); i++) {
                JSONObject kill = kills.optJSONObject(i);
                if (kill == null) continue;
                ChampionStatsData.Player killer = resolve(kill.opt("killer"), participantRefs, byPuuid);
                if (killer != null) {
                    EventCounter counter = counters.computeIfAbsent(killer.puuid(), ignored -> new EventCounter());
                    counter.kills++;
                    if (kill.optLong("timestamp", Long.MAX_VALUE) <= AT_15_MS) counter.killsAt15++;
                    JSONArray assists = kill.optJSONArray("assists");
                    if (assists == null || assists.length() == 0) counter.soloKills++;
                    if (killer.team() != null) teamKills.merge(killer.team(), 1, Integer::sum);
                }
                ChampionStatsData.Player victim = resolve(kill.opt("victim"), participantRefs, byPuuid);
                if (victim != null) {
                    EventCounter counter = counters.computeIfAbsent(victim.puuid(), ignored -> new EventCounter());
                    counter.deaths++;
                    if (kill.optLong("timestamp", Long.MAX_VALUE) <= AT_15_MS) counter.deathsAt15++;
                }
                JSONArray assists = kill.optJSONArray("assists");
                if (assists != null) for (int j = 0; j < assists.length(); j++) {
                    ChampionStatsData.Player assister = resolve(assists.opt(j), participantRefs, byPuuid);
                    if (assister != null) counters.computeIfAbsent(assister.puuid(), ignored -> new EventCounter()).assists++;
                }
            }
        }

        Map<TeamType, Map<LaneType, Integer>> plates = new HashMap<>();
        JSONArray plateEvents = events.optJSONArray("turret_plate_events");
        if (plateEvents != null) for (int i = 0; i < plateEvents.length(); i++) {
            JSONObject plate = plateEvents.optJSONObject(i);
            if (plate == null || plate.optLong("timestamp", Long.MAX_VALUE) > AT_15_MS) continue;
            TeamType team = enumValue(plate.optString("team", null), TeamType.class);
            LaneType lane = enumValue(plate.optString("lane", null), LaneType.class);
            if (lane == LaneType.UTILITY) lane = LaneType.BOT;
            if (team != null && lane != null) plates.computeIfAbsent(team, ignored -> new HashMap<>())
                .merge(lane, 1, Integer::sum);
        }

        Map<String, ChampionStatsData.EventMetric> metrics = new HashMap<>();
        for (ChampionStatsData.Player player : players) {
            if (player.puuid() == null || player.puuid().isBlank()) continue;
            EventCounter counter = counters.getOrDefault(player.puuid(), new EventCounter());
            int teamKillsForPlayer = player.team() == null ? 0 : teamKills.getOrDefault(player.team(), 0);
            int enemyTeamKills = 0;
            for (Map.Entry<TeamType, Integer> entry : teamKills.entrySet())
                if (player.team() != null && entry.getKey() != player.team()) enemyTeamKills += entry.getValue();
            LaneType plateLane = player.lane() == LaneType.UTILITY ? LaneType.BOT : player.lane();
            int plateCount = player.team() == null || plateLane == null ? 0
                : plates.getOrDefault(player.team(), Map.of()).getOrDefault(plateLane, 0);
            metrics.put(player.puuid(), new ChampionStatsData.EventMetric(counter.kills, counter.soloKills,
                counter.assists, teamKillsForPlayer, counter.deaths, enemyTeamKills,
                counter.killsAt15, counter.deathsAt15, plateCount, available));
        }

        Map<String, ChampionStatsData.Snapshot> snapshots = new HashMap<>();
        JSONArray snapshotArray = events.optJSONArray("snapshots");
        if (snapshotArray != null && participantRefs != null) {
            for (int i = 0; i < snapshotArray.length(); i++) {
                JSONObject snapshot = snapshotArray.optJSONObject(i);
                if (snapshot == null || snapshot.optInt("minute", -1) != 15) continue;
                JSONObject participants = snapshot.optJSONObject("participants");
                if (participants != null) for (String participantId : participants.keySet()) {
                    String puuid = participantRefs.optString(participantId, null);
                    JSONObject values = participants.optJSONObject(participantId);
                    if (puuid != null && values != null)
                        snapshots.put(puuid, new ChampionStatsData.Snapshot(nullableInt(values, "cs"),
                            nullableInt(values, "total_gold"), nullableInt(values, "xp"),
                            nullableInt(values, "level")));
                }
                break;
            }
        }
        return new ChampionStatsData.MatchData(metrics, snapshots, available);
    }

    private static Map<TeamType, List<ChampionStatsData.Player>> byTeam(
            List<ChampionStatsData.Player> players) {
        Map<TeamType, List<ChampionStatsData.Player>> result = new HashMap<>();
        for (ChampionStatsData.Player player : players)
            result.computeIfAbsent(player.team(), ignored -> new ArrayList<>()).add(player);
        return result;
    }



    private static double durationMinutes(ChampionStatsData.Player player) {
        long duration = player.timeEnd() - player.timeStart();
        return duration > 0 ? duration / 60000d : 0;
    }



    private static ChampionStatsData.Player resolve(Object value, JSONObject refs,
                                                    Map<String, ChampionStatsData.Player> byPuuid) {
        if (value == null || value == JSONObject.NULL) return null;
        String key = String.valueOf(value);
        String puuid = refs == null ? key : refs.optString(key, key);
        return byPuuid.get(puuid);
    }

    private static Integer nullableInt(JSONObject object, String key) {
        return object.has(key) && !object.isNull(key) ? object.optInt(key) : null;
    }

    private static void setRelationValues(MatchupStats target, double[] values) {
        target.games = (long) values[MATCHES];
        target.wins = (long) values[WINS];
        target.goldDiff = (long) values[GOLD_DIFF_SUM];
        target.goldDiffGames = (long) values[GOLD_DIFF_GAMES];
        target.csDiff = (long) values[CS_DIFF_SUM];
        target.csDiffGames = (long) values[CS_DIFF_GAMES];
        target.soloKills = (long) values[SOLO_KILLS];
        target.kills = (long) values[KILLS];
        target.kp = values[KILL_PARTICIPATION_SUM];
        target.kpGames = (long) values[KILL_PARTICIPATION_GAMES];
        target.metricGames = (long) values[METRIC_GAMES];
        target.kdaSum = values[KDA_SUM];
        target.kdaGames = (long) values[MATCHUP_KDA_GAMES];
        target.goldPerMinuteSum = values[MATCHUP_GOLD_PER_MINUTE_SUM];
        target.goldPerMinuteGames = (long) values[MATCHUP_GOLD_PER_MINUTE_GAMES];
        target.deathShareSum = values[DEATH_SHARE_SUM];
        target.deathShareGames = (long) values[DEATH_SHARE_GAMES];
        target.xpDiff = (long) values[XP_DIFF_SUM];
        target.xpDiffGames = (long) values[XP_DIFF_GAMES];
        target.killDiff = (long) values[KILL_DIFF_SUM];
        target.killDiffGames = (long) values[KILL_DIFF_GAMES];
        target.levelDiff = (long) values[LEVEL_DIFF_SUM];
        target.levelDiffGames = (long) values[LEVEL_DIFF_GAMES];
        target.plateDiff = (long) values[PLATE_DIFF_SUM];
        target.plateDiffGames = (long) values[PLATE_DIFF_GAMES];
    }

    private static <T extends Enum<T>> T enumValue(String value, Class<T> type) {
        if (value == null || value.isBlank()) return null;
        try { return Enum.valueOf(type, value); }
        catch (IllegalArgumentException ignored) { return null; }
    }


    // assemble(RawProjection) removed — new flow uses direct Leaf

    record RawProjection(
        Filter filter,
        int totalGames,
        int banGames,
        Map<Integer, int[]> pickWin,
        Map<Integer, int[]> banCount,
        Map<Integer, double[]> metricsRaw,
        Map<Integer, Map<Integer, double[]>> matchupRaw,
        Map<Integer, Map<ChampionStatsData.SynergyKey, double[]>> synergyRaw,
        Map<Integer, Map<String, int[]>> powerCurveRaw,
        Map<Integer, Map<String, int[]>> arenaSynergies,
        Map<Integer, Map<String, int[]>> arenaSubteams,
        Map<Integer, Map<String, int[]>> arenaSubteamIds,
        Map<Integer, Map<String, Integer>> arenaPlacements
    ) {}

    static final class RawMatrix {

        private static final int LANE_BITS = 4;
        private static final int POWER_BITS = 3;
        private static final int CHAMPION_BITS = 24;
        private static final int CHAMPION_MASK = (1 << CHAMPION_BITS) - 1;

        private final Int2ObjectOpenHashMap<RawBucket> buckets = new Int2ObjectOpenHashMap<>();
        private final Int2IntOpenHashMap championIndexes = new Int2IntOpenHashMap();
        private final IntArrayList championIds = new IntArrayList();
        private int sequence;

        RawMatrix() {
            championIndexes.defaultReturnValue(0);
            championIds.add(0);
        }

        long totalGames() {
            long total = 0L;
            for (RawBucket bucket : buckets.values())
                total += bucket.totalGames;
            return total;
        }

        List<Document> snapshot() {
            return ChampionAccumulatorState.write(output -> {
                output.writeInt(sequence);
                output.writeInt(championIds.size() - 1);
                for (int index = 1; index < championIds.size(); index++)
                    output.writeInt(championIds.getInt(index));
                output.writeInt(buckets.size());
                for (RawBucket bucket : buckets.values())
                    bucket.write(output);
            });
        }

        static RawMatrix restore(List<Document> parts) {
            return ChampionAccumulatorState.read(parts, input -> {
                RawMatrix matrix = new RawMatrix();
                matrix.sequence = ChampionAccumulatorState.count(input);
                int champions = ChampionAccumulatorState.count(input);
                for (int index = 1; index <= champions; index++) {
                    if (matrix.index(input.readInt()) != index)
                        throw new IOException("Duplicate champion in matrix state");
                }
                int buckets = ChampionAccumulatorState.count(input);
                for (int index = 0; index < buckets; index++) {
                    RawBucket bucket = RawBucket.read(input);
                    int key = regionCode(bucket.region) << 8 | rankCode(bucket.rank);
                    if (matrix.buckets.put(key, bucket) != null)
                        throw new IOException("Duplicate bucket in champion matrix state");
                }
                return matrix;
            });
        }

        void merge(RawMatrix source) {
            int[] indexes = new int[source.championIds.size()];
            for (int index = 1; index < indexes.length; index++)
                indexes[index] = index(source.championIds.getInt(index));
            int laneMask = (1 << LANE_BITS) - 1;
            int powerMask = (1 << POWER_BITS) - 1;
            LongUnaryOperator player = key -> playerKey(indexes[(int) (key >>> LANE_BITS)], (int) (key & laneMask));
            LongUnaryOperator pair = key -> packedPair(indexes[(int) (key >>> 28)],
                indexes[(int) ((key >>> LANE_BITS) & CHAMPION_MASK)], (int) (key & laneMask));
            LongUnaryOperator synergy = key -> synergyKey(indexes[(int) (key >>> 32)],
                (int) ((key >>> LANE_BITS) & laneMask), indexes[(int) ((key >>> 8) & CHAMPION_MASK)], (int) (key & laneMask));
            LongUnaryOperator power = key -> (player.applyAsLong(key >>> POWER_BITS) << POWER_BITS) | (key & powerMask);
            for (Int2ObjectMap.Entry<RawBucket> entry : source.buckets.int2ObjectEntrySet()) {
                RawBucket bucket = entry.getValue();
                buckets.computeIfAbsent(entry.getIntKey(), ignored -> new RawBucket(bucket.region, bucket.rank))
                    .merge(bucket, player, pair, synergy, power, sequence);
            }
            sequence += source.sequence;
        }

        void addBase(ChampionStatsData.Game game, ChampionStatsData.MatchMeta metadata) {
            RawBucket bucket = bucket(metadata);
            bucket.totalGames++;
            if (game.bans() != null && !game.bans().isEmpty()) bucket.banGames++;
            addBans(bucket, game.bans());

            for (ChampionStatsData.Player player : game.players()) {
                long key = playerKey(index(player.champion()), laneCode(player.lane()));
                bucket.markPlayer(key, sequence++);
                int[] pickWin = ints(bucket.pickWin, key, 2);
                pickWin[0]++;
                if (player.win()) pickWin[1]++;
                addMetrics(bucket, key, player, false, game.data());
                addPowerCurve(bucket, key, player);
                if (metadata.queue() == GameQueueType.CHERRY)
                    addArenaPlacement(bucket, player.champion(), player.subTeamPlacement());
            }

            if (metadata.queue() == GameQueueType.CHERRY) {
                addArenaRelations(bucket, game.players());
                return;
            }
            Map<TeamType, List<ChampionStatsData.Player>> teams = byTeam(game.players());
            List<List<ChampionStatsData.Player>> sides = new ArrayList<>(teams.values());
            if (sides.size() == 2) {
                addMatchups(bucket, sides.get(0), sides.get(1), game.data(), false);
                addMatchups(bucket, sides.get(1), sides.get(0), game.data(), false);
            }
            addSynergies(bucket, game.players(), teams, game.data(), false);
        }

        void addEvents(ChampionStatsData.Game game, ChampionStatsData.MatchMeta metadata) {
            RawBucket bucket = bucket(metadata);
            for (ChampionStatsData.Player player : game.players()) {
                long key = playerKey(index(player.champion()), laneCode(player.lane()));
                addMetrics(bucket, key, player, true, game.data());
            }
            if (metadata.queue() == GameQueueType.CHERRY)
                return;
            Map<TeamType, List<ChampionStatsData.Player>> teams = byTeam(game.players());
            List<List<ChampionStatsData.Player>> sides = new ArrayList<>(teams.values());
            if (sides.size() == 2) {
                addMatchups(bucket, sides.get(0), sides.get(1), game.data(), true);
                addMatchups(bucket, sides.get(1), sides.get(0), game.data(), true);
            }
            addSynergies(bucket, game.players(), teams, game.data(), true);
        }

        RawProjection project(Filter filter) {
            RawBucket rollup = new RawBucket(null, null);
            for (RawBucket bucket : buckets.values()) if (matches(filter, bucket)) rollup.merge(bucket);

            Map<Integer, int[]> pickWin = new LinkedHashMap<>();
            Map<Integer, Map<Integer, double[]>> matchupAccum = new LinkedHashMap<>();
            Map<Integer, Map<ChampionStatsData.SynergyKey, double[]>> synergyAccum = new HashMap<>();
            Map<Integer, double[]> metricAccum = new HashMap<>();
            Map<Integer, Map<String, int[]>> powerCurveAccum = new HashMap<>();

            for (long key : orderedKeys(rollup, filter.lane())) {
                int champion = champion(key);
                int[] values = rollup.pickWin.get(key);
                merge(pickWin, champion, values, 2);
            }
            for (var entry : rollup.metrics.long2ObjectEntrySet()) {
                long key = entry.getLongKey();
                if (!matchesLane(key, filter.lane())) continue;
                merge(metricAccum, champion(key), entry.getValue(), METRIC_VALUE_SIZE);
            }
            for (var entry : rollup.powerCurve.long2ObjectEntrySet()) {
                long playerKey = entry.getLongKey() >>> POWER_BITS;
                if (!matchesLane(playerKey, filter.lane())) continue;
                String duration = POWER_BUCKETS.get((int) (entry.getLongKey() & ((1 << POWER_BITS) - 1)));
                merge(powerCurveAccum.computeIfAbsent(champion(playerKey), ignored -> new LinkedHashMap<>()),
                    duration, entry.getValue(), 2);
            }
            for (long key : orderedPackedPairs(rollup, filter.lane())) {
                if (!matchesLane(key, filter.lane())) continue;
                int champion = matchupChampion(key);
                int opponent = matchupOpponent(key);
                merge(matchupAccum.computeIfAbsent(champion, ignored -> new LinkedHashMap<>()), opponent,
                    rollup.matchups.get(key), MATCHUP_VALUE_SIZE);
            }
            for (var entry : rollup.synergies.long2ObjectEntrySet()) {
                long key = entry.getLongKey();
                if (!matchesSynergyLane(key, filter.lane())) continue;
                int champion = synergyChampion(key);
                ChampionStatsData.SynergyKey synergy = new ChampionStatsData.SynergyKey(
                    synergyAlly(key), synergyAllyLane(key));
                merge(synergyAccum.computeIfAbsent(champion, ignored -> new HashMap<>()), synergy,
                    entry.getValue(), MATCHUP_VALUE_SIZE);
            }

            Map<Integer, int[]> banCount = toJavaMap(rollup.banCount);
            return new RawProjection(filter, rollup.totalGames, rollup.banGames, pickWin,
                banCount, metricAccum, matchupAccum, synergyAccum, powerCurveAccum,
                rollup.arenaSynergies, rollup.arenaSubteams, rollup.arenaSubteamIds, rollup.arenaPlacements);
        }

        private void addArenaRelations(RawBucket bucket, List<ChampionStatsData.Player> players) {
            Map<Integer, List<ChampionStatsData.Player>> teams = new HashMap<>();
            for (ChampionStatsData.Player player : players) if (player.subTeam() > 0)
                teams.computeIfAbsent(player.subTeam(), ignored -> new ArrayList<>()).add(player);
            for (Map.Entry<Integer, List<ChampionStatsData.Player>> entry : teams.entrySet()) {
                int subteamId = entry.getKey();
                List<ChampionStatsData.Player> team = entry.getValue();
                for (ChampionStatsData.Player player : team)
                    addArenaCount(bucket.arenaSubteamIds, player.champion(), String.valueOf(subteamId), player.win());
                if (team.size() != 2 && team.size() != 3) continue;
                for (ChampionStatsData.Player player : team) {
                    List<Integer> allies = new ArrayList<>();
                    for (ChampionStatsData.Player ally : team) if (ally != player) allies.add(ally.champion());
                    if (allies.size() != team.size() - 1 || allies.contains(0)) continue;
                    allies.sort(Integer::compareTo);
                    addArenaCount(bucket.arenaSynergies, player.champion(), BuildUtils.joinInts(allies), player.win());
                    addArenaCount(bucket.arenaSubteams, player.champion(), String.valueOf(team.size()), player.win());
                }
            }
        }

        private static void addArenaCount(Map<Integer, Map<String, int[]>> target, int champion, String key, boolean win) {
            int[] count = target.computeIfAbsent(champion, ignored -> new HashMap<>())
                .computeIfAbsent(key, ignored -> new int[2]);
            count[0]++;
            if (win) count[1]++;
        }

        private static void addArenaPlacement(RawBucket bucket, int champion, int placement) {
            String key = String.valueOf(placement);
            if (placement <= 0 || !ChampionStatsDocument.ARENA_PLACEMENTS.contains(key)) return;
            bucket.arenaPlacements.computeIfAbsent(champion, ignored -> new HashMap<>())
                .merge(key, 1, Integer::sum);
        }

        private void addMatchups(RawBucket bucket, List<ChampionStatsData.Player> team,
                                 List<ChampionStatsData.Player> enemies, ChampionStatsData.MatchData data,
                                 boolean events) {
            for (ChampionStatsData.Player player : team) {
                if (player.lane() == null) continue;
                int playerIndex = index(player.champion());
                int playerLane = laneCode(player.lane());
                for (ChampionStatsData.Player opponent : enemies) {
                    if (opponent.lane() != player.lane() || opponent.champion() == player.champion()) continue;
                    long key = packedPair(playerIndex, index(opponent.champion()), playerLane);
                    double[] value = doubles(bucket.matchups, key, MATCHUP_VALUE_SIZE);
                    if (!events) {
                        bucket.markMatchup(key, sequence++);
                        value[MATCHES]++;
                        if (player.win()) value[WINS]++;
                        addOverallMetrics(value, player);
                        continue;
                    }
                    ChampionStatsData.Snapshot playerSnapshot = data.snapshots().get(player.puuid());
                    ChampionStatsData.Snapshot opponentSnapshot = data.snapshots().get(opponent.puuid());
                    if (playerSnapshot != null && opponentSnapshot != null) {
                        if (playerSnapshot.gold() != null && opponentSnapshot.gold() != null) {
                            value[GOLD_DIFF_SUM] += playerSnapshot.gold() - opponentSnapshot.gold();
                            value[GOLD_DIFF_GAMES]++;
                        }
                        if (playerSnapshot.cs() != null && opponentSnapshot.cs() != null) {
                            value[CS_DIFF_SUM] += playerSnapshot.cs() - opponentSnapshot.cs();
                            value[CS_DIFF_GAMES]++;
                        }
                        if (playerSnapshot.xp() != null && opponentSnapshot.xp() != null) {
                            value[XP_DIFF_SUM] += playerSnapshot.xp() - opponentSnapshot.xp();
                            value[XP_DIFF_GAMES]++;
                        }
                        if (playerSnapshot.level() != null && opponentSnapshot.level() != null) {
                            value[LEVEL_DIFF_SUM] += playerSnapshot.level() - opponentSnapshot.level();
                            value[LEVEL_DIFF_GAMES]++;
                        }
                    }
                    ChampionStatsData.EventMetric metric = data.eventMetrics().get(player.puuid());
                    ChampionStatsData.EventMetric opponentMetric = data.eventMetrics().get(opponent.puuid());
                    if (metric == null || opponentMetric == null || !metric.available() || !opponentMetric.available()) continue;
                    value[METRIC_GAMES]++;
                    value[SOLO_KILLS] += metric.soloKills();
                    value[KILLS] += metric.kills();
                    value[KILL_DIFF_SUM] += metric.killsAt15() - opponentMetric.killsAt15();
                    value[KILL_DIFF_GAMES]++;
                    value[PLATE_DIFF_SUM] += metric.platesAt15() - opponentMetric.platesAt15();
                    value[PLATE_DIFF_GAMES]++;
                    if (metric.enemyTeamKills() > 0) {
                        value[DEATH_SHARE_SUM] += (double) metric.deaths() / metric.enemyTeamKills();
                        value[DEATH_SHARE_GAMES]++;
                    }
                    if (metric.teamKills() > 0) {
                        value[KILL_PARTICIPATION_SUM] += (double) (metric.kills() + metric.assists()) / metric.teamKills();
                        value[KILL_PARTICIPATION_GAMES]++;
                    }
                }
            }
        }

        private void addSynergies(RawBucket bucket, List<ChampionStatsData.Player> players,
                                  Map<TeamType, List<ChampionStatsData.Player>> teams,
                                  ChampionStatsData.MatchData data, boolean events) {
            for (ChampionStatsData.Player player : players) {
                int playerIndex = index(player.champion());
                int playerLane = laneCode(player.lane());
                for (ChampionStatsData.Player ally : teams.getOrDefault(player.team(), List.of())) {
                    if (ally == player || !LaneTypeUtils.isDuo(player.lane(), ally.lane()) || player.champion() == ally.champion()) continue;
                    long key = synergyKey(playerIndex, playerLane, index(ally.champion()), laneCode(ally.lane()));
                    double[] value = doubles(bucket.synergies, key, MATCHUP_VALUE_SIZE);
                    if (!events) {
                        value[MATCHES]++;
                        if (player.win()) value[WINS]++;
                        addOverallMetrics(value, player);
                        continue;
                    }
                    List<ChampionStatsData.Player> enemies = teams.getOrDefault(
                        player.team() == TeamType.BLUE ? TeamType.RED : TeamType.BLUE, List.of());
                    ChampionStatsData.Player opponent = null;
                    ChampionStatsData.Player opponentAlly = null;
                    for (ChampionStatsData.Player enemy : enemies) {
                        if (enemy.lane() == player.lane()) opponent = enemy;
                        if (enemy.lane() == ally.lane()) opponentAlly = enemy;
                    }
                    if (opponent == null || opponentAlly == null) continue;
                    ChampionStatsData.Snapshot own = data.snapshots().get(player.puuid());
                    ChampionStatsData.Snapshot ownAlly = data.snapshots().get(ally.puuid());
                    ChampionStatsData.Snapshot enemy = data.snapshots().get(opponent.puuid());
                    ChampionStatsData.Snapshot enemyAlly = data.snapshots().get(opponentAlly.puuid());
                    if (own != null && ownAlly != null && enemy != null && enemyAlly != null) {
                        if (own.gold() != null && ownAlly.gold() != null && enemy.gold() != null && enemyAlly.gold() != null) {
                            value[GOLD_DIFF_SUM] += own.gold() + ownAlly.gold() - enemy.gold() - enemyAlly.gold();
                            value[GOLD_DIFF_GAMES]++;
                        }
                        if (own.cs() != null && ownAlly.cs() != null && enemy.cs() != null && enemyAlly.cs() != null) {
                            value[CS_DIFF_SUM] += own.cs() + ownAlly.cs() - enemy.cs() - enemyAlly.cs();
                            value[CS_DIFF_GAMES]++;
                        }
                        if (own.xp() != null && ownAlly.xp() != null && enemy.xp() != null && enemyAlly.xp() != null) {
                            value[XP_DIFF_SUM] += own.xp() + ownAlly.xp() - enemy.xp() - enemyAlly.xp();
                            value[XP_DIFF_GAMES]++;
                        }
                        if (own.level() != null && ownAlly.level() != null && enemy.level() != null && enemyAlly.level() != null) {
                            value[LEVEL_DIFF_SUM] += own.level() + ownAlly.level() - enemy.level() - enemyAlly.level();
                            value[LEVEL_DIFF_GAMES]++;
                        }
                    }
                    ChampionStatsData.EventMetric ownMetric = data.eventMetrics().get(player.puuid());
                    ChampionStatsData.EventMetric allyMetric = data.eventMetrics().get(ally.puuid());
                    ChampionStatsData.EventMetric enemyMetric = data.eventMetrics().get(opponent.puuid());
                    ChampionStatsData.EventMetric enemyAllyMetric = data.eventMetrics().get(opponentAlly.puuid());
                    if (ownMetric != null && allyMetric != null && enemyMetric != null && enemyAllyMetric != null
                            && ownMetric.available() && allyMetric.available() && enemyMetric.available() && enemyAllyMetric.available()) {
                        value[METRIC_GAMES]++;
                        value[KILL_DIFF_SUM] += ownMetric.killsAt15() + allyMetric.killsAt15()
                            - enemyMetric.killsAt15() - enemyAllyMetric.killsAt15();
                        value[KILL_DIFF_GAMES]++;
                        value[PLATE_DIFF_SUM] += ownMetric.platesAt15() - enemyMetric.platesAt15();
                        value[PLATE_DIFF_GAMES]++;
                        if (ownMetric.teamKills() > 0) {
                            value[KILL_PARTICIPATION_SUM] += (double) (ownMetric.kills() + ownMetric.assists()) / ownMetric.teamKills();
                            value[KILL_PARTICIPATION_GAMES]++;
                        }
                        if (ownMetric.enemyTeamKills() > 0) {
                            value[DEATH_SHARE_SUM] += (double) ownMetric.deaths() / ownMetric.enemyTeamKills();
                            value[DEATH_SHARE_GAMES]++;
                        }
                    }
                }
            }
        }

        private void addOverallMetrics(double[] value, ChampionStatsData.Player player) {
            int[] kda = KdaUtils.parse(player.kda());
            double kdaValue = kda[1] == 0 ? kda[0] + kda[2] : (double) (kda[0] + kda[2]) / kda[1];
            value[KDA_SUM] += kdaValue;
            value[MATCHUP_KDA_GAMES]++;
            double minutes = durationMinutes(player);
            if (minutes > 0 && player.gold() != null) {
                value[MATCHUP_GOLD_PER_MINUTE_SUM] += player.gold() / minutes;
                value[MATCHUP_GOLD_PER_MINUTE_GAMES]++;
            }
        }

        private void addMetrics(RawBucket bucket, long key, ChampionStatsData.Player player,
                                boolean events, ChampionStatsData.MatchData data) {
            double[] value = doubles(bucket.metrics, key, METRIC_VALUE_SIZE);
            if (!events) {
                if (player.kda() != null) {
                    int[] kda = KdaUtils.parse(player.kda());
                    value[KDA_KILLS] += kda[0]; value[KDA_DEATHS] += kda[1]; value[KDA_ASSISTS] += kda[2]; value[KDA_GAMES]++;
                }
                double minutes = durationMinutes(player);
                if (player.cs() != null && minutes != 0) { value[CS_PER_MINUTE_SUM] += player.cs() / minutes; value[CS_PER_MINUTE_GAMES]++; }
                if (player.gold() != null && minutes != 0) { value[GOLD_PER_MINUTE_SUM] += player.gold() / minutes; value[GOLD_PER_MINUTE_GAMES]++; }
                return;
            }
            ChampionStatsData.EventMetric metric = data.eventMetrics().get(player.puuid());
            if (metric != null && metric.available()) value[EVENT_GAMES]++;
        }

        private void addPowerCurve(RawBucket bucket, long key, ChampionStatsData.Player player) {
            long duration = player.timeEnd() - player.timeStart();
            if (duration <= 0) return;
            long minutes = duration / 60000;
            int power = minutes <= 15 ? 0 : minutes <= 25 ? 1 : minutes <= 35 ? 2 : minutes <= 45 ? 3 : 4;
            int[] value = ints(bucket.powerCurve, (key << POWER_BITS) | power, 2);
            value[0]++;
            if (player.win()) value[1]++;
        }

        private void addBans(RawBucket bucket, Map<String, Object> bans) {
            if (bans == null) return;
            for (Object value : bans.values()) {
                if (!(value instanceof List<?> champions)) continue;
                for (Object item : champions) if (item instanceof Number number && number.intValue() != 0)
                    bucket.banCount.addTo(number.intValue(), 1);
            }
        }

        private RawBucket bucket(ChampionStatsData.MatchMeta metadata) {
            int key = regionCode(metadata.region()) << 8 | rankCode(metadata.rank());
            RawBucket result = buckets.get(key);
            if (result == null) {
                result = new RawBucket(metadata.region(), metadata.rank());
                buckets.put(key, result);
            }
            return result;
        }

        private boolean matches(Filter filter, RawBucket bucket) {
            if (filter.region() != null && filter.region() != bucket.region) return false;
            if (filter.rank() == null) return true;
            if (bucket.rank == null) return false;
            return filter.rankBehavior() == Filter.RankBehavior.EXACT
                ? bucket.rank == filter.rank()
                : bucket.rank.ordinal() <= filter.rank().ordinal();
        }

        private int index(int champion) {
            int index = championIndexes.get(champion);
            if (index != 0) return index;
            index = championIds.size();
            if (index > CHAMPION_MASK) throw new IllegalStateException("Champion index exceeds long key capacity");
            championIndexes.put(champion, index);
            championIds.add(champion);
            return index;
        }

        private List<Long> orderedKeys(RawBucket bucket, LaneType lane) {
            List<Long> keys = new ArrayList<>();
            for (long value : bucket.pickWin.keySet()) {
                if (matchesLane(value, lane)) keys.add(value);
            }
            keys.sort(Comparator.comparingInt(value -> bucket.playerOrder.get(value.longValue())));
            return keys;
        }

        private List<Long> orderedPackedPairs(RawBucket bucket, LaneType lane) {
            List<Long> keys = new ArrayList<>();
            for (long key : bucket.matchups.keySet()) if (matchesLane(key, lane)) keys.add(key);
            keys.sort(Comparator.comparingInt(value -> bucket.matchupOrder.get(value.longValue())));
            return keys;
        }

        private boolean matchesLane(long key, LaneType lane) {
            return lane == null || laneCode(lane) == (int) (key & ((1 << LANE_BITS) - 1));
        }

        private boolean matchesSynergyLane(long key, LaneType lane) {
            return lane == null || laneCode(lane) == (int) ((key >>> LANE_BITS) & ((1 << LANE_BITS) - 1));
        }

        private int champion(long playerKey) { return championIds.getInt((int) (playerKey >>> LANE_BITS)); }
        private int matchupChampion(long key) { return championIds.getInt((int) (key >>> 28)); }
        private int matchupOpponent(long key) { return championIds.getInt((int) ((key >>> LANE_BITS) & CHAMPION_MASK)); }
        private int synergyChampion(long key) { return championIds.getInt((int) (key >>> 32)); }
        private int synergyAlly(long key) { return championIds.getInt((int) ((key >>> 8) & CHAMPION_MASK)); }
        private LaneType synergyAllyLane(long key) { return lane((int) (key & ((1 << LANE_BITS) - 1))); }

        private static long playerKey(int champion, int lane) { return ((long) champion << LANE_BITS) | lane; }
        private static long packedPair(int champion, int opponent, int lane) { return ((long) champion << 28) | ((long) opponent << LANE_BITS) | lane; }
        private static long synergyKey(int champion, int lane, int ally, int allyLane) {
            return ((long) champion << 32) | ((long) ally << 8) | ((long) lane << LANE_BITS) | allyLane;
        }

        private static int[] ints(Long2ObjectOpenHashMap<int[]> values, long key, int size) {
            int[] result = values.get(key);
            if (result == null) { result = new int[size]; values.put(key, result); }
            return result;
        }

        private static double[] doubles(Long2ObjectOpenHashMap<double[]> values, long key, int size) {
            double[] result = values.get(key);
            if (result == null) { result = new double[size]; values.put(key, result); }
            return result;
        }

        private static <K> void merge(Map<K, int[]> values, K key, int[] source, int size) {
            int[] target = values.computeIfAbsent(key, ignored -> new int[size]);
            for (int index = 0; index < size; index++) target[index] += source[index];
        }

        private static <K> void merge(Map<K, double[]> values, K key, double[] source, int size) {
            double[] target = values.computeIfAbsent(key, ignored -> new double[size]);
            for (int index = 0; index < size; index++) target[index] += source[index];
        }

        private static Map<Integer, int[]> toJavaMap(Int2IntOpenHashMap values) {
            Map<Integer, int[]> result = new HashMap<>();
            for (var entry : values.int2IntEntrySet()) result.put(entry.getIntKey(), new int[]{entry.getIntValue()});
            return result;
        }

        private static int regionCode(no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard region) {
            if (region == null) return 0;
            return switch (region.name()) {
                case "EUW1" -> 1; case "NA1" -> 2; case "KR" -> 3; case "EUN1" -> 4; case "JP1" -> 5;
                case "BR1" -> 6; case "LA1" -> 7; case "LA2" -> 8; case "TR1" -> 9; case "RU" -> 10;
                case "OC1" -> 11; case "VN2" -> 12; case "SG2" -> 13; case "TW2" -> 14; case "ME1" -> 15;
                default -> 16;
            };
        }

        private static int rankCode(no.stelar7.api.r4j.basic.constants.types.lol.TierType rank) {
            if (rank == null) return 0;
            return switch (rank.name()) {
                case "CHALLENGER" -> 1; case "GRANDMASTER" -> 2; case "MASTER" -> 3; case "DIAMOND" -> 4;
                case "EMERALD" -> 5; case "PLATINUM" -> 6; case "GOLD" -> 7; case "SILVER" -> 8;
                case "BRONZE" -> 9; case "IRON" -> 10; default -> 11;
            };
        }

        private static int laneCode(LaneType lane) {
            if (lane == null) return 0;
            return switch (lane.name()) {
                case "TOP" -> 1; case "JUNGLE" -> 2; case "MID" -> 3; case "BOT" -> 4; case "UTILITY" -> 5;
                case "NONE" -> 6; default -> 7;
            };
        }

        private static LaneType lane(int code) {
            return switch (code) {
                case 1 -> LaneType.TOP; case 2 -> LaneType.JUNGLE; case 3 -> LaneType.MID;
                case 4 -> LaneType.BOT; case 5 -> LaneType.UTILITY; case 6 -> LaneType.NONE;
                default -> null;
            };
        }

        private void clear() {
            for (RawBucket bucket : buckets.values()) bucket.clear();
            buckets.clear(); championIndexes.clear(); championIds.clear();
            sequence = 0;
        }
    }

    private static final class RawBucket {
        private final LeagueShard region;
        private final TierType rank;
        private int totalGames;
        private int banGames;
        private final Int2IntOpenHashMap banCount = new Int2IntOpenHashMap();
        private final Long2ObjectOpenHashMap<int[]> pickWin = new Long2ObjectOpenHashMap<>();
        private final Long2IntOpenHashMap playerOrder = new Long2IntOpenHashMap();
        private final Long2IntOpenHashMap matchupOrder = new Long2IntOpenHashMap();
        private final Long2ObjectOpenHashMap<double[]> metrics = new Long2ObjectOpenHashMap<>();
        private final Long2ObjectOpenHashMap<int[]> powerCurve = new Long2ObjectOpenHashMap<>();
        private final Long2ObjectOpenHashMap<double[]> matchups = new Long2ObjectOpenHashMap<>();
        private final Long2ObjectOpenHashMap<double[]> synergies = new Long2ObjectOpenHashMap<>();
        private final Map<Integer, Map<String, int[]>> arenaSynergies = new HashMap<>();
        private final Map<Integer, Map<String, int[]>> arenaSubteams = new HashMap<>();
        private final Map<Integer, Map<String, int[]>> arenaSubteamIds = new HashMap<>();
        private final Map<Integer, Map<String, Integer>> arenaPlacements = new HashMap<>();

        private RawBucket(LeagueShard region, TierType rank) {
            this.region = region;
            this.rank = rank;
            playerOrder.defaultReturnValue(Integer.MAX_VALUE);
            matchupOrder.defaultReturnValue(Integer.MAX_VALUE);
        }

        private void write(DataOutputStream output) throws IOException {
            output.writeUTF(region == null ? "" : region.name());
            output.writeUTF(rank == null ? "" : rank.name());
            output.writeInt(totalGames);
            output.writeInt(banGames);
            output.writeInt(banCount.size());
            for (Int2IntMap.Entry entry : banCount.int2IntEntrySet()) {
                output.writeInt(entry.getIntKey());
                output.writeInt(entry.getIntValue());
            }
            writeOrder(output, playerOrder);
            writeOrder(output, matchupOrder);
            writeRows(output, pickWin, RawBucket::writeInts);
            writeRows(output, metrics, RawBucket::writeDoubles);
            writeRows(output, powerCurve, RawBucket::writeInts);
            writeRows(output, matchups, RawBucket::writeDoubles);
            writeRows(output, synergies, RawBucket::writeDoubles);
            writeArena(output, arenaSynergies, RawBucket::writeInts);
            writeArena(output, arenaSubteams, RawBucket::writeInts);
            writeArena(output, arenaSubteamIds, RawBucket::writeInts);
            writeArena(output, arenaPlacements, DataOutputStream::writeInt);
        }

        private static RawBucket read(DataInputStream input) throws IOException {
            String region = input.readUTF();
            String rank = input.readUTF();
            RawBucket bucket = new RawBucket(region.isEmpty() ? null : LeagueShard.valueOf(region),
                rank.isEmpty() ? null : TierType.valueOf(rank));
            bucket.totalGames = ChampionAccumulatorState.count(input);
            bucket.banGames = ChampionAccumulatorState.count(input);
            for (int remaining = ChampionAccumulatorState.count(input); remaining > 0; remaining--)
                bucket.banCount.put(input.readInt(), input.readInt());
            readOrder(input, bucket.playerOrder);
            readOrder(input, bucket.matchupOrder);
            readRows(input, bucket.pickWin, RawBucket::readPair);
            readRows(input, bucket.metrics, data -> readDoubles(data, METRIC_VALUE_SIZE));
            readRows(input, bucket.powerCurve, RawBucket::readPair);
            readRows(input, bucket.matchups, data -> readDoubles(data, MATCHUP_VALUE_SIZE));
            readRows(input, bucket.synergies, data -> readDoubles(data, MATCHUP_VALUE_SIZE));
            readArena(input, bucket.arenaSynergies, RawBucket::readPair);
            readArena(input, bucket.arenaSubteams, RawBucket::readPair);
            readArena(input, bucket.arenaSubteamIds, RawBucket::readPair);
            readArena(input, bucket.arenaPlacements, DataInputStream::readInt);
            return bucket;
        }

        private static void writeOrder(DataOutputStream output, Long2IntOpenHashMap order) throws IOException {
            output.writeInt(order.size());
            for (Long2IntMap.Entry entry : order.long2IntEntrySet()) {
                output.writeLong(entry.getLongKey());
                output.writeInt(entry.getIntValue());
            }
        }

        private static void readOrder(DataInputStream input, Long2IntOpenHashMap order) throws IOException {
            for (int remaining = ChampionAccumulatorState.count(input); remaining > 0; remaining--)
                order.put(input.readLong(), input.readInt());
        }

        private static <T> void writeRows(DataOutputStream output, Long2ObjectOpenHashMap<T> rows,
                ChampionAccumulatorState.ValueWriter<T> writer) throws IOException {
            output.writeInt(rows.size());
            for (Long2ObjectMap.Entry<T> entry : rows.long2ObjectEntrySet()) {
                output.writeLong(entry.getLongKey());
                writer.write(output, entry.getValue());
            }
        }

        private static <T> void readRows(DataInputStream input, Long2ObjectOpenHashMap<T> rows,
                ChampionAccumulatorState.Reader<T> reader) throws IOException {
            for (int remaining = ChampionAccumulatorState.count(input); remaining > 0; remaining--)
                rows.put(input.readLong(), reader.read(input));
        }

        private static <T> void writeArena(DataOutputStream output, Map<Integer, Map<String, T>> rows,
                ChampionAccumulatorState.ValueWriter<T> writer) throws IOException {
            output.writeInt(rows.size());
            for (Map.Entry<Integer, Map<String, T>> champion : rows.entrySet()) {
                output.writeInt(champion.getKey());
                output.writeInt(champion.getValue().size());
                for (Map.Entry<String, T> row : champion.getValue().entrySet()) {
                    output.writeUTF(row.getKey());
                    writer.write(output, row.getValue());
                }
            }
        }

        private static <T> void readArena(DataInputStream input, Map<Integer, Map<String, T>> rows,
                ChampionAccumulatorState.Reader<T> reader) throws IOException {
            for (int champions = ChampionAccumulatorState.count(input); champions > 0; champions--) {
                int champion = input.readInt();
                Map<String, T> values = new HashMap<>();
                for (int count = ChampionAccumulatorState.count(input); count > 0; count--)
                    values.put(input.readUTF(), reader.read(input));
                rows.put(champion, values);
            }
        }

        private static void writeInts(DataOutputStream output, int[] values) throws IOException {
            for (int value : values)
                output.writeInt(value);
        }

        private static int[] readPair(DataInputStream input) throws IOException {
            return new int[]{input.readInt(), input.readInt()};
        }

        private static void writeDoubles(DataOutputStream output, double[] values) throws IOException {
            for (double value : values)
                output.writeDouble(value);
        }

        private static double[] readDoubles(DataInputStream input, int size) throws IOException {
            double[] values = new double[size];
            for (int index = 0; index < size; index++)
                values[index] = input.readDouble();
            return values;
        }

        private void merge(RawBucket source) {
            LongUnaryOperator identity = LongUnaryOperator.identity();
            merge(source, identity, identity, identity, identity, 0);
        }

        private void merge(RawBucket source, LongUnaryOperator player, LongUnaryOperator pair,
                LongUnaryOperator synergy, LongUnaryOperator power, int orderOffset) {
            totalGames += source.totalGames;
            banGames += source.banGames;
            for (var entry : source.banCount.int2IntEntrySet()) banCount.addTo(entry.getIntKey(), entry.getIntValue());
            for (var entry : source.playerOrder.long2IntEntrySet()) {
                long key = player.applyAsLong(entry.getLongKey());
                int order = entry.getIntValue() + orderOffset;
                if (order < playerOrder.get(key)) playerOrder.put(key, order);
            }
            for (var entry : source.matchupOrder.long2IntEntrySet()) {
                long key = pair.applyAsLong(entry.getLongKey());
                int order = entry.getIntValue() + orderOffset;
                if (order < matchupOrder.get(key)) matchupOrder.put(key, order);
            }
            mergeInts(pickWin, source.pickWin, player);
            mergeDoubles(metrics, source.metrics, player);
            mergeInts(powerCurve, source.powerCurve, power);
            mergeDoubles(matchups, source.matchups, pair);
            mergeDoubles(synergies, source.synergies, synergy);
            mergeArenaCounts(arenaSynergies, source.arenaSynergies);
            mergeArenaCounts(arenaSubteams, source.arenaSubteams);
            mergeArenaCounts(arenaSubteamIds, source.arenaSubteamIds);
            mergeArenaPlacements(arenaPlacements, source.arenaPlacements);
        }

        private static void mergeArenaCounts(Map<Integer, Map<String, int[]>> target,
                Map<Integer, Map<String, int[]>> source) {
            for (var champion : source.entrySet()) {
                Map<String, int[]> values = target.computeIfAbsent(champion.getKey(), ignored -> new HashMap<>());
                for (var entry : champion.getValue().entrySet()) {
                    int[] count = values.computeIfAbsent(entry.getKey(), ignored -> new int[2]);
                    count[0] += entry.getValue()[0];
                    count[1] += entry.getValue()[1];
                }
            }
        }

        private static void mergeArenaPlacements(Map<Integer, Map<String, Integer>> target,
                Map<Integer, Map<String, Integer>> source) {
            for (var champion : source.entrySet()) {
                Map<String, Integer> values = target.computeIfAbsent(champion.getKey(), ignored -> new HashMap<>());
                for (var entry : champion.getValue().entrySet())
                    values.merge(entry.getKey(), entry.getValue(), Integer::sum);
            }
        }

        private void markPlayer(long key, int order) {
            if (!playerOrder.containsKey(key)) playerOrder.put(key, order);
        }

        private void markMatchup(long key, int order) {
            if (!matchupOrder.containsKey(key)) matchupOrder.put(key, order);
        }

        private static void mergeInts(Long2ObjectOpenHashMap<int[]> target,
                Long2ObjectOpenHashMap<int[]> source, LongUnaryOperator remap) {
            for (var entry : source.long2ObjectEntrySet()) {
                long key = remap.applyAsLong(entry.getLongKey());
                int[] value = target.get(key);
                if (value == null) target.put(key, entry.getValue().clone());
                else for (int index = 0; index < value.length; index++) value[index] += entry.getValue()[index];
            }
        }

        private static void mergeDoubles(Long2ObjectOpenHashMap<double[]> target,
                Long2ObjectOpenHashMap<double[]> source, LongUnaryOperator remap) {
            for (var entry : source.long2ObjectEntrySet()) {
                long key = remap.applyAsLong(entry.getLongKey());
                double[] value = target.get(key);
                if (value == null) target.put(key, entry.getValue().clone());
                else for (int index = 0; index < value.length; index++) value[index] += entry.getValue()[index];
            }
        }

        private void clear() {
            banCount.clear(); pickWin.clear(); playerOrder.clear(); matchupOrder.clear(); metrics.clear(); powerCurve.clear(); matchups.clear(); synergies.clear();
            arenaSynergies.clear();
            arenaSubteams.clear();
            arenaSubteamIds.clear();
            arenaPlacements.clear();
            totalGames = 0;
            banGames = 0;
        }

    }

    public record MatrixResult(int filters, int emptyFilters, int persistedChampions, boolean buildsSucceeded) {}

    private static final class EventCounter {
        int kills;
        int soloKills;
        int assists;
        int deaths;
        int killsAt15;
        int deathsAt15;
    }
}
