package com.safjnest.spring.mcp;

import static com.safjnest.spring.mcp.IodidMcpResponse.*;
import static com.safjnest.spring.mcp.IodidMcpTool.invalid;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.ai.mcp.annotation.McpTool;

import com.safjnest.lol.model.match.Match;
import com.safjnest.lol.model.match.Participant;
import com.safjnest.lol.service.MatchService;
import com.safjnest.spring.controller.lol.LolApiParameters;
import com.safjnest.spring.mcp.IodidMcpTool.Arguments;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;

public final class IodidMcpMatches {

    static final List<String> EVENT_TYPES = List.of("champion_kills", "monster_events", "building_events", "objective_events",
        "turret_plate_events", "ward_events", "item_events", "skill_events", "level_events", "game_events", "snapshots");
    static final List<String> HIGHLIGHTS = EVENT_TYPES.subList(0, 4);

    record Reference(String id, LeagueShard region) {
        static Reference parse(String matchId) {
            String id = matchId.strip().toUpperCase(Locale.ROOT);
            if (!id.matches("[A-Z][A-Z0-9]{1,7}_[1-9][0-9]{0,18}"))
                throw invalid("matchId", "must be a full game ID such as EUW1_123456789");
            return new Reference(id, LolApiParameters.requiredShard(id.substring(0, id.indexOf('_'))));
        }
    }

    private record Event(String type, long timestamp, Object data) {}

    @McpTool(name = "get_match_details",
        description = "Read stored match metadata, team assignments and participant performance.")
    public CallToolResult detailsTool(CallToolRequest request) {
        return toolResult(request, this::details);
    }

    private Map<String, Object> details(Arguments args) {
        Reference ref = Reference.parse(args.text("matchId"));
        return details(summary(ref), args.strings("include"));
    }

    @McpTool(name = "get_match_timeline",
        description = "Read chronological events from the stored match timeline with pagination, event types and time bounds.")
    public CallToolResult timelineTool(CallToolRequest request) {
        return toolResult(request, this::timeline);
    }

    private Map<String, Object> timeline(Arguments args) {
        Reference ref = Reference.parse(args.text("matchId"));
        long start = args.longValue("fromMillis");
        long end = args.has("toMillis") ? args.longValue("toMillis") : Long.MAX_VALUE;
        if (start > end)
            throw invalid("toMillis", "must be greater than or equal to fromMillis");
        return timeline(ref, args.strings("eventTypes"), args.integer("offset"), args.integer("limit"), start, end, args.strings("include"));
    }

    @McpTool(name = "analyze_match",
        description = "Summarize participant and team performance and highlight early stored kills, buildings and objectives. Missing timelines leave performance available.")
    public CallToolResult analyzeTool(CallToolRequest request) {
        return toolResult(request, this::analyze);
    }

    private Map<String, Object> analyze(Arguments args) {
        Reference ref = Reference.parse(args.text("matchId"));
        List<String> include = args.strings("include");
        Sections sections = new Sections();
        if (include.contains("performance"))
            sections.read("performance", () -> {
                Match match = summary(ref);
                Map<String, Object> result = details(match, List.of("bans", "items"));
                Map<String, List<Participant>> teams = new LinkedHashMap<>();
                for (Participant participant : participants(match)) {
                    String team = match.queue == GameQueueType.CHERRY && participant.subTeam > 0
                        ? String.valueOf(participant.subTeam) : participant.team();
                    if (team != null)
                        teams.computeIfAbsent(team, key -> new ArrayList<>()).add(participant);
                }
                result.put("teams", teams.entrySet().stream().map(entry -> teamSummary(entry.getKey(), entry.getValue())).toList());
                return result;
            });
        if (include.contains("timeline"))
            sections.read("timeline", () -> timeline(ref, HIGHLIGHTS, 0, args.integer("eventLimit"), 0, Long.MAX_VALUE, List.of("participants")));
        return sections.result("matchId", ref.id(), "region", ref.region(), "url", matchUrl(ref.id()));
    }

    static Match summary(Reference ref) {
        return available(MatchService.find(ref.id(), ref.region(), false), "match_not_found", "No stored match for this ID");
    }

    static Map<String, Object> details(Match match, List<String> include) {
        Map<String, Object> result = header(match);
        List<Participant> participants = participants(match);
        result.put("sampleParticipants", participants.size());
        result.put("participants", participants.stream().map(participant -> performance(participant, include)).toList());
        if (include.contains("bans"))
            result.put("bans", match.bans);
        return result;
    }

    static Map<String, Object> playerMatch(Match match, String puuid, List<String> include) {
        Map<String, Object> result = header(match);
        Participant player = participant(match, puuid);
        if (player != null)
            result.put("performance", performance(player, include));
        return result;
    }

