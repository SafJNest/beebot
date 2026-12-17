package com.safjnest.config;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonProperty;

public enum BotModule {
    @JsonProperty("api") API,
    @JsonProperty("lol") LOL,
    @JsonProperty("tracker") TRACKER,
    @JsonProperty("leagueJobs") LEAGUE_JOBS,
    @JsonProperty("owner") OWNER,
    @JsonProperty("music") MUSIC,
    @JsonProperty("sounds") SOUNDS,
    @JsonProperty("moderation") MODERATION,
    @JsonProperty("alerts") ALERTS,
    @JsonProperty("utility") UTILITY,
    AUDIO;

    private static volatile Set<BotModule> active;

    public static boolean has(BotModule module) {
        return active().contains(module);
    }

    public static Set<BotModule> active() {
        if (active == null)
            active = Settings.get().modules();

        return active;
    }

    public static Set<BotModule> enabled(Map<BotModule, Boolean> declared) {
        EnumSet<BotModule> modules = EnumSet.noneOf(BotModule.class);
        declared.forEach((module, enabled) -> {
            if (enabled)
                modules.add(module);
        });

        if (!modules.contains(LOL))
            modules.removeAll(EnumSet.of(TRACKER, LEAGUE_JOBS));
        if (modules.contains(MUSIC) || modules.contains(SOUNDS))
            modules.add(AUDIO);

        return Collections.unmodifiableSet(modules);
    }
}
