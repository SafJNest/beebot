package com.safjnest.lol.service;

import java.util.List;

import com.safjnest.lol.model.Filter;
import com.safjnest.lol.model.match.Match;
import com.safjnest.lol.model.match.Participant;
import com.safjnest.lol.model.statistics.ProfileActivity;
import com.safjnest.lol.model.statistics.ProfileMatchups;
import com.safjnest.lol.model.statistics.ProfileStatistics;
import com.safjnest.lol.utils.GameQueueTypeUtils;
import com.safjnest.lol.utils.KdaUtils;

public final class ProfileAnalyzer {

    private ProfileAnalyzer() {}

    public static ProfileActivity activity(List<Match> matches, String puuid, Filter filter) {
        return ProfileActivity.from(matches == null ? List.of() : matches, puuid, filter);
    }

    public static ProfileMatchups matchups(List<Match> matches, String puuid, Filter filter) {
        return ProfileMatchups.from(matches == null ? List.of() : matches, puuid, filter)
            .withLastUpdate(System.currentTimeMillis());
    }

    static void accumulate(Match match, Participant player, ProfileStatistics statistics,
            ProfileMatchups.Accumulator matchups) {
        if (statistics == null && matchups == null)
            return;
        boolean arena = GameQueueTypeUtils.isCherry(match.queue);
        int teamKills = kills(match, player, arena, false);
        int enemyTeamKills = arena ? 0 : kills(match, player, false, true);
        if (statistics != null)
            statistics.accumulate(match, player, teamKills, enemyTeamKills, arena);
        if (matchups != null)
            matchups.accept(match, player, teamKills, enemyTeamKills, arena);
    }

    static Participant participant(Match match, String puuid) {
        if (match == null || match.participants == null || puuid == null) return null;
        for (Participant participant : match.participants)
            if (participant != null && puuid.equals(participant.puuid)) return participant;
        return null;
    }

    private static int kills(Match match, Participant player, boolean sameArenaTeam, boolean enemyTeam) {
        int result = 0;
        if (match == null || match.participants == null) return result;
        for (Participant participant : match.participants) {
            if (participant == null) continue;
            boolean selected = sameArenaTeam
                ? participant.subTeam == player.subTeam
                : enemyTeam ? participant.team != player.team : participant.team == player.team;
            if (selected) result += KdaUtils.getKills(participant.kda);
        }
        return result;
    }
}
