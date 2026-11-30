package com.safjnest.spring.mcp;

import static com.safjnest.spring.mcp.IodidMcpResponse.*;
import static com.safjnest.spring.mcp.IodidMcpTool.invalid;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.mcp.annotation.McpTool;

import com.safjnest.lol.model.ApiResult;
import com.safjnest.lol.model.Build;
import com.safjnest.lol.model.ChampionBuildSnapshot;
import com.safjnest.lol.model.ChampionStatistics;
import com.safjnest.lol.model.ChampionTierList;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.service.ChampionService;
import com.safjnest.lol.service.ChampionService.StoredBuilds;
import com.safjnest.lol.service.ChampionService.StoredStatistics;
import com.safjnest.lol.service.MatchupRankingAnalyzer;
import com.safjnest.lol.utils.ChampionUtils;
import com.safjnest.lol.utils.GameQueueTypeUtils;
import com.safjnest.lol.utils.LaneTypeUtils;
import com.safjnest.lol.utils.PatchUtils;
import com.safjnest.spring.controller.lol.LolApiParameters;
import com.safjnest.spring.mcp.IodidMcpTool.Arguments;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;
import no.stelar7.api.r4j.basic.constants.types.lol.TierType;
import no.stelar7.api.r4j.pojo.lol.staticdata.champion.StaticChampion;

public final class IodidMcpChampions {

    private static final List<String> RATES = List.of("winrate", "pickrate", "banrate");
    private static final List<String> METRICS = List.of("sampleGames", "kda", "goldPerMinute", "csPerMinute", "averagePlacement");

    private final ChampionService champions = new ChampionService();

    record Scope(String patch, GameQueueType queue, TierType rank, LeagueShard region, LaneType role) {
        static Scope from(Arguments args) {
            String patch = args.text("patch");
            if (patch == null)
                patch = args.has("patches") ? args.strings("patches").getFirst() : PatchUtils.patchMajor(PatchUtils.getPatch());
            return new Scope(patch, LolApiParameters.queue(args.text("queue")), LolApiParameters.rank(args.text("rank")),
                LolApiParameters.region(args.text("region")), LolApiParameters.role(args.text("role")));
        }

        Filter filter() {
            validateRole();
            return Filter.championBuild(0, patch, queue).setRank(rank).setRegion(region).setLane(role);
        }

        Scope withPatch(String value) {
            return new Scope(value, queue, rank, region, role);
        }

        void validateRole() {
            if (role != null && !GameQueueTypeUtils.hasLane(queue))
                throw invalid("role", "is unavailable for this queue");
        }
    }

    @McpTool(name = "get_champion_stats",
        description = "Read stored sample sizes, win, pick and ban rates and available performance metrics. A lane champion defaults to its stored primary role.")
    public CallToolResult statsTool(CallToolRequest request) {
        return toolResult(request, this::stats);
    }

    private Map<String, Object> stats(Arguments args) {
        StaticChampion champion = requiredChampion(args.text("champion"));
        Filter filter = championFilter(champion, Scope.from(args));
        StoredStatistics stored = statistics(filter, Collections.singletonMap(champion.getId(), filter.lane()));
        return stats(champion, find(stored, champion, args.integer("minGames")), stored.updatedAt(), args.strings("include"));
    }

    @McpTool(name = "get_champion_builds",
        description = "Read stored ordered-core build variants with samples. Arena returns one aggregate with optional Arena item and augment details.")
    public CallToolResult buildsTool(CallToolRequest request) {
        return toolResult(request, this::builds);
    }

    private Map<String, Object> builds(Arguments args) {
        StaticChampion champion = requiredChampion(args.text("champion"));
        return builds(champion, championFilter(champion, Scope.from(args)), args);
    }

    @McpTool(name = "get_champion_matchups",
        description = "Read ranked head-to-head rows for lane opponents. Early-game metric sample sizes appear individually when available.")
    public CallToolResult matchupsTool(CallToolRequest request) {
        return toolResult(request, this::matchups);
    }

