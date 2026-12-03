package com.safjnest.lol.service;

import static com.safjnest.database.nosql.AnalyticsRefresh.ProfileSection.ACTIVITY;
import static com.safjnest.database.nosql.AnalyticsRefresh.ProfileSection.MATCHUPS;
import static com.safjnest.database.nosql.AnalyticsRefresh.ProfileSection.RECORDS;
import static com.safjnest.database.nosql.AnalyticsRefresh.ProfileSection.STATISTICS;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.safjnest.database.nosql.AnalyticsRefresh;
import com.safjnest.database.nosql.AnalyticsRefresh.ProfileSection;
import com.safjnest.database.nosql.MongoAnalytics;
import com.safjnest.database.nosql.MongoDB;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.model.match.Match;
import com.safjnest.lol.model.match.Participant;
import com.safjnest.lol.model.record.ProfileRecord;
import com.safjnest.lol.model.record.RecordMetric;
import com.safjnest.lol.model.statistics.ProfileActivity;
import com.safjnest.lol.model.statistics.ProfileMatchups;
import com.safjnest.lol.model.statistics.ProfileStatistics;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;

final class ProfileAnalyticsRefresh {

    private static final Logger LOG = LoggerFactory.getLogger(ProfileAnalyticsRefresh.class);
    private static final int DELTA_PAGE_SIZE = 500;

    private static final class Work {
        private final AnalyticsRefresh.Run run;
        private long newest;
        private boolean full;
        private boolean changed;
        private boolean deferred;

        private Work(AnalyticsRefresh.Run run) {
            this.run = run;
        }

        private boolean replaces(ProfileSection section, List<ProfileRecord> recordChanges) {
            return full || (section == RECORDS ? !recordChanges.isEmpty() : changed);
        }

        private AnalyticsRefresh.Publication publication() {
            return new AnalyticsRefresh.Publication(deferred ? run.withoutCheckpoint() : run, List.of());
        }
    }

    private final String puuid;
    private final LeagueShard shard;
    private final Filter filter;
    private final long statisticsCutoff;
    private final EnumMap<ProfileSection, Work> sections = new EnumMap<>(ProfileSection.class);

    private ProfileStatistics statistics;
    private ProfileActivity.Accumulator activity;
    private ProfileMatchups.Accumulator matchups;
    private ProfileRecordAnalyzer.Accumulator records;
    private List<ProfileRecord> previousRecords = List.of();
    private ProfileActivity storedActivity;
    private ProfileMatchups storedMatchups;

    private ProfileAnalyticsRefresh(String puuid, LeagueShard shard, Filter filter) {
        this.puuid = puuid;
        this.shard = shard;
        this.filter = filter;
        statisticsCutoff = Filter.canonical().toSummonerKey().equals(filter.toSummonerKey())
            ? 0 : System.currentTimeMillis();
    }

    static boolean run(String puuid, LeagueShard shard, Filter filter, EnumSet<ProfileSection> selected, boolean forceFull) {
        if (puuid == null || puuid.isBlank() || shard == null || filter == null)
            return false;

        ProfileAnalyticsRefresh refresh = new ProfileAnalyticsRefresh(puuid, shard, filter);
        try (AnalyticsRefresh.Source input = AnalyticsRefresh.open()) {
            MongoAnalytics.beginProfile(puuid, shard, filter, selected, input.position())
                .forEach((section, run) -> refresh.sections.put(section, new Work(run)));
            refresh.compute(input, forceFull);
        }
        return refresh.publish();
    }

    private void compute(AnalyticsRefresh.Source input, boolean forceFull) {
        if (sections.containsKey(RECORDS))
            previousRecords = MongoDB.findProfileRecords(puuid, filter);

        AnalyticsRefresh.Run earliest = forceFull ? null : earliestRun();
        AnalyticsRefresh.Window window = earliest == null ? null : earliest.delta(true, false);
        if (window != null && restore()) {
            readDelta(input, earliest, window);
        } else {
            // One historical scan also seeds any other requested sections.
            for (Work work : sections.values())
                work.full = true;
        }

        boolean withEvents = needsFull(MATCHUPS) || needsFull(RECORDS);
        if (sections.values().stream().anyMatch(work -> work.full)) {
            for (Map.Entry<ProfileSection, Work> entry : sections.entrySet()) {
                if (entry.getValue().full)
                    reset(entry.getKey());
            }
            input.readProfile(puuid, shard, filter, null, withEvents, match -> accept(match, null));
        }

        if (LOG.isDebugEnabled()) {
            LOG.debug("[ProfileAnalytics] modes={} puuid={} filter={}",
                sections.entrySet().stream().map(entry -> entry.getKey() + "=" + (entry.getValue().full ? "FULL" : "DELTA")).toList(),
                puuid, filter.toSummonerKey());
        }
    }

