package com.safjnest.lol.model.summoner;

import java.util.Map;

import com.safjnest.lol.model.ResponseMetadata;
import com.safjnest.lol.model.match.MatchPage;

import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;

public record ProfileRefreshResult(
    Summoner summoner,
    Map<GameQueueType, Rank> ranks,
    SummonerOverview overview,
    ResponseMetadata metadata,
    MatchPage matches,
    Live live,
    long completedAt,
    long nextRefreshAt
) {
    public ProfileRefreshResult(SummonerView profile, MatchPage matches, Live live, long completedAt, long nextRefreshAt) {
        this(profile.summoner(), profile.ranks(), profile.overview(), profile.metadata(), matches, live, completedAt, nextRefreshAt);
    }

    public record Live(Boolean inGame, Long gameId) {}
}
