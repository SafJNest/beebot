package com.safjnest.lol.model.summoner;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;

public record LinkedSummoner(String puuid, String riotId, LeagueShard region, int level, int icon, Rank rank, Rank flexRank,
        List<Mastery> masteries, boolean tracking) {

    private static final int TOP_MASTERIES = 3;

    public static LinkedSummoner from(Summoner summoner) {
        Map<GameQueueType, Rank> ranks = summoner.ranks() == null ? Map.of() : summoner.ranks();
        List<Mastery> masteries = summoner.masteries() == null ? List.of() : summoner.masteries();
        List<Mastery> topMasteries = masteries.stream()
            .sorted(Comparator.comparingInt(Mastery::points).reversed())
            .limit(TOP_MASTERIES)
            .toList();

        return new LinkedSummoner(summoner.puuid(), summoner.riotId(), summoner.region(), summoner.level(), summoner.icon(),
            ranks.get(GameQueueType.RANKED_SOLO_5X5), ranks.get(GameQueueType.RANKED_FLEX_SR), topMasteries, summoner.tracking());
    }
}
