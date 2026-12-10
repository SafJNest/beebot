package com.safjnest.lol.service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;

import com.safjnest.lol.model.ChampionTierList;
import com.safjnest.lol.model.statistics.ChampionStatsDocument;
import com.safjnest.lol.model.statistics.shared.ChampionLeafStats;
import com.safjnest.lol.model.statistics.shared.ChampionNode;
import com.safjnest.lol.model.statistics.shared.MatchupStats;
import com.safjnest.lol.model.ChampionTierSource;
import com.safjnest.lol.model.ChampionView;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.utils.ChampionUtils;
import com.safjnest.lol.utils.TierMathUtils;
import com.safjnest.lol.utils.TierMathUtils.Moments;

import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;
import no.stelar7.api.r4j.pojo.lol.staticdata.champion.StaticChampion;

public final class ChampionTierAnalyzer {

    public static final int FORMULA_VERSION = 1;

    private static final int MATCHUP_LIMIT = 3;
    private static final double WINRATE_WEIGHT = 0.90;
    private static final double PICKRATE_WEIGHT = 0.05;
    private static final double BANRATE_WEIGHT = 0.05;

    private ChampionTierAnalyzer() {}

    public static List<ChampionTierList.Role> analyze(ChampionStatsDocument stats, boolean includeMatchups,
            Map<String, Map<Integer, ChampionTierList.Rating>> ratings) {
        return analyze(stats, includeMatchups, ratings, ChampionUtils.getChampions());
    }

    private static List<ChampionTierList.Role> analyze(ChampionStatsDocument stats, boolean includeMatchups,
            Map<String, Map<Integer, ChampionTierList.Rating>> ratings, Map<Integer, StaticChampion> catalog) {
        return analyze(stats, includeMatchups, ratings, id -> champion(catalog, id));
    }

    static List<ChampionTierList.Role> analyze(ChampionStatsDocument stats, boolean includeMatchups,
            Map<String, Map<Integer, ChampionTierList.Rating>> ratings, IntFunction<ChampionView.Champion> championsById) {
        Filter scope = Filter.championBuild(0, stats.scope.patch(), stats.scope.queue()).setRank(stats.scope.rank())
            .setRankBehavior(stats.scope.rankBehavior()).setRegion(stats.scope.region());
        List<Filter> filters = ChampionService.tierFilters(scope);
        Map<String, ChampionTierSource> sources = new LinkedHashMap<>();
        for (Filter filter : filters) {
            Map<Integer, ChampionTierSource.Champion> champions = new LinkedHashMap<>();
            for (Map.Entry<Integer, ChampionNode> entry : stats.champions.entrySet()) {
                ChampionNode node = entry.getValue();
                ChampionLeafStats leaf = filter.lane() != null ? node.lane(filter.lane().name())
                    : includeMatchups ? node.overall() : node.lane(LaneType.NONE.name());
                if (leaf == null || leaf.games <= 0)
                    continue;

                List<ChampionTierSource.Matchup> matchups = new ArrayList<>();
                if (includeMatchups) {
                    for (Map.Entry<Integer, MatchupStats> opponent : leaf.matchups.entrySet()) {
                        MatchupStats value = opponent.getValue();
                        matchups.add(new ChampionTierSource.Matchup(opponent.getKey(), (int) value.games, (int) value.wins));
                    }
                }
                champions.put(entry.getKey(), new ChampionTierSource.Champion(
                    ChampionTierList.Statistics.of(stats.games, stats.banGames, node.bans, leaf.games, leaf.wins), matchups));
            }
            sources.put(filter.genericKey(), new ChampionTierSource(true, stats.updatedAt, champions));
        }
        return analyze(filters, sources, championsById, includeMatchups, ratings);
    }

    public static Map<String, Map<Integer, ChampionTierList.Rating>> ratings(ChampionStatsDocument stats,
            Map<Integer, StaticChampion> catalog) {
        Map<String, Map<Integer, ChampionTierList.Rating>> result = new LinkedHashMap<>();
        for (ChampionTierList.Role role : analyze(stats, false, null, catalog)) {
            Map<Integer, ChampionTierList.Rating> champions = new LinkedHashMap<>();
            for (ChampionTierList.Champion champion : role.champions())
                champions.put(champion.champion().id(), new ChampionTierList.Rating(champion.tier(), champion.tierScore()));
            result.put(laneKey(role.role()), champions);
        }
        return result;
    }

    public static String laneKey(LaneType lane) {
        return lane == null ? LaneType.NONE.name() : lane.name();
    }

