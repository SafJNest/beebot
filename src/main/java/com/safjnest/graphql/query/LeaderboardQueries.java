package com.safjnest.graphql.query;

import com.netflix.graphql.dgs.client.codegen.GraphQLQuery;
import com.safjnest.graphql.GraphQuery;
import com.safjnest.graphql.generated.client.LeaderboardChampionProjection;
import com.safjnest.graphql.generated.client.LeaderboardDistributionProjection;
import com.safjnest.graphql.generated.client.LeaderboardDivisionCountProjection;
import com.safjnest.graphql.generated.client.LeaderboardEntryProjection;
import com.safjnest.graphql.generated.client.LeaderboardGraphQLQuery;
import com.safjnest.graphql.generated.client.LeaderboardPageProjection;
import com.safjnest.graphql.generated.client.LeaderboardProjectionRoot;
import com.safjnest.graphql.generated.client.LeaderboardRegionCountProjection;
import com.safjnest.graphql.generated.client.LeaderboardTierCountProjection;
import com.safjnest.graphql.generated.types.LeaderboardFilter;
import com.safjnest.graphql.generated.types.LeaderboardScope;

public final class LeaderboardQueries {

    private LeaderboardQueries() {}

    public static GraphQuery<LeaderboardScope> page(LeaderboardFilter filter, int page, int limit) {
        LeaderboardProjectionRoot<?, ?> scope = scope();

        LeaderboardPageProjection<?, ?> entries = scope.entries(limit, null, page, null);
        entries.status();
        entries.refreshing().retryAfterMs().total().totalPages().page().limit();
        select(entries.nodes());

        return GraphQuery.of(request("BotLeaderboard", filter), scope, LeaderboardScope.class);
    }

    public static GraphQuery<LeaderboardScope> position(String puuid, LeaderboardFilter filter) {
        LeaderboardProjectionRoot<?, ?> scope = scope();
        scope.status();
        scope.total();
        select(scope.positionOf(puuid));

        return GraphQuery.of(request("BotLeaderboardPosition", filter), scope, LeaderboardScope.class);
    }

    public static GraphQuery<LeaderboardScope> distribution(LeaderboardFilter filter) {
        LeaderboardProjectionRoot<?, ?> scope = scope();
        scope.status();

        LeaderboardDistributionProjection<?, ?> distribution = scope.distribution();
        distribution.total();

        LeaderboardTierCountProjection<?, ?> tier = distribution.tiers();
        tier.tier();
        tier.players().percentage();

        LeaderboardDivisionCountProjection<?, ?> division = distribution.divisions();
        division.tier();
        division.division();
        division.players().percentage();

        LeaderboardRegionCountProjection<?, ?> region = distribution.regions();
        region.region();
        region.players().percentage();

        return GraphQuery.of(request("BotLeaderboardDistribution", filter), scope, LeaderboardScope.class);
    }

    // ============================================================================

    private static GraphQLQuery request(String name, LeaderboardFilter filter) {
        return LeaderboardGraphQLQuery.newRequest().queryName(name).filter(filter).build();
    }

    private static LeaderboardProjectionRoot<?, ?> scope() {
        LeaderboardProjectionRoot<?, ?> scope = new LeaderboardProjectionRoot<>();
        scope.queue();
        scope.region();
        scope.tier();
        scope.division();
        scope.role();
        scope.otpChampionId();

        return scope;
    }

    private static void select(LeaderboardEntryProjection<?, ?> entry) {
        entry.position().globalPosition().regionPosition();
        SummonerQueries.selectIdentity(entry.summoner());
        SummonerQueries.select(entry.competitive());

        LeaderboardChampionProjection<?, ?> played = entry.mostPlayedChampions();
        played.games().wins().losses().winrate().kda().isOtp();
        played.champion().id();
    }
}
