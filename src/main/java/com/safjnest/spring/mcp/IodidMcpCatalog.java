package com.safjnest.spring.mcp;

import static com.safjnest.spring.mcp.IodidMcpChampions.requiredChampion;
import static com.safjnest.spring.mcp.IodidMcpResponse.*;
import static com.safjnest.spring.mcp.IodidMcpTool.invalid;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;

import com.safjnest.database.nosql.MongoDB.ChampionCoverage;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.model.match.Match;
import com.safjnest.lol.model.record.RecordMetric;
import com.safjnest.lol.model.record.RecordPage;
import com.safjnest.lol.model.record.RecordsOverview;
import com.safjnest.lol.model.statistics.shared.ChampionStatsScope;
import com.safjnest.lol.model.summoner.Summoner;
import com.safjnest.lol.model.summoner.SummonerView;
import com.safjnest.lol.service.ChampionService;
import com.safjnest.lol.service.LeaderboardService;
import com.safjnest.lol.service.ProfileRecordService;
import com.safjnest.lol.service.SummonerService;
import com.safjnest.lol.utils.ChampionUtils;
import com.safjnest.lol.utils.GameQueueTypeUtils;
import com.safjnest.lol.utils.LaneTypeUtils;
import com.safjnest.lol.utils.LeagueShardUtils;
import com.safjnest.lol.utils.PatchUtils;
import com.safjnest.lol.utils.SeasonUtils;
import com.safjnest.spring.controller.lol.LolApiParameters;
import com.safjnest.spring.mcp.IodidMcpMatches.Reference;
import com.safjnest.spring.mcp.IodidMcpTool.Arguments;
import com.safjnest.utils.JsonCodec;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;
import no.stelar7.api.r4j.pojo.lol.staticdata.champion.StaticChampion;

public final class IodidMcpCatalog {

    private static final int SEARCH_LIMIT = 12;
    private static final List<Content> CONTENT = List.of(
        new Content("champions", "Champions", "/champions", "Champion catalog and pages for builds, roles and matchups."),
        new Content("tier-list", "Tier List", "/tier-list", "Champion tier scores and statistics by patch, queue, rank, region and role."),
        new Content("leaderboard", "Ranked Leaderboard", "/leaderboard", "Competitive standings for Solo/Duo, Flex and supported premade queues."),
        new Content("records", "Records", "/records", "Stored records for match performance, objectives and champion mastery."),
        new Content("documentation", "Iodid Documentation", "/doc", "Iodid data models, formulas and API documentation."));

    private final LeaderboardService leaderboard = new LeaderboardService();
    private final ProfileRecordService records = new ProfileRecordService();
    private final IodidMcpPlayers players;

    private record Content(String id, String title, String path, String text) {}

    IodidMcpCatalog(IodidMcpPlayers players) {
        this.players = players;
    }

    @McpTool(name = "search",
        description = "Find Iodid players, champions, matches by full match ID, and key site pages. Returns IDs for fetch and citation URLs.")
    public CallToolResult searchTool(
            @McpToolParam(description = "Player name or Riot ID, champion name or ID, full match ID, or Iodid page title.") String query) {
        return toolResult(() -> search(query));
    }

    private Map<String, Object> search(String input) {
        String query = input.strip();
        if (query.isEmpty())
            throw invalid("query", "must not be blank");

        List<Map<String, Object>> results = new ArrayList<>();
        if (query.toUpperCase(Locale.ROOT).matches("[A-Z][A-Z0-9]{1,7}_[1-9][0-9]{0,18}")) {
            Reference ref = Reference.parse(query);
            try {
                Match match = IodidMcpMatches.summary(ref);
                results.add(hit("match:" + match.gameId, "Match " + match.gameId, matchUrl(match.gameId)));
            } catch (Missing unavailable) {
                return fields("results", List.of());
            }
            return fields("results", results);
        }
        String normalized = slug(query);
        if (!normalized.isEmpty()) {
            ChampionUtils.getChampions().values().stream()
                .filter(champion -> slug(champion.getName()).contains(normalized) || normalized.equals(String.valueOf(champion.getId())))
                .sorted(Comparator.comparing((StaticChampion champion) -> !slug(champion.getName()).startsWith(normalized))
                    .thenComparing(StaticChampion::getName))
                .limit(4)
                .map(champion -> hit("champion:" + champion.getId(), champion.getName(), championUrl(champion)))
                .forEach(results::add);
            for (Content content : CONTENT) {
                if (slug(content.title()).contains(normalized) || normalized.contains(slug(content.id())))
                    results.add(hit("content:" + content.id(), content.title(), SITE + content.path()));
            }
        }
        if (SummonerService.normalizeSearch(query).length() >= 2) {
            List<SummonerView> stored = SummonerService.search(query, null);
            for (SummonerView row : stored) {
                if (results.size() >= SEARCH_LIMIT)
                    break;
                Summoner player = row.summoner();
                String url = playerUrl(player);
                if (url != null)
                    results.add(hit("player:" + player.region().name() + ":" + player.puuid(), player.riotId(), url));
            }
        }
        return fields("results", results);
    }

