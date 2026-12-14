package com.safjnest.database.redis;

import java.time.Duration;
import java.util.Locale;

public enum RedisKey {

    R4J_SUMMONER("r4j:summoner:by-id:%s:%s", Duration.ofHours(1)),
    R4J_SUMMONER_NOT_FOUND("r4j:summoner:not-found:%s:%s", Duration.ofHours(1)),
    R4J_SUMMONER_ID("r4j:summoner:id-by-puuid:%s:%s", Duration.ofHours(1)),
    R4J_ACCOUNT("r4j:account:by-puuid:%s:%s", Duration.ofHours(1)),
    R4J_ACCOUNT_BY_NAME("r4j:account:by-name:%s:%s:%s", Duration.ofHours(1)),
    R4J_ACCOUNT_BY_NAME_NOT_FOUND("r4j:account:by-name:not-found:%s:%s:%s", Duration.ofHours(1)),
    R4J_USER_ID_BY_PUUID("r4j:account:user-id-by-puuid:%s:%s", Duration.ofHours(6)),
    R4J_LEAGUE_ENTRIES("r4j:league:entries:%s:%s", Duration.ofHours(1)),
    R4J_CHAMPION_MASTERIES("r4j:league:champion-masteries:%s:%s", Duration.ofHours(1)),
    R4J_SPECTATOR_CURRENT("r4j:match:current:%s:%s", Duration.ofSeconds(60)),
    R4J_MATCH_LIST("r4j:match:list:%s:%s:%s:%s", Duration.ofHours(1)),
    R4J_MATCH("r4j:match:by-id:%s:%s", Duration.ofHours(1)),
    R4J_TIMELINE("r4j:match:timeline:%s:%s", Duration.ofMinutes(2)),
    PROFILE_REFRESH_RESULT("iodid:%s:%s:profile-refresh", Duration.ofMinutes(2)),

    DDRAGON_ITEMS("r4j:static:items:%s", Duration.ofDays(1)),
    DDRAGON_CHAMPIONS("r4j:static:champions:%s", Duration.ofDays(1)),
    DDRAGON_SUMMONER_SPELLS("r4j:static:summoner-spells:%s", Duration.ofDays(1)),
    DDRAGON_RUNES("r4j:static:runes:%s", Duration.ofDays(1)),
    DDRAGON_VERSIONS("r4j:static:versions:%s", Duration.ZERO),

    MATCH_DETAIL("iodid:%s:%s:match:%s:detail", Duration.ofHours(6)),
    SUMMONER_DATA("iodid:%s:%s:summoner:%s:data", Duration.ofHours(1)),
    SUMMONER_AUTOCOMPLETE("iodid:%s:%s:summoner:autocomplete:%s", Duration.ofHours(6)),
    SUMMONER_SEARCH("iodid:%s:%s:summoner:search:%s", Duration.ofHours(1)),
    SUMMONER("iodid:%s:%s:summoner:%s", Duration.ofHours(4)),
    SUMMONER_OVERVIEW("iodid:%s:%s:summoner:%s:overview", Duration.ofHours(4)),
    SUMMONER_RANK("iodid:%s:%s:summoner:%s:rank", Duration.ofHours(4)),
    SUMMONER_RANKS("iodid:%s:%s:summoner:%s:ranks", Duration.ofHours(4)),
    SUMMONER_MASTERIES("iodid:%s:%s:summoner:%s:masteries", Duration.ofHours(12)),
    SUMMONER_STATISTICS("iodid:%s:%s:summoner:%s:statistics:%s", Duration.ofHours(12)),
    SUMMONER_ACTIVITY("iodid:%s:%s:summoner:%s:activity:%s", Duration.ofHours(12)),
    SUMMONER_MATCHUPS("iodid:%s:%s:summoner:%s:matchups:%s", Duration.ofHours(12)),
    SUMMONER_MATCH_FACETS("iodid:%s:%s:summoner:%s:facets:%s", Duration.ofSeconds(10)),
    SUMMONER_MATCH_FACET_COUNT("iodid:summoner:%s:facets:count", Duration.ofSeconds(10)),
    SUMMONER_RANK_HISTORY("iodid:cache:rank-history:%s:%s:%s:%s", Duration.ofDays(1)),
    LEADERBOARD_PAGE("iodid:leaderboard:page:%s:%s:%s:%s:%s:%s:%s", Duration.ofDays(1)),
    LEADERBOARD_COUNT("iodid:leaderboard:count:%s:%s:%s:%s:%s", Duration.ofHours(12)),
    LEADERBOARD_COUNT_LOCK("iodid:leaderboard:count-lock:%s:%s:%s:%s:%s", Duration.ofMinutes(1)),
    LEADERBOARD_RANK_DISTRIBUTION("iodid:leaderboard:rank-distribution:%s:%s", Duration.ofHours(12)),
    LEADERBOARD_TOP_REGIONS("iodid:leaderboard:top-regions:%s:%s", Duration.ofHours(12)),
    CONTEXTUAL_LEADERBOARD_SEGMENT("iodid:leaderboard:segment:%s:%s:%s", Duration.ofHours(6)),
    CONTEXTUAL_LEADERBOARD_COUNTS("iodid:leaderboard:counts:%s:%s", Duration.ZERO),
    CONTEXTUAL_LEADERBOARD_SEGMENTS("iodid:leaderboard:segments", Duration.ZERO),
    CONTEXTUAL_LEADERBOARD_ACCESS("iodid:leaderboard:access", Duration.ZERO),
    RECORD_COUNT("iodid:records:count:%s:%s:%s:%s", Duration.ofMinutes(1)),
    CONTEXTUAL_LEADERBOARD_BUILD("iodid:leaderboard:building:%s", Duration.ofMinutes(10)),
    CHAMPION_PAGE("iodid:champion:%s:page:%s", Duration.ofHours(1)),
    CHAMPION_TIER_LIST("iodid:champion:tier-list:%s", Duration.ofDays(1)),

