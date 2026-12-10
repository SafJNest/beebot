package com.safjnest.database.nosql;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.util.List;
import java.util.Map;

import org.bson.Document;
import org.junit.Test;

import com.safjnest.lol.model.ChampionTierList;
import com.safjnest.lol.model.ChampionTierManifest;
import com.safjnest.lol.model.statistics.ChampionStatsDocument;
import com.safjnest.lol.model.statistics.shared.ChampionLeafStats;
import com.safjnest.lol.model.statistics.shared.ChampionNode;
import com.safjnest.lol.model.statistics.shared.ChampionStatsScope;

public class ChampionTierManifestTest {

    @Test
    public void readsBothLaneMappingsAndLegacyLaneArrays() {
        ChampionStatsDocument statistics = new ChampionStatsDocument(ChampionStatsScope.indexables("16.24"), 100, 90, null);
        ChampionNode thresh = new ChampionNode(12);
        ChampionLeafStats support = new ChampionLeafStats();
        support.games = 25L;
        support.wins = 14L;
        thresh.lanes.put("UTILITY", support);
        statistics.champions.put(412, thresh);
        ChampionTierList.Rating rating = new ChampionTierList.Rating("B", 0.12);

        Document stored = MongoAnalytics.championTierNodes(statistics, Map.of("UTILITY", Map.of(412, rating)));
        ChampionTierManifest ranked = MongoAnalytics.readChampionTierManifest(
            manifest(stored).append("tierFormulaVersion", 1));
        assertEquals(Long.valueOf(25), ranked.champions().get(412).lanes().get("UTILITY").picks());
        assertEquals(rating, ranked.ratings().get("UTILITY").get(412));

        Document old = new Document("412", new Document("bans", 12L).append("lanes", List.of("UTILITY")));
        ChampionTierManifest legacy = MongoAnalytics.readChampionTierManifest(manifest(old));
        assertNull(legacy.champions().get(412).lanes().get("UTILITY").picks());
        assertEquals(Map.of(), legacy.ratings());
    }

    private static Document manifest(Document champions) {
        return new Document("generation", "generation").append("updatedAt", 1L)
            .append("games", 100L).append("banGames", 90L).append("champions", champions);
    }
}