    private AnalyticsRefresh.Run earliestRun() {
        AnalyticsRefresh.Run earliest = null;
        for (Work work : sections.values()) {
            AnalyticsRefresh.Run run = work.run;
            if (!run.resumable())
                return null;
            if (earliest == null || run.previous().sequence() < earliest.previous().sequence())
                earliest = run;
        }
        return earliest;
    }

    private boolean restore() {
        for (Map.Entry<ProfileSection, Work> entry : sections.entrySet()) {
            Work work = entry.getValue();
            switch (entry.getKey()) {
                case STATISTICS -> {
                    statistics = MongoAnalytics.restoreProfile(work.run, STATISTICS, ProfileStatistics.class);
                    if (statistics == null || statistics.timeStart != filter.timeStart() || statistics.pings == null
                            || statistics.spellOne == null || statistics.spellTwo == null || !statistics.hasSpellCastBreakdowns())
                        return false;
                    work.newest = statistics.newestMatchAt;
                }
                case ACTIVITY -> {
                    storedActivity = MongoAnalytics.restoreProfile(work.run, ACTIVITY, ProfileActivity.class);
                    activity = ProfileActivity.restore(puuid, filter, storedActivity);
                    if (activity == null)
                        return false;
                    work.newest = storedActivity.coverage().newestMatchAt();
                }
                case MATCHUPS -> {
                    storedMatchups = MongoAnalytics.restoreProfile(work.run, MATCHUPS, ProfileMatchups.class);
                    matchups = ProfileMatchups.restore(filter, storedMatchups);
                    if (matchups == null)
                        return false;
                    work.newest = matchups.newestMatchStart();
                }
                case RECORDS -> {
                    if (!recordsPresent(work.run))
                        return false;
                    records = ProfileRecordAnalyzer.accumulator(puuid, filter, previousRecords);
                }
            }
        }
        return true;
    }

    private boolean recordsPresent(AnalyticsRefresh.Run run) {
        if (run.recordCount() != previousRecords.size())
            return false;
        EnumSet<RecordMetric> metrics = EnumSet.noneOf(RecordMetric.class);
        for (ProfileRecord record : previousRecords) {
            if (record.metric == null || record.metric == RecordMetric.HIGHEST_MASTERY || record.matchId == null
                    || record.matchId.isBlank() || record.value <= 0 || !metrics.add(record.metric))
                return false;
        }
        return true;
    }

    private void reset(ProfileSection section) {
        switch (section) {
            case STATISTICS -> statistics = new ProfileStatistics(filter.timeStart());
            case ACTIVITY -> activity = ProfileActivity.accumulator(puuid, filter);
            case MATCHUPS -> matchups = ProfileMatchups.accumulator(filter);
            case RECORDS -> records = ProfileRecordAnalyzer.accumulator(puuid, filter);
        }
    }

    private boolean needsFull(ProfileSection section) {
        Work work = sections.get(section);
        return work != null && work.full;
    }

    private void readDelta(AnalyticsRefresh.Source input, AnalyticsRefresh.Run earliest, AnalyticsRefresh.Window window) {
        while (window.after() < window.through().sequence()) {
            List<AnalyticsRefresh.MatchChange> page = earliest.changes(window, DELTA_PAGE_SIZE);
            if (page.isEmpty())
                break;

            Map<String, Long> sequences = new HashMap<>(page.size());
            for (AnalyticsRefresh.MatchChange change : page)
                sequences.put(change.matchId(), change.sequence());
            long lastSequence = page.getLast().sequence();
            boolean withEvents = needsEvents(MATCHUPS, lastSequence) || needsEvents(RECORDS, lastSequence);
            input.readProfile(puuid, shard, filter, List.copyOf(sequences.keySet()), withEvents, match -> {
                Long sequence = sequences.get(match.gameId);
                if (sequence == null)
                    throw new IllegalStateException("Profile match returned outside the selected delta");
                accept(match, sequence);
            });
            if (page.size() < DELTA_PAGE_SIZE || sections.values().stream().allMatch(work -> work.full))
                break;
            window = new AnalyticsRefresh.Window(lastSequence, window.through());
        }
    }

