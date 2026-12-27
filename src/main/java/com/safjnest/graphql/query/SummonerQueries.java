package com.safjnest.graphql.query;

import java.util.List;

import com.netflix.graphql.dgs.client.codegen.GraphQLQuery;
import com.safjnest.graphql.GraphQuery;
import com.safjnest.graphql.generated.client.ActivityHeatmapProjection;
import com.safjnest.graphql.generated.client.ActivityQueueProjection;
import com.safjnest.graphql.generated.client.CompetitiveProjection;
import com.safjnest.graphql.generated.client.LiveGameBansProjection;
import com.safjnest.graphql.generated.client.LiveGameParticipantProjection;
import com.safjnest.graphql.generated.client.LiveGameProjection;
import com.safjnest.graphql.generated.client.ProfileActivityProjection;
import com.safjnest.graphql.generated.client.ProfileMatchupProjection;
import com.safjnest.graphql.generated.client.ProfileMatchupSetProjection;
import com.safjnest.graphql.generated.client.ProfileMatchupsProjection;
import com.safjnest.graphql.generated.client.ProfileRecordsProjection;
import com.safjnest.graphql.generated.client.RankHistoryEntryProjection;
import com.safjnest.graphql.generated.client.RankHistoryProjection;
import com.safjnest.graphql.generated.client.SearchSummonersGraphQLQuery;
import com.safjnest.graphql.generated.client.SearchSummonersProjectionRoot;
import com.safjnest.graphql.generated.client.StatisticsMetricsProjection;
import com.safjnest.graphql.generated.client.StatisticsProjection;
import com.safjnest.graphql.generated.client.StatisticsScopeProjection;
import com.safjnest.graphql.generated.client.SummonerGraphQLQuery;
import com.safjnest.graphql.generated.client.SummonerLookupGraphQLQuery;
import com.safjnest.graphql.generated.client.SummonerLookupProjectionRoot;
import com.safjnest.graphql.generated.client.SummonerProjection;
import com.safjnest.graphql.generated.client.SummonerProjectionRoot;
import com.safjnest.graphql.generated.types.ProfileFilter;
import com.safjnest.graphql.generated.types.RiotIdInput;
import com.safjnest.graphql.generated.types.Summoner;
import com.safjnest.graphql.generated.types.SummonerLookup;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;

public final class SummonerQueries {

    private SummonerQueries() {}

    public static GraphQuery<Summoner> identity(String puuid) {
        SummonerProjectionRoot<?, ?> summoner = new SummonerProjectionRoot<>();
        summoner.region();
        summoner.puuid().profileIconId().level().nextRefreshAt();
        summoner.riotId().gameName().tagLine();

        return GraphQuery.of(request("BotSummoner", puuid), summoner, Summoner.class);
    }

    public static GraphQuery<SummonerLookup> identity(String gameName, String tagLine, LeagueShard region) {
        SummonerLookupProjectionRoot<?, ?> lookup = new SummonerLookupProjectionRoot<>();
        lookup.status();
        lookup.retryAfterMs();

        SummonerProjection<?, ?> summoner = lookup.summoner();
        selectIdentity(summoner);
        summoner.nextRefreshAt();

        return GraphQuery.of(request("BotSummonerIdentity", gameName, tagLine, region), lookup, SummonerLookup.class);
    }

    public static GraphQuery<Summoner> profile(String puuid, ProfileFilter filter) {
        SummonerProjectionRoot<?, ?> summoner = new SummonerProjectionRoot<>();
        summoner.region();
        summoner.puuid().profileIconId().level().tracking().nextRefreshAt().isInGame();
        summoner.riotId().gameName().tagLine();
        summoner.masteries().championId().level().points();
        select(summoner.competitive());
        select(summoner.statistics(filter));

        LiveGameProjection<?, ?> game = summoner.liveGame();
        game.status();
        game.queue();
        game.retryAfterMs();
        game.participants().puuid().championId();

        return GraphQuery.of(request("BotSummonerProfile", puuid), summoner, Summoner.class);
    }

