package com.safjnest.lol;

import java.time.Duration;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.safjnest.graphql.GraphQLClient;
import com.safjnest.graphql.GraphQLException;
import com.safjnest.graphql.GraphQuery;
import com.safjnest.graphql.generated.types.LeagueJob;
import com.safjnest.graphql.generated.types.Summoner;
import com.safjnest.graphql.generated.types.SummonerLookup;
import com.safjnest.graphql.query.JobQueries;
import com.safjnest.graphql.query.SummonerQueries;
import com.safjnest.config.GraphQLSettings;
import com.safjnest.config.Settings;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;

public final class LeagueGraph {

    private static final Logger LOG = LoggerFactory.getLogger(LeagueGraph.class);
    private static final Duration DATA_WAIT = Duration.ofSeconds(20);
    private static final Duration REFRESH_WAIT = Duration.ofSeconds(15);
    private static final int SEARCH_LIMIT = 25;

    private static final GraphQLClient instance = connect();

    private LeagueGraph() {}

    public static <T> T get(GraphQuery<T> query) {
        return instance.await(query, DATA_WAIT);
    }

    public static Summoner getSummoner(String puuid, String riotId, LeagueShard region) {
        try {
            Summoner summoner = instance.get(SummonerQueries.identity(puuid));
            if (summoner != null || riotId == null || !riotId.contains("#"))
                return summoner;
        } catch (GraphQLException failure) {
            LOG.warn("[GraphQL] summoner lookup failed type={}", failure.getType(), failure);

            return null;
        }

        String[] parts = riotId.split("#", 2);

        return findSummoner(parts[0], parts[1], region);
    }

    public static Summoner findSummoner(String gameName, String tagLine, LeagueShard region) {
        try {
            SummonerLookup lookup = get(SummonerQueries.identity(gameName, tagLine, region));

            return lookup == null ? null : lookup.getSummoner();
        } catch (GraphQLException failure) {
            LOG.warn("[GraphQL] Riot ID lookup failed type={}", failure.getType(), failure);

            return null;
        }
    }

    public static List<Summoner> search(String text, LeagueShard region) {
        try {
            List<Summoner> summoners = instance.get(SummonerQueries.search(text, region, SEARCH_LIMIT));

            return summoners == null ? List.of() : summoners;
        } catch (GraphQLException failure) {
            LOG.warn("[GraphQL] summoner search failed type={}", failure.getType(), failure);

            return List.of();
        }
    }

    public static void refresh(String puuid, LeagueShard region) {
        try {
            LeagueJob job = instance.get(JobQueries.refreshProfile(puuid, region));
            if (job != null)
                instance.awaitJob(job.getId(), REFRESH_WAIT);
        } catch (GraphQLException failure) {
            LOG.warn("[GraphQL] profile refresh failed type={}", failure.getType(), failure);
        }
    }

    // ============================================================================

    private static GraphQLClient connect() {
        GraphQLSettings settings = Settings.get().services().getGraphql();
        if (settings == null || settings.url() == null || settings.url().isBlank())
            throw new IllegalStateException("services.graphql.url is required");

        return GraphQLClient.builder().url(settings.url()).build();
    }
}
