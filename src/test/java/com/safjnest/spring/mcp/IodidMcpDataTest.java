package com.safjnest.spring.mcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;

import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.safjnest.lol.model.match.Match;
import com.safjnest.lol.model.summoner.Summoner;
import com.safjnest.spring.mcp.IodidMcpResponse.Missing;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;

public class IodidMcpDataTest {

    @Test
    public void computesRateDeltasInPercentagePointsAndOmitsMissingMetrics() {
        Map<String, Object> baseline = Map.of("sampleGames", 30, "winrate", 0.5);
        Map<String, Object> target = Map.of("sampleGames", 48, "winrate", 0.5755, "banrate", 0.07);
        assertEquals(Map.of("sampleGames", 18d, "winratePp", 7.55),
            IodidMcpResponse.differences(baseline, target, List.of("winrate", "banrate"), List.of("sampleGames")));
    }

    @Test
    public void mergesTimelineGroupsInTimeOrderFiltersBoundsAndReportsMissingGroups() {
        Match match = new Match();
        match.gameId = "EUW1_123456789";
        match.leagueShard = LeagueShard.EUW1;
        match.patch = "16.26";
        match.eventData = Map.of("champion_kills", List.of(Map.of("timestamp", 40), Map.of("timestamp", 20)),
            "monster_events", List.of(Map.of("timestamp", 30), Map.of("timestamp", 50)));

        JsonNode timeline = IodidMcpServlet.JSON.valueToTree(IodidMcpMatches.timeline(match,
            List.of("champion_kills", "monster_events", "item_events"), 1, 2, 20, 40, List.of()));
        assertEquals("partial", timeline.path("status").asText());
        assertEquals("item_events", timeline.at("/unavailableEventTypes/0").asText());
        assertEquals(3, timeline.path("total").asInt());
        assertEquals(30, timeline.at("/events/0/data/timestamp").asInt());
        assertEquals(40, timeline.at("/events/1/data/timestamp").asInt());
        assertFalse(timeline.path("hasMore").asBoolean());

        match.eventData = null;
        assertEquals("timeline_unavailable", assertThrows(Missing.class, () -> IodidMcpMatches.timeline(match,
            List.of("champion_kills"), 0, 10, 0, 60, List.of())).code);
    }

    @Test
    public void buildsCanonicalPathsFromIodidRoutes() {
        Summoner summoner = new Summoner("id", "Name-With Tag#EUW", LeagueShard.EUW1, 5, 6);
        assertEquals("https://iodid.xyz/euw1/summoners/Name%2DWith%20Tag-EUW", IodidMcpResponse.playerUrl(summoner));
        assertEquals("https://iodid.xyz/euw1/match/123456789", IodidMcpResponse.matchUrl("EUW1_123456789"));
        assertEquals("kaisa", IodidMcpResponse.slug("Kai'Sa"));
    }
}
