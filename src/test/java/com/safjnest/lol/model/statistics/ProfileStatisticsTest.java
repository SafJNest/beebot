package com.safjnest.lol.model.statistics;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import com.safjnest.lol.model.match.Match;
import com.safjnest.lol.model.match.Participant;
import com.safjnest.lol.model.statistics.shared.ProfileLeafStats;
import com.safjnest.utils.JsonCodec;

import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;

public class ProfileStatisticsTest {
    @Test
    public void persistsIndependentSamplesForProfilesAndMatchups() {
        ProfileStatistics statistics = new ProfileStatistics();
        Match match = Match.hydrated();
        match.queue = GameQueueType.RANKED_SOLO_5X5;
        Participant player = new Participant();
        player.champion = 103;
        player.kda = "2/1/3";
        player.damageTaken = 0;
        player.d = 2;
        player.summonerSpell1 = 4;
        statistics.accumulate(match, player, 10, 4, false);

        player.damageTaken = 200;
        player.championLevel = 12;
        statistics.accumulate(match, player, 10, 4, false);

        player.champion = 9;
        player.damageTaken = null;
        statistics.accumulate(match, player, 10, 4, false);

        ProfileStatistics decoded = JsonCodec.fromDocument(JsonCodec.toDocument(statistics), ProfileStatistics.class);
        ProfileLeafStats total = decoded.total();
        assertEquals(3L, total.games);
        assertEquals(Long.valueOf(200), total.damageTaken);
        assertEquals(Long.valueOf(2), total.damageTakenGames);
        assertEquals(Long.valueOf(24), total.championLevelTotal);
        assertEquals(Long.valueOf(2), total.championLevelGames);
        assertEquals(Long.valueOf(1), decoded.championStats().get(103).championLevelGames);
        assertEquals(Long.valueOf(6), total.spellDCasts.get(4));

        ProfileMatchupLeaf matchup = new ProfileMatchupLeaf();
        matchup.accumulate(player, 0, 100, 10, 4, false);
        assertNull(matchup.damageTaken);
        assertEquals(Long.valueOf(0), matchup.damageTakenGames);
        assertEquals(Long.valueOf(1), matchup.championLevelGames);
    }

    @Test
    public void mergingHistoricalSumsCannotInventCoverage() {
        ProfileLeafStats legacy = new ProfileLeafStats();
        legacy.games = 3;
        legacy.damageTaken = 300L;
        ProfileLeafStats current = new ProfileLeafStats();
        Participant player = new Participant();
        player.damageTaken = 100;
        player.championLevel = 10;
        current.accumulate(player, 0, 100, 0, 0, false);
        current.merge(legacy);
        current.accumulate(player, 0, 100, 0, 0, false);

        assertEquals(Long.valueOf(500), current.damageTaken);
        assertNull(current.damageTakenGames);
        assertEquals(Long.valueOf(2), current.championLevelGames);
    }
}
