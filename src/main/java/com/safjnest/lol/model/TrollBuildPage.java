package com.safjnest.lol.model;

import java.util.List;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;

public record TrollBuildPage(
    int page,
    int pageSize,
    long total,
    long pages,
    List<TrollBuild> builds
) {

    public record Query(LaneType role, Integer championId, String puuid, LeagueShard region, int page, int limit) {}
}