    public static GraphQuery<SummonerLookup> lookup(String gameName, String tagLine, LeagueShard region, ProfileFilter filter) {
        SummonerLookupProjectionRoot<?, ?> lookup = new SummonerLookupProjectionRoot<>();
        lookup.status();
        lookup.refreshing().retryAfterMs();

        SummonerProjection<?, ?> summoner = lookup.summoner();
        selectIdentity(summoner);
        summoner.tracking().nextRefreshAt().isInGame();
        summoner.masteries().championId().level().points();
        select(summoner.competitive());
        select(summoner.statistics(filter));

        return GraphQuery.of(request("BotSummonerLookup", gameName, tagLine, region), lookup, SummonerLookup.class);
    }

    public static GraphQuery<List<Summoner>> search(String text, LeagueShard region, int limit) {
        SearchSummonersProjectionRoot<?, ?> summoner = new SearchSummonersProjectionRoot<>();
        summoner.region();
        summoner.puuid().profileIconId().level();
        summoner.riotId().gameName().tagLine();
        select(summoner.competitive());

        return GraphQuery.ofList(
            SearchSummonersGraphQLQuery.newRequest().queryName("BotSummonerSearch").query(text).region(region).limit(limit).build(),
            summoner, Summoner.class);
    }

    public static GraphQuery<Summoner> liveGame(String puuid) {
        SummonerProjectionRoot<?, ?> summoner = new SummonerProjectionRoot<>();
        summoner.region();
        summoner.puuid();
        summoner.riotId().gameName().tagLine();

        LiveGameProjection<?, ?> game = summoner.liveGame();
        game.status();
        game.platform();
        game.queue();
        game.refreshing().retryAfterMs().notInGame().gameId().startedAt().gameLength().mode().type().map();

        LiveGameBansProjection<?, ?> bans = game.bans();
        bans.team();
        bans.championIds();

        LiveGameParticipantProjection<?, ?> participant = game.participants();
        participant.team();
        participant.puuid().displayName().championId().icon().summonerSpell1().summonerSpell2();
        participant.riotId().gameName().tagLine();
        participant.runes().primaryStyleId().keystoneId().primarySelections().secondaryStyleId().secondarySelections().shards();

        SummonerProjection<?, ?> profile = participant.summoner();
        profile.level();
        profile.masteries().championId().level();
        select(profile.competitive());

        return GraphQuery.of(request("BotLiveGame", puuid), summoner, Summoner.class);
    }

    public static GraphQuery<Summoner> rankHistory(String puuid, GameQueueType queue, Integer year) {
        SummonerProjectionRoot<?, ?> summoner = new SummonerProjectionRoot<>();
        summoner.puuid();

        RankHistoryProjection<?, ?> history = summoner.rankHistory(queue, year, null, null, null, null, null);
        history.total();

        RankHistoryEntryProjection<?, ?> entry = history.items();
        entry.queue();
        entry.lane();
        entry.gameId().patch().timeStart().timeEnd().win();
        entry.player().championId();
        entry.enemy().puuid().championId();
        MatchQueries.select(entry.rankProgress());

        return GraphQuery.of(request("BotRankHistory", puuid), summoner, Summoner.class);
    }

    public static GraphQuery<Summoner> activity(String puuid, ProfileFilter filter) {
        SummonerProjectionRoot<?, ?> summoner = new SummonerProjectionRoot<>();
        summoner.puuid();

        ProfileActivityProjection<?, ?> activity = summoner.activity(filter);
        activity.status();
        activity.refreshing().retryAfterMs().lastUpdate().zone();
        activity.summary().games().wins().losses().winrate().gamesPerDay().sessionCount().averageSessionDurationMs();
        activity.dailyActivity().day().games().wins().losses().share().winrate();
        activity.hourlyTrend().hour().games().wins().losses().share().winrate();
        activity.bestTimeWindows().rank().day().startHour().endHour().games().wins().losses().winrate();
        activity.recentSessions().start().end().durationMs().games().wins().losses().winrate().championIds();

        ActivityHeatmapProjection<?, ?> heatmap = activity.heatmap();
        heatmap.days().hours();
        heatmap.cells().day().hour().games().wins().losses().winrate();

        ActivityQueueProjection<?, ?> queue = activity.queueActivity();
        queue.queue();
        queue.games().wins().losses().share().winrate();

        return GraphQuery.of(request("BotActivity", puuid), summoner, Summoner.class);
    }

