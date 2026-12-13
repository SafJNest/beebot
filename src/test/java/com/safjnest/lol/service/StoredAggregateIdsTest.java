package com.safjnest.lol.service;

import static org.junit.Assert.assertEquals;

import java.util.List;

import org.junit.Test;

import com.safjnest.database.redis.RedisKey;

public class StoredAggregateIdsTest {
    @Test
    public void changingRedisKeysPreservesExistingMongoIdentities() {
        assertEquals("beebot:lol:los:records:count:filter:KILLS:GLOBAL:all",
            StoredAggregateIds.of(RedisKey.RECORD_COUNT, List.of("filter", "KILLS", "GLOBAL", "all"), false));
        assertEquals("beebot_test:lol:status:total-summoners",
            StoredAggregateIds.of(RedisKey.STATUS_TOTAL_SUMMONERS, List.of(), true));
    }
}