    private Map<String, Object> matchups(Arguments args) {
        StaticChampion champion = requiredChampion(args.text("champion"));
        Filter filter = championFilter(champion, Scope.from(args));
        validateMatchups(filter);
        Integer opponent = args.has("opponent") ? requiredChampion(args.text("opponent")).getId() : null;
        if (opponent != null && opponent == champion.getId())
            throw invalid("opponent", "must differ from champion");
        StoredStatistics stored = statistics(filter, Collections.singletonMap(champion.getId(), filter.lane()));
        return matchups(champion, find(stored, champion, 1), stored.updatedAt(), opponent, args);
    }

    @McpTool(name = "get_champion_overview",
        description = "Read champion statistics, top build variants, lane matchups and tier position in one call. Sections may be partial.")
    public CallToolResult overviewTool(CallToolRequest request) {
        return toolResult(request, this::overview);
    }

    private Map<String, Object> overview(Arguments args) {
        StaticChampion champion = requiredChampion(args.text("champion"));
        Scope scope = Scope.from(args);
        Filter filter = championFilter(champion, scope);
        List<String> include = args.strings("include");
        Sections sections = new Sections();
        StoredStatistics[] source = new StoredStatistics[1];
        if (include.contains("stats"))
            sections.read("stats", () -> {
                source[0] = statistics(filter, Collections.singletonMap(champion.getId(), filter.lane()));
                return stats(champion, find(source[0], champion, args.integer("minGames")), source[0].updatedAt(), List.of());
            });
        if (include.contains("matchups"))
            sections.read("matchups", () -> {
                if (!GameQueueTypeUtils.hasLane(filter.queue()))
                    throw new Missing("matchups_unavailable", "This queue has no lane-opponent aggregate");
                StoredStatistics stored = include.contains("stats")
                    ? available(source[0], "stats_unavailable", "No stored matchup aggregate for this scope")
                    : statistics(filter, Collections.singletonMap(champion.getId(), filter.lane()));
                return matchups(champion, find(stored, champion, 1), stored.updatedAt(), null, args);
            });
        addOverviewSections(champion, scope, filter, args, sections);
        return sections.result("champion", identity(champion), "scope", scope(filter), "url", championUrl(champion));
    }

    @McpTool(name = "get_tier_list",
        description = "Read Iodid's stored-statistics tier ranking. Paging and minimum games are applied independently per role.")
    public CallToolResult tierListTool(CallToolRequest request) {
        return toolResult(request, this::tierList);
    }

    private Map<String, Object> tierList(Arguments args) {
        Scope scope = Scope.from(args);
        ChampionTierList list = tierList(scope);
        int minimum = args.integer("minGames");
        String sort = args.text("sort");
        List<Map<String, Object>> roles = new ArrayList<>();
        for (ChampionTierList.Role role : list.roles()) {
            if (scope.role() != null && scope.role() != role.role())
                continue;
            List<ChampionTierList.Champion> entries = role.champions().stream()
                .filter(row -> row.stats().picks() >= minimum).sorted(tierOrder(sort)).toList();
            int offset = args.integer("offset");
            int limit = args.integer("limit");
            List<Map<String, Object>> rows = entries.stream().skip(offset).limit(limit)
                .map(IodidMcpChampions::tierRow).toList();
            roles.add(fields("role", role.role(), "entries", rows, "total", entries.size(), "hasMore", offset + rows.size() < entries.size()));
        }
        return fields("url", SITE + "/tier-list", "scope", scope(scope.filter()), "updatedAt", list.metadata().lastUpdate(),
            "offset", args.integer("offset"), "limit", args.integer("limit"), "roles", roles);
    }

    @McpTool(name = "compare_champions",
        description = "Compare 2–5 champions at the same stored scope. Uses the first as baseline, all roles when role is omitted, and returns rate deltas in percentage points.")
    public CallToolResult compareChampionsTool(CallToolRequest request) {
        return toolResult(request, this::compareChampions);
    }

