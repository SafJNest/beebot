package com.safjnest.lol.events;

import java.util.UUID;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;

public final class RedisEventKeys {
    public static final String REQUEST = "iodid:events:request";
    public static final String LIVE_READY = "iodid:events:live-ready";
    public static final String COMMAND_STREAM = "iodid:commands";
    static final String INVALID_COMMAND = COMMAND_STREAM + ":invalid";
    static final String COMMAND_WORKER = COMMAND_STREAM + ":worker";
    static final String COMMAND_FIELD = "request";

    static final String LIVE_GAME_LOOKUP = "live-game.lookup";
    static final String SUMMONER_RESOLVE = "summoner.resolve";
    static final String PROFILE_HYDRATE = "profile.hydrate";
    public static final String MATCH_ENSURE = "match.ensure";
    static final String PROFILE_ANALYTICS_ENSURE = "profile-analytics.ensure";
    static final String CHAMPION_ANALYTICS_ENSURE = "champion-analytics.ensure";
    static final String LEADERBOARD_ENSURE_INDEX = "leaderboard.ensure-index";
    static final String PROFILE_REFRESH = "profile.refresh";
    static final String MATCH_HISTORY_IMPORT = "match-history.import";
    static final String BRAVERY_GENERATE = "bravery.generate";
    static final String BRAVERY_SUBMIT = "bravery.submit";

    public static final int LIVE_TTL_SECONDS = 30;
    public static final int LOOKUP_TTL_SECONDS = 60;
    static final int JOB_TTL_SECONDS = 86_400;
    static final int REQUEST_TTL_SECONDS = 3_600;
    static final int OWNER_JOBS_LIMIT = 128;

    private RedisEventKeys() {}

    public static String liveResult(LeagueShard shard, String puuid) {
        return "iodid:live:" + shard.name() + ":" + puuid;
    }

    public static String lookupResult(String kind, LeagueShard shard, String identity) {
        return "registry:lookup:" + kind + ":" + shard.name() + ":" + identity;
    }

    static String jobRequest(String job) {
        return job + ":request";
    }

    static String jobRetry(String job) {
        return job + ":retry";
    }

    static String jobAttempts(String job) {
        return job + ":attempts";
    }

    static String jobPatch(String job) {
        return job + ":patch";
    }

    static String job(UUID id) {
        return "registry:job:" + id;
    }

    static String ownerJobs(String owner) {
        return "registry:owner:" + owner + ":jobs";
    }
}
