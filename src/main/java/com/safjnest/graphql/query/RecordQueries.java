package com.safjnest.graphql.query;

import com.netflix.graphql.dgs.client.codegen.GraphQLQuery;
import com.safjnest.graphql.GraphQuery;
import com.safjnest.graphql.generated.client.MatchProjection;
import com.safjnest.graphql.generated.client.ParticipantProjection;
import com.safjnest.graphql.generated.client.RecordPageProjection;
import com.safjnest.graphql.generated.client.RecordProjection;
import com.safjnest.graphql.generated.client.RecordRankingProjection;
import com.safjnest.graphql.generated.client.RecordsGraphQLQuery;
import com.safjnest.graphql.generated.client.RecordsProjectionRoot;
import com.safjnest.graphql.generated.types.RecordBoard;
import com.safjnest.graphql.generated.types.RecordFilter;
import com.safjnest.graphql.generated.types.RecordMetric;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;

public final class RecordQueries {

    private RecordQueries() {}

    public static GraphQuery<RecordBoard> overview(LeagueShard region) {
        RecordsProjectionRoot<?, ?> board = new RecordsProjectionRoot<>();
        board.region();

        RecordRankingProjection<?, ?> ranking = board.overview();
        selectDefinition(ranking);
        ranking.total();
        select(ranking.top());

        return GraphQuery.of(request("BotRecords", region), board, RecordBoard.class);
    }

    public static GraphQuery<RecordBoard> ranking(RecordMetric metric, LeagueShard region, int offset, int limit) {
        RecordsProjectionRoot<?, ?> board = new RecordsProjectionRoot<>();
        board.region();

        RecordRankingProjection<?, ?> ranking = board.metric(metric);
        selectDefinition(ranking);

        RecordPageProjection<?, ?> entries = ranking.entries(limit, offset);
        entries.limit().offset().total().hasMore();
        select(entries.items());

        return GraphQuery.of(request("BotRecordRanking", region), board, RecordBoard.class);
    }

    // ============================================================================

    private static GraphQLQuery request(String name, LeagueShard region) {
        RecordFilter filter = region == null ? null : RecordFilter.newBuilder().region(region).build();
        return RecordsGraphQLQuery.newRequest().queryName(name).filter(filter).build();
    }

    private static void selectDefinition(RecordRankingProjection<?, ?> ranking) {
        ranking.metric();
        ranking.owner();
        ranking.order();
    }

    static void select(RecordProjection<?, ?> record) {
        record.__typename();
        record.metric();
        record.owner();
        record.order();
        record.region();
        record.value().occurredAt().mmr().position();
        SummonerQueries.selectIdentity(record.summoner());
        record.champion().id();

        MatchProjection<?, ?> match = record.match();
        match.queue();
        match.gameId();

        ParticipantProjection<?, ?> participant = record.participant();
        participant.lane();
        participant.kills().deaths().assists().win();

        record.onTeamRecord().team();
        record.onMasteryRecord().mastery().championId().level().points();
    }
}
