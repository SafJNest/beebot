package com.safjnest.database.nosql;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.bson.Document;
import org.json.JSONObject;
import org.junit.Test;

import com.safjnest.lol.arena.ArenaGameParser;
import com.safjnest.lol.arena.ArenaItemCatalog;
import com.safjnest.lol.utils.ChampionBuildTimelineUtils;
import com.safjnest.lol.utils.MatchupTimelineUtils;

public class ChampionTimelineParserTest {

    @Test
    public void preservesBuildAndArenaExtraction() throws IOException {
        String data = Files.readString(Path.of("rsc/testing/lol_testing/events.json"));
        JSONObject legacy = MatchupTimelineUtils.eventObject(data);
        JSONObject builds = ChampionTimelineParser.read(data, true, false);
        ArenaItemCatalog catalog = ArenaItemCatalog.fromItems(Map.of());

        assertTrue(MatchupTimelineUtils.hasTimeline(builds));
        assertFalse(builds.has("ward_events"));
        for (String id : legacy.getJSONObject("participants").keySet()) {
            String puuid = legacy.getJSONObject("participants").getString(id);
            assertEquals(ChampionBuildTimelineUtils.itemEvents(legacy, puuid), ChampionBuildTimelineUtils.itemEvents(builds, puuid));
            assertEquals(ChampionBuildTimelineUtils.skillEvents(legacy, puuid), ChampionBuildTimelineUtils.skillEvents(builds, puuid));
            Document pick = new Document("id", Integer.parseInt(id)).append("puuid", puuid);
            assertEquals(ArenaGameParser.parse("16.20", legacy, pick, catalog), ArenaGameParser.parse("16.20", builds, pick, catalog));
        }
    }

    @Test
    public void keepsStatisticsSectionsInCombinedReads() throws IOException {
        String data = Files.readString(Path.of("rsc/testing/lol_testing/events.json"));
        JSONObject legacy = MatchupTimelineUtils.eventObject(data);
        JSONObject combined = ChampionTimelineParser.read(data, true, true);

        for (String field : List.of("participants", "snapshots", "champion_kills", "turret_plate_events",
                "item_events", "skill_events", "level_events")) {
            assertTrue(field, new JSONObject().put(field, legacy.opt(field)).similar(new JSONObject().put(field, combined.opt(field))));
        }
    }

    @Test
    public void preservesTimelineAvailabilityAndLegacySyntax() {
        String statsOnly = """
            {"participants":{"1":"a"},"snapshots":[{"minute":15}]}
            """;
        String historical = """
            {'participants':'{"1":"a"}','item_events':'[{"participant":1,"timestamp":0,"event":"ITEM_PURCHASED","item":1001}]'}
            """;
        String missing = """
            {"participants":{"1":"a"},"ward_events":[]}
            """;
        String duplicateInSkippedField = """
            {"participants":{"1":"a"},"item_events":[],"ward_events":[{"a":1,"a":2}]}
            """;

        assertTrue(MatchupTimelineUtils.hasTimeline(ChampionTimelineParser.read(statsOnly, true, false)));
        assertFalse(MatchupTimelineUtils.hasTimeline(ChampionTimelineParser.read(missing, true, false)));
        assertEquals(ChampionBuildTimelineUtils.itemEvents(MatchupTimelineUtils.eventObject(historical), "a"),
            ChampionBuildTimelineUtils.itemEvents(ChampionTimelineParser.read(historical, true, false), "a"));
        assertNull(ChampionTimelineParser.read(duplicateInSkippedField, true, false));
        assertNull(ChampionTimelineParser.read("{\"item_events\":[1,", true, false));
    }
}
