package com.safjnest.spring.mcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Collectors;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.safjnest.config.Settings;

public class IodidMcpServletTest {

    private static final String ACCEPT = "application/json, text/event-stream";
    private static final String TOKEN = "iodid-test@token";
    private static final String MODERN = "2026-07-28";

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    private IodidMcpServlet servlet = new IodidMcpServlet(new Settings.Mcp(TOKEN));

    @After
    public void stop() {
        servlet.destroy();
    }

    @Test
    public void tokenIsWriteOnlyAndPlaceholderFailsClosed() throws Exception {
        Settings.Mcp config = new YAMLMapper().readValue("bearerToken: " + TOKEN, Settings.Mcp.class);
        assertEquals(TOKEN, config.bearerToken());
        assertFalse(config.toString().contains(TOKEN));
        assertFalse(IodidMcpServlet.JSON.writeValueAsString(config).contains(TOKEN));

        servlet.destroy();
        servlet = new IodidMcpServlet(new Settings.Mcp("replace-with-mcp-bearer-token"));
        MockHttpServletRequest request = request("GET", "");
        request.removeHeader("Authorization");
        request.addHeader("Authorization", "Bearer replace-with-mcp-bearer-token");
        assertEquals(401, send(request).getStatus());
    }

    @Test
    public void authenticatesAllMethodsAndRequiresTheDedicatedHostAndOrigin() throws Exception {
        MockHttpServletRequest get = request("GET", "");
        get.removeHeader("Authorization");
        MockHttpServletResponse unauthorized = send(get);
        assertEquals(401, unauthorized.getStatus());
        assertEquals("Bearer", unauthorized.getHeader("WWW-Authenticate"));
        assertEquals("no-store", unauthorized.getHeader("Cache-Control"));
        get.addHeader("Authorization", "bearer " + TOKEN);
        assertEquals(405, send(get).getStatus());

        MockHttpServletRequest duplicate = request("POST", rpc("ping", "{}"));
        duplicate.addHeader("Authorization", "Bearer " + TOKEN);
        assertEquals(401, send(duplicate).getStatus());

        MockHttpServletRequest wrongHost = request("POST", rpc("ping", "{}"));
        wrongHost.setServerName("api.safjnest.com");
        assertEquals(404, send(wrongHost).getStatus());

        MockHttpServletRequest wrongOrigin = request("POST", rpc("ping", "{}"));
        wrongOrigin.addHeader("Origin", "https://different.example");
        assertEquals(403, send(wrongOrigin).getStatus());
    }

    @Test
    public void listsAllToolsAndFetchesCitableContentOverLegacyStreamableHttp() throws Exception {
        MockHttpServletResponse init = send(request("POST", rpc("initialize", """
            {"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"tests","version":"1"}}
            """)));
        assertEquals(200, init.getStatus());
        assertEquals("2025-06-18", body(init).at("/result/protocolVersion").asText());
        assertEquals("iodid", body(init).at("/result/serverInfo/name").asText());

        MockHttpServletResponse initialized = send(request("POST", """
            {"jsonrpc":"2.0","method":"notifications/initialized"}
            """));
        assertEquals(202, initialized.getStatus());
        assertEquals(0, initialized.getContentAsByteArray().length);

        JsonNode tools = body(send(request("POST", rpc("tools/list", "{}")))).at("/result/tools");
        Set<String> names = tools.valueStream().map(tool -> tool.path("name").asText()).collect(Collectors.toSet());
        assertEquals(Set.of("search", "fetch", "get_metadata", "get_champion_stats", "get_champion_builds",
            "get_champion_matchups", "get_player_profile", "get_player_stats", "get_player_champions", "get_player_activity",
            "get_player_matches", "get_match_details", "get_match_timeline", "get_leaderboard", "get_tier_list",
            "get_records", "get_champion_overview", "get_player_overview", "compare_champions", "compare_players",
            "compare_patches", "compare_builds", "analyze_player", "analyze_match", "analyze_matchup", "analyze_meta"), names);
        for (JsonNode tool : tools) {
            assertTrue(tool.at("/annotations/readOnlyHint").asBoolean());
            assertFalse(tool.at("/inputSchema/additionalProperties").asBoolean(true));
            for (JsonNode param : tool.at("/inputSchema/properties"))
                assertFalse(param.path("description").asText().isBlank());
        }
        JsonNode fetch = body(send(request("POST", rpc("tools/call", "{\"name\":\"fetch\",\"arguments\":{\"id\":\"content:leaderboard\"}}"))))
            .path("result");
        JsonNode hit = fetch.path("structuredContent");
        assertEquals("https://iodid.xyz/leaderboard", hit.path("url").asText());
        assertEquals(hit, IodidMcpServlet.JSON.readTree(fetch.at("/content/0/text").asText()));
    }

    @Test
    public void discoversModernProtocolAndValidatesMirroredHeaders() throws Exception {
        String meta = """
            "_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}
            """;
        MockHttpServletRequest discover = modern("server/discover", "{" + meta + "}");
        JsonNode result = body(send(discover)).path("result");
        assertEquals(MODERN, result.at("/supportedVersions/0").asText());
        assertEquals("iodid", result.path("_meta").path("io.modelcontextprotocol/serverInfo").path("name").asText());

        MockHttpServletRequest mismatched = modern("tools/call", "{\"name\":\"fetch\"," + meta + "}");
        mismatched.addHeader("Mcp-Name", "search");
        MockHttpServletResponse response = send(mismatched);
        assertEquals(400, response.getStatus());
        assertEquals(-32020, body(response).at("/error/code").asInt());

        MockHttpServletRequest correct = modern("tools/call", "{\"name\":\"fetch\",\"arguments\":{\"id\":\"content:records\"}," + meta + "}");
        correct.addHeader("Mcp-Name", "=?base64?ZmV0Y2g=?=");
        assertEquals("https://iodid.xyz/records", body(send(correct)).at("/result/structuredContent/url").asText());
    }

