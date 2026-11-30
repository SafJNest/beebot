package com.safjnest.spring.mcp;

import static com.safjnest.spring.mcp.IodidMcpChampions.requireSample;
import static com.safjnest.spring.mcp.IodidMcpChampions.requiredChampion;
import static com.safjnest.spring.mcp.IodidMcpResponse.*;
import static com.safjnest.spring.mcp.IodidMcpTool.invalid;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.ai.mcp.annotation.McpTool;

import com.safjnest.lol.model.ChampionStatistics;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.model.PlayerChampionStats;
import com.safjnest.lol.model.match.Match;
import com.safjnest.lol.model.match.MatchOrder;
import com.safjnest.lol.model.match.Participant;
import com.safjnest.lol.model.statistics.ProfileActivity;
import com.safjnest.lol.model.statistics.ProfileStatistics;
import com.safjnest.lol.model.statistics.shared.ProfileLeafStats;
import com.safjnest.lol.model.summoner.Rank;
import com.safjnest.lol.model.summoner.Summoner;
import com.safjnest.lol.service.ChampionService.StoredStatistics;
import com.safjnest.lol.service.MatchService;
import com.safjnest.lol.service.MatchService.StoredPage;
import com.safjnest.lol.service.ProfileService;
import com.safjnest.lol.service.RankService;
import com.safjnest.lol.service.SummonerService;
import com.safjnest.lol.utils.GameQueueTypeUtils;
import com.safjnest.spring.controller.lol.LolApiParameters;
import com.safjnest.spring.mcp.IodidMcpTool.Arguments;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;

public final class IodidMcpPlayers {

    private static final List<String> COMPARABLE_METRICS = List.of("sampleGames", "kda", "averageKills", "averageDeaths",
        "averageAssists", "averageCs", "averageGold", "averageVision", "averageDamage");

    private final ProfileService profiles = new ProfileService();
    private final IodidMcpChampions champions;

    IodidMcpPlayers(IodidMcpChampions champions) {
        this.champions = champions;
    }

    @McpTool(name = "get_player_profile",
        description = "Read a stored player's identity, level, icon and ranks by queue.")
    public CallToolResult profileTool(CallToolRequest request) {
        return toolResult(request, this::profile);
    }

    private Map<String, Object> profile(Arguments args) {
        return profile(player(args));
    }

    @McpTool(name = "get_player_stats",
        description = "Read a persisted player aggregate at the exact queue, season and patch scope.")
    public CallToolResult statsTool(CallToolRequest request) {
        return toolResult(request, this::stats);
    }

    private Map<String, Object> stats(Arguments args) {
        Filter filter = profileFilter(args);
        Summoner player = player(args);
        return stats(player, filter, statistics(player, filter), args);
    }

    @McpTool(name = "get_player_champions",
        description = "Read the player's best or most played champions from a persisted player aggregate.")
    public CallToolResult championsTool(CallToolRequest request) {
        return toolResult(request, this::champions);
    }

    private Map<String, Object> champions(Arguments args) {
        Filter filter = profileFilter(args);
        Summoner player = player(args);
        return champions(player, filter, statistics(player, filter), args);
    }

    @McpTool(name = "get_player_activity",
        description = "Read a stored activity summary by exact period, queue and champion, with optional sessions and activity breakdowns.")
    public CallToolResult activityTool(CallToolRequest request) {
        return toolResult(request, this::activity);
    }

    private Map<String, Object> activity(Arguments args) {
        Filter filter = activityFilter(args);
        Summoner player = player(args);
        return activity(player, filter, args.strings("include"), args.integer("limit"));
    }

    @McpTool(name = "get_player_matches",
        description = "Read a bounded page of stored matches for a player without a total count. Returns that player's performance in each match.")
    public CallToolResult matchesTool(CallToolRequest request) {
        return toolResult(request, this::matches);
    }

