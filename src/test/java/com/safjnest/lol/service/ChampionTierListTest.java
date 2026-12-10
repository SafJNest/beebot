package com.safjnest.lol.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.safjnest.lol.model.ChampionFacets;
import com.safjnest.lol.model.ChampionTierList;
import com.safjnest.lol.model.ChampionTierManifest;
import com.safjnest.lol.model.ChampionView;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.model.match.MatchFacets.Option;
import com.safjnest.lol.model.statistics.ChampionStatsDocument;
import com.safjnest.lol.model.statistics.shared.ChampionLeafStats;
import com.safjnest.lol.model.statistics.shared.ChampionNode;
import com.safjnest.lol.model.statistics.shared.ChampionStatsScope;

import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;

public class ChampionTierListTest {

    @Test
    public void reusesPersistedRatingsInTheDetailedTierList() {
        ChampionStatsScope scope = scope("16.23", GameQueueType.ARAM);
        ChampionStatsDocument statistics = new ChampionStatsDocument(scope, 1000, 0, "16.22");
        ChampionNode thresh = new ChampionNode();
        ChampionLeafStats lane = new ChampionLeafStats();
        lane.games = 100;
        lane.wins = 52;
        thresh.lanes.put(LaneType.NONE.name(), lane);
        statistics.champions.put(412, thresh);

        Map<String, Map<Integer, ChampionTierList.Rating>> ratings =
            Map.of("NONE", Map.of(412, new ChampionTierList.Rating("D", -1.32)));
        List<ChampionTierList.Role> roles = ChampionTierAnalyzer.analyze(statistics, true,
            ratings, id -> new ChampionView.Champion(id, "Thresh", "thresh.png"));

        ChampionTierList.Champion champion = roles.getFirst().champions().getFirst();
        assertEquals("D", champion.tier());
        assertEquals(-1.32, champion.tierScore(), 0.00001);
        assertEquals(0.52, champion.stats().winrate(), 0.00001);
    }

    @Test
    public void facetsRemoveOnlyTheirOwnSelectionAndExposeLanelessQueues() {
        GameQueueType solo = GameQueueType.TEAM_BUILDER_RANKED_SOLO;
        GameQueueType flex = GameQueueType.RANKED_FLEX_SR;
        ChampionFacets.Query query = new ChampionFacets.Query(List.of("16.23", "16.24"), "16.24",
            solo, LaneType.UTILITY, 412, null, null);
        ChampionFacets result = ChampionService.championFacets(query, Map.of(
            scope("16.23", solo), manifest(412, "UTILITY", 7),
            scope("16.24", solo), manifest(412, "TOP", 14),
            scope("16.24", flex), manifest(412, "UTILITY", 1),
            scope("16.24", GameQueueType.ARAM), manifest(412, "NONE", 20),
            scope("16.23", flex), manifest(412, "UTILITY", 0)));

        assertEquals(List.of(new Option<>("16.23", 1, false), new Option<>("16.24", 0, true)), result.facets().patch());
        assertTrue(result.facets().queue().contains(new Option<>(flex, 1, false)));
        assertTrue(result.facets().queue().contains(new Option<>(solo, 0, true)));
        assertTrue(result.facets().lane().contains(new Option<>("TOP", 1, false)));
        assertTrue(result.patches().isEmpty());
    }

    @Test
    public void globalCoverageIncludesPublishedPatchesAndAppliesChampionSelection() {
        GameQueueType solo = GameQueueType.TEAM_BUILDER_RANKED_SOLO;
        Map<ChampionStatsScope, ChampionTierManifest> manifests = Map.of(
            scope("16.4", solo), manifest(412, "UTILITY", 7),
            scope("16.24", solo), manifest(99, "TOP", 14),
            scope("16.24", GameQueueType.ARAM), manifest(412, "NONE", 20));

        ChampionFacets.Query all = new ChampionFacets.Query(List.of(), null, null, null, null, null, null);
        ChampionFacets result = ChampionService.championFacets(all, manifests);
        assertEquals(List.of("16.4", "16.24"), result.patches().stream().map(ChampionFacets.Patch::patch).toList());
        assertEquals(List.of(412), result.patches().getLast().queues().get(GameQueueType.ARAM).get("ALL"));

        ChampionFacets.Query champion = new ChampionFacets.Query(List.of(), null, null, null, 412, null, null);
        ChampionFacets filtered = ChampionService.championFacets(champion, manifests);
        assertEquals(Map.of(GameQueueType.ARAM, Map.of("ALL", List.of(412))), filtered.patches().getLast().queues());
        assertTrue(filtered.facets().champion().contains(new Option<>(99, 1, false)));
    }

    @Test
    public void selectingOnePatchPreservesAlternativesFromAllPublishedPatches() {
        GameQueueType solo = GameQueueType.TEAM_BUILDER_RANKED_SOLO;
        ChampionFacets.Query query = new ChampionFacets.Query(List.of(), "16.24", null, null, null, null, null);
        ChampionFacets result = ChampionService.championFacets(query, Map.of(
            scope("16.4", solo), manifest(412, "UTILITY", 7),
            scope("16.24", solo), manifest(99, "TOP", 14)));

        assertEquals(List.of("16.24"), result.patches().stream().map(ChampionFacets.Patch::patch).toList());
        assertEquals(List.of(new Option<>("16.4", 1, false), new Option<>("16.24", 1, true)), result.facets().patch());
    }

    private static ChampionStatsScope scope(String patch, GameQueueType queue) {
        return new ChampionStatsScope(queue, null, Filter.RankBehavior.GREATER_OR_EQUAL, patch, null);
    }

    private static ChampionTierManifest manifest(int champion, String lane, long picks) {
        return new ChampionTierManifest("generation", 1, 100, 100, 1,
            Map.of(champion, new ChampionTierManifest.Champion(0,
                Map.of(lane, new ChampionTierManifest.Lane(picks, 0, null)))));
    }
}
