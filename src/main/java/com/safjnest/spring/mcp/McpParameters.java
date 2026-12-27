package com.safjnest.spring.mcp;

import java.util.Locale;
import java.util.StringJoiner;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.safjnest.utils.ParseUtils;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.model.match.MatchOrder;
import com.safjnest.lol.utils.GameQueueTypeUtils;
import com.safjnest.lol.utils.LaneTypeUtils;
import com.safjnest.lol.utils.LeagueConstants;
import com.safjnest.lol.utils.SeasonUtils;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;
import no.stelar7.api.r4j.basic.constants.types.lol.TierType;

final class McpParameters {

    private static final GameQueueType DEFAULT_QUEUE = GameQueueType.TEAM_BUILDER_RANKED_SOLO;

    private McpParameters() {}

    static TierType rank(String value) {
        if (value == null || value.isBlank()) return null;
        return parseEnum(value, TierType.class, "rank");
    }

    static GameQueueType queue(String value) {
        if (value == null || value.isBlank()) return DEFAULT_QUEUE;
        return parseEnum(value, GameQueueType.class, "queue");
    }

    static GameQueueType activityQueue(String value) {
        return optionalQueue(value);
    }

    static GameQueueType optionalQueue(String value) {
        if (value == null || value.isBlank() || LeagueConstants.ALL.equalsIgnoreCase(value.trim())) return null;
        return parseEnum(value, GameQueueType.class, "queue");
    }