    private Map<String, Object> matches(Arguments args) {
        Summoner player = player(args);
        Filter filter = matchFilter(args, player.region());
        int offset = args.integer("offset");
        int limit = args.integer("limit");
        StoredPage page = MatchService.findPage(player.puuid(), filter, offset, limit, LolApiParameters.matchOrder(args.text("sort")));
        List<Map<String, Object>> rows = page.matches().stream()
            .map(match -> IodidMcpMatches.playerMatch(match, player.puuid(), args.strings("include"))).toList();
        return fields("player", identity(player), "url", playerUrl(player), "scope", scope(filter), "matches", rows,
            "limit", limit, "offset", offset, "hasMore", page.hasMore());
    }

    @McpTool(name = "get_player_overview",
        description = "Read player profile and ranks, persisted statistics, top champions and recent sessions. Patch scopes apply to statistics and champion rows.")
    public CallToolResult overviewTool(CallToolRequest request) {
        return toolResult(request, this::overview);
    }

    private Map<String, Object> overview(Arguments args) {
        Filter filter = profileFilter(args);
        Summoner player = player(args);
        List<String> include = args.strings("include");
        Sections sections = new Sections();
        if (include.contains("profile"))
            sections.read("profile", () -> profile(player));
        ProfileStatistics[] stored = new ProfileStatistics[1];
        if (include.contains("stats"))
            sections.read("stats", () -> {
                stored[0] = statistics(player, filter);
                return stats(player, filter, stored[0], args);
            });
        if (include.contains("champions"))
            sections.read("champions", () -> champions(player, filter, include.contains("stats")
                ? available(stored[0], "profile_stats_unavailable", "No stored statistics for this player and scope")
                : statistics(player, filter), args));
        if (include.contains("activity"))
            sections.read("activity", () -> {
                if (filter.patch() != null)
                    throw new Missing("activity_patch_unavailable", "Stored player activity does not support the patch filter");
                return activity(player, filter, List.of("sessions"), args.integer("activityLimit"));
            });
        return sections.result("player", identity(player), "scope", scope(filter), "url", playerUrl(player));
    }

    @McpTool(name = "compare_players",
        description = "Compare persisted statistics for 2–5 players in one region and scope, using the first player as baseline.")
    public CallToolResult compareTool(CallToolRequest request) {
        return toolResult(request, this::compare);
    }

    private Map<String, Object> compare(Arguments args) {
        LeagueShard region = LolApiParameters.requiredShard(args.text("region"));
        Filter filter = profileFilter(args);
        List<String> inputs = args.strings("players");
        Map<String, Summoner> players = new LinkedHashMap<>();
        Sections sections = new Sections();
        Set<String> puuids = new HashSet<>();
        for (int index = 0; index < inputs.size(); index++) {
            String input = inputs.get(index);
            String label = "player_" + (index + 1);
            try {
                Summoner player = player(input, region);
                if (!puuids.add(player.puuid()))
                    throw invalid("players", "must identify different players");
                players.put(label, player);
            } catch (Missing missing) {
                sections.issue(label, missing.code, missing.getMessage());
            } catch (IodidMcpTool.InvalidArgument invalid) {
                throw invalid;
            } catch (RuntimeException failure) {
                sections.failed(label, failure);
            }
        }
        Map<String, ProfileStatistics> stored = profiles.getStatistics(List.copyOf(puuids), region, filter);
        Map<String, Object> baseline = Map.of();
        for (Map.Entry<String, Summoner> entry : players.entrySet()) {
            Map<String, Object> comparedTo = baseline;
            Map<String, Object> row = sections.read(entry.getKey(), () -> {
                Summoner player = entry.getValue();
                ProfileStatistics stats = available(stored.get(player.puuid()), "profile_stats_unavailable",
                    "No stored statistics for this player and scope");
                ProfileLeafStats total = stats.total();
                requireSample(total.games, args.integer("minGames"));
                Map<String, Object> metrics = metrics(total);
                Map<String, Object> changes = differences(comparedTo, metrics, List.of("winrate"), COMPARABLE_METRICS);
                return fields("player", identity(player), "updatedAt", positive(stats.lastUpdate), "url", playerUrl(player),
                    "metrics", metrics, "deltaFromBaseline", changes.isEmpty() ? null : changes);
            });
            if (entry.getKey().equals("player_1") && row.get("metrics") instanceof Map<?, ?>)
                baseline = map(row.get("metrics"));
        }
        return sections.result("baseline", "player_1", "region", region, "scope", scope(filter));
    }

