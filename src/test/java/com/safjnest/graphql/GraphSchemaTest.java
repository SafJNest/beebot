package com.safjnest.graphql;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.junit.BeforeClass;
import org.junit.Test;

import com.safjnest.graphql.generated.client.ChampionGraphQLQuery;
import com.safjnest.graphql.generated.client.ChampionProjectionRoot;
import com.safjnest.graphql.generated.types.BraveryOptions;
import com.safjnest.graphql.generated.types.Champion;
import com.safjnest.graphql.generated.types.ChampionStatisticsFilter;
import com.safjnest.graphql.generated.types.LeaderboardFilter;
import com.safjnest.graphql.generated.types.ProfileFilter;
import com.safjnest.graphql.generated.types.RecordMetric;
import com.safjnest.graphql.generated.types.RuneSelectionInput;
import com.safjnest.graphql.generated.types.TierListFilter;
import com.safjnest.graphql.generated.types.TierListSelection;
import com.safjnest.graphql.generated.types.TrollBuildDetailsInput;
import com.safjnest.graphql.generated.types.TrollBuildFilter;
import com.safjnest.graphql.generated.types.TrollBuildSubmissionInput;
import com.safjnest.graphql.query.BraveryQueries;
import com.safjnest.graphql.query.ChampionQueries;
import com.safjnest.graphql.query.JobQueries;
import com.safjnest.graphql.query.LeaderboardQueries;
import com.safjnest.graphql.query.MatchQueries;
import com.safjnest.graphql.query.RecordQueries;
import com.safjnest.graphql.query.StaticDataQueries;
import com.safjnest.graphql.query.SummonerQueries;

import graphql.GraphQLContext;
import graphql.execution.CoercedVariables;
import graphql.language.EnumTypeDefinition;
import graphql.language.Value;
import graphql.parser.Parser;
import graphql.schema.Coercing;
import graphql.schema.GraphQLScalarType;
import graphql.schema.GraphQLSchema;
import graphql.schema.idl.RuntimeWiring;
import graphql.schema.idl.SchemaGenerator;
import graphql.schema.idl.SchemaParser;
import graphql.schema.idl.TypeDefinitionRegistry;
import graphql.validation.ValidationError;
import graphql.validation.Validator;
import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;
import no.stelar7.api.r4j.basic.constants.types.lol.TeamType;
import no.stelar7.api.r4j.basic.constants.types.lol.TierType;

public class GraphSchemaTest {

    private static final class AnyValue implements Coercing<Object, Object> {
        private static final AnyValue instance = new AnyValue();

        @Override
        public Object parseLiteral(Value<?> value, CoercedVariables variables, GraphQLContext context, Locale locale) {
            return value;
        }
    }

    private static TypeDefinitionRegistry registry;
    private static GraphQLSchema schema;

    @BeforeClass
    public static void readSchema() throws IOException {
        registry = new SchemaParser().parse(Files.readString(Path.of("src/main/graphql/schema.graphql")));

        RuntimeWiring.Builder wiring = RuntimeWiring.newRuntimeWiring()
            .type("Record", type -> type.typeResolver(environment -> null));
        for (String name : List.of("Long", "DateTime", "JSON"))
            wiring.scalar(GraphQLScalarType.newScalar().name(name).coercing(AnyValue.instance).build());

        schema = new SchemaGenerator().makeExecutableSchema(registry, wiring.build());
    }

    @Test
    public void everyQueryMatchesTheSchema() {
        for (GraphQuery<?> query : queries()) {
            List<ValidationError> errors = new Validator().validateDocument(schema, Parser.parse(query.text()), Locale.ENGLISH);
            assertTrue(query.name() + " " + errors, errors.isEmpty());
        }
    }

    @Test
    public void omittedArgumentsKeepTheDefaultsOfTheSchema() {
        for (GraphQuery<?> query : queries())
            assertFalse(query.text(), query.text().contains(":null"));
    }

    @Test
    public void aSelectionMayEndOnANestedField() {
        GraphQuery<Champion> query = GraphQuery.of(
            ChampionGraphQLQuery.newRequest().id("157").build(),
            new ChampionProjectionRoot<>().name().statistics().total().games(),
            Champion.class);

        assertEquals("{champion(id:\"157\"){name statistics{total{games}}}}", query.text());
        assertEquals("champion", query.name());
    }

    @Test
    public void textFromUsersStaysInsideItsArgument() {
        GraphQuery<?> query = SummonerQueries.search("a\"){puuid} x\\\n", LeagueShard.EUW1, 5);

        assertEquals(1, Parser.parse(query.text()).getDefinitions().size());
        assertTrue(query.text(), query.text().contains("query:\"a\\\"){puuid} x\\\\\\n\""));
    }

