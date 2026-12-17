package com.safjnest.lol.events;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionException;

import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;

import com.safjnest.utils.JsonCodec;

public class LolEventsTest {
    @Test
    public void channelsAndLookupKeysUseTheIodidPrefix() {
        assertEquals("iodid:events:request", RedisEventKeys.REQUEST);
        assertEquals("iodid:events:live-ready", RedisEventKeys.LIVE_READY);
        assertEquals("iodid:commands", RedisEventKeys.COMMAND_STREAM);
        assertEquals("iodid:live:EUW1:player", RedisEventKeys.liveResult(LeagueShard.EUW1, "player"));
        assertEquals("registry:lookup:match:EUW1:EUW1_42",
            RedisEventKeys.lookupResult("match", LeagueShard.EUW1, "EUW1_42"));
        assertEquals("registry:job:02ed07a3-c2d8-44c9-8a83-91b60712e457",
            RedisEventKeys.job(UUID.fromString("02ed07a3-c2d8-44c9-8a83-91b60712e457")));
        assertEquals("registry:owner:42:jobs", RedisEventKeys.ownerJobs("42"));
    }

    @Test
    public void everyEntryHasTheSameFields() {
        LolEvents.Entry running = LolEvents.Entry.running(UUID.fromString("02ed07a3-c2d8-44c9-8a83-91b60712e457"),
            "match.ensure", Map.of("gameId", "EUW1_42"), null);
        LolEvents.Entry failed = running.progress(Map.of("phase", "FETCH"))
            .failed(LolEvents.Error.of("NOT_FOUND", "Riot has no match with this ID.", null));
        JsonNode json = JsonCodec.fromJson(JsonCodec.toJson(failed), JsonNode.class);

        assertEquals(List.of("id", "type", "owner", "payload", "status", "progress", "result", "error", "createdAt", "updatedAt"),
            fieldNames(json));
        assertEquals("FAILED", json.get("status").asText());
        assertEquals("FETCH", json.get("progress").get("phase").asText());
        assertTrue(json.get("result").isNull());
        assertEquals("NOT_FOUND", json.get("error").get("code").asText());
        assertEquals(running.createdAt(), JsonCodec.fromJson(JsonCodec.toJson(failed), LolEvents.Entry.class).createdAt());
    }

    @Test
    public void unexpectedFailuresKeepTheirCause() {
        LolEvents.Error riot = LolEvents.Error.from(new CompletionException(new IllegalStateException("Riot summoner lookup failed")));
        LolEvents.Error known = LolEvents.Error.from(new CompletionException(new LolEvents.Failure("NOT_FOUND", "Missing.")));
        LolEvents.Error invalid = LolEvents.Error.from(new IllegalArgumentException("Missing puuid"));

        assertEquals("RIOT_UNAVAILABLE", riot.code());
        assertEquals("IllegalStateException: Riot summoner lookup failed", riot.cause());
        assertEquals("NOT_FOUND", known.code());
        assertEquals("INVALID_REQUEST", invalid.code());
        assertEquals("IllegalArgumentException: Missing puuid", invalid.cause());
    }

    private static List<String> fieldNames(JsonNode json) {
        List<String> names = new ArrayList<>();
        json.fieldNames().forEachRemaining(names::add);
        return names;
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
