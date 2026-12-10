package com.safjnest.lol.model;

import java.util.LinkedHashMap;
import java.util.Map;

public record ChampionTierManifest(String generation, long updatedAt, long games, long banGames, int tierFormulaVersion,
        Map<Integer, Champion> champions) {

    public record Champion(long bans, Map<String, Lane> lanes) {}

    public record Lane(Long picks, long wins, ChampionTierList.Rating rating) {}

    public Map<String, Map<Integer, ChampionTierList.Rating>> ratings() {
        Map<String, Map<Integer, ChampionTierList.Rating>> result = new LinkedHashMap<>();
        champions.forEach((id, champion) -> champion.lanes().forEach((lane, data) -> {
            if (data.rating() != null)
                result.computeIfAbsent(lane, ignored -> new LinkedHashMap<>()).put(id, data.rating());
        }));
        return result;
    }
}
