package com.safjnest.graphql;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.safjnest.graphql.GraphQLException.Type;
import com.safjnest.graphql.generated.types.Champion;
import com.safjnest.graphql.generated.types.LeagueJobStatus;
import com.safjnest.graphql.generated.types.RecordBoard;
import com.safjnest.graphql.generated.types.RecordMetric;
import com.safjnest.graphql.generated.types.ResourceStatus;
import com.safjnest.graphql.generated.types.TeamRecord;
import com.safjnest.graphql.query.ChampionQueries;
import com.safjnest.graphql.query.JobQueries;
import com.safjnest.graphql.query.RecordQueries;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;
import no.stelar7.api.r4j.basic.constants.types.lol.TeamType;

public class GraphQLClientTest {

    private static final String HEALTHY = "{\"data\":{\"health\":true}}";
    private static final String LIMITED = "{\"errors\":[{\"message\":\"Too many requests\",\"extensions\":{\"code\":\"RATE_LIMITED\"}}]}";

    private record Answer(int status, String body, Map<String, String> headers) {}

    private final Deque<Answer> answers = new ArrayDeque<>();
    private final List<Long> calls = Collections.synchronizedList(new ArrayList<>());

    private ExecutorService executor;
    private HttpServer server;
    private GraphQLClient graph;

    @Before
    public void start() throws IOException {
        executor = Executors.newCachedThreadPool();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(executor);
        server.createContext("/graph", this::answer);
        server.start();

        graph = GraphQLClient.builder()
            .url("http://127.0.0.1:" + server.getAddress().getPort() + "/graph")
            .timeout(Duration.ofSeconds(5))
            .build();
    }

    @After
    public void stop() {
        server.stop(0);
        executor.shutdownNow();
    }

    @Test
    public void readsR4jTypesAndLeavesUnselectedFieldsNull() {
        reply(200, """
            {"data":{"champion":{"id":157,"name":"Yasuo","statistics":{"lane":"MID",
            "total":{"status":"READY","retryAfterMs":null,"games":"5000000000","lastUpdate":1.7e12}}}}}""");

        Champion champion = graph.get(ChampionQueries.build(157, null));

        assertEquals(LaneType.MID, champion.getStatistics().getLane());
        assertEquals(Long.valueOf(5_000_000_000L), champion.getStatistics().getTotal().getGames());
        assertNull(champion.getStatistics().getOpponent());
    }

    @Test
    public void readsTheConcreteTypeOfARecord() {
        reply(200, """
            {"data":{"records":{"region":null,"metric":{"metric":"BARON_KILLS","entries":{"items":[
            {"__typename":"TeamRecord","value":"5","team":"BLUE"}]}}}}}""");

        RecordBoard board = graph.get(RecordQueries.ranking(
            RecordMetric.BARON_KILLS, null, 0, 20));
        TeamRecord record = (TeamRecord) board.getMetric().getEntries().getItems().getFirst();

        assertEquals(TeamType.BLUE, record.getTeam());
    }

    @Test
    public void followsTheLimitOfTheLastAnswer() {
        Map<String, String> narrow = Map.of("X-App-Rate-Limit", "5:1", "X-App-Rate-Limit-Count", "5:1");
        reply(200, HEALTHY, narrow);
        reply(200, HEALTHY, Map.of("X-App-Rate-Limit", "1000:1", "X-App-Rate-Limit-Count", "1:1"));

        graph.get(JobQueries.health());
        graph.get(JobQueries.health());
        assertTrue("waits for the window", elapsed(0, 1) >= 900);

        for (int call = 0; call < 10; call++)
            graph.get(JobQueries.health());
        assertTrue("the wider limit applies at once", elapsed(1, 11) < 900);
    }

    @Test
    public void waitsAndRepeatsARefusedQuery() {
        reply(429, LIMITED, Map.of("Retry-After", "1", "X-App-Rate-Limit", "1000:1"));

        assertTrue(graph.get(JobQueries.health()));
        assertEquals(2, calls.size());
        assertTrue(elapsed(0, 1) >= 1_000);
    }

    @Test
    public void aRefusalWithoutLimitHeadersStillStopsTheCalls() {
        reply(429, LIMITED, Map.of("Retry-After", "1"));

        assertTrue(graph.get(JobQueries.health()));
        assertTrue(elapsed(0, 1) >= 1_000);
    }