    private Map<String, Object> compareChampions(Arguments args) {
        Scope scope = Scope.from(args);
        Filter filter = scope.filter();
        List<StaticChampion> targets = targets(args);
        Map<Integer, LaneType> selection = selection(targets, scope.role());
        StoredStatistics stored = statistics(filter, selection);
        Sections sections = new Sections();
        Map<String, Object> baseline = Map.of();
        for (StaticChampion champion : targets) {
            Map<String, Object> comparedTo = baseline;
            Map<String, Object> row = sections.read("champion_" + champion.getId(), () -> {
                Map<String, Object> data = stats(champion, find(stored, champion, args.integer("minGames")), stored.updatedAt(), List.of());
                addDifference(data, comparedTo, "metrics");
                return data;
            });
            if (champion == targets.getFirst())
                baseline = row;
        }
        return sections.result("baselineChampionId", targets.getFirst().getId(), "scope", scope(filter));
    }

    @McpTool(name = "compare_patches",
        description = "Compare the same champions across 2–5 ordered patches at a fixed queue, rank, region and role. Uses the first patch as baseline.")
    public CallToolResult comparePatchesTool(CallToolRequest request) {
        return toolResult(request, this::comparePatches);
    }

    private Map<String, Object> comparePatches(Arguments args) {
        List<StaticChampion> targets = targets(args);
        List<String> patches = args.strings("patches");
        Scope scope = Scope.from(args);
        Map<Integer, LaneType> selection = selection(targets, scope.role());
        Map<Integer, Map<String, Object>> baseline = new LinkedHashMap<>();
        Sections sections = new Sections();
        for (String patch : patches) {
            Filter filter = scope.withPatch(patch).filter();
            sections.read(patch, () -> {
                StoredStatistics stored = statistics(filter, selection);
                Sections entries = new Sections(false);
                for (StaticChampion champion : targets)
                    entries.read("champion_" + champion.getId(), () -> {
                        Map<String, Object> data = stats(champion, find(stored, champion, args.integer("minGames")), stored.updatedAt(), List.of());
                        if (patch.equals(patches.getFirst()))
                            baseline.put(champion.getId(), data);
                        else
                            addDifference(data, baseline.getOrDefault(champion.getId(), Map.of()), "metrics");
                        return data;
                    });
                Map<String, Object> result = entries.result("scope", scope(filter), "updatedAt", positive(stored.updatedAt()));
                if (!"ready".equals(result.get("status"))) {
                    result.put("code", "champion_samples_missing");
                    result.put("message", "One or more champion samples could not be compared for this patch");
                }
                return result;
            });
        }
        return sections.result("baselinePatch", patches.getFirst(), "patches", patches);
    }

    @McpTool(name = "compare_builds",
        description = "Compare ordered-core build variants for one champion and scope. Use build IDs from get_champion_builds. Arena has no comparable build variant IDs.")
    public CallToolResult compareBuildsTool(CallToolRequest request) {
        return toolResult(request, this::compareBuilds);
    }

    private Map<String, Object> compareBuilds(Arguments args) {
        StaticChampion champion = requiredChampion(args.text("champion"));
        Filter filter = championFilter(champion, Scope.from(args));
        if (filter.queue() == GameQueueType.CHERRY)
            throw invalid("queue", "Arena has aggregate options rather than ordered-core build variants");
        StoredBuilds stored = storedBuilds(filter);
        List<String> ids = args.strings("buildIds");
        Sections sections = new Sections();
        Map<String, Object> baseline = Map.of();
        for (String id : ids) {
            Map<String, Object> comparedTo = baseline;
            Map<String, Object> row = sections.read(id, () -> {
                Build build = stored.snapshot().builds().stream().filter(item -> id.equals(buildId(item))).findFirst()
                    .orElseThrow(() -> new Missing("build_not_found", "Build ID is unavailable in this scope"));
                requireSample(build.games(), args.integer("minGames"));
                Map<String, Object> summary = buildSummary(build, List.of(), 0);
                Map<String, Object> change = differences(comparedTo, summary, List.of("winrate"), List.of("sampleGames", "wins"));
                if (!change.isEmpty())
                    summary.put("deltaFromBaseline", change);
                return summary;
            });
            if (id.equals(ids.getFirst()))
                baseline = row;
        }
        return sections.result("champion", identity(champion), "scope", scope(filter), "updatedAt", positive(stored.updatedAt()),
            "baselineBuildId", ids.getFirst(), "url", championUrl(champion));
    }

