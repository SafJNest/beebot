package com.safjnest.spring.mcp;

import static com.safjnest.spring.mcp.IodidMcpTool.array;
import static com.safjnest.spring.mcp.IodidMcpTool.choice;
import static com.safjnest.spring.mcp.IodidMcpTool.integer;
import static com.safjnest.spring.mcp.IodidMcpTool.string;
import static com.safjnest.spring.mcp.IodidMcpTool.text;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.mcp.annotation.provider.tool.SyncStatelessMcpToolProvider;

import com.safjnest.lol.model.ChaosLevel;
import com.safjnest.lol.model.record.RecordMetric;
import com.safjnest.lol.service.BraveryService;
import com.safjnest.lol.utils.GameQueueTypeUtils;
import com.safjnest.lol.utils.LaneTypeUtils;
import com.safjnest.lol.utils.LeagueShardUtils;
import com.safjnest.spring.mcp.IodidMcpTool.Parameter;

import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;

import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.lol.TierType;

final class IodidMcpTools {

    static final List<String> RANKS = names(Arrays.stream(TierType.values()).filter(value -> value != TierType.UNRANKED).toList());
    static final List<String> MATCH_QUEUES = names(Arrays.asList(GameQueueType.values()));
    private static final List<String> BUILD_DETAILS = List.of("items", "runes", "spells", "skills", "arena");

    private static final Parameter REGION = choice("region", "League shard. Omit for global aggregate scope.", names(LeagueShardUtils.getActives()));
    private static final Parameter PLAYER_REGION = choice("region", "League shard of the player or group of players.", names(LeagueShardUtils.getActives())).requiredValue();
    private static final Parameter RANK = choice("rank", "Rank threshold for champion aggregates. Omit for all ranks.", RANKS);
    private static final Parameter CHAMPION_QUEUE = choice("queue", "Exact stored champion aggregate queue. Defaults to Solo/Duo.",
        names(GameQueueTypeUtils.championBuildQueues())).documentedDefault("TEAM_BUILDER_RANKED_SOLO");
    private static final Parameter MATCH_QUEUE = choice("queue", "Exact match or profile queue. Omit for all queues.", MATCH_QUEUES);
    private static final Parameter ROLE = choice("role", "Role within the selected lane-based queue. UTILITY is support.", names(LaneTypeUtils.playables()));
    private static final Parameter PATCH = string("patch", "Data patch in major.minor form, for example 16.26.", 3, 7, "(0|[1-9][0-9]{0,2})\\.(0|[1-9][0-9]{0,2})");
    private static final Parameter PLAYER = text("player", "Player PUUID or exact Riot ID in gameName#tagLine form.", 128);
    private static final Parameter CHAMPION = text("champion", "Champion name or numeric champion ID as a string.", 40);
    private static final Parameter OPPONENT = text("opponent", "Opponent champion name or numeric champion ID as a string.", 40);
    private static final Parameter MATCH_ID = text("matchId", "Full match ID, for example EUW1_123456789.", 30).requiredValue();
    private static final Parameter OFFSET = integer("offset", "Zero-based offset into the filtered results.", 0, 1000).documentedDefault(0);
    private static final Parameter TIME_START = integer("timeStart", "Inclusive start in Unix epoch milliseconds.", 1, 253402300799999L);
    private static final Parameter TIME_END = integer("timeEnd", "Inclusive end in Unix epoch milliseconds.", 1, 253402300799999L);
    private static final Parameter PROFILE_SEASON = string("season", "Configured season year such as 2026, or all. Defaults to current season, or the patch's season when selecting a patch.", 3, 4, "all|20[0-9]{2}");
    private static final Parameter MATCH_SEASON = choice("season", "Match history period when no time bounds are supplied. Omit to use the current season or the explicit time bounds.", List.of("current", "previous", "all"));
    private static final List<Parameter> CHAMPION_SCOPE = List.of(PATCH, CHAMPION_QUEUE, RANK, REGION, ROLE);
    private static final List<Parameter> COMPARISON_SCOPE = List.of(CHAMPION_QUEUE, RANK, REGION, ROLE);
    private static final List<Parameter> PROFILE_SCOPE = List.of(PLAYER.requiredValue(), PLAYER_REGION, MATCH_QUEUE, PATCH, PROFILE_SEASON);
    private static final List<Parameter> MATCH_SCOPE = List.of(PLAYER.requiredValue(), PLAYER_REGION, MATCH_QUEUE, PATCH, CHAMPION, ROLE, MATCH_SEASON, TIME_START, TIME_END);
    private static final Parameter OPTION_LIMIT = integer("optionLimit", "Maximum number of choices per build option list or item slot.", 1, 5).documentedDefault(3);