    static Participant participant(Match match, String puuid) {
        for (Participant participant : participants(match))
            if (puuid.equals(participant.puuid))
                return participant;
        return null;
    }

    static List<Integer> finalItems(Participant participant) {
        return Arrays.stream(new int[]{participant.item0, participant.item1, participant.item2, participant.item3,
            participant.item4, participant.item5, participant.item6}).filter(id -> id > 0).boxed().toList();
    }

    private static Map<String, Object> timeline(Reference ref, List<String> eventTypes, int offset, int limit, long start,
            long end, List<String> include) {
        Match match = available(MatchService.find(ref.id(), ref.region()), "match_not_found", "No stored match for this ID");
        return timeline(match, eventTypes, offset, limit, start, end, include);
    }

    static Map<String, Object> timeline(Match match, List<String> eventTypes, int offset, int limit, long start,
            long end, List<String> include) {
        Map<String, Object> source = available(match.eventData, "timeline_unavailable", "No stored timeline for this match");
        if (source.isEmpty())
            throw new Missing("timeline_unavailable", "No stored timeline for this match");
        List<Event> events = new ArrayList<>();
        Map<String, Integer> coverage = new LinkedHashMap<>();
        List<String> unavailable = new ArrayList<>();
        for (String type : eventTypes) {
            if (!(source.get(type) instanceof List<?> group)) {
                unavailable.add(type);
                continue;
            }
            coverage.put(type, group.size());
            for (Object item : group) {
                if (item instanceof Map<?, ?> data && data.get("timestamp") instanceof Number timestamp
                        && timestamp.longValue() >= start && timestamp.longValue() <= end)
                    events.add(new Event(type, timestamp.longValue(), item));
            }
        }
        if (coverage.isEmpty())
            throw new Missing("event_types_unavailable", "No stored timeline data for the requested event types");
        events.sort(Comparator.comparingLong(Event::timestamp).thenComparing(Event::type));
        Map<String, Object> result = header(match);
        result.putAll(fields("coverage", coverage, "unavailableEventTypes", unavailable.isEmpty() ? null : unavailable,
            "fromMillis", start, "toMillis", end == Long.MAX_VALUE ? null : end,
            "offset", offset, "limit", limit, "total", events.size(), "hasMore", (long) offset + limit < events.size(),
            "events", events.stream().skip(offset).limit(limit).map(event -> fields("type", event.type(), "data", event.data())).toList()));
        if (!unavailable.isEmpty())
            result.putAll(fields("status", "partial", "code", "event_types_unavailable", "message", "Some event types are absent in the stored timeline"));
        if (include.contains("participants") && source.get("participants") != null)
            result.put("participantIndex", source.get("participants"));
        if (include.contains("dragonSoul") && source.get("dragon_soul") != null)
            result.put("dragonSoul", source.get("dragon_soul"));
        return result;
    }

    private static Map<String, Object> header(Match match) {
        return fields("matchId", match.gameId, "region", match.leagueShard, "queue", match.queue, "rank", match.rank,
            "patch", match.patch, "timeStart", positive(match.timeStart), "timeEnd", positive(match.timeEnd),
            "durationMillis", positive(match.getDuration()), "updatedAt", positive(match.lastUpdate), "url", matchUrl(match.gameId));
    }

    private static List<Participant> participants(Match match) {
        return match.participants == null ? List.of() : match.participants;
    }

    private static Map<String, Object> performance(Participant participant, List<String> include) {
        Map<String, Object> result = fields("puuid", participant.puuid, "riotId", participant.riotId,
            "riotTag", participant.riotTag, "championId", participant.champion, "role", participant.lane, "team", participant.team,
            "subTeam", positive(participant.subTeam), "placement", positive(participant.subTeamPlacement), "win", participant.win,
            "kills", participant.kills, "deaths", participant.deaths, "assists", participant.assists, "cs", participant.cs,
            "gold", participant.goldEarned, "damage", participant.damage, "vision", participant.visionScore);
        if (include.contains("items"))
            result.put("finalItems", finalItems(participant));
        if (include.contains("rankProgress") && participant.rankProgress != null)
            result.put("rankProgress", participant.rankProgress);
        return result;
    }

    private static Map<String, Object> teamSummary(String team, List<Participant> participants) {
        return fields("team", team, "participants", participants.size(), "win", participants.stream().anyMatch(value -> value.win),
            "kills", participants.stream().mapToLong(value -> value.kills).sum(),
            "gold", participants.stream().mapToLong(value -> value.goldEarned).sum(),
            "damage", participants.stream().mapToLong(value -> value.damage).sum());
    }
}
