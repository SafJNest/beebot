package com.safjnest.lol.model;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.safjnest.lol.champion.RuneSignature;

import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;

public record BraveryBuild(
    int engineVersion,
    long seed,
    String patch,
    ChaosLevel chaos,
    int championId,
    LaneType role,
    List<Integer> items,
    RuneSignature runes,
    List<Integer> summonerSpells,
    List<String> skillOrder,
    @JsonInclude(JsonInclude.Include.ALWAYS) List<String> evolutionOrder,
    Source source,
    @JsonInclude(JsonInclude.Include.NON_NULL) Troll troll,
    String id
) {

    public enum Source { STATISTICAL, RANDOM, CURATED }

    public record Troll(String strategy, String name) {}

    public BraveryBuild {
        items = List.copyOf(items);
        summonerSpells = List.copyOf(summonerSpells);
        skillOrder = List.copyOf(skillOrder);
        evolutionOrder = evolutionOrder == null ? null : List.copyOf(evolutionOrder);
    }

    public String key() {
        return key(patch, engineVersion, chaos, championId, role, seed);
    }

    public BraveryBuild withId(String value) {
        return new BraveryBuild(engineVersion, seed, patch, chaos, championId, role, items, runes, summonerSpells,
            skillOrder, evolutionOrder, source, troll, value);
    }

    public static String key(String patch, int engineVersion, ChaosLevel chaos, int championId, LaneType role, long seed) {
        return patch + "|" + engineVersion + "|" + chaos + "|" + championId + "|" + role + "|" + seed;
    }
}