    STATUS_GAME_QUEUE("iodid:status:game-queue", Duration.ofDays(10)),
    STATUS_GAMES_ANALYZED("iodid:status:games-analyzed", Duration.ofDays(10)),
    STATUS_TOTAL_SUMMONERS("iodid:status:total-summoners", Duration.ofDays(10)),
    STATUS_TOTAL_MASTERIES("iodid:status:total-masteries", Duration.ofDays(10)),
    STATUS_RANKS_BY_QUEUE("iodid:status:ranks-by-queue", Duration.ofDays(10)),
    STATUS_TRACKED_SUMMONERS("iodid:status:tracked-summoners", Duration.ofDays(10)),

    SUMMONER_PROJECTION("iodid:cache:projection:summoner:%s", Duration.ofSeconds(60)),
    MATCH_PROJECTION("iodid:cache:projection:match:%s", Duration.ofSeconds(60));

    private static final int TEMPORARY_CACHE_TTL_SECONDS = 60;

    private final String pattern;
    private final Duration ttl;
    private final String metricLabel = name().toLowerCase(Locale.ROOT);

    RedisKey(String pattern, Duration ttl) {
        this.pattern = pattern;
        this.ttl = ttl;
    }

    public String of(Object... args) {
        return String.format(Locale.ROOT, pattern, args);
    }

    public String metricLabel() {
        return metricLabel;
    }

    public int ttlSeconds() {
        return switch (this) {
            case DDRAGON_ITEMS,
                 DDRAGON_CHAMPIONS,
                 DDRAGON_SUMMONER_SPELLS,
                 DDRAGON_RUNES,
                 DDRAGON_VERSIONS,

                 LEADERBOARD_PAGE,
                 LEADERBOARD_COUNT,
                 LEADERBOARD_COUNT_LOCK,
                 LEADERBOARD_RANK_DISTRIBUTION,
                 LEADERBOARD_TOP_REGIONS,
                 CONTEXTUAL_LEADERBOARD_SEGMENT,
                 CONTEXTUAL_LEADERBOARD_COUNTS,
                 CONTEXTUAL_LEADERBOARD_SEGMENTS,
                 CONTEXTUAL_LEADERBOARD_ACCESS,
                 CONTEXTUAL_LEADERBOARD_BUILD,

                 PROFILE_REFRESH_RESULT,
                 R4J_MATCH_LIST ->
                    Math.toIntExact(ttl.toSeconds());

            default -> ttl.isZero()
                ? 0
                : Math.min(
                    Math.toIntExact(ttl.toSeconds()),
                    TEMPORARY_CACHE_TTL_SECONDS
                );
        };
    }
}