    @McpTool(name = "analyze_matchup",
        description = "Analyze a lane matchup against one opponent with head-to-head statistics, a champion baseline, and availability of opponent-specific builds.")
    public CallToolResult analyzeMatchupTool(CallToolRequest request) {
        return toolResult(request, this::analyzeMatchup);
    }

    private Map<String, Object> analyzeMatchup(Arguments args) {
        StaticChampion champion = requiredChampion(args.text("champion"));
        StaticChampion opponent = requiredChampion(args.text("opponent"));
        if (opponent.getId() == champion.getId())
            throw invalid("opponent", "must differ from champion");
        Filter filter = championFilter(champion, Scope.from(args));
        validateMatchups(filter);
        Sections sections = new Sections();
        List<String> include = args.strings("include");
        if (include.contains("matchup"))
            sections.read("matchup", () -> {
                StoredStatistics stored = statistics(filter, Collections.singletonMap(champion.getId(), filter.lane()));
                ChampionStatistics stats = find(stored, champion, 1);
                ChampionStatistics.Matchup matchup = available(MatchupRankingAnalyzer.rank(stats).getOpponentMatchup(opponent.getId()),
                    "matchup_unavailable", "No stored head-to-head sample for this scope");
                requireSample(matchup.matches(), args.integer("minGames"));
                return fields("stats", matchup, "sampleGames", matchup.matches(), "championWinrate", stats.winrate(),
                    "deltaFromChampionWinratePp", delta(stats.winrate(), matchup.winrate(), 100), "updatedAt", positive(stored.updatedAt()));
            });
        if (include.contains("builds"))
            sections.read("builds", () -> {
                throw new Missing("opponent_builds_unavailable", "Stored build snapshots are not segmented by opponent");
            });
        return sections.result("champion", identity(champion), "opponent", identity(opponent), "scope", scope(filter),
            "url", championUrl(champion));
    }

    @McpTool(name = "analyze_meta",
        description = "Find champions with the largest positive changes over 2–4 patches. Uses comparable per-role samples from Iodid tier lists and the first patch as baseline.")
    public CallToolResult analyzeMetaTool(CallToolRequest request) {
        return toolResult(request, this::analyzeMeta);
    }

    private Map<String, Object> analyzeMeta(Arguments args) {
        Scope scope = Scope.from(args);
        scope.validateRole();
        List<String> patches = args.strings("patches");
        Sections sections = new Sections();
        Map<String, Map<String, Object>> baseline = new LinkedHashMap<>();
        int minimum = args.integer("minGames");
        int limit = args.integer("limit");
        String sort = args.text("sort");
        for (String patch : patches)
            sections.read(patch, () -> {
                ChampionTierList list = tierList(scope.withPatch(patch));
                List<Map<String, Object>> rows = new ArrayList<>();
                for (ChampionTierList.Role role : list.roles()) {
                    if (scope.role() != null && role.role() != scope.role())
                        continue;
                    for (ChampionTierList.Champion champion : role.champions()) {
                        if (champion.stats().picks() < minimum)
                            continue;
                        Map<String, Object> row = tierRow(champion);
                        row.put("role", role.role() == null ? "ALL" : role.role().name());
                        String key = String.valueOf(role.role()) + "/" + champion.champion().id();
                        if (patch.equals(patches.getFirst()))
                            baseline.put(key, row);
                        else if (baseline.containsKey(key)) {
                            Map<String, Object> prior = baseline.get(key);
                            row.put("baselineSampleGames", prior.get("sampleGames"));
                            row.put("deltaFromBaseline", differences(prior, row, RATES, List.of("sampleGames", "tierScore")));
                        }
                        rows.add(row);
                    }
                }
                rows.sort(Comparator.<Map<String, Object>, Double>comparing(row -> patch.equals(patches.getFirst()) ? numeric(row, "pickrate") : metaSort(row, sort), Comparator.nullsLast(Comparator.reverseOrder()))
                    .thenComparing(row -> (Integer) row.get("championId")).thenComparing(row -> (String) row.get("role")));
                return fields("scope", scope(scope.withPatch(patch).filter()), "updatedAt", list.metadata().lastUpdate(), "sampleChampionsAndRoles", rows.size(),
                    "entries", rows.stream().limit(limit).toList());
            });
        return sections.result("baselinePatch", patches.getFirst(), "patches", patches, "url", SITE + "/tier-list");
    }