    private static List<ChampionTierList.Role> analyze(List<Filter> filters, Map<String, ChampionTierSource> sources,
            IntFunction<ChampionView.Champion> champions, boolean includeMatchups,
            Map<String, Map<Integer, ChampionTierList.Rating>> ratings) {
        List<ChampionTierList.Role> roles = new ArrayList<>();
        RoleEligibility eligible = roleEligibility(filters, sources);
        for (Filter filter : filters) {
            ChampionTierSource source = sources.get(filter.genericKey());
            Map<Integer, ChampionTierList.Rating> stored = ratings == null ? null
                : ratings.getOrDefault(laneKey(filter.lane()), Map.of());
            roles.add(new ChampionTierList.Role(filter.lane(), analyzeRole(filter, source, eligible, champions,
                includeMatchups, stored)));
        }
        return roles;
    }

    // ============================================================================

    private static List<ChampionTierList.Champion> analyzeRole(
            Filter filter,
            ChampionTierSource source,
            RoleEligibility eligibleForRole,
            IntFunction<ChampionView.Champion> champions, boolean includeMatchups,
            Map<Integer, ChampionTierList.Rating> stored) {
        List<SourceChampion> eligible = sourceChampions(filter, source, eligibleForRole, champions);
        if (eligible.isEmpty()) return List.of();

        double roleAverageWinrate = roleAverageWinrate(eligible);
        double priorStrength = medianPicks(eligible);
        if (priorStrength == 0) return List.of();
        List<SourceChampion> values = adjustedChampions(eligible, roleAverageWinrate, priorStrength);
        Moments winrates = stored == null ? adjustedWinrateMoments(values, priorStrength) : null;
        Moments pickrates = stored == null ? moments(values, Metric.PICKRATE) : null;
        Moments banrates = stored == null ? moments(values, Metric.BANRATE) : null;
        List<ChampionTierList.Champion> result = new ArrayList<>(values.size());
        for (SourceChampion value : values) {
            ChampionTierList.Rating rating;
            if (stored == null) {
                double score = TierMathUtils.z(value.adjustedWinrate(), winrates) * WINRATE_WEIGHT
                    + TierMathUtils.z(value.statistics().pickrate(), pickrates) * PICKRATE_WEIGHT
                    + TierMathUtils.z(value.statistics().banrate(), banrates) * BANRATE_WEIGHT;
                rating = new ChampionTierList.Rating(TierMathUtils.tier(score), score);
            } else {
                rating = stored.get(value.id());
                if (rating == null)
                    continue;
            }

            MatchupAnalysis matchups = includeMatchups ? matchups(filter, value, eligibleForRole, champions) : null;
            result.add(new ChampionTierList.Champion(value.champion(), true, rating.tier(), rating.tierScore(),
                value.statistics(), matchups == null ? List.of() : counters(matchups),
                matchups == null ? List.of() : strongAgainst(matchups)));
        }
        result.sort(Comparator.comparingDouble(ChampionTierList.Champion::tierScore).reversed()
            .thenComparing(value -> value.champion().id()));
        return result;
    }

    private static RoleEligibility roleEligibility(
            List<Filter> filters,
            Map<String, ChampionTierSource> sources) {
        List<RoleBucket> buckets = roleBuckets(filters, sources);
        Map<Integer, Long> totalPicks = totalPicks(buckets);
        long offRoleResolution = offRoleResolution(buckets, totalPicks);
        List<RolePoint> points = rolePoints(buckets, totalPicks, offRoleResolution);
        if (points.isEmpty()) return new RoleEligibility(Set.of());
        if (buckets.size() == 1) return new RoleEligibility(roleChampions(points));
        boolean[] assignments = highCluster(points);
        Set<RoleChampion> result = new HashSet<>();
        for (int i = 0; i < points.size(); i++) if (assignments[i]) result.add(points.get(i).roleChampion());
        return new RoleEligibility(result);
    }

    private static List<RoleBucket> roleBuckets(
            List<Filter> filters,
            Map<String, ChampionTierSource> sources) {
        List<RoleBucket> result = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        for (Filter filter : filters) {
            if (filter == null || !keys.add(filter.genericKey())) continue;
            ChampionTierSource source = sources.get(filter.genericKey());
            if (source != null && source.ready()) result.add(new RoleBucket(filter.genericKey(), source));
        }
        return result;
    }