    private boolean needsEvents(ProfileSection section, long through) {
        Work work = sections.get(section);
        return work != null && !work.full && through > work.run.previous().sequence();
    }

    private void accept(Match match, Long sequence) {
        Participant player = ProfileAnalyzer.participant(match, puuid);
        if (player == null)
            return;
        boolean includeStatistics = accepts(STATISTICS, match, sequence);
        boolean includeMatchups = accepts(MATCHUPS, match, sequence);
        ProfileAnalyzer.accumulate(match, player, includeStatistics ? statistics : null, includeMatchups ? matchups : null);
        if (accepts(ACTIVITY, match, sequence))
            activity.accept(match, player);
        if (accepts(RECORDS, match, sequence))
            records.accept(match, player);
    }

    private boolean accepts(ProfileSection section, Match match, Long sequence) {
        Work work = sections.get(section);
        if (work == null || (sequence == null ? !work.full : work.full || sequence <= work.run.previous().sequence()))
            return false;

        if (section == STATISTICS && statisticsCutoff != 0
                && (match.timeStart > statisticsCutoff || match.timeEnd > statisticsCutoff)) {
            // A future-dated game remains eligible on the next refresh.
            work.full = true;
            work.deferred = true;
            return false;
        }
        if (sequence != null && section != RECORDS && match.timeStart <= work.newest) {
            // Insertion order matters to sessions and to the public statistics breakdowns.
            work.full = true;
            return false;
        }
        work.changed = true;
        work.newest = Math.max(work.newest, match.timeStart);
        return true;
    }

    private boolean publish() {
        long now = System.currentTimeMillis();
        List<ProfileRecord> recordChanges = records == null ? List.of() : records.changedRecords();
        List<AnalyticsRefresh.Run> checked = new ArrayList<>();
        for (Map.Entry<ProfileSection, Work> entry : sections.entrySet()) {
            Work work = entry.getValue();
            if (!work.replaces(entry.getKey(), recordChanges))
                checked.add(work.run);
        }
        MongoAnalytics.checkProfiles(checked, now);

        for (Map.Entry<ProfileSection, Work> entry : sections.entrySet()) {
            Work work = entry.getValue();
            boolean replace = work.replaces(entry.getKey(), recordChanges);
            switch (entry.getKey()) {
                case STATISTICS -> {
                    if (replace)
                        statistics.finish();
                    statistics.lastUpdate = now;
                    if (replace && !MongoAnalytics.saveProfile(puuid, shard, filter, entry.getKey(), statistics, work.publication()))
                        return false;
                    ProfileService.cacheStatistics(puuid, shard, filter, statistics);
                }
                case ACTIVITY -> {
                    ProfileActivity value = replace ? activity.finish() : storedActivity.withCalculatedAt(now);
                    if (replace && !MongoAnalytics.saveProfile(puuid, shard, filter, entry.getKey(), value, work.publication()))
                        return false;
                    ProfileService.cacheActivity(puuid, shard, filter, value);
                }
                case MATCHUPS -> {
                    ProfileMatchups value = (replace ? matchups.finish() : storedMatchups).withLastUpdate(now);
                    if (replace && !MongoAnalytics.saveProfile(puuid, shard, filter, entry.getKey(), value, work.publication()))
                        return false;
                    ProfileService.cacheMatchups(puuid, shard, filter, value);
                }
                case RECORDS -> {
                    if (replace) {
                        List<ProfileRecord> winners = records.finish();
                        List<String> counts = ProfileRecordService.changedCountKeys(previousRecords, winners);
                        MongoAnalytics.publishProfileRecords(puuid, shard, filter, work.run, winners, recordChanges, work.full, counts);
                        AggregateService.invalidate(counts);
                    }
                }
            }
        }
        return true;
    }
}