    public static GraphQuery<Summoner> matchups(String puuid, ProfileFilter filter, Integer minGames) {
        SummonerProjectionRoot<?, ?> summoner = new SummonerProjectionRoot<>();
        summoner.puuid();

        ProfileMatchupsProjection<?, ?> matchups = summoner.matchups(filter, minGames);
        matchups.status();
        matchups.refreshing().retryAfterMs().lastUpdate();

        ProfileMatchupSetProjection<?, ?> combination = matchups.combinations();
        combination.queue();
        combination.lane();
        combination.championId();
        select(combination.statistics());
        select(combination.matchups());
        select(combination.synergies());

        return GraphQuery.of(request("BotMatchups", puuid), summoner, Summoner.class);
    }

    public static GraphQuery<Summoner> records(String puuid, ProfileFilter filter) {
        SummonerProjectionRoot<?, ?> summoner = new SummonerProjectionRoot<>();
        summoner.puuid();

        ProfileRecordsProjection<?, ?> records = summoner.records(filter);
        records.status();
        records.refreshing().retryAfterMs().lastUpdate();
        RecordQueries.select(records.entries());

        return GraphQuery.of(request("BotSummonerRecords", puuid), summoner, Summoner.class);
    }

    // ============================================================================

    static GraphQLQuery request(String name, String puuid) {
        return SummonerGraphQLQuery.newRequest().queryName(name).puuid(puuid).build();
    }

    private static GraphQLQuery request(String name, String gameName, String tagLine, LeagueShard region) {
        RiotIdInput riotId = RiotIdInput.newBuilder().gameName(gameName).tagLine(tagLine).build();

        return SummonerLookupGraphQLQuery.newRequest().queryName(name).riotId(riotId).region(region).build();
    }

    static void selectIdentity(SummonerProjection<?, ?> summoner) {
        summoner.region();
        summoner.puuid().profileIconId().level();
        summoner.riotId().gameName().tagLine();
    }

    static void select(CompetitiveProjection<?, ?> competitive) {
        competitive.queue();
        competitive.tier();
        competitive.division();
        competitive.primaryRole();
        competitive.leaguePoints().mmr().wins().losses().winrate().globalRanking().regionRanking().otpChampionId();
    }

    private static void select(StatisticsProjection<?, ?> statistics) {
        statistics.status();
        statistics.refreshing().retryAfterMs().lastUpdate().timeStart().timeEnd().oldestMatchAt().newestMatchAt();
        statistics.pings().name().count();
        statistics.spellOne().spellId().count();
        statistics.spellTwo().spellId().count();

        StatisticsMetricsProjection<?, ?> total = statistics.total();
        select(total);
        total.cs().averageDamageBuilding().averageWard().averageWardKilled().deathShare();
        total.quadruples().triples().doubles().q().w().e().r().arenaFirst().arenaSecond().arenaThird();
        total.spellDCasts().spellId().count();
        total.spellFCasts().spellId().count();

        StatisticsScopeProjection<?, ?> champion = statistics.champions();
        champion.championId();
        select(champion.total());

        StatisticsScopeProjection<?, ?> lane = statistics.lanes();
        lane.lane();
        select(lane.total());

        StatisticsScopeProjection<?, ?> queue = statistics.queues();
        queue.queue();
        select(queue.total());
    }

    private static void select(StatisticsMetricsProjection<?, ?> metrics) {
        metrics.games().wins().losses().winrate().kda().killParticipation();
        metrics.averageKills().averageDeaths().averageAssists().averageDamage().averageCs().averageGold().averageVision();
        metrics.csPerMinute().goldPerMinute().lpGain().averageLpGain().pentas().playtime().lastPlayedAt().averageArenaPlacement();
    }

    private static void select(ProfileMatchupProjection<?, ?> matchup) {
        matchup.championId().other();
        select(matchup.statistics());
    }
}