    @Test
    public void neverRepeatsAMutation() {
        reply(429, LIMITED, Map.of("Retry-After", "1"));
        GraphQLException limited = assertThrows(GraphQLException.class,
            () -> graph.get(JobQueries.refreshProfile("puuid", LeagueShard.EUW1)));

        assertEquals(Type.RATE_LIMITED, limited.getType());
        assertEquals(1, calls.size());
    }

    @Test
    public void repeatsAQueryWhileTheServerIsUnavailable() {
        reply(503, "");
        reply(502, "");

        assertTrue(graph.get(JobQueries.health()));
        assertEquals(3, calls.size());
    }

    @Test
    public void reportsAnUnreachableServer() {
        server.stop(0);

        GraphQLException failure = assertThrows(GraphQLException.class, () -> graph.get(JobQueries.health()));
        assertEquals(Type.UNAVAILABLE, failure.getType());
    }

    @Test
    public void keepsTheDataBesideTheErrors() {
        String partial = "{\"data\":{\"champion\":{\"id\":157}},\"errors\":[{\"message\":\"broken\",\"path\":[\"champion\",\"statistics\"]}]}";
        reply(200, partial);
        reply(200, partial);

        GraphResponse<Champion> response = graph.execute(ChampionQueries.build(157, null));
        assertEquals(Integer.valueOf(157), response.data().getId());
        assertEquals(List.of("champion", "statistics"), response.errors().getFirst().path());

        GraphQLException failure = assertThrows(GraphQLException.class, () -> graph.get(ChampionQueries.build(157, null)));
        assertEquals(Type.QUERY_FAILED, failure.getType());
    }

    @Test
    public void waitsForDataInPreparation() {
        reply(200, total("PENDING", "200", "null"));
        reply(200, total("READY", "null", "\"10\""));

        Champion champion = graph.await(ChampionQueries.build(157, null), Duration.ofSeconds(5));

        assertEquals(Long.valueOf(10), champion.getStatistics().getTotal().getGames());
        assertEquals(2, calls.size());
    }

    @Test
    public void returnsWhatIsAvailableWhenTheTimeRunsOut() {
        for (int call = 0; call < 5; call++)
            reply(200, total("PENDING", "5000", "null"));

        Champion champion = graph.await(ChampionQueries.build(157, null), Duration.ofMillis(300));

        assertEquals(ResourceStatus.PENDING, champion.getStatistics().getTotal().getStatus());
        assertEquals(2, calls.size());
    }

    @Test
    public void waitsForAJob() {
        reply(200, "{\"data\":{\"job\":{\"id\":\"1\",\"status\":\"RUNNING\"}}}");
        reply(200, "{\"data\":{\"job\":{\"id\":\"1\",\"status\":\"READY\",\"updatedAt\":\"2026-12-27T09:00:00.000Z\"}}}");

        assertEquals(LeagueJobStatus.READY, graph.awaitJob("1", Duration.ofSeconds(5)).getStatus());
    }

    @Test
    public void sendsParallelCalls() {
        List<CompletableFuture<Boolean>> results = new ArrayList<>();
        for (int call = 0; call < 100; call++)
            results.add(graph.async(JobQueries.health()));

        for (CompletableFuture<Boolean> result : results)
            assertTrue(result.join());
    }

    // ============================================================================

    private static String total(String status, String retryAfterMs, String games) {
        return "{\"data\":{\"champion\":{\"id\":157,\"statistics\":{\"total\":{\"status\":\"" + status
            + "\",\"retryAfterMs\":" + retryAfterMs + ",\"games\":" + games + "}}}}}";
    }

    private void reply(int status, String body) {
        reply(status, body, Map.of());
    }

    private void reply(int status, String body, Map<String, String> headers) {
        answers.add(new Answer(status, body, headers));
    }

    private long elapsed(int first, int last) {
        return calls.get(last) - calls.get(first);
    }

    private void answer(HttpExchange exchange) throws IOException {
        Answer answer;
        synchronized (answers) {
            calls.add(System.nanoTime() / 1_000_000);
            answer = answers.isEmpty() ? new Answer(200, HEALTHY, Map.of()) : answers.poll();
        }

        exchange.getRequestBody().readAllBytes();
        answer.headers().forEach((name, value) -> exchange.getResponseHeaders().set(name, value));

        byte[] body = answer.body().getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(answer.status(), body.length == 0 ? -1 : body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }
}
