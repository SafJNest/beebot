package com.safjnest.graphql.query;

import com.safjnest.graphql.GraphQuery;
import com.safjnest.graphql.generated.client.ArenaBuildSummaryProjection;
import com.safjnest.graphql.generated.client.BuildAugmentOptionProjection;
import com.safjnest.graphql.generated.client.BuildAugmentSlotProjection;
import com.safjnest.graphql.generated.client.BuildCoreProjection;
import com.safjnest.graphql.generated.client.BuildItemOptionProjection;
import com.safjnest.graphql.generated.client.BuildItemSlotProjection;
import com.safjnest.graphql.generated.client.BuildPageProjection;
import com.safjnest.graphql.generated.client.BuildProjection;
import com.safjnest.graphql.generated.client.BuildRuneOptionProjection;
import com.safjnest.graphql.generated.client.BuildSkillOrderProjection;
import com.safjnest.graphql.generated.client.BuildStatisticsProjection;
import com.safjnest.graphql.generated.client.BuildSummonerSpellOptionProjection;
import com.safjnest.graphql.generated.client.ChampionGraphQLQuery;
import com.safjnest.graphql.generated.client.ChampionProjectionRoot;
import com.safjnest.graphql.generated.client.ChampionRelationProjection;
import com.safjnest.graphql.generated.client.ChampionStatisticsProjection;
import com.safjnest.graphql.generated.client.ChampionStatisticsTotalProjection;
import com.safjnest.graphql.generated.client.TierListChampionsProjection;
import com.safjnest.graphql.generated.client.TierListEntryProjection;
import com.safjnest.graphql.generated.client.TierListGraphQLQuery;
import com.safjnest.graphql.generated.client.TierListProjectionRoot;
import com.safjnest.graphql.generated.types.Champion;
import com.safjnest.graphql.generated.types.ChampionStatisticsFilter;
import com.safjnest.graphql.generated.types.TierList;
import com.safjnest.graphql.generated.types.TierListFilter;
import com.safjnest.graphql.generated.types.TierListSelection;

public final class ChampionQueries {

    private static final int MATCHUPS = 100;
    private static final int SYNERGIES = 20;
    private static final int OPTIONS = 5;
    private static final int SLOT_OPTIONS = 4;

    private ChampionQueries() {}

    public static GraphQuery<Champion> build(int championId, ChampionStatisticsFilter filter) {
        ChampionProjectionRoot<?, ?> champion = new ChampionProjectionRoot<>();
        champion.id().name().title().image().splashArt();

        ChampionStatisticsProjection<?, ?> statistics = champion.statistics(filter, null);
        select(statistics);

        BuildPageProjection<?, ?> builds = statistics.builds(null, null, null, null, null, null, null, null, null, null, 1, null);
        builds.status();
        builds.refreshing().retryAfterMs().lastUpdate().total().defaultBuildId();
        select(builds.defaultBuild());
        select(builds.arena());

        return GraphQuery.of(
            ChampionGraphQLQuery.newRequest().queryName("BotChampionBuild").id(Integer.toString(championId)).build(),
            champion, Champion.class);
    }

    public static GraphQuery<Champion> statistics(int championId, ChampionStatisticsFilter filter) {
        ChampionProjectionRoot<?, ?> champion = new ChampionProjectionRoot<>();
        champion.id().name().image();
        select(champion.statistics(filter, null));

        return GraphQuery.of(
            ChampionGraphQLQuery.newRequest().queryName("BotChampionStatistics").id(Integer.toString(championId)).build(),
            champion, Champion.class);
    }

    public static GraphQuery<Champion> lanes(int championId, ChampionStatisticsFilter filter) {
        ChampionProjectionRoot<?, ?> champion = new ChampionProjectionRoot<>();
        champion.id().name();

        ChampionStatisticsProjection<?, ?> statistics = champion.statistics(filter, null);
        statistics.total().retryAfterMs().status();

        ChampionStatisticsProjection<?, ?> lane = statistics.lanes();
        lane.lane();
        lane.total().games();

        return GraphQuery.of(
            ChampionGraphQLQuery.newRequest().queryName("BotChampionLanes").id(Integer.toString(championId)).build(),
            champion, Champion.class);
    }