    StoredStatistics statistics(Filter filter, Map<Integer, LaneType> selection) {
        return available(champions.findStatistics(filter, selection), "stats_unavailable", "No stored champion aggregate for this scope");
    }

    static StaticChampion requiredChampion(String value) {
        StaticChampion champion = ChampionUtils.findChampion(value);
        if (champion == null && value.matches("[0-9]{1,9}"))
            champion = ChampionUtils.getChampion(Integer.parseInt(value));
        if (champion == null)
            throw invalid("champion", "must identify a known champion by name or numeric ID");
        return champion;
    }

    static Map<String, Object> identity(StaticChampion champion) {
        return fields("id", champion.getId(), "name", champion.getName());
    }

    static Map<String, Object> metrics(ChampionStatistics stats) {
        ChampionStatistics.Overview overview = stats.overview();
        return fields("sampleGames", overview.picks(), "populationGames", overview.games(), "wins", overview.wins(),
            "bans", overview.bans(), "winrate", overview.winrate(), "pickrate", overview.pickrate(), "banrate", overview.banrate(),
            "kda", overview.kda(), "csPerMinute", overview.csPerMinute(), "goldPerMinute", overview.goldPerMinute(),
            "averagePlacement", overview.averagePlacement(), "placements", overview.placements());
    }

    static void requireSample(long sample, int minimum) {
        if (sample < minimum)
            throw new Missing("insufficient_sample", "The stored sample is smaller than minGames");
    }

    private Filter championFilter(StaticChampion champion, Scope scope) {
        scope.validateRole();
        return champions.resolveFilter(champion.getId(), scope.patch(), scope.rank(), scope.region(), scope.queue(), scope.role());
    }

    private static ChampionStatistics find(StoredStatistics stored, StaticChampion champion, int minimum) {
        ChampionStatistics stats = available(stored.champions().get(champion.getId()), "champion_sample_missing",
            "No stored champion sample for this scope");
        requireSample(stats.picks(), minimum);
        return stats;
    }

    private static List<StaticChampion> targets(Arguments args) {
        Map<Integer, StaticChampion> unique = new LinkedHashMap<>();
        for (String value : args.strings("champions")) {
            StaticChampion champion = requiredChampion(value);
            if (unique.putIfAbsent(champion.getId(), champion) != null)
                throw invalid("champions", "must identify different champions");
        }
        return List.copyOf(unique.values());
    }

    private static Map<Integer, LaneType> selection(List<StaticChampion> targets, LaneType role) {
        Map<Integer, LaneType> selected = new LinkedHashMap<>();
        for (StaticChampion champion : targets)
            selected.put(champion.getId(), role);
        return selected;
    }

    private static Map<String, Object> stats(StaticChampion champion, ChampionStatistics stats, long updatedAt, List<String> include) {
        Map<String, Object> result = fields("champion", identity(champion), "scope", scope(stats.filter()), "metrics", metrics(stats),
            "updatedAt", positive(updatedAt), "url", championUrl(champion));
        if (include.contains("roles"))
            result.put("roles", stats.laneStats());
        if (include.contains("powerCurve"))
            result.put("powerCurve", stats.powerCurve());
        if (include.contains("trend") && stats.trend() != null)
            result.put("trend", stats.trend());
        if (include.contains("damageProfile") && stats.overview().damageProfile() != null)
            result.put("damageProfile", stats.overview().damageProfile());
        return result;
    }

    private static void validateMatchups(Filter filter) {
        if (!GameQueueTypeUtils.hasLane(filter.queue()))
            throw invalid("queue", "has no lane-opponent aggregate");
    }

