package com.safjnest.graphql.query;

import com.safjnest.graphql.GraphQuery;
import com.safjnest.graphql.generated.client.CompetitiveProjection;
import com.safjnest.graphql.generated.client.MatchGraphQLQuery;
import com.safjnest.graphql.generated.client.MatchItemEventProjection;
import com.safjnest.graphql.generated.client.MatchLookupGraphQLQuery;
import com.safjnest.graphql.generated.client.MatchLookupProjectionRoot;
import com.safjnest.graphql.generated.client.MatchPageProjection;
import com.safjnest.graphql.generated.client.MatchProjection;
import com.safjnest.graphql.generated.client.MatchProjectionRoot;
import com.safjnest.graphql.generated.client.MatchTimelineProjection;
import com.safjnest.graphql.generated.client.ParticipantProjection;
import com.safjnest.graphql.generated.client.RankPlacementProjection;
import com.safjnest.graphql.generated.client.RankProgressProjection;
import com.safjnest.graphql.generated.client.RuneConfigurationProjection;
import com.safjnest.graphql.generated.client.SummonerProjectionRoot;
import com.safjnest.graphql.generated.client.TimelineBuildingProjection;
import com.safjnest.graphql.generated.client.TimelineKillProjection;
import com.safjnest.graphql.generated.client.TimelineMonsterProjection;
import com.safjnest.graphql.generated.client.TimelineSkillProjection;
import com.safjnest.graphql.generated.types.Match;
import com.safjnest.graphql.generated.types.MatchLookup;
import com.safjnest.graphql.generated.types.ProfileFilter;
import com.safjnest.graphql.generated.types.Summoner;
import com.safjnest.graphql.generated.types.TimelineWindow;

import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;

public final class MatchQueries {

    private static final int TIMELINE_EVENTS = 200;

    private MatchQueries() {}

    public static GraphQuery<Summoner> history(String puuid, ProfileFilter filter, int offset, int limit) {
        ProfileFilter selected = filter == null ? new ProfileFilter() : filter;
        String champion = selected.getChampionId() == null ? null : selected.getChampionId().toString();

        SummonerProjectionRoot<?, ?> summoner = new SummonerProjectionRoot<>();
        summoner.puuid();

        MatchPageProjection<?, ?> matches = summoner.matches(selected.getQueue(), limit, offset, selected.getTimeStart(),
            selected.getTimeEnd(), selected.getSeason(), null, champion, selected.getLane(), selected.getPatch());
        matches.limit().offset().total().hasMore();

        MatchProjection<?, ?> match = matches.items();
        select(match);
        select(match.participants().nodes());

        return GraphQuery.of(SummonerQueries.request("BotMatchHistory", puuid), summoner, Summoner.class);
    }

    public static GraphQuery<MatchLookup> match(String gameId) {
        MatchLookupProjectionRoot<?, ?> lookup = new MatchLookupProjectionRoot<>();
        lookup.status();
        lookup.refreshing().retryAfterMs();

        MatchProjection<?, ?> match = lookup.match();
        select(match);

        ParticipantProjection<?, ?> participant = match.participants().nodes();
        select(participant);

        CompetitiveProjection<?, ?> rank = participant.summoner().competitive(GameQueueType.RANKED_SOLO_5X5);
        rank.tier();
        rank.division();

        return GraphQuery.of(MatchLookupGraphQLQuery.newRequest().queryName("BotMatch").gameId(gameId).build(),
            lookup, MatchLookup.class);
    }

    public static GraphQuery<Match> timeline(String gameId) {
        TimelineWindow window = TimelineWindow.newBuilder().limit(TIMELINE_EVENTS).offset(0).build();

        MatchProjectionRoot<?, ?> match = new MatchProjectionRoot<>();
        match.gameId();

        MatchTimelineProjection<?, ?> timeline = match.timeline();
        timeline.participants().participantId().puuid();

        TimelineKillProjection<?, ?> kill = timeline.championKills(window, null, null, null, null, null);
        kill.killerTeam();
        kill.timestampMs().killerId().victimId().assistantIds().killType().bounty().shutdownBounty();

        TimelineMonsterProjection<?, ?> monster = timeline.monsters(window, null, null, null, null, null);
        monster.monster();
        monster.subtype();
        monster.killerTeam();
        monster.timestampMs().killerId().assistantIds();

        TimelineBuildingProjection<?, ?> building = timeline.buildings(window, null, null, null, null, null, null);
        building.building();
        building.tower();
        building.lane();
        building.team();
        building.timestampMs().killerId().assistantIds();

        MatchItemEventProjection<?, ?> item = timeline.items(window, null, null, null);
        item.kind();
        item.timestampMs().participantId().itemId().beforeItemId().afterItemId();

        TimelineSkillProjection<?, ?> skill = timeline.skills(window, null, null, null);
        skill.levelUpType();
        skill.timestampMs().participantId().skillSlot();

        return GraphQuery.of(MatchGraphQLQuery.newRequest().queryName("BotTimeline").gameId(gameId).build(),
            match, Match.class);
    }

    // ============================================================================

    static void select(RuneConfigurationProjection<?, ?> runes) {
        runes.keystoneId().primaryTreeId().secondaryTreeId().primaryRuneIds().secondaryRuneIds().statShardIds();
    }

    static void select(RankProgressProjection<?, ?> progress) {
        progress.lp().gain().previousLp();
        select(progress.rank());
        select(progress.previousRank());
    }

    private static void select(RankPlacementProjection<?, ?> placement) {
        placement.tier();
        placement.division();
    }

    private static void select(MatchProjection<?, ?> match) {
        match.region();
        match.queue();
        match.rank();
        match.gameId().patch().timeStart().timeEnd().durationMs();
        match.bans().blue().red();
    }

    private static void select(ParticipantProjection<?, ?> participant) {
        participant.lane();
        participant.team();
        participant.riotId().gameName().tagLine();
        participant.id().puuid().championId().championLevel().subTeam().subTeamPlacement().win();
        participant.kda().kills().deaths().assists().doubles().triples().quadruples().pentas();
        participant.damage().damageTaken().damageBuilding().healing().cs().goldEarned();
        participant.turretKills().ward().wardKilled().visionScore();
        participant.item0().item1().item2().item3().item4().item5().item6().roleQuestId();
        participant.summonerSpell1().summonerSpell2().starterItems().buildPath().skillOrder().augments();
        participant.primaryRunes().secondaryRunes();
        select(participant.runeConfiguration());
        select(participant.rankProgress());
    }
}