    @Test
    public void r4jKnowsTheValuesOfTheSchema() {
        Map<String, Class<? extends Enum<?>>> types = Map.of(
            "Role", LaneType.class,
            "MatchLane", LaneType.class,
            "GameQueue", GameQueueType.class,
            "RankedQueue", GameQueueType.class,
            "Region", LeagueShard.class,
            "Tier", TierType.class,
            "TeamSide", TeamType.class);

        types.forEach((name, type) -> {
            List<String> missing = new ArrayList<>();
            registry.getType(name, EnumTypeDefinition.class).orElseThrow().getEnumValueDefinitions()
                .forEach(value -> missing.add(value.getName()));
            Arrays.stream(type.getEnumConstants()).forEach(value -> missing.remove(value.name()));

            assertEquals(name, name.equals("Role") ? List.of("UNKNOWN") : List.of(), missing);
        });
    }

    static List<GraphQuery<?>> queries() {
        ChampionStatisticsFilter champion = ChampionStatisticsFilter.newBuilder()
            .queue(GameQueueType.RANKED_SOLO_5X5).lane(LaneType.MID).region(LeagueShard.EUW1).rank(TierType.EMERALD).build();
        ProfileFilter profile = ProfileFilter.newBuilder().queue(GameQueueType.RANKED_SOLO_5X5).championId(157).build();
        LeaderboardFilter leaderboard = LeaderboardFilter.newBuilder().queue(GameQueueType.RANKED_SOLO_5X5).region(LeagueShard.KR).build();
        TrollBuildSubmissionInput submission = TrollBuildSubmissionInput.newBuilder()
            .championId(157).roles(List.of(LaneType.MID)).summonerSpellIds(List.of(4, 14)).starterIds(List.of(1055))
            .itemIds(List.of(3031)).skillOrder(List.of("Q", "W", "E")).email("test@example.com")
            .runes(RuneSelectionInput.newBuilder().primaryTree(8000).keystone(8008).primaryRunes(List.of(9111, 9104, 8014))
                .secondaryTree(8400).secondaryRunes(List.of(8429, 8451)).statShards(List.of(5005, 5008, 5001)).build())
            .troll(TrollBuildDetailsInput.newBuilder().name("Test").strategy("Strategy").description("Description").author("Me").build())
            .build();

        return List.of(
            ChampionQueries.build(157, champion),
            ChampionQueries.build(157, null),
            ChampionQueries.statistics(157, champion),
            ChampionQueries.tierList(
                TierListFilter.newBuilder().queue(GameQueueType.ARAM).build(),
                TierListSelection.newBuilder().lane(LaneType.TOP).build(), 1, 50),
            ChampionQueries.lanes(157, champion),
            ChampionQueries.matchups(157, champion, 100),
            SummonerQueries.identity("puuid"),
            SummonerQueries.identity("Name", "TAG", LeagueShard.EUW1),
            SummonerQueries.profile("puuid", profile),
            SummonerQueries.lookup("Name", "TAG", LeagueShard.EUW1, null),
            SummonerQueries.search("Name", null, 25),
            SummonerQueries.liveGame("puuid"),
            SummonerQueries.rankHistory("puuid", GameQueueType.RANKED_FLEX_SR, 2026),
            SummonerQueries.activity("puuid", null),
            SummonerQueries.matchups("puuid", profile, 3),
            SummonerQueries.records("puuid", null),
            MatchQueries.history("puuid", profile, 0, 20),
            MatchQueries.history("puuid", null, 0, 100),
            MatchQueries.match("EUW1_1"),
            MatchQueries.timeline("EUW1_1"),
            LeaderboardQueries.page(leaderboard, 1, 50),
            LeaderboardQueries.position("puuid", leaderboard),
            LeaderboardQueries.distribution(null),
            RecordQueries.overview(null),
            RecordQueries.ranking(RecordMetric.KILLS, LeagueShard.EUW1, 0, 20),
            BraveryQueries.generate(BraveryOptions.newBuilder().championId(157).seed(9_000_000_000L).build()),
            BraveryQueries.generate(null),
            BraveryQueries.build("id"),
            BraveryQueries.trollBuilds(TrollBuildFilter.newBuilder().role(LaneType.MID).build(), 1, 20),
            BraveryQueries.review("id"),
            BraveryQueries.submit(submission),
            StaticDataQueries.item(3031, "16.24"),
            StaticDataQueries.items(null, 0, 100),
            StaticDataQueries.augment(1, null),
            StaticDataQueries.augments(null, 0, 100),
            StaticDataQueries.runes(null, 0, 100),
            StaticDataQueries.summonerSpells(null, 0, 100),
            JobQueries.job("id"),
            JobQueries.refreshProfile("puuid", LeagueShard.EUW1),
            JobQueries.importMatchHistory("puuid", LeagueShard.EUW1),
            JobQueries.status(),
            JobQueries.health());
    }
}
