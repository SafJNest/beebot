package com.safjnest.lol.service;

import static com.safjnest.database.nosql.AnalyticsRefresh.ProfileSection.ACTIVITY;
import static com.safjnest.database.nosql.AnalyticsRefresh.ProfileSection.MATCHUPS;
import static com.safjnest.database.nosql.AnalyticsRefresh.ProfileSection.RECORDS;
import static com.safjnest.database.nosql.AnalyticsRefresh.ProfileSection.STATISTICS;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;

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

    private static final class Work {
        private final AnalyticsRefresh.Run run;
        private long newest;
        private boolean changed;

        private Work(AnalyticsRefresh.Run run) {
            this.run = run;
        }

    }

    private final String puuid;
    private final LeagueShard shard;
    private final Filter filter;
    private final long statisticsCutoff;
    private final EnumMap<ProfileSection, Work> sections = new EnumMap<>(ProfileSection.class);

    private boolean full;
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
        try (AnalyticsRefresh.Source input = AnalyticsRefresh.openProfile()) {
            MongoAnalytics.beginProfile(puuid, shard, filter, selected)
                .forEach((section, run) -> refresh.sections.put(section, new Work(run)));
            refresh.compute(input, forceFull);
        }
        return refresh.publish();
    }

    private void compute(AnalyticsRefresh.Source input, boolean forceFull) {
        if (sections.containsKey(RECORDS))
            previousRecords = MongoDB.findProfileRecords(puuid, filter);

        full = forceFull || !restore(input);
        long fromStart = 0;
        if (full) {
            for (ProfileSection section : sections.keySet())
                reset(section);
        } else {
            fromStart = sections.values().stream().mapToLong(work -> work.newest).min().orElseThrow() + 1;
        }
        boolean withEvents = sections.containsKey(MATCHUPS) || sections.containsKey(RECORDS);
        input.readProfile(puuid, shard, filter, fromStart, withEvents, this::accept);

        if (LOG.isDebugEnabled()) {
            LOG.debug("[ProfileAnalytics] modes={} puuid={} filter={}",
                sections.entrySet().stream().map(entry -> entry.getKey() + "=" + (full ? "FULL" : "DELTA")).toList(),
                puuid, filter.toSummonerKey());
        }
    }

    private boolean restore(AnalyticsRefresh.Source input) {
        if (filter.opponent() != 0 || filter.duo() != 0)
            return false;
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
                    Work stats = sections.get(STATISTICS);
                    if (stats == null || work.run.updatedAt() < stats.run.updatedAt() || !recordsPresent(work.run))
                        return false;
                    work.newest = stats.newest;
                    records = ProfileRecordAnalyzer.accumulator(puuid, filter, previousRecords);
                }
            }
        }
        return statistics == null || input.countProfileThrough(puuid, shard, filter, statistics.newestMatchAt) == statistics.total().games;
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

    private void accept(Match match) {
        Participant player = ProfileAnalyzer.participant(match, puuid);
        if (player == null)
            return;
        boolean includeStatistics = accepts(STATISTICS, match);
        boolean includeMatchups = accepts(MATCHUPS, match);
        ProfileAnalyzer.accumulate(match, player, includeStatistics ? statistics : null, includeMatchups ? matchups : null);
        if (accepts(ACTIVITY, match))
            activity.accept(match, player);
        if (accepts(RECORDS, match))
            records.accept(match, player);
    }

    private boolean accepts(ProfileSection section, Match match) {
        Work work = sections.get(section);
        if (work == null || (!full && match.timeStart <= work.newest))
            return false;
        if (section == STATISTICS && statisticsCutoff != 0
                && (match.timeStart > statisticsCutoff || match.timeEnd > statisticsCutoff))
            return false;
        work.changed = true;
        return true;
    }

    private boolean publish() {
        long now = System.currentTimeMillis();
        List<ProfileRecord> recordChanges = records == null ? List.of() : records.changedRecords();
        List<AnalyticsRefresh.Run> checked = new ArrayList<>();
        for (Map.Entry<ProfileSection, Work> entry : sections.entrySet()) {
            Work work = entry.getValue();
            if (!full && !work.changed)
                checked.add(work.run);
        }
        MongoAnalytics.checkProfiles(checked, now);

        for (Map.Entry<ProfileSection, Work> entry : sections.entrySet()) {
            Work work = entry.getValue();
            boolean replace = full || work.changed;
            AnalyticsRefresh.Publication publication = new AnalyticsRefresh.Publication(work.run, List.of());
            switch (entry.getKey()) {
                case STATISTICS -> {
                    if (replace)
                        statistics.finish();
                    statistics.lastUpdate = now;
                    if (replace && !MongoAnalytics.saveProfile(puuid, shard, filter, entry.getKey(), statistics, publication))
                        return false;
                    ProfileService.cacheStatistics(puuid, shard, filter, statistics);
                }
                case ACTIVITY -> {
                    ProfileActivity value = replace ? activity.finish() : storedActivity.withCalculatedAt(now);
                    if (replace && !MongoAnalytics.saveProfile(puuid, shard, filter, entry.getKey(), value, publication))
                        return false;
                    ProfileService.cacheActivity(puuid, shard, filter, value);
                }
                case MATCHUPS -> {
                    ProfileMatchups value = (replace ? matchups.finish() : storedMatchups).withLastUpdate(now);
                    if (replace && !MongoAnalytics.saveProfile(puuid, shard, filter, entry.getKey(), value, publication))
                        return false;
                    ProfileService.cacheMatchups(puuid, shard, filter, value);
                }
                case RECORDS -> {
                    if (replace) {
                        List<ProfileRecord> winners = records.finish();
                        List<AggregateService.Scope> counts = ProfileRecordService.changedCountKeys(previousRecords, winners);
                        MongoAnalytics.publishProfileRecords(puuid, shard, filter, work.run, winners, recordChanges, full,
                            counts.stream().map(AggregateService.Scope::aggregateId).toList());
                        AggregateService.invalidate(counts);
                    }
                }
            }
        }
        return true;
    }
}
