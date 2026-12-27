package com.safjnest.graphql.query;

import com.safjnest.graphql.GraphQuery;
import com.safjnest.graphql.generated.client.BraveryBuildGraphQLQuery;
import com.safjnest.graphql.generated.client.BraveryBuildProjection;
import com.safjnest.graphql.generated.client.BraveryBuildProjectionRoot;
import com.safjnest.graphql.generated.client.GenerateBraveryGraphQLQuery;
import com.safjnest.graphql.generated.client.GenerateBraveryProjectionRoot;
import com.safjnest.graphql.generated.client.SubmitTrollBuildGraphQLQuery;
import com.safjnest.graphql.generated.client.SubmitTrollBuildProjectionRoot;
import com.safjnest.graphql.generated.client.TrollBuildProjection;
import com.safjnest.graphql.generated.client.TrollBuildReviewGraphQLQuery;
import com.safjnest.graphql.generated.client.TrollBuildReviewProjection;
import com.safjnest.graphql.generated.client.TrollBuildReviewProjectionRoot;
import com.safjnest.graphql.generated.client.TrollBuildRoleOverrideProjection;
import com.safjnest.graphql.generated.client.TrollBuildSummonerProjection;
import com.safjnest.graphql.generated.client.TrollBuildsGraphQLQuery;
import com.safjnest.graphql.generated.client.TrollBuildsProjectionRoot;
import com.safjnest.graphql.generated.types.BraveryBuild;
import com.safjnest.graphql.generated.types.BraveryGeneration;
import com.safjnest.graphql.generated.types.BraveryOptions;
import com.safjnest.graphql.generated.types.TrollBuildFilter;
import com.safjnest.graphql.generated.types.TrollBuildPage;
import com.safjnest.graphql.generated.types.TrollBuildReview;
import com.safjnest.graphql.generated.types.TrollBuildSubmission;
import com.safjnest.graphql.generated.types.TrollBuildSubmissionInput;

public final class BraveryQueries {

    private BraveryQueries() {}

    public static GraphQuery<BraveryGeneration> generate(BraveryOptions options) {
        GenerateBraveryProjectionRoot<?, ?> generation = new GenerateBraveryProjectionRoot<>();
        JobQueries.select(generation.job());

        BraveryBuildProjection<?, ?> build = generation.build();
        build.chaos();
        build.role();
        build.source();
        build.id().seed().patch().championId().itemIds().summonerSpellIds().skillOrder().evolutionOrder();
        build.troll().strategy().name();
        MatchQueries.select(build.runes());

        return GraphQuery.of(GenerateBraveryGraphQLQuery.newRequest().queryName("BotBravery").options(options).build(),
            generation, BraveryGeneration.class);
    }

    public static GraphQuery<BraveryBuild> build(String id) {
        BraveryBuildProjectionRoot<?, ?> build = new BraveryBuildProjectionRoot<>();
        build.chaos();
        build.role();
        build.source();
        build.id().seed().patch().championId().itemIds().summonerSpellIds().skillOrder().evolutionOrder();
        build.troll().strategy().name();
        MatchQueries.select(build.runes());

        return GraphQuery.of(BraveryBuildGraphQLQuery.newRequest().queryName("BotBraveryBuild").id(id).build(),
            build, BraveryBuild.class);
    }

    public static GraphQuery<TrollBuildPage> trollBuilds(TrollBuildFilter filter, int page, int limit) {
        TrollBuildsProjectionRoot<?, ?> builds = new TrollBuildsProjectionRoot<>();
        builds.page().pageSize().total().pages();
        select(builds.builds());

        return GraphQuery.of(
            TrollBuildsGraphQLQuery.newRequest().queryName("BotTrollBuilds").filter(filter).page(page).limit(limit).build(),
            builds, TrollBuildPage.class);
    }

    public static GraphQuery<TrollBuildReview> review(String id) {
        TrollBuildReviewProjectionRoot<?, ?> review = new TrollBuildReviewProjectionRoot<>();
        review.status();
        review.id().submittedAt().decidedAt().rejectionReason().buildId().published();
        select(review.build());

        return GraphQuery.of(TrollBuildReviewGraphQLQuery.newRequest().queryName("BotTrollBuildReview").id(id).build(),
            review, TrollBuildReview.class);
    }

    public static GraphQuery<TrollBuildSubmission> submit(TrollBuildSubmissionInput build) {
        SubmitTrollBuildProjectionRoot<?, ?> submission = new SubmitTrollBuildProjectionRoot<>();
        JobQueries.select(submission.job());

        TrollBuildReviewProjection<?, ?> review = submission.review();
        review.status();
        review.id().submittedAt();

        return GraphQuery.of(SubmitTrollBuildGraphQLQuery.newRequest().queryName("BotSubmitTrollBuild").submission(build).build(),
            submission, TrollBuildSubmission.class);
    }

    // ============================================================================

    private static void select(TrollBuildProjection<?, ?> build) {
        build.roles();
        build.id().patch().championId().summonerSpellIds().starterIds().itemIds().supportItemId().jungleItemId();
        build.skillOrder().evolutionOrder().createdAt().updatedAt();
        build.troll().name().strategy().description().author();
        MatchQueries.select(build.runes());

        TrollBuildSummonerProjection<?, ?> summoner = build.summoner();
        summoner.region();
        summoner.puuid();

        TrollBuildRoleOverrideProjection<?, ?> override = build.roleOverrides();
        override.role();
        override.starterIds().itemIds().summonerSpellIds().skillOrder();
        MatchQueries.select(override.runes());
    }
}