    private final Map<String, IodidMcpTool> tools;

    IodidMcpTools() {
        IodidMcpChampions champions = new IodidMcpChampions();
        IodidMcpPlayers players = new IodidMcpPlayers(champions);
        IodidMcpCatalog catalog = new IodidMcpCatalog(players);
        IodidMcpMatches matches = new IodidMcpMatches();
        IodidMcpBravery bravery = new IodidMcpBravery();
        IodidMcpStaticData staticData = new IodidMcpStaticData();
        Map<String, List<Parameter>> inputs = new LinkedHashMap<>();

        add(inputs, "search",
            text("query", "Player name or Riot ID, champion name or ID, full match ID, or Iodid page title.", 128).requiredValue());
        add(inputs, "fetch",
            text("id", "Exact opaque ID returned by search.", 160).requiredValue());
        add(inputs, "get_metadata",
            CHAMPION_QUEUE, RANK, REGION, array("patches", "Up to six patches to check for coverage. Defaults to the six most recent catalog patches.", PATCH, 1, 6),
            include("include", "Optional stored dataset coverage. The catalog is always returned.", List.of("coverage"), List.of("coverage"), 0));
        add(inputs, "get_static_data",
            choice("dataset", "Riot Data Dragon catalog to read.", IodidMcpStaticData.DATASETS).requiredValue(),
            PATCH, text("query", "Filter by exact numeric ID or part of the name.", 80),
            integer("offset", "Zero-based offset into the filtered catalog.", 0, 10000).documentedDefault(0),
            limit("Catalog entries per page.", IodidMcpStaticData.DEFAULT_LIMIT, 25));

        add(inputs, "get_champion_stats", CHAMPION_SCOPE,
            CHAMPION.requiredValue(), minGames(1), include("include", "Additional stored statistic sections.", List.of("roles", "powerCurve", "trend", "damageProfile"), List.of(), 0));
        add(inputs, "get_champion_builds", CHAMPION_SCOPE,
            CHAMPION.requiredValue(), minGames(1), OFFSET, limit("Build variants per page.", 5, 10), OPTION_LIMIT,
            sort("Order by stored ranking, raw win rate, or number of games.", "ranked", "winrate", "games"),
            include("include", "Optional sections for each variant. Arena options require the arena section.", BUILD_DETAILS, List.of(), 0));
        add(inputs, "get_champion_matchups", CHAMPION_SCOPE,
            CHAMPION.requiredValue(), OPPONENT, minGames(1), OFFSET, limit("Opponent rows per page.", 10, 25), matchupSort());

        add(inputs, "get_player_profile",
            PLAYER.requiredValue(), PLAYER_REGION);
        add(inputs, "get_player_stats", PROFILE_SCOPE,
            minGames(1), include("include", "Optional breakdowns derived from the same stored aggregate.", List.of("queues", "roles"), List.of(), 0));
        add(inputs, "get_player_champions", PROFILE_SCOPE,
            minGames(1), OFFSET, limit("Champion rows per page.", 10, 25), sort("Rank champions by games, win rate, or KDA, descending.", "games", "winrate", "kda"));
        add(inputs, "get_player_activity",
            PLAYER.requiredValue(), PLAYER_REGION, MATCH_QUEUE, CHAMPION, TIME_START, TIME_END, limit("Maximum number of recent sessions.", 5, 20),
            include("include", "Additional activity sections.", List.of("sessions", "heatmap", "queues"), List.of("sessions"), 0));
        add(inputs, "get_player_matches", MATCH_SCOPE,
            OFFSET, limit("Matches per page.", 10, 30), sort("Order by stored match start time.", "timeStart:desc", "timeStart:asc"),
            include("include", "Optional fields for the selected player's match rows.", List.of("items", "rankProgress"), List.of(), 0));
        add(inputs, "get_match_details", MATCH_ID,
            include("include", "Optional fields for bans and participant details.", List.of("bans", "items", "rankProgress"), List.of("bans", "items"), 0));
        add(inputs, "get_match_timeline", MATCH_ID, OFFSET,
            limit("Maximum number of chronological events per page.", 30, 60),
            array("eventTypes", "Stored event groups to merge in chronological order.", choice("eventType", "Timeline event group.", IodidMcpMatches.EVENT_TYPES), 1, 6).documentedDefault(IodidMcpMatches.HIGHLIGHTS),
            integer("fromMillis", "Inclusive milliseconds since match start.", 0, 86400000).documentedDefault(0),
            integer("toMillis", "Inclusive milliseconds since match start. Omit for the end of the match.", 0, 86400000),
            include("include", "Additional timeline identifiers or dragon soul result.", List.of("participants", "dragonSoul"), List.of("participants"), 0));
        add(inputs, "get_leaderboard",
            REGION, choice("rank", "Exact rank tier. Omit for all ranked tiers.", RANKS),
            choice("queue", "Competitive queue. Defaults to ranked Solo/Duo.", names(GameQueueTypeUtils.leaderboardQueues())).documentedDefault("RANKED_SOLO_5X5"),
            ROLE, text("champion", "Filter to players marked as one-tricks of this champion name or numeric ID.", 40),
            integer("page", "One-based page in competitive standings.", 1, 100).documentedDefault(1), limit("Players per page.", 10, 25));
        add(inputs, "get_tier_list", CHAMPION_SCOPE,
            OFFSET, minGames(1), limit("Champion rows per role.", 10, 25),
            sort("Order results by Iodid tier score, win rate, pick rate, or games.", "tier", "winrate", "pickrate", "games"));
        add(inputs, "get_records", REGION,
            choice("metric", "Stored record metric.", names(Arrays.asList(RecordMetric.values()))), CHAMPION, OFFSET,
            integer("limit", "Rows per metric page. Defaults to 10 when metric is selected.", 1, 25));

        add(inputs, "get_champion_overview", CHAMPION_SCOPE,
            CHAMPION.requiredValue(), minGames(1), limit("Maximum rows per multi-row section.", 5, 10), OPTION_LIMIT,
            include("buildInclude", "Optional details inside the builds section.", BUILD_DETAILS, List.of(), 0),
            include("include", "Overview sections to request.", List.of("stats", "builds", "matchups", "tierList"),
                List.of("stats", "builds", "matchups", "tierList"), 1));
        add(inputs, "get_player_overview", PROFILE_SCOPE,
            minGames(1), limit("Maximum champion rows, by games.", 5, 15),
            integer("activityLimit", "Maximum recent sessions in the activity section.", 1, 10).documentedDefault(5),
            include("include", "Overview sections to request.", List.of("profile", "stats", "champions", "activity"),
                List.of("profile", "stats", "champions", "activity"), 1));

        add(inputs, "compare_champions", CHAMPION_SCOPE,
            array("champions", "Ordered list of champions. The first is the baseline.", CHAMPION, 2, 5).requiredValue(), minGames(1));
        add(inputs, "compare_players",
            array("players", "Ordered player identities in the specified region. The first is the baseline.", PLAYER, 2, 5).requiredValue(),
            PLAYER_REGION, MATCH_QUEUE, PATCH, PROFILE_SEASON, minGames(1));
        add(inputs, "compare_patches", COMPARISON_SCOPE,
            array("champions", "Champion names or IDs to compare across all patches, maximum four.", CHAMPION, 1, 4).requiredValue(),
            patches(5), minGames(1));
        add(inputs, "compare_builds", CHAMPION_SCOPE,
            CHAMPION.requiredValue(), array("buildIds", "Ordered build IDs. The first is the baseline.", text("buildId", "Stored ordered-core build ID.", 128), 2, 5).requiredValue(), minGames(2));
        add(inputs, "analyze_player", MATCH_SCOPE,
            limit("Maximum recent matches in the analysis sample.", 15, 30), minGames(3),
            choice("referenceRank", "Optional champion aggregate rank threshold. Requires patch, champion, queue and role when the queue has lanes.", RANKS),
            include("include", "Include performance, a recent trend, observed builds or a rank reference. Defaults to reference as well when referenceRank is supplied.",
                List.of("performance", "trend", "builds", "reference"), null, 1));
        add(inputs, "analyze_match", MATCH_ID,
            integer("eventLimit", "Maximum number of chronological highlight events.", 1, 40).documentedDefault(20),
            include("include", "Match analysis sections to request.", List.of("performance", "timeline"), List.of("performance", "timeline"), 1));
        add(inputs, "analyze_matchup", CHAMPION_SCOPE,
            CHAMPION.requiredValue(), OPPONENT.requiredValue(), minGames(1),
            include("include", "Matchup data to return. Opponent-specific builds may be unavailable.", List.of("matchup", "builds"), List.of("matchup", "builds"), 1));
        add(inputs, "analyze_meta", COMPARISON_SCOPE,
            patches(4), minGames(100), limit("Maximum champion-role rows returned per patch.", 10, 20),
            sort("Rank changes by pick-rate or win-rate gain, descending.", "pickrate_delta", "winrate_delta"));

        add(inputs, "generate_bravery_build",
            PATCH, CHAMPION, ROLE,
            choice("chaos", "STANDARD keeps a published build, SPICY shuffles a low win-rate build, EXTREME mixes the champion's worst items with anti-synergy items, UNHINGED is fully random, TROLL applies a theme or transplants another champion's build.",
                names(Arrays.asList(ChaosLevel.values()))).documentedDefault("STANDARD"),
            integer("seed", "Seed for a reproducible build. Omit to generate one; it is returned.", 0, BraveryService.MAX_SEED));

        SyncStatelessMcpToolProvider provider = new SyncStatelessMcpToolProvider(List.of(catalog, champions, players, matches, bravery, staticData));
        Map<String, SyncToolSpecification> specifications = new LinkedHashMap<>();
        for (SyncToolSpecification spec : provider.getToolSpecifications()) {
            if (specifications.putIfAbsent(spec.tool().name(), spec) != null)
                throw new IllegalStateException("Duplicate Iodid MCP tool " + spec.tool().name());
        }
        if (!specifications.keySet().equals(inputs.keySet()))
            throw new IllegalStateException("Iodid MCP tool annotations and input schemas differ");

        Map<String, IodidMcpTool> registered = new LinkedHashMap<>();
        inputs.forEach((name, parameters) -> registered.put(name, IodidMcpTool.from(specifications.get(name), parameters)));
        tools = Collections.unmodifiableMap(registered);
    }