    public static GraphQuery<Champion> matchups(int championId, ChampionStatisticsFilter filter, int offset) {
        ChampionProjectionRoot<?, ?> champion = new ChampionProjectionRoot<>();
        champion.id().name();

        ChampionStatisticsProjection<?, ?> statistics = champion.statistics(filter, null);
        statistics.total().retryAfterMs().status();
        select(statistics.matchups(MATCHUPS, offset, null));

        return GraphQuery.of(
            ChampionGraphQLQuery.newRequest().queryName("BotChampionMatchups").id(Integer.toString(championId)).build(),
            champion, Champion.class);
    }

    public static GraphQuery<TierList> tierList(TierListFilter filter, TierListSelection selection, int page, int limit) {
        TierListProjectionRoot<?, ?> list = new TierListProjectionRoot<>();
        list.status();
        list.queue();
        list.rank();
        list.region();
        list.lane();
        list.refreshing().retryAfterMs().sampleGames().lastUpdate().totalChampions();

        TierListChampionsProjection<?, ?> champions = list.champions(null, null, null, page, limit, null);
        champions.total().page().limit().totalPages().hasMore();

        TierListEntryProjection<?, ?> entry = champions.entries();
        entry.lane();
        entry.tier();
        entry.championId().patch().score().position().games().wins().losses().bans();
        entry.winrate().pickrate().banrate().kda();

        return GraphQuery.of(
            TierListGraphQLQuery.newRequest().queryName("BotTierList").filter(filter).selection(selection).build(),
            list, TierList.class);
    }

    // ============================================================================

    private static void select(ChampionStatisticsProjection<?, ?> statistics) {
        statistics.patch();
        statistics.lane();
        statistics.queue();
        statistics.region();
        statistics.rank();
        statistics.rankBehavior();
        statistics.trend().previousPatch().games().winrate().deltaWinrate();
        statistics.powerCurve().durationBucket().games().wins().winrate();

        ChampionStatisticsTotalProjection<?, ?> total = statistics.total();
        total.status();
        total.refreshing().retryAfterMs().lastUpdate().sampleGames().games().wins().losses().bans();
        total.winrate().pickrate().banrate().kda().csPerMinute().goldPerMinute().averagePlacement();
        total.damageProfile().physical().magic().trueDamage();

        select(statistics.matchups(MATCHUPS, null, null));
        select(statistics.synergies(SYNERGIES, null, null));
    }

    private static void select(ChampionRelationProjection<?, ?> relation) {
        relation.lane();
        relation.championId().tier().deltaWinrate().weightedDelta().matchupScore().reliable();
        select(relation.statistics());
    }

    private static void select(BuildStatisticsProjection<?, ?> statistics) {
        statistics.games().wins().losses().winrate().pickrate().adjustedWinrate().averagePlacement().firstPlaceRate();
    }

    private static void select(BuildProjection<?, ?> build) {
        build.id().name().nameKeystoneId();
        build.badges();
        select(build.statistics());

        BuildCoreProjection<?, ?> core = build.core();
        core.itemIds().averageCompletionTimeSeconds();
        select(core.statistics());

        BuildItemSlotProjection<?, ?> slots = build.slots();
        slots.position();
        select(slots.options(null, null, null, SLOT_OPTIONS, null));

        select(build.starters(null, null, null, OPTIONS, null));
        select(build.boots(null, null, null, OPTIONS, null));
        select(build.supportItems(null, null, null, OPTIONS, null));
        select(build.roleBoundItems(null, null, null, OPTIONS, null));
        select(build.prismatics(null, null, null, OPTIONS, null));
        select(build.augments());
        select(build.skillOrders());

        BuildRuneOptionProjection<?, ?> runes = build.runes(null, null, null, OPTIONS, null);
        MatchQueries.select(runes.configuration());
        select(runes.statistics());

        BuildSummonerSpellOptionProjection<?, ?> spells = build.summonerSpells(null, null, null, OPTIONS, null);
        spells.spellIds();
        select(spells.statistics());
    }

    private static void select(ArenaBuildSummaryProjection<?, ?> arena) {
        select(arena.statistics());
        select(arena.coreItems());
        select(arena.boots());
        select(arena.prismatics());
        select(arena.augments());
        select(arena.skillOrders());
    }

    private static void select(BuildItemOptionProjection<?, ?> option) {
        option.itemIds().averagePurchaseTimeSeconds();
        select(option.statistics());
    }

    private static void select(BuildAugmentSlotProjection<?, ?> slot) {
        slot.position();

        BuildAugmentOptionProjection<?, ?> option = slot.options();
        option.augmentId();
        select(option.statistics());
    }

    private static void select(BuildSkillOrderProjection<?, ?> order) {
        order.order().skill().level().slot().abilitySlot();
    }
}