    private static Map<String, Object> matchups(StaticChampion champion, ChampionStatistics stats, long updatedAt,
            Integer opponent, Arguments args) {
        ChampionStatistics ranked = MatchupRankingAnalyzer.rank(stats);
        int minimum = args.integer("minGames");
        List<Map.Entry<Integer, ChampionStatistics.Matchup>> filtered = ranked.matchups().entrySet().stream()
            .filter(row -> (opponent == null || row.getKey().equals(opponent)) && row.getValue().matches() >= minimum)
            .sorted(matchupOrder(args.has("sort") ? args.text("sort") : "games")).toList();
        List<Map<String, Object>> rows = filtered.stream().skip(args.integer("offset")).limit(args.integer("limit"))
            .map(row -> fields("opponentId", row.getKey(), "stats", row.getValue())).toList();
        return fields("champion", identity(champion), "scope", scope(stats.filter()), "updatedAt", positive(updatedAt),
            "championSampleGames", stats.picks(), "url", championUrl(champion), "total", filtered.size(), "matchups", rows,
            "hasMore", args.integer("offset") + rows.size() < filtered.size());
    }

    private static Comparator<Map.Entry<Integer, ChampionStatistics.Matchup>> matchupOrder(String sort) {
        Comparator<Map.Entry<Integer, ChampionStatistics.Matchup>> order = switch (sort) {
            case "winrate_desc" -> Comparator.comparingDouble(row -> -row.getValue().winrate());
            case "winrate_asc" -> Comparator.comparingDouble(row -> row.getValue().winrate());
            default -> Comparator.comparingInt(row -> -row.getValue().matches());
        };
        return order.thenComparing(Map.Entry::getKey);
    }

    private Map<String, Object> builds(StaticChampion champion, Filter filter, Arguments args) {
        StoredBuilds stored = storedBuilds(filter);
        ChampionBuildSnapshot snapshot = stored.snapshot();
        List<Build> source = snapshot == null ? List.of(stored.arenaBuild()) : snapshot.builds();
        int minimum = args.integer("minGames");
        String sort = args.has("sort") ? args.text("sort") : "ranked";
        List<Build> filtered = source.stream().filter(build -> build.games() >= minimum).sorted(switch (sort) {
            case "winrate" -> Comparator.comparingDouble(Build::winrate).reversed().thenComparing(Comparator.comparingInt(Build::games).reversed());
            case "games" -> Comparator.comparingInt(Build::games).reversed();
            default -> (left, right) -> 0;
        }).toList();
        List<String> selectedSections = args.strings(args.has("buildInclude") ? "buildInclude" : "include");
        int offset = args.integer("offset");
        List<Map<String, Object>> items = filtered.stream().skip(offset).limit(args.integer("limit"))
            .map(build -> buildSummary(build, selectedSections, args.integer("optionLimit"))).toList();
        return fields("champion", identity(champion), "scope", scope(filter), "updatedAt", positive(stored.updatedAt()),
            "url", championUrl(champion), "defaultBuildId", snapshot == null ? null : snapshot.defaultBuildId(),
            "bestAdjustedWinrateBuildId", snapshot == null ? null : snapshot.bestAdjustedWinrateBuildId(),
            "total", filtered.size(), "hasMore", offset + items.size() < filtered.size(), "builds", items);
    }

    private StoredBuilds storedBuilds(Filter filter) {
        return available(ChampionService.findBuilds(filter), "builds_unavailable", "No stored build snapshot for this scope");
    }

    private static String buildId(Build build) {
        return build.coreBuilds().isEmpty() ? null : build.coreBuilds().getFirst().id();
    }

    private static Map<String, Object> buildSummary(Build build, List<String> include, int limit) {
        boolean arena = build.arena() != null;
        Build.CoreBuildOption core = arena || build.coreBuilds().isEmpty() ? null : build.coreBuilds().getFirst();
        Map<String, Object> result = fields("buildId", arena ? null : buildId(build), "name", build.name(),
            "core", core, "sampleGames", build.games(), "wins", build.wins(), "winrate", build.winrate(), "badges", build.badges());
        if (include.contains("items"))
            result.put("items", fields("starters", top(build.starterOptions(), limit), "boots", top(build.bootOptions(), limit),
                "roleBoundItems", top(build.roleBoundItemOptions(), limit), "supportItems", top(build.supportItemOptions(), limit),
                "slots", build.itemSlots().stream().map(slot -> top(slot, limit)).toList()));
        if (include.contains("runes"))
            result.put("runes", top(build.runeOptions(), limit));
        if (include.contains("spells"))
            result.put("spells", top(build.summonerSpellOptions(), limit));
        if (include.contains("skills"))
            result.put("skills", fields("orders", top(build.skillOrders(), limit), "evolutions", build.skillEvolutions()));
        if (arena && include.contains("arena"))
            result.put("arena", fields("coverage", build.arena().coverage(), "cores", top(build.coreBuilds(), limit),
                "prismatics", top(build.prismaticOptions(), limit), "augments", build.augmentOptions().stream().map(slot -> top(slot, limit)).toList()));
        return result;
    }

