package com.safjnest.lol.service;

import java.util.List;
import java.util.Locale;

import com.safjnest.database.redis.RedisKey;

final class StoredAggregateIds {
    private StoredAggregateIds() {}

    // These are the existing MongoDB _ids. Redis can rename its cache keys independently.
    static String of(RedisKey key, List<String> arguments, boolean testing) {
        String pattern = switch (key) {
            case LEADERBOARD_COUNT -> "los:leaderboard:count:%s:%s:%s:%s:%s";
            case LEADERBOARD_RANK_DISTRIBUTION -> "los:leaderboard:rank-distribution:%s:%s";
            case LEADERBOARD_TOP_REGIONS -> "los:leaderboard:top-regions:%s:%s";
            case CONTEXTUAL_LEADERBOARD_COUNTS -> "los:leaderboard:counts:%s:%s";
            case RECORD_COUNT -> "los:records:count:%s:%s:%s:%s";
            case STATUS_GAMES_ANALYZED -> "status:games-analyzed";
            case STATUS_TOTAL_SUMMONERS -> "status:total-summoners";
            case STATUS_TOTAL_MASTERIES -> "status:total-masteries";
            case STATUS_RANKS_BY_QUEUE -> "status:ranks-by-queue";
            case STATUS_TRACKED_SUMMONERS -> "status:tracked-summoners";
            default -> throw new IllegalArgumentException("Unsupported MongoDB aggregate: " + key);
        };
        String prefix = testing ? "beebot_test:lol" : "beebot:lol";
        return prefix + ":" + String.format(Locale.ROOT, pattern, arguments.toArray());
    }
}
