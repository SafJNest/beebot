package com.safjnest.lol.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.safjnest.lol.champion.RuneSignature;

import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;

public record TrollBuild(
    String id,
    int engineVersion,
    ChaosLevel chaos,
    String patch,
    String status,
    int championId,
    List<String> roles,
    List<Integer> summonerSpells,
    List<Integer> starter,
    List<Integer> items,
    Integer supportItem,
    Integer jungleItem,
    RuneSignature runes,
    List<String> skillOrder,
    List<String> evolutionOrder,
    Map<String, RoleOverride> roleOverrides,
    Troll troll,
    Summoner summoner,
    String reviewId,
    String reviewedBy,
    long createdAt,
    long updatedAt
) {

    public static final String KIND = "TROLL";
    public static final String APPROVED = "APPROVED";
    public static final Set<String> EXCLUDED = Set.of("REJECTED", "ARCHIVED");

    private static final int BUILD_SIZE = 6;
    private static final int SPELL_COUNT = 2;
    private static final int SKILL_COUNT = 3;

    public record Troll(String name, String strategy, String description, String author) {}

    public record Summoner(String puuid, String region) {}

    public record RoleOverride(
        List<Integer> starter,
        List<Integer> items,
        RuneSignature runes,
        List<Integer> summonerSpells,
        List<String> skillOrder
    ) {}

    public TrollBuild forRole(LaneType role) {
        RoleOverride override = roleOverrides == null ? null : roleOverrides.get(role.name());
        if (override == null)
            return this;

        return new TrollBuild(id, engineVersion, chaos, patch, status, championId, roles,
            override.summonerSpells() == null ? summonerSpells : override.summonerSpells(),
            override.starter() == null ? starter : override.starter(),
            override.items() == null ? items : override.items(),
            supportItem, jungleItem,
            override.runes() == null ? runes : override.runes(),
            override.skillOrder() == null ? skillOrder : override.skillOrder(),
            evolutionOrder, roleOverrides, troll, summoner, reviewId, reviewedBy, createdAt, updatedAt);
    }

    public List<Integer> roleItems() {
        List<Integer> result = new ArrayList<>(items);
        if (supportItem != null)
            result.add(supportItem);
        if (jungleItem != null)
            result.add(jungleItem);
        return result;
    }

    public String name() {
        return troll == null ? null : troll.name();
    }

    public boolean playable() {
        return id != null && troll != null && troll.name() != null && !EXCLUDED.contains(status)
            && roles != null && !roles.isEmpty() && items != null && items.size() == BUILD_SIZE && runes != null
            && summonerSpells != null && summonerSpells.size() == SPELL_COUNT
            && skillOrder != null && skillOrder.size() == SKILL_COUNT;
    }

    public TrollBuild withReview(String id, String status, String patch, String reviewId, String reviewedBy, long updatedAt) {
        return new TrollBuild(id, engineVersion, chaos, patch, status, championId, roles, summonerSpells, starter, items,
            supportItem, jungleItem, runes, skillOrder, evolutionOrder, roleOverrides, troll, summoner,
            reviewId, reviewedBy, createdAt, updatedAt);
    }
}