    @McpTool(name = "fetch",
        description = "Retrieve an Iodid resource returned by search as a citable document. Use the dedicated tools for filtered statistics or timelines.")
    public CallToolResult fetchTool(
            @McpToolParam(description = "Exact opaque ID returned by search.") String id) {
        return toolResult(() -> fetch(id));
    }

    private Map<String, Object> fetch(String id) {
        String[] parts = id.split(":", 3);
        if (parts.length < 2 || parts[1].isBlank())
            throw invalid("id", "must be an ID returned by search");
        return switch (parts[0]) {
            case "champion" -> {
                singleId(parts);
                StaticChampion champion = requiredChampion(parts[1]);
                yield document(id, champion.getName(), championUrl(champion), JsonCodec.toJson(IodidMcpChampions.identity(champion)));
            }
            case "player" -> {
                if (parts.length != 3 || !parts[2].matches("[A-Za-z0-9_-]{1,128}"))
                    throw invalid("id", "must use player:REGION:PUUID");
                Summoner player = IodidMcpPlayers.player(parts[2], LolApiParameters.requiredShard(parts[1]));
                yield document(id, player.riotId(), playerUrl(player), JsonCodec.toJson(players.profile(player)));
            }
            case "match" -> {
                singleId(parts);
                Reference ref = Reference.parse(parts[1]);
                Match match = IodidMcpMatches.summary(ref);
                yield document(id, "Match " + match.gameId, matchUrl(match.gameId), JsonCodec.toJson(IodidMcpMatches.details(match, List.of("bans"))));
            }
            case "content" -> {
                singleId(parts);
                Content content = CONTENT.stream().filter(value -> value.id().equals(parts[1])).findFirst()
                    .orElseThrow(() -> new Missing("content_not_found", "Content ID is unavailable"));
                yield document(id, content.title(), SITE + content.path(), content.text());
            }
            default -> throw invalid("id", "must be an ID returned by search");
        };
    }

    @McpTool(name = "get_metadata",
        description = "List patch catalog, configured seasons, enums and optional actual coverage of stored champion statistics for one queue, rank and region.")
    public CallToolResult metadataTool(CallToolRequest request) {
        return toolResult(request, this::metadata);
    }

    private Map<String, Object> metadata(Arguments args) {
        IodidMcpChampions.Scope scope = IodidMcpChampions.Scope.from(args);
        List<String> catalog = List.copyOf(new LinkedHashSet<>(PatchUtils.getPatches().stream().map(PatchUtils::patchMajor).toList()));
        List<String> patches = args.has("patches") ? args.strings("patches") : catalog.stream().limit(6).toList();
        Sections sections = new Sections();
        sections.read("catalog", () -> fields("currentPatch", PatchUtils.patchMajor(PatchUtils.getPatch()), "patches", catalog.stream().limit(30).toList(),
            "seasons", SeasonUtils.getSeasonRanges(), "regions", LeagueShardUtils.getActives(), "roles", LaneTypeUtils.playables(),
            "ranks", IodidMcpTools.RANKS, "championQueues", GameQueueTypeUtils.championBuildQueues(),
            "leaderboardQueues", GameQueueTypeUtils.leaderboardQueues(), "matchQueues", IodidMcpTools.MATCH_QUEUES,
            "recordMetrics", Arrays.asList(RecordMetric.values())));
        if (args.strings("include").contains("coverage"))
            sections.read("coverage", () -> {
                List<Filter> filters = patches.stream().map(patch -> scope.withPatch(patch).filter()).toList();
                Map<ChampionStatsScope, ChampionCoverage> stored = ChampionService.findStatisticsCoverage(filters);
                List<Map<String, Object>> rows = new ArrayList<>();
                for (Filter filter : filters) {
                    ChampionCoverage coverage = stored.get(ChampionStatsScope.from(filter));
                    rows.add(fields("scope", scope(filter), "stored", coverage != null,
                        "sampleGames", coverage == null ? null : coverage.games(),
                        "banSampleGames", coverage == null ? null : coverage.banGames(),
                        "updatedAt", coverage == null ? null : positive(coverage.updatedAt())));
                }
                return fields("dataset", "champion_statistics", "patches", rows);
            });
        return sections.result("url", SITE);
    }

