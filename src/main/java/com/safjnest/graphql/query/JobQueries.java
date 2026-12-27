package com.safjnest.graphql.query;

import com.safjnest.graphql.GraphQuery;
import com.safjnest.graphql.generated.client.HealthGraphQLQuery;
import com.safjnest.graphql.generated.client.ImportMatchHistoryGraphQLQuery;
import com.safjnest.graphql.generated.client.ImportMatchHistoryProjectionRoot;
import com.safjnest.graphql.generated.client.JobGraphQLQuery;
import com.safjnest.graphql.generated.client.JobProjectionRoot;
import com.safjnest.graphql.generated.client.LeagueJobErrorProjection;
import com.safjnest.graphql.generated.client.LeagueJobProjection;
import com.safjnest.graphql.generated.client.RefreshProfileGraphQLQuery;
import com.safjnest.graphql.generated.client.RefreshProfileProjectionRoot;
import com.safjnest.graphql.generated.client.StatusGraphQLQuery;
import com.safjnest.graphql.generated.client.StatusProjectionRoot;
import com.safjnest.graphql.generated.types.LeagueJob;
import com.safjnest.graphql.generated.types.Status;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;

public final class JobQueries {

    private JobQueries() {}

    public static GraphQuery<LeagueJob> job(String id) {
        JobProjectionRoot<?, ?> job = new JobProjectionRoot<>();
        job.status();
        job.id().type().progress().result().createdAt().updatedAt();
        select(job.error());

        return GraphQuery.of(JobGraphQLQuery.newRequest().queryName("BotJob").id(id).build(), job, LeagueJob.class);
    }

    public static GraphQuery<LeagueJob> refreshProfile(String puuid, LeagueShard region) {
        RefreshProfileProjectionRoot<?, ?> job = new RefreshProfileProjectionRoot<>();
        job.status();
        job.id().type().createdAt().updatedAt();
        select(job.error());

        return GraphQuery.of(
            RefreshProfileGraphQLQuery.newRequest().queryName("BotRefreshProfile").puuid(puuid).region(region).build(),
            job, LeagueJob.class);
    }

    public static GraphQuery<LeagueJob> importMatchHistory(String puuid, LeagueShard region) {
        ImportMatchHistoryProjectionRoot<?, ?> job = new ImportMatchHistoryProjectionRoot<>();
        job.status();
        job.id().type().createdAt().updatedAt();
        select(job.error());

        return GraphQuery.of(
            ImportMatchHistoryGraphQLQuery.newRequest().queryName("BotImportMatchHistory").puuid(puuid).region(region).build(),
            job, LeagueJob.class);
    }

    public static GraphQuery<Status> status() {
        StatusProjectionRoot<?, ?> status = new StatusProjectionRoot<>();
        status.matches().summoners().trackedSummoners().masteries();
        select(status.jobs());

        return GraphQuery.of(StatusGraphQLQuery.newRequest().queryName("BotStatus").build(), status, Status.class);
    }

    public static GraphQuery<Boolean> health() {
        return GraphQuery.of(HealthGraphQLQuery.newRequest().queryName("BotHealth").build(), null, Boolean.class);
    }

    // ============================================================================

    static void select(LeagueJobProjection<?, ?> job) {
        job.status();
        job.id().type().createdAt().updatedAt();
        select(job.error());
    }

    private static void select(LeagueJobErrorProjection<?, ?> error) {
        error.code();
        error.message().traceId();
    }
}
