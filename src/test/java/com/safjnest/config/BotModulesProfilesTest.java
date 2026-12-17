package com.safjnest.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

/**
 * Reads only the {@code bot.<profile>.modules} maps, never the credentials.
 */
public class BotModulesProfilesTest {
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    public static final BotModules BEEBOT = new BotModules(true, true, true, true, true, true, true, true, true, true);
    public static final BotModules UDID = new BotModules(false, true, true, false, false, false, false, false, false, false);
    public static final BotModules MUSIC = new BotModules(false, false, false, true, true, false, false, false, false, false);

    @Test
    public void exampleProfilesDeclareTheExpectedModules() throws IOException {
        assertProfiles(Path.of("beebot.example.yml"));
    }

    @Test
    public void localProfilesDeclareTheExpectedModules() throws IOException {
        Path local = Path.of("beebot.yml");
        assumeTrue("beebot.yml is not present", Files.exists(local));

        assertProfiles(local);
    }

    @Test
    public void leagueJobsRequireLeague() {
        BotModules modules = new BotModules(false, false, false, false, false, false, false, false, true, true);

        assertFalse(modules.tracker());
        assertFalse(modules.leagueJobs());
    }

    @Test
    public void profileWithoutApiDropsTheApiSection() throws IOException {
        Settings settings = load("udid", "lol: true");

        assertFalse(settings.modules().api());
        assertEquals(Integer.valueOf(8080), settings.api().port());
        assertNull(settings.api().cdnUrl());
        assertNull(settings.runtime().observability().opsBearerToken());
    }

    @Test
    public void profileWithApiKeepsTheApiSection() throws IOException {
        Settings settings = load("beebot", "api: true");

        assertTrue(settings.modules().api());
        assertEquals(Integer.valueOf(9999), settings.api().port());
        assertEquals("https://cdn.test", settings.api().cdnUrl());
        assertEquals("ops-test", settings.runtime().observability().opsBearerToken());
    }

    @Test
    public void profileWithoutModulesStartsOnlyTheCore() throws IOException {
        Settings settings = load("core", null);

        assertEquals(new BotModules(false, false, false, false, false, false, false, false, false, false), settings.modules());
    }

    // ============================================================================

    private static void assertProfiles(Path source) throws IOException {
        JsonNode bots = YAML.readTree(source.toFile()).path("bot");

        assertEquals("beebot", BEEBOT, modules(bots, "beebot"));
        assertEquals("beebot 117", UDID, modules(bots, "beebot 117"));
        assertEquals("beebot music", MUSIC, modules(bots, "beebot music"));
    }

    private static BotModules modules(JsonNode bots, String profile) throws IOException {
        JsonNode modules = bots.path(profile).path("modules");
        assertTrue("Missing bot." + profile + ".modules", modules.isObject());

        return YAML.treeToValue(modules, BotModules.class);
    }

    private static Settings load(String profile, String module) throws IOException {
        Path directory = Files.createTempDirectory("beebot-modules");
        String modules = module == null ? "" : "    modules:\n      " + module + "\n";
        Files.writeString(directory.resolve("beebot.yml"), """
            runtime:
              bot: %s
              observability:
                metricsPort: 0
                opsBearerToken: ops-test
            api:
              port: 9999
              cdnUrl: https://cdn.test
            bot:
              %s:
                name: Test
            %s    discordToken: test-token
            services:
              database:
                host: localhost
                username: test
            """.formatted(profile, profile, modules));

        return SettingsLoader.load(directory, Map.of());
    }
}