    private static <T> List<T> top(List<T> entries, int limit) {
        return entries == null ? List.of() : entries.stream().limit(limit).toList();
    }

    private void addOverviewSections(StaticChampion champion, Scope scope, Filter filter, Arguments args, Sections sections) {
        List<String> include = args.strings("include");
        if (include.contains("builds"))
            sections.read("builds", () -> builds(champion, filter, args));
        if (include.contains("tierList"))
            sections.read("tierList", () -> {
                ChampionTierList list = tierList(scope);
                for (ChampionTierList.Role role : list.roles()) {
                    if (filter.lane() != role.role() && (filter.lane() != null || GameQueueTypeUtils.hasLane(scope.queue())))
                        continue;
                    for (int index = 0; index < role.champions().size(); index++) {
                        ChampionTierList.Champion entry = role.champions().get(index);
                        if (entry.champion().id() == champion.getId())
                            return fields("position", index + 1, "role", role.role(), "entry", tierRow(entry),
                                "updatedAt", list.metadata().lastUpdate(), "url", SITE + "/tier-list");
                    }
                }
                throw new Missing("tier_position_unavailable", "No stored tier position for this champion and role");
            });
    }

    private ChampionTierList tierList(Scope scope) {
        scope.validateRole();
        ApiResult<ChampionTierList> result = champions.findTierList(scope.patch(), scope.rank(), scope.region(), scope.queue());
        if (result.payload() == null || result.payload().roles().isEmpty())
            throw new Missing("tier_list_unavailable", "No stored tier list for this scope");
        return result.payload();
    }

    private static Comparator<ChampionTierList.Champion> tierOrder(String sort) {
        return switch (sort) {
            case "winrate" -> Comparator.<ChampionTierList.Champion>comparingDouble(row -> row.stats().winrate()).reversed();
            case "pickrate" -> Comparator.<ChampionTierList.Champion>comparingDouble(row -> row.stats().pickrate()).reversed();
            case "games" -> Comparator.<ChampionTierList.Champion>comparingInt(row -> row.stats().picks()).reversed();
            default -> (left, right) -> 0;
        };
    }

    private static Map<String, Object> tierRow(ChampionTierList.Champion row) {
        ChampionTierList.Statistics stats = row.stats();
        return fields("championId", row.champion().id(), "name", row.champion().name(), "tier", row.tier(),
            "tierScore", row.tierScore(), "eligibleForRole", row.eligibleForRole(), "populationGames", stats.games(),
            "sampleGames", stats.picks(), "wins", stats.wins(), "winrate", stats.winrate(), "pickrate", stats.pickrate(),
            "banrate", stats.banrate());
    }

    private static Double metaSort(Map<String, Object> row, String sort) {
        if (row.get("deltaFromBaseline") instanceof Map<?, ?> delta) {
            Object change = delta.get(sort.equals("winrate_delta") ? "winratePp" : "pickratePp");
            if (change instanceof Number number)
                return number.doubleValue();
        }
        return null;
    }

    private static void addDifference(Map<String, Object> row, Map<String, Object> baseline, String field) {
        if (baseline.get(field) instanceof Map<?, ?> && row.get(field) instanceof Map<?, ?>) {
            Map<String, Object> changes = differences(map(baseline.get(field)), map(row.get(field)), RATES, METRICS);
            if (!changes.isEmpty())
                row.put("deltaFromBaseline", changes);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }
}