    private static Map<Integer, Long> totalPicks(List<RoleBucket> buckets) {
        Map<Integer, Long> result = new HashMap<>();
        for (RoleBucket bucket : buckets) {
            for (Map.Entry<Integer, ChampionTierSource.Champion> entry : bucket.source().champions().entrySet()) {
                ChampionTierList.Statistics statistics = entry.getValue().statistics();
                if (statistics == null || statistics.picks() <= 0) continue;
                result.merge(entry.getKey(), (long) statistics.picks(), Long::sum);
            }
        }
        return result;
    }

    private static long offRoleResolution(List<RoleBucket> buckets, Map<Integer, Long> totalPicks) {
        long resolution = Long.MAX_VALUE;
        long smallestRole = Long.MAX_VALUE;
        for (RoleBucket bucket : buckets) {
            for (Map.Entry<Integer, ChampionTierSource.Champion> entry : bucket.source().champions().entrySet()) {
                ChampionTierList.Statistics statistics = entry.getValue().statistics();
                if (statistics == null || statistics.picks() <= 0) continue;
                smallestRole = Math.min(smallestRole, statistics.picks());
                long otherRoles = totalPicks.getOrDefault(entry.getKey(), 0L) - statistics.picks();
                if (otherRoles > 0) resolution = Math.min(resolution, otherRoles);
            }
        }
        return resolution < Long.MAX_VALUE ? resolution : smallestRole;
    }

    private static List<RolePoint> rolePoints(
            List<RoleBucket> buckets,
            Map<Integer, Long> totalPicks,
            long offRoleResolution) {
        List<RolePoint> result = new ArrayList<>();
        for (RoleBucket bucket : buckets) {
            for (Map.Entry<Integer, ChampionTierSource.Champion> entry : bucket.source().champions().entrySet()) {
                ChampionTierList.Statistics statistics = entry.getValue().statistics();
                long total = totalPicks.getOrDefault(entry.getKey(), 0L);
                if (statistics == null || statistics.picks() <= 0 || total <= 0) continue;
                double share = (double) statistics.picks() / total;
                double boundedShare = share < 1 || offRoleResolution <= 0 ? share
                    : (double) statistics.picks() / (statistics.picks() + offRoleResolution);
                result.add(new RolePoint(new RoleChampion(bucket.filterKey(), entry.getKey()),
                    Math.log1p(statistics.picks()), Math.log(boundedShare / (1 - boundedShare))));
            }
        }
        return result;
    }

    private static Set<RoleChampion> roleChampions(List<RolePoint> points) {
        Set<RoleChampion> result = new HashSet<>();
        for (RolePoint point : points) result.add(point.roleChampion());
        return result;
    }

    private static boolean[] highCluster(List<RolePoint> points) {
        boolean[] all = new boolean[points.size()];
        Arrays.fill(all, true);
        if (points.size() < 2) return all;

        Moments xMoments = pointMoments(points, true);
        Moments yMoments = pointMoments(points, false);
        List<ClusterPoint> normalized = normalized(points, xMoments, yMoments);
        int low = projectionIndex(normalized, false);
        int high = projectionIndex(normalized, true);
        if (low == high) return all;

        Centroid first = new Centroid(normalized.get(low).x(), normalized.get(low).y());
        Centroid second = new Centroid(normalized.get(high).x(), normalized.get(high).y());
        int[] assignments = new int[points.size()];
        Arrays.fill(assignments, -1);
        while (true) {
            boolean changed = false;
            double firstX = 0;
            double firstY = 0;
            double secondX = 0;
            double secondY = 0;
            int firstCount = 0;
            int secondCount = 0;
            for (int i = 0; i < normalized.size(); i++) {
                ClusterPoint point = normalized.get(i);
                int cluster = distance(point, second) < distance(point, first) ? 1 : 0;
                if (assignments[i] != cluster) changed = true;
                assignments[i] = cluster;
                if (cluster == 0) {
                    firstX += point.x();
                    firstY += point.y();
                    firstCount++;
                } else {
                    secondX += point.x();
                    secondY += point.y();
                    secondCount++;
                }
            }
            if (firstCount == 0 || secondCount == 0) return all;
            first = new Centroid(firstX / firstCount, firstY / firstCount);
            second = new Centroid(secondX / secondCount, secondY / secondCount);
            if (!changed) break;
        }

        int eligible = eligibleCluster(first, second);
        boolean[] result = new boolean[assignments.length];
        for (int i = 0; i < assignments.length; i++) result[i] = assignments[i] == eligible;
        return result;
    }

    private static Moments pointMoments(List<RolePoint> points, boolean xAxis) {
        List<Double> values = new ArrayList<>(points.size());
        for (RolePoint point : points) values.add(xAxis ? point.x() : point.y());
        return TierMathUtils.moments(values);
    }

