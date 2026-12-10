package com.safjnest.lol.model.status;

import java.util.List;

public record BotStatus(
    String status,
    LeagueMetrics league,
    List<SchedulerStatus> dispatchers,
    List<JobStatus> jobs
) {
    public static BotStatus online(LeagueMetrics league, List<SchedulerStatus> dispatchers, List<JobStatus> jobs) {
        return new BotStatus("online", league, dispatchers, jobs);
    }
}