    @McpTool(name = "analyze_player",
        description = "Summarize a bounded sample of recent stored matches, compare older and newer halves, and report observed builds and an optional rank benchmark.")
    public CallToolResult analyzeTool(CallToolRequest request) {
        return toolResult(request, this::analyze);
    }

    private Map<String, Object> analyze(Arguments args) {
        Summoner player = player(args);
        Filter filter = matchFilter(args, player.region());
        if (args.has("referenceRank") && (filter.patch() == null || filter.champion() == 0
                || filter.queue() == null || !GameQueueTypeUtils.championBuildQueues().contains(filter.queue())
                || (GameQueueTypeUtils.hasLane(filter.queue()) && filter.lane() == null)))
            throw invalid("referenceRank", "requires patch, champion, a champion statistics queue, and role when supported");
        List<String> include = args.has("include") ? args.strings("include") : args.has("referenceRank")
            ? List.of("performance", "trend", "builds", "reference") : List.of("performance", "trend", "builds");
        if (args.has("referenceRank") && !include.contains("reference"))
            throw invalid("include", "must contain reference when referenceRank is supplied");
        Sections sections = new Sections();
        int limit = args.integer("limit");
        List<Match> matches = MatchService.findPage(player.puuid(), filter, 0, limit, MatchOrder.DESC).matches();
        List<Match> played = matches.stream().filter(match -> IodidMcpMatches.participant(match, player.puuid()) != null).toList();
        Map<String, Object> totals = sample(played, player.puuid());
        int minimum = args.integer("minGames");
        if (include.contains("performance"))
            sections.read("performance", () -> {
                requireSample(played.size(), minimum);
                return totals;
            });
        if (include.contains("trend"))
            sections.read("trend", () -> {
                requireSample(played.size(), Math.max(2, minimum));
                int half = played.size() / 2;
                Map<String, Object> newer = sample(played.subList(0, half), player.puuid());
                Map<String, Object> older = sample(played.subList(half, played.size()), player.puuid());
                return fields("older", older, "newer", newer, "deltaFromOlder", differences(older, newer,
                    List.of("winrate"), List.of("kda")));
            });
        if (include.contains("builds"))
            sections.read("builds", () -> {
                requireSample(played.size(), minimum);
                return usedBuilds(played, player.puuid());
            });
        if (include.contains("reference"))
            sections.read("reference", () -> reference(args, filter, totals, played.size()));
        return sections.result("player", identity(player), "scope", scope(filter), "url", playerUrl(player),
            "sampleGames", played.size(), "sampleLimit", limit);
    }

    static Map<String, Object> identity(Summoner player) {
        return fields("puuid", player.puuid(), "riotId", player.riotId(), "region", player.region());
    }

    static Summoner player(String identity, LeagueShard region) {
        String value = identity.strip();
        int separator = value.lastIndexOf('#');
        Summoner result;
        if (separator >= 0) {
            if (separator == 0 || separator == value.length() - 1)
                throw invalid("player", "must use gameName#tagLine or a PUUID");
            result = SummonerService.findByRiotId(value.substring(0, separator).strip(), value.substring(separator + 1).strip(), region);
        } else {
            if (!value.matches("[A-Za-z0-9_-]{1,128}"))
                throw invalid("player", "must use gameName#tagLine or a PUUID");
            result = SummonerService.find(value, region);
        }
        return available(result, "player_not_found", "No stored player for this identity and region");
    }

    Map<String, Object> profile(Summoner player) {
        Map<GameQueueType, Rank> ranks = RankService.find(player.puuid(), player.region());
        return fields("player", identity(player), "level", player.level(), "icon", player.icon(), "ranks", ranks,
            "url", playerUrl(player));
    }

    private static Summoner player(Arguments args) {
        return player(args.text("player"), LolApiParameters.requiredShard(args.text("region")));
    }