    private static List<ClusterPoint> normalized(
            List<RolePoint> points,
            Moments xMoments,
            Moments yMoments) {
        List<ClusterPoint> result = new ArrayList<>(points.size());
        for (RolePoint point : points) result.add(new ClusterPoint(
            TierMathUtils.z(point.x(), xMoments), TierMathUtils.z(point.y(), yMoments)));
        return result;
    }

    private static int projectionIndex(List<ClusterPoint> points, boolean maximum) {
        int index = 0;
        double selected = points.get(0).x() + points.get(0).y();
        for (int i = 1; i < points.size(); i++) {
            double projection = points.get(i).x() + points.get(i).y();
            if ((maximum && projection > selected) || (!maximum && projection < selected)) {
                selected = projection;
                index = i;
            }
        }
        return index;
    }

    private static double distance(ClusterPoint point, Centroid centroid) {
        return Math.pow(point.x() - centroid.x(), 2) + Math.pow(point.y() - centroid.y(), 2);
    }

    private static int eligibleCluster(Centroid first, Centroid second) {
        if (first.x() > second.x() && first.y() > second.y()) return 0;
        if (second.x() > first.x() && second.y() > first.y()) return 1;
        return first.x() + first.y() >= second.x() + second.y() ? 0 : 1;
    }

    private static List<SourceChampion> sourceChampions(
            Filter filter,
            ChampionTierSource source,
            RoleEligibility eligible,
            IntFunction<ChampionView.Champion> champions) {
        List<SourceChampion> result = new ArrayList<>();
        for (Map.Entry<Integer, ChampionTierSource.Champion> entry : source.champions().entrySet()) {
            ChampionTierList.Statistics statistics = entry.getValue().statistics();
            ChampionView.Champion champion = champions.apply(entry.getKey());
            if (statistics != null && champion != null && eligible.isEligible(filter, entry.getKey())) {
                result.add(new SourceChampion(entry.getKey(), champion, statistics, entry.getValue().matchups(), 0));
            }
        }
        return result;
    }

    private static List<SourceChampion> adjustedChampions(
            List<SourceChampion> values,
            double roleAverageWinrate,
            double priorStrength) {
        List<SourceChampion> result = new ArrayList<>(values.size());
        for (SourceChampion value : values) {
            ChampionTierList.Statistics statistics = value.statistics();
            double adjustedWinrate = TierMathUtils.shrinkRate(
                statistics.wins(), statistics.picks(), roleAverageWinrate, priorStrength);
            result.add(new SourceChampion(value.id(), value.champion(), statistics, value.matchups(), adjustedWinrate));
        }
        return result;
    }

    private static double roleAverageWinrate(List<SourceChampion> values) {
        long picks = 0;
        long wins = 0;
        for (SourceChampion value : values) {
            picks += value.statistics().picks();
            wins += value.statistics().wins();
        }
        if (picks == 0) return 0;
        return (double) wins / picks;
    }

    private static double medianPicks(List<SourceChampion> values) {
        List<Integer> picks = new ArrayList<>(values.size());
        for (SourceChampion value : values) if (value.statistics().picks() > 0) picks.add(value.statistics().picks());
        return TierMathUtils.median(picks);
    }

    private static List<ChampionTierList.Matchup> counters(MatchupAnalysis matchups) {
        List<ChampionTierList.Matchup> result = reliable(matchups, false);
        result.sort(Comparator.comparingDouble(ChampionTierList.Matchup::weightedDelta)
            .thenComparing(matchup -> matchup.champion().id()));
        return limited(result);
    }

    private static List<ChampionTierList.Matchup> strongAgainst(MatchupAnalysis matchups) {
        List<ChampionTierList.Matchup> result = reliable(matchups, true);
        result.sort(Comparator.comparingDouble(ChampionTierList.Matchup::weightedDelta).reversed()
            .thenComparing(matchup -> matchup.champion().id()));
        return limited(result);
    }

