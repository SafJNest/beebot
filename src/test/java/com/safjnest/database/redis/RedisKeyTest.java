package com.safjnest.database.redis;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class RedisKeyTest {
    @Test
    public void cacheKeysUseTheirOwnerWithoutAnEnvironment() {
        assertEquals("iodid:leaderboard:segment:RANKED_SOLO_5X5:GLOBAL:GOLD_IV",
            RedisKey.CONTEXTUAL_LEADERBOARD_SEGMENT.of("RANKED_SOLO_5X5", "GLOBAL", "GOLD_IV"));
        assertEquals("iodid:cache:rank-history:EUROPE:EUW1:player:16",
            RedisKey.SUMMONER_RANK_HISTORY.of("EUROPE", "EUW1", "player", 16));
        assertEquals("r4j:summoner:by-id:EUW1:player",
            RedisKey.R4J_SUMMONER.of("EUW1", "player"));
    }
}