    private ProfileStatistics statistics(Summoner player, Filter filter) {
        return available(profiles.getStatistics(player.puuid(), player.region(), filter), "profile_stats_unavailable",
            "No stored statistics for this player and scope");
    }

    private static Map<String, Object> stats(Summoner player, Filter filter, ProfileStatistics stats, Arguments args) {
        ProfileLeafStats total = stats.total();
        requireSample(total.games, args.integer("minGames"));
        Map<String, Object> result = statisticsContext(player, filter, stats);
        result.put("metrics", metrics(total));
        if (args.strings("include").contains("queues"))
            result.put("queues", stats.queueStats().entrySet().stream()
                .map(entry -> fields("queue", entry.getKey(), "metrics", metrics(entry.getValue()))).toList());
        if (args.strings("include").contains("roles"))
            result.put("roles", stats.laneStats().entrySet().stream()
                .map(entry -> fields("role", entry.getKey(), "metrics", metrics(entry.getValue()))).toList());
        return result;
    }

    private static Map<String, Object> champions(Summoner player, Filter filter, ProfileStatistics stats, Arguments args) {
        int minimum = args.integer("minGames");
        Comparator<Map.Entry<Integer, ProfileLeafStats>> order = switch (args.has("sort") ? args.text("sort") : "games") {
            case "winrate" -> Comparator.comparingDouble(entry -> -entry.getValue().winratePercent());
            case "kda" -> Comparator.comparingDouble(entry -> -entry.getValue().kdaVal());
            default -> Comparator.comparingLong(entry -> -entry.getValue().games);
        };
        List<Map.Entry<Integer, ProfileLeafStats>> filtered = stats.championStats().entrySet().stream()
            .filter(entry -> entry.getValue().games >= minimum)
            .sorted(order.thenComparingLong(entry -> -entry.getValue().games).thenComparing(Map.Entry::getKey)).toList();
        int offset = args.integer("offset");
        int limit = args.integer("limit");
        List<Map<String, Object>> rows = filtered.stream().skip(offset).limit(limit)
            .map(entry -> fields("championId", entry.getKey(), "metrics", metrics(entry.getValue()))).toList();
        Map<String, Object> result = statisticsContext(player, filter, stats);
        result.putAll(fields("champions", rows, "total", filtered.size(), "limit", limit, "offset", offset,
            "hasMore", offset + rows.size() < filtered.size()));
        return result;
    }

    private Map<String, Object> activity(Summoner player, Filter filter, List<String> include, int limit) {
        ProfileActivity activity = available(profiles.findActivity(player.region(), player.puuid(), filter), "activity_unavailable",
            "No stored activity for this player and exact scope");
        ProfileActivity.Coverage coverage = activity.coverage();
        Map<String, Object> result = fields("player", identity(player), "scope", scope(filter), "url", playerUrl(player),
            "coverage", coverage, "updatedAt", coverage == null ? null : positive(coverage.calculatedAt()), "summary", activity.summary());
        if (include.contains("sessions") && activity.recentSessions() != null)
            result.put("sessions", activity.recentSessions().stream().limit(limit).toList());
        if (include.contains("heatmap"))
            result.put("heatmap", activity.heatmap());
        if (include.contains("queues"))
            result.put("queues", activity.queueActivity());
        return result;
    }

    private Map<String, Object> reference(Arguments args, Filter filter, Map<String, Object> totals, int sampleGames) {
        if (!args.has("referenceRank"))
            throw new Missing("reference_rank_required", "Supply referenceRank for a rank benchmark");
        requireSample(sampleGames, args.integer("minGames"));
        Filter scope = Filter.championBuild(filter.champion(), filter.patch(), filter.queue())
            .setRegion(filter.region()).setLane(filter.lane()).setRank(LolApiParameters.rank(args.text("referenceRank")));
        StoredStatistics stored = champions.statistics(scope, Collections.singletonMap(filter.champion(), filter.lane()));
        ChampionStatistics stats = available(stored.champions().get(filter.champion()), "reference_unavailable",
            "No stored rank benchmark for the selected champion and scope");
        requireSample(stats.picks(), args.integer("minGames"));
        return fields("scope", scope(scope), "metrics", IodidMcpChampions.metrics(stats), "updatedAt", positive(stored.updatedAt()),
            "playerSampleGames", sampleGames, "playerMinusReferenceWinratePp", delta(stats.winrate(), numeric(totals, "winrate"), 100),
            "playerMinusReferenceKda", delta(stats.overview().kda(), numeric(totals, "kda"), 1));
    }