    private static MatchupAnalysis matchups(
            Filter filter,
            SourceChampion value,
            RoleEligibility roleEligibility,
            IntFunction<ChampionView.Champion> champions) {
        List<ChampionTierSource.Matchup> roleMatchups = roleMatchups(filter, value.matchups(), roleEligibility);
        double priorStrength = medianMatchupGames(roleMatchups);
        if (priorStrength == 0) return new MatchupAnalysis(0, List.of());
        List<ChampionTierList.Matchup> result = new ArrayList<>();
        for (ChampionTierSource.Matchup source : roleMatchups) {
            ChampionView.Champion opponent = champions.apply(source.champion());
            if (opponent == null) continue;
            double rawWinrate = (double) source.wins() / source.games();
            double adjustedWinrate = TierMathUtils.shrinkRate(
                source.wins(), source.games(), value.adjustedWinrate(), priorStrength);
            double weightedDelta = adjustedWinrate - value.adjustedWinrate();
            result.add(new ChampionTierList.Matchup(opponent, source.games(), source.wins(),
                source.games() - source.wins(), rawWinrate, adjustedWinrate, weightedDelta));
        }
        result.sort(Comparator.comparingDouble(ChampionTierList.Matchup::weightedDelta)
            .thenComparing(matchup -> matchup.champion().id()));
        return new MatchupAnalysis(priorStrength, result);
    }

    private static List<ChampionTierSource.Matchup> roleMatchups(
            Filter filter,
            List<ChampionTierSource.Matchup> values,
            RoleEligibility roleEligibility) {
        List<ChampionTierSource.Matchup> result = new ArrayList<>();
        for (ChampionTierSource.Matchup value : values) {
            if (value != null && value.games() > 0 && roleEligibility.isEligible(filter, value.champion()))
                result.add(value);
        }
        return result;
    }

    private static List<ChampionTierList.Matchup> reliable(MatchupAnalysis matchups, boolean strong) {
        List<ChampionTierList.Matchup> result = new ArrayList<>();
        for (ChampionTierList.Matchup matchup : matchups.values()) {
            if (matchup.games() < matchups.priorStrength()) continue;
            if ((strong && matchup.weightedDelta() > 0) || (!strong && matchup.weightedDelta() < 0)) result.add(matchup);
        }
        return result;
    }

    private static double medianMatchupGames(List<ChampionTierSource.Matchup> values) {
        List<Integer> games = new ArrayList<>(values.size());
        for (ChampionTierSource.Matchup value : values) if (value != null && value.games() > 0) games.add(value.games());
        return TierMathUtils.median(games);
    }

    private static List<ChampionTierList.Matchup> limited(List<ChampionTierList.Matchup> values) {
        return values.size() <= MATCHUP_LIMIT ? values : new ArrayList<>(values.subList(0, MATCHUP_LIMIT));
    }

    private static Moments adjustedWinrateMoments(List<SourceChampion> values, double priorStrength) {
        List<Double> rates = new ArrayList<>(values.size());
        List<Integer> samples = new ArrayList<>(values.size());
        for (SourceChampion value : values) {
            rates.add(value.adjustedWinrate());
            samples.add(value.statistics().picks());
        }
        return TierMathUtils.posteriorRateMoments(rates, samples, priorStrength);
    }

    private static Moments moments(List<SourceChampion> values, Metric metric) {
        List<Double> samples = new ArrayList<>(values.size());
        for (SourceChampion value : values) {
            Double metricValue = metric.value(value.statistics());
            if (metricValue != null) samples.add(metricValue);
        }
        return TierMathUtils.moments(samples);
    }

    private static ChampionView.Champion champion(Map<Integer, StaticChampion> catalog, int championId) {
        StaticChampion champion = catalog.get(championId);
        return champion == null ? null : new ChampionView.Champion(championId, champion.getName(),
            ChampionUtils.getChampionProfilePic(championId));
    }

    private enum Metric {
        PICKRATE {
            @Override
            Double value(ChampionTierList.Statistics statistics) {
                return statistics.pickrate();
            }
        },
        BANRATE {
            @Override
            Double value(ChampionTierList.Statistics statistics) {
                return statistics.banrate();
            }
        };

        abstract Double value(ChampionTierList.Statistics statistics);
    }

    private record RoleBucket(String filterKey, ChampionTierSource source) {}

    private record RoleChampion(String filterKey, int championId) {}

    private record RoleEligibility(Set<RoleChampion> roles) {
        private RoleEligibility {
            roles = roles == null ? Set.of() : Set.copyOf(roles);
        }

        private boolean isEligible(Filter filter, int champion) {
            return filter != null && roles.contains(new RoleChampion(filter.genericKey(), champion));
        }
    }

    private record RolePoint(RoleChampion roleChampion, double x, double y) {}

    private record ClusterPoint(double x, double y) {}

    private record Centroid(double x, double y) {}

    private record MatchupAnalysis(double priorStrength, List<ChampionTierList.Matchup> values) {}

    private record SourceChampion(
        int id,
        ChampionView.Champion champion,
        ChampionTierList.Statistics statistics,
        List<ChampionTierSource.Matchup> matchups,
        double adjustedWinrate
    ) {}

}
