package com.safjnest.bot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.junit.Test;

import com.jagrosh.jdautilities.command.Command;
import com.jagrosh.jdautilities.command.SlashCommand;
import com.safjnest.bot.events.EventUtils;
import com.safjnest.config.BotModule;
import com.safjnest.config.BotModulesProfilesTest;
import com.safjnest.config.BotSettings;

public class BotWiringTest {
    private static final Set<String> CORE = Set.of("ping", "help", "prefix");
    private static final Set<String> LOL = Set.of("summoner", "augment", "livegame", "champion", "opgg", "region",
        "ultimatebravery", "item", "champions");
    private static final Set<String> LOL_JOBS = Set.of("championstats", "tracker");
    private static final Set<String> MUSIC = Set.of("play youtube", "search youtube", "playlist", "tts", "voice", "spotify");
    private static final Set<String> SOUNDS = Set.of("play sound", "search sound", "list", "sound", "soundboard", "greet");
    private static final Set<String> MODERATION = Set.of("ban", "kick", "mute", "blacklist", "warn");
    private static final Set<String> ALERTS = Set.of("welcome", "leave", "boost", "twitch", "levelup");
    private static final Set<String> OWNER = Set.of("test", "printcache", "shutdown", "restart", "query");

    @Test
    public void beebotWiresEveryModule() throws ReflectiveOperationException {
        Set<String> commands = commands(BotModulesProfilesTest.BEEBOT);

        for (Set<String> module : List.of(CORE, LOL, LOL_JOBS, MUSIC, SOUNDS, MODERATION, ALERTS, OWNER))
            assertContains(commands, module, true);
        assertInteractions(BotModulesProfilesTest.BEEBOT, "sound", "spotify", "player", "ban", "twitch", "chat");
    }

    @Test
    public void udidWiresLeagueCommandsWithoutJobs() throws ReflectiveOperationException {
        Set<String> commands = commands(BotModulesProfilesTest.UDID);

        assertContains(commands, CORE, true);
        assertContains(commands, LOL, true);
        assertContains(commands, OWNER, true);
        for (Set<String> module : List.of(LOL_JOBS, MUSIC, SOUNDS, MODERATION, ALERTS))
            assertContains(commands, module, false);
        assertInteractions(BotModulesProfilesTest.UDID);
    }

    @Test
    public void musicWiresOnlyAudio() throws ReflectiveOperationException {
        Set<String> commands = commands(BotModulesProfilesTest.MUSIC);

        assertContains(commands, CORE, true);
        assertContains(commands, MUSIC, true);
        assertContains(commands, SOUNDS, true);
        for (Set<String> module : List.of(LOL, LOL_JOBS, MODERATION, ALERTS, OWNER))
            assertContains(commands, module, false);
        assertInteractions(BotModulesProfilesTest.MUSIC, "sound", "spotify", "player");
    }

    // ============================================================================

    private static Set<String> commands(Set<BotModule> modules) throws ReflectiveOperationException {
        BotSettings settings = new BotSettings();
        settings.setMaxPrime(1000);
        set("settings", settings);
        set("modules", modules);

        Set<String> names = new TreeSet<>();
        for (Command command : invoke("prefixCommands"))
            names.add(command.getName());
        for (Command command : invoke("slashCommands")) {
            SlashCommand slash = (SlashCommand) command;
            names.add(slash.getName());
            for (SlashCommand child : slash.getChildren())
                names.add(slash.getName() + " " + child.getName());
        }

        return names;
    }

    private static void assertContains(Set<String> commands, Set<String> expected, boolean present) {
        for (String command : expected)
            assertEquals(command + " in " + commands, present, commands.contains(command));
    }

    private static void assertInteractions(Set<BotModule> modules, String... enabled) throws ReflectiveOperationException {
        set("modules", modules);
        Set<String> allowed = Set.of(enabled);

        assertTrue(EventUtils.isEnabled("help"));
        for (String prefix : List.of("sound", "spotify", "player", "ban", "twitch", "chat", "lol", "champion"))
            assertEquals(prefix, allowed.contains(prefix), EventUtils.isEnabled(prefix));
    }

    @SuppressWarnings("unchecked")
    private static ArrayList<Command> invoke(String name) throws ReflectiveOperationException {
        Method method = Bot.class.getDeclaredMethod(name);
        method.setAccessible(true);

        return (ArrayList<Command>) method.invoke(null);
    }

    private static void set(String name, Object value) throws ReflectiveOperationException {
        Class<?> owner = name.equals("modules") ? BotModule.class : Bot.class;
        Field field = owner.getDeclaredField(name.equals("modules") ? "active" : name);
        field.setAccessible(true);
        field.set(null, value);
    }
}
