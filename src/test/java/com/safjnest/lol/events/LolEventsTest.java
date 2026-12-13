package com.safjnest.lol.events;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;

import com.safjnest.utils.JsonCodec;

public class LolEventsTest {
    @Test
    public void channelsAndLookupKeysUseTheIodidPrefix() {
        assertEquals("iodid:events:request", RedisEventKeys.REQUEST);
        assertEquals("iodid:events:live-ready", RedisEventKeys.LIVE_READY);
        assertEquals("iodid:commands", RedisEventKeys.COMMAND_STREAM);
        assertEquals("iodid:live:EUW1:player", RedisEventKeys.liveResult(LeagueShard.EUW1, "player"));
        assertEquals("iodid:lookup:match:EUW1:EUW1_42",
            RedisEventKeys.lookupResult("match", LeagueShard.EUW1, "EUW1_42"));
    }

    @Test
    public void readsTheUnversionedBridgeEnvelope() {
        LolEvents.Request request = JsonCodec.fromJson("""
            {"type":"summoner.resolve","requestId":"02ed07a3-c2d8-44c9-8a83-91b60712e457",
             "payload":{"shard":"EUW1","puuid":"player"}}
            """, LolEvents.Request.class);

        assertNotNull(request);
        assertEquals("summoner.resolve", request.type());
        assertEquals("player", LolEvents.required(request.payload(), "puuid"));
        assertNull(JsonCodec.fromJson("""
            {"type":"summoner.resolve","requestId":"02ed07a3-c2d8-44c9-8a83-91b60712e457","payload":[]}
            """, LolEvents.Request.class));
    }
}