    @McpTool(name = "get_leaderboard",
        description = "Read the current competitive standings at the selected exact rank, queue and region, optionally filtered by role or OTP champion.")
    public CallToolResult leaderboardTool(CallToolRequest request) {
        return toolResult(request, this::leaderboard);
    }

    private Map<String, Object> leaderboard(Arguments args) {
        GameQueueType queue = GameQueueTypeUtils.canonicalQueue(LolApiParameters.queue(args.text("queue")));
        LeagueShard region = LolApiParameters.region(args.text("region"));
        LaneType role = LolApiParameters.role(args.text("role"));
        LolApiParameters.validateRole(queue, role);
        int page = args.integer("page");
        int limit = args.integer("limit");
        Integer otp = args.has("champion") ? requiredChampion(args.text("champion")).getId() : null;
        LeaderboardService.StoredPage stored = leaderboard.findPage(LolApiParameters.rank(args.text("rank")), queue, region,
            role, otp, page, limit);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int index = 0; index < stored.summoners().size(); index++) {
            Summoner player = stored.summoners().get(index);
            rows.add(fields("position", (page - 1) * limit + index + 1, "player", IodidMcpPlayers.identity(player),
                "rank", player.ranks() == null ? null : player.ranks().get(queue), "url", playerUrl(player)));
        }
        return fields("url", SITE + "/leaderboard", "queue", queue, "region", region, "rank", args.text("rank"),
            "role", args.text("role"), "otpChampionId", otp, "page", page, "limit", limit, "total", stored.total(),
            "hasMore", stored.hasMore(), "players", rows);
    }

    @McpTool(name = "get_records",
        description = "Read current-season Iodid records. Omit metric for a five-row overview per metric.")
    public CallToolResult recordsTool(CallToolRequest request) {
        return toolResult(request, this::records);
    }

    private Map<String, Object> records(Arguments args) {
        Filter filter = Filter.canonical();
        LeagueShard region = LolApiParameters.region(args.text("region"));
        if (!args.has("metric")) {
            if (args.has("champion") || args.integer("offset") != 0 || args.has("limit"))
                throw invalid("metric", "is required with champion or pagination");
            RecordsOverview result = records.getGlobalOverview(filter, region);
            return fields("url", SITE + "/records", "region", region, "scope", scope(filter),
                "updatedAt", result.metadata().lastUpdate(), "records", result.records());
        }
        RecordMetric metric = RecordMetric.valueOf(args.text("metric"));
        if (args.has("champion") && !metric.championScoped())
            throw invalid("champion", "is supported only with HIGHEST_MASTERY");
        Integer champion = args.has("champion") ? requiredChampion(args.text("champion")).getId() : null;
        int limit = args.has("limit") ? args.integer("limit") : 10;
        RecordPage page = records.findGlobalPage(filter, metric, region, champion, limit, args.integer("offset"));
        return fields("url", SITE + "/records", "region", region, "scope", scope(filter),
            "metric", metric, "championId", champion, "records", page.records(), "updatedAt", page.metadata().lastUpdate(),
            "limit", limit, "offset", page.offset(), "total", page.metadata().pagination().total(), "hasMore", page.hasMore());
    }

    private static void singleId(String[] parts) {
        if (parts.length != 2)
            throw invalid("id", "must be an ID returned by search");
    }

    private static Map<String, Object> hit(String id, String title, String url) {
        return fields("id", id, "title", title, "url", url);
    }

    private static Map<String, Object> document(String id, String title, String url, String text) {
        return fields("id", id, "title", title, "url", url, "text", text);
    }
}
