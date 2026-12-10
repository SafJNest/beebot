package com.safjnest.lol.service;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import com.safjnest.database.nosql.MongoDB;
import com.safjnest.database.redis.RedisClient;
import com.safjnest.database.redis.RedisKey;
import com.safjnest.lol.model.match.MatchFacetQuery;
import com.safjnest.lol.model.match.MatchFacets;
import com.safjnest.lol.utils.LeagueShardUtils;
import com.safjnest.utils.JsonCodec;

public final class FacetsService {

    private FacetsService() {}

    public static MatchFacets get(String puuid, MatchFacetQuery filter) {
        if (puuid == null || puuid.isBlank() || filter == null || filter.shard() == null) return empty();

        String filterKey = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(JsonCodec.toJson(filter).getBytes(StandardCharsets.UTF_8));
        Object[] keyArguments = {
            LeagueShardUtils.cacheRegion(filter.shard()), filter.shard().name(), puuid, filterKey
        };
        MatchFacets facets = RedisClient.get(RedisKey.SUMMONER_MATCH_FACETS, MatchFacets.class, keyArguments);
        if (facets != null) return facets;

        RedisClient.recordMongoFallback(RedisKey.SUMMONER_MATCH_FACETS);
        facets = MongoDB.searchFacets(puuid, filter);
        if (facets != null) RedisClient.set(RedisKey.SUMMONER_MATCH_FACETS, facets, keyArguments);
        return facets;
    }

    public static long count(String puuid, MatchFacetQuery filter) {
        return get(puuid, filter).total();
    }

    public static long count(String puuid) {
        if (puuid == null || puuid.isBlank()) return 0;
        Object[] keyArguments = {puuid};
        Long count = RedisClient.get(RedisKey.SUMMONER_MATCH_FACET_COUNT, Long.class, keyArguments);
        if (count != null) return count;

        RedisClient.recordMongoFallback(RedisKey.SUMMONER_MATCH_FACET_COUNT);
        count = MongoDB.countMatchIndex(puuid);
        RedisClient.set(RedisKey.SUMMONER_MATCH_FACET_COUNT, count, keyArguments);
        return count;
    }

    //====

    private static MatchFacets empty() {
        return new MatchFacets(0, new MatchFacets.Facets(
            List.of(), List.of(), List.of(), List.of(), List.of(), new MatchFacets.Range(null, null)));
    }
}
