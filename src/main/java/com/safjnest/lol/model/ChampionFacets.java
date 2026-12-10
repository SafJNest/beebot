package com.safjnest.lol.model;

import java.util.List;
import java.util.Map;

import com.safjnest.lol.model.match.MatchFacets.Option;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;
import no.stelar7.api.r4j.basic.constants.types.lol.TierType;

public record ChampionFacets(List<Patch> patches, Facets facets) {

    public record Query(List<String> patches, String selectedPatch, GameQueueType queue, LaneType lane, Integer champion,
            TierType rank, LeagueShard region) {}

    public record Patch(String patch, Map<GameQueueType, Map<String, List<Integer>>> queues) {}

    public record Facets(List<Option<String>> patch, List<Option<GameQueueType>> queue,
            List<Option<String>> lane, List<Option<Integer>> champion) {}
}