    static String patch(String value) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.trim();
        if (!normalized.matches("\\d+\\.\\d+")) throw invalid("patch", "must have the form major.minor");
        return normalized;
    }

    static Filter activityFilter(long start, long end, GameQueueType queue, int champion) {
        if (start < 0) throw invalid("start", "must be greater than or equal to 0");
        if (end < 0) throw invalid("end", "must be greater than or equal to 0");
        if (start != 0 && end != 0 && end < start) throw invalid("end", "must be greater than or equal to start");
        if (champion < 0) throw invalid("champion", "must be greater than or equal to 0");
        Filter filter = start == 0 && end == 0 ? Filter.canonical() : Filter.summoner(start, end);
        return filter.setQueue(queue).setChampion(champion);
    }

    static Filter matchesFilter(
        long timeStart,
        long timeEnd,
        String seasonValue,
        boolean timeBoundsProvided,
        GameQueueType queue,
        int champion
    ) {
        if (seasonValue == null || seasonValue.isBlank()) return activityFilter(timeStart, timeEnd, queue, champion);
        if (timeBoundsProvided) throw invalid("season", "cannot be combined with timeStart or timeEnd");

        String season = seasonValue.trim().toLowerCase(Locale.ROOT);
        if (LeagueConstants.ALL.equalsIgnoreCase(season)) {
            if (champion < 0) throw invalid("champion", "must be greater than or equal to 0");
            return Filter.summoner(0, 0).setQueue(queue).setChampion(champion);
        }

        SeasonUtils.SeasonRange selected = switch (season) {
            case "current" -> SeasonUtils.getCurrentSeasonRange();
            case "previous" -> SeasonUtils.getPreviousSeasonRange(SeasonUtils.getCurrentSeasonRange());
            default -> throw invalid("season", "must be current, previous or all");
        };
        if (selected == null) throw invalid("season", "is not available in the configured season data");
        return activityFilter(selected.start(), selected.end(), queue, champion);
    }

    static Filter profileFilter(String queueValue, String patchValue, String seasonValue) {
        GameQueueType queue = optionalQueue(queueValue);
        String patch = patch(patchValue);
        boolean allSeasons = seasonValue != null && LeagueConstants.ALL.equalsIgnoreCase(seasonValue.trim());
        SeasonUtils.SeasonRange season = allSeasons ? null : profileSeason(seasonValue);
        if (patch != null) {
            int patchSeason = patchMajor(patch);
            SeasonUtils.SeasonRange patchSeasonRange = SeasonUtils.getSeasonRange(2010 + patchSeason);
            if (patchSeasonRange == null) {
                throw invalid("patch", "must identify a patch from a configured season; available season years are " + rankHistorySeasons());
            }
            if (season != null && patchSeason != season.season()) {
                throw invalid("patch", "must start with " + season.season() + ". for season " + season.year());
            }
            if (season == null && !allSeasons) {
                season = patchSeasonRange;
            }
        }

        Filter filter = allSeasons ? Filter.summoner(0, 0) : season == null
            ? Filter.canonical()
            : Filter.summoner(season.start(), season.end());
        return filter.setQueue(queue).setPatch(patch);
    }

    static LeagueShard region(String value) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        LeagueShard shard = parseEnum(normalized, LeagueShard.class, "region");
        if (shard == LeagueShard.UNKNOWN) throw invalid("region", "must be a valid League shard");
        return shard;
    }

    static LeagueShard requiredShard(String value) {
        if (value == null || value.isBlank()) throw invalid("shard", "is required");
        return region(value);
    }

    static LaneType role(String value) {
        if (value == null || value.isBlank()) return null;
        LaneType role = parseEnum(value, LaneType.class, "role");
        if (!LaneTypeUtils.playables().contains(role)) {
            throw invalid("role", "must be one of: TOP, JUNGLE, MID, BOT, UTILITY");
        }
        return role;
    }

    static void validateRole(GameQueueType queue, LaneType role) {
        if (role != null && !GameQueueTypeUtils.hasLane(queue)) {
            throw invalid("role", "is not supported by the selected queue");
        }
    }

    static LaneType matchLane(String value, GameQueueType queue) {
        if (value == null || value.isBlank()) return null;
        LaneType lane = parseEnum(value, LaneType.class, "lane");
        if (!LaneTypeUtils.playables().contains(lane)) {
            throw invalid("lane", "must be one of: TOP, JUNGLE, MID, BOT, UTILITY");
        }
        if (!GameQueueTypeUtils.hasLane(queue)) throw invalid("lane", "is not supported by the selected queue");
        return lane;
    }

    static MatchOrder matchOrder(String value) {
        if (value == null || value.isBlank() || "timeStart:desc".equalsIgnoreCase(value.trim())) {
            return MatchOrder.DESC;
        }
        if ("timeStart:asc".equalsIgnoreCase(value.trim())) return MatchOrder.ASC;
        throw invalid("sort", "must be timeStart:asc or timeStart:desc");
    }

    // ============================================================================

    private static ResponseStatusException invalid(String parameter, String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid " + parameter + ": " + reason);
    }

    private static String rankHistorySeasons() {
        StringJoiner joiner = new StringJoiner(", ");
        for (SeasonUtils.SeasonRange season : SeasonUtils.getSeasonRanges()) {
            joiner.add(String.valueOf(season.year()));
        }
        return joiner.length() == 0 ? "none" : joiner.toString();
    }

    private static SeasonUtils.SeasonRange profileSeason(String value) {
        if (value == null || value.isBlank())
            return null;

        Integer year = ParseUtils.parseIntOrNull(value);
        if (year == null)
            throw invalid("season", "must be all or a configured season year; available years are " + rankHistorySeasons());

        SeasonUtils.SeasonRange season = SeasonUtils.getSeasonRange(year);
        if (season == null) {
            throw invalid("season", "must be all or a configured season year; available years are " + rankHistorySeasons());
        }

        return season;
    }

    private static int patchMajor(String patch) {
        return Integer.parseInt(patch.substring(0, patch.indexOf('.')));
    }

    private static <T extends Enum<T>> T parseEnum(String value, Class<T> type, String parameter) {
        T parsed = ParseUtils.valueOf(value.trim().toUpperCase(Locale.ROOT), type);
        if (parsed == null)
            throw invalid(parameter, "must be one of: " + enumNames(type.getEnumConstants()));

        return parsed;
    }

    private static <T extends Enum<T>> String enumNames(T[] values) {
        StringJoiner names = new StringJoiner(", ");
        for (T value : values) {
            if ("UNKNOWN".equals(value.name())) continue;
            names.add(value.name());
        }
        return names.toString();
    }
}