    private static Map<String, Object> usedBuilds(List<Match> matches, String puuid) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Match match : matches) {
            Participant participant = IodidMcpMatches.participant(match, puuid);
            rows.add(fields("matchId", match.gameId, "patch", match.patch, "championId", participant.champion,
                "buildPath", participant.buildPath == null || participant.buildPath.isEmpty() ? null : participant.buildPath,
                "finalItems", IodidMcpMatches.finalItems(participant), "win", participant.win));
        }
        if (rows.isEmpty())
            throw new Missing("builds_unavailable", "No stored match samples for this player and scope");
        return fields("sampleGames", rows.size(), "matches", rows);
    }

    private static Map<String, Object> sample(List<Match> matches, String puuid) {
        PlayerChampionStats sample = new PlayerChampionStats(0);
        for (Match match : matches) {
            Participant participant = IodidMcpMatches.participant(match, puuid);
            sample.add(participant.kills, participant.deaths, participant.assists, 0, participant.win);
        }
        return fields("sampleGames", sample.getGames(), "wins", sample.getWins(),
            "winrate", sample.getGames() == 0 ? null : sample.winrate() / 100,
            "kda", sample.getGames() == 0 ? null : sample.avgKDA(), "averageKills", sample.avgKills(),
            "averageDeaths", sample.avgDeaths(), "averageAssists", sample.avgAssists(),
            "oldestMatchAt", matches.isEmpty() ? null : positive(matches.getLast().timeStart),
            "newestMatchAt", matches.isEmpty() ? null : positive(matches.getFirst().timeStart));
    }

    private static Map<String, Object> metrics(ProfileLeafStats stats) {
        return fields("sampleGames", stats.games, "wins", stats.wins, "winrate", stats.games == 0 ? null : stats.winratePercent() / 100,
            "kda", stats.games == 0 ? null : stats.kdaVal(), "averageKills", stats.avgKills(), "averageDeaths", stats.avgDeaths(),
            "averageAssists", stats.avgAssists(), "averageCs", stats.avgCs(), "averageGold", stats.avgGold(),
            "averageVision", stats.avgVision(), "averageDamage", stats.avgDamage());
    }

    private static Map<String, Object> statisticsContext(Summoner player, Filter filter, ProfileStatistics stats) {
        return fields("player", identity(player), "scope", scope(filter), "url", playerUrl(player),
            "updatedAt", positive(stats.lastUpdate), "oldestMatchAt", positive(stats.oldestMatchAt),
            "newestMatchAt", positive(stats.newestMatchAt));
    }

    private static Filter profileFilter(Arguments args) {
        return LolApiParameters.profileFilter(args.text("queue"), args.text("patch"), args.text("season"));
    }

    private static Filter activityFilter(Arguments args) {
        GameQueueType queue = LolApiParameters.activityQueue(args.text("queue"));
        int champion = args.has("champion") ? requiredChampion(args.text("champion")).getId() : 0;
        return LolApiParameters.activityFilter(args.longValue("timeStart"), args.longValue("timeEnd"), queue, champion);
    }

    private static Filter matchFilter(Arguments args, LeagueShard region) {
        GameQueueType queue = LolApiParameters.optionalQueue(args.text("queue"));
        int champion = args.has("champion") ? requiredChampion(args.text("champion")).getId() : 0;
        LaneType role = LolApiParameters.matchLane(args.text("role"), queue);
        return LolApiParameters.matchesFilter(args.longValue("timeStart"), args.longValue("timeEnd"),
            args.text("season"), args.has("timeStart") || args.has("timeEnd"), queue, champion)
            .setPatch(LolApiParameters.patch(args.text("patch"))).setLane(role).setRegion(region);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }
}
