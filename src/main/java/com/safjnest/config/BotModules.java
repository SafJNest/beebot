package com.safjnest.config;

public record BotModules(boolean api, boolean lol, boolean owner, boolean music, boolean sounds,
        boolean moderation, boolean alerts, boolean utility, boolean tracker, boolean leagueJobs) {
    static final BotModules NONE = new BotModules(false, false, false, false, false, false, false, false, false, false);

    public BotModules {
        tracker = lol && tracker;
        leagueJobs = lol && leagueJobs;
    }

    public boolean audio() {
        return music || sounds;
    }
}