    IodidMcpTools(Map<String, IodidMcpTool> tools) {
        this.tools = Map.copyOf(tools);
    }

    List<Map<String, Object>> definitions() {
        return tools.values().stream().map(IodidMcpTool::definition).toList();
    }

    IodidMcpTool get(String name) {
        return tools.get(name);
    }

    private static Parameter patches(int maximum) {
        return array("patches", "Ordered patches in major.minor form. The first is the baseline.", PATCH, 2, maximum).requiredValue();
    }

    private static Parameter minGames(int fallback) {
        return integer("minGames", "Minimum number of games in the statistical sample.", 1, 10_000_000).documentedDefault(fallback);
    }

    private static Parameter limit(String description, int fallback, int maximum) {
        return integer("limit", description, 1, maximum).documentedDefault(fallback);
    }

    private static Parameter sort(String description, String... values) {
        return choice("sort", description, List.of(values)).documentedDefault(values[0]);
    }

    private static Parameter matchupSort() {
        return sort("Sort by sample games (descending) or raw win rate.", "games", "winrate_desc", "winrate_asc");
    }

    private static Parameter include(String name, String description, List<String> values, List<String> fallback, int minimum) {
        Parameter parameter = array(name, description, choice("section", "Section name.", values), minimum, values.size());
        return fallback == null ? parameter : parameter.documentedDefault(fallback);
    }

    private static List<String> names(List<? extends Enum<?>> values) {
        return values.stream().map(Enum::name).toList();
    }

    private static void add(Map<String, List<Parameter>> inputs, String name, Parameter... parameters) {
        add(inputs, name, List.of(), parameters);
    }

    private static void add(Map<String, List<Parameter>> inputs, String name, List<Parameter> scope, Parameter... parameters) {
        List<Parameter> all = new ArrayList<>(scope);
        all.addAll(List.of(parameters));
        inputs.put(name, List.copyOf(all));
    }
}
