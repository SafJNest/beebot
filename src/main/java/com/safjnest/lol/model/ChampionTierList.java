package com.safjnest.lol.model;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;

public record ChampionTierList(
    List<Role> roles,
    ResponseMetadata metadata,
    @JsonInclude(JsonInclude.Include.NON_NULL) ChampionFacets.Facets facets
) {

    public ChampionTierList {
        roles = roles == null ? List.of() : List.copyOf(roles);
    }

    public ChampionTierList(List<Role> roles, ResponseMetadata metadata) {
        this(roles, metadata, null);
    }

    public ChampionTierList withFacets(ChampionFacets.Facets value) {
        return new ChampionTierList(roles, metadata, value);
    }

    public ChampionTierList withMetadata(ResponseMetadata value) {
        return new ChampionTierList(roles, value, facets);
    }

    public record Role(
        LaneType role,
        List<Champion> champions
    ) {
        public Role {
            champions = champions == null ? List.of() : List.copyOf(champions);
        }
    }

    public record Champion(
        ChampionView.Champion champion,
        boolean eligibleForRole,
        String tier,
        double tierScore,
        Statistics stats,
        List<Matchup> counters,
        List<Matchup> strongAgainst
    ) {
        public Champion {
            counters = counters == null ? List.of() : List.copyOf(counters);
            strongAgainst = strongAgainst == null ? List.of() : List.copyOf(strongAgainst);
        }
    }

    public record Rating(String tier, double tierScore) {}

    public record Statistics(
        int games,
        int picks,
        int bans,
        int wins,
        double winrate,
        double pickrate,
        Double banrate
    ) {
        public static Statistics of(long games, long banGames, long bans, long picks, long wins) {
            return new Statistics((int) games, (int) picks, (int) bans, (int) wins,
                picks == 0 ? 0 : (double) wins / picks, games == 0 ? 0 : (double) picks / games,
                banGames == 0 ? null : (double) bans / banGames);
        }
    }

    public record Bulk(List<Patch> patches, ChampionFacets.Facets facets) {}

    public record Patch(String patch, List<CompactRole> roles, ResponseMetadata metadata) {}

    public record CompactRole(LaneType role, List<CompactChampion> champions) {}

    public record CompactChampion(int championId, String tier, double tierScore, Statistics stats) {}

    public record Matchup(
        ChampionView.Champion champion,
        int games,
        int wins,
        int losses,
        double winrate,
        double adjustedWinrate,
        double weightedDelta
    ) {}
}
