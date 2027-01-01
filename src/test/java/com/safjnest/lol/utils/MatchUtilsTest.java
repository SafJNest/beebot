package com.safjnest.lol.utils;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class MatchUtilsTest {
    @Test
    public void skipsBotAndMissingPuuidsForPlayerLookups() {
        assertFalse(MatchUtils.isPlayerPuuid("BOT"));
        assertFalse(MatchUtils.isPlayerPuuid(null));
        assertFalse(MatchUtils.isPlayerPuuid(" "));
        assertTrue(MatchUtils.isPlayerPuuid("player-BOT-123"));
    }
}