    @Test
    public void validatesLimitsTypesArgumentsAndBatchRequests() throws Exception {
        callInvalid("search", "{\"query\":\"   \"}");
        callInvalid("get_player_matches", "{\"player\":\"player\",\"region\":\"EUW1\",\"limit\":31}");
        callInvalid("get_player_matches", "{\"player\":\"player\",\"region\":\"EUW1\",\"limit\":\"1\"}");
        callInvalid("compare_patches", "{\"patches\":[\"16.25\",\"16.25\"],\"champions\":[\"Jinx\"]}");
        callInvalid("get_metadata", "{\"extra\":true}");
        callInvalid("get_match_details", "{\"matchId\":\"bad-match-id\"}");
        callInvalid("get_match_timeline", "{\"matchId\":\"EUW1_123\",\"fromMillis\":30,\"toMillis\":10}");

        MockHttpServletResponse batch = send(request("POST", "[" + rpc("ping", "{}") + "]"));
        assertEquals(400, batch.getStatus());
        assertEquals(-32600, body(batch).at("/error/code").asInt());
        assertEquals(413, send(request("POST", " ".repeat(16 * 1024 + 1))).getStatus());

        MockHttpServletRequest wrongAccept = request("POST", rpc("ping", "{}"));
        wrongAccept.removeHeader("Accept");
        wrongAccept.addHeader("Accept", "application/json");
        assertEquals(406, send(wrongAccept).getStatus());
    }

    @Test
    public void rateLimitsAuthorizedBursts() throws Exception {
        for (int index = 0; index < 30; index++) {
            MockHttpServletResponse response = send(request("POST", rpc("ping", "{}")));
            if (response.getStatus() == 429) {
                assertEquals("1", response.getHeader("Retry-After"));
                return;
            }
            assertEquals(200, response.getStatus());
        }
        throw new AssertionError("Expected rate limiting");
    }

    @Test
    public void retainsCompletedSectionsWhenAnotherSectionReachesTheDeadline() throws Exception {
        IodidMcpTool tool = new IodidMcpTool("sample", "Test tool", List.of(), arguments -> {
            IodidMcpResponse.Sections sections = new IodidMcpResponse.Sections();
            sections.read("first", () -> Map.of("games", 15));
            sections.read("slow", () -> {
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IodidMcpResponse.Missing("timeout", "Interrupted");
                }
                return Map.of();
            });
            return sections.result();
        });
        servlet.destroy();
        servlet = new IodidMcpServlet(TOKEN, Duration.ofMillis(500), 1, new IodidMcpTools(Map.of("sample", tool)));
        JsonNode result = body(send(request("POST", rpc("tools/call", "{\"name\":\"sample\"}")))).path("result");
        assertFalse(result.path("isError").asBoolean());
        assertEquals("partial", result.at("/structuredContent/status").asText());
        assertEquals(15, result.at("/structuredContent/sections/first/games").asInt());
        assertEquals("timeout", result.at("/structuredContent/issues/deadline/code").asText());
    }

    @Test
    public void servesTheTransportOnEmbeddedTomcat() throws Exception {
        org.apache.catalina.startup.Tomcat tomcat = new org.apache.catalina.startup.Tomcat();
        java.io.File base = temporary.newFolder();
        tomcat.setBaseDir(base.getAbsolutePath());
        tomcat.setPort(0);
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        org.apache.catalina.Context context = tomcat.addContext("", Files.createDirectory(base.toPath().resolve("web")).toString());
        org.apache.catalina.startup.Tomcat.addServlet(context, "iodidMcp", servlet);
        context.addServletMappingDecoded("/mcp", "iodidMcp");

        tomcat.start();
        try (java.net.http.HttpClient client = java.net.http.HttpClient.newHttpClient()) {
            java.net.URI uri = java.net.URI.create("http://127.0.0.1:" + tomcat.getConnector().getLocalPort() + "/mcp");
            java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + TOKEN).header("Content-Type", "application/json").header("Accept", ACCEPT)
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(rpc("ping", "{}"))).build();
            java.net.http.HttpResponse<String> response = client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertTrue(IodidMcpServlet.JSON.readTree(response.body()).path("result").isObject());
        } finally {
            tomcat.stop();
            tomcat.destroy();
        }
    }

    private void callInvalid(String name, String arguments) throws Exception {
        JsonNode response = body(send(request("POST", rpc("tools/call", "{\"name\":\"" + name + "\",\"arguments\":" + arguments + "}"))));
        assertTrue(response.at("/result/isError").asBoolean());
        assertEquals("invalid_arguments", response.at("/result/structuredContent/code").asText());
    }

    private MockHttpServletResponse send(MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        servlet.service(request, response);
        return response;
    }

    private static MockHttpServletRequest request(String method, String body) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, "/mcp");
        request.setServerName("mcp.iodid.xyz");
        request.addHeader("Authorization", "Bearer " + TOKEN);
        request.addHeader("Accept", ACCEPT);
        request.setContentType("application/json");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        return request;
    }

    private static MockHttpServletRequest modern(String method, String params) {
        MockHttpServletRequest request = request("POST", rpc(method, params));
        request.addHeader("MCP-Protocol-Version", MODERN);
        request.addHeader("Mcp-Method", method);
        return request;
    }

    private static String rpc(String method, String params) {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":" + params + "}";
    }

    private static JsonNode body(MockHttpServletResponse response) throws Exception {
        return IodidMcpServlet.JSON.readTree(response.getContentAsByteArray());
    }
}
