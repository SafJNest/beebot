package com.safjnest.lol.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import com.safjnest.database.nosql.MongoDB;
import com.safjnest.database.redis.RedisKey;
import com.safjnest.lol.model.ApiResult;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.model.ResponseMetadata;
import com.safjnest.lol.model.record.ProfileRecord;
import com.safjnest.lol.model.record.ProfileRecordPage;
import com.safjnest.lol.model.record.RecordMetric;
import com.safjnest.lol.model.summoner.Mastery;
import com.safjnest.lol.model.record.RecordPage;
import com.safjnest.lol.model.record.RecordsOverview;
import com.safjnest.lol.model.summoner.Summoner;
import com.safjnest.lol.queue.scheduler.ComputeScheduler;
import com.safjnest.lol.utils.LeagueShardUtils;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;

public final class ProfileRecordService {

    public ApiResult<ProfileRecordPage> get(String puuid, LeagueShard shard, Filter filter) {
        if (puuid == null || puuid.isBlank() || shard == null || filter == null) return ApiResult.notFound();
        List<ProfileRecord> records = MongoDB.findProfileRecords(puuid, filter);
        long lastUpdate = records.isEmpty() ? MongoDB.findProfileEmptyRecordsUpdatedAt(puuid, shard, filter) : lastUpdate(records);
        if (!records.isEmpty() || lastUpdate > 0) {
            ProfileRecordPage page = ProfileRecordPage.of(records, lastUpdate, ResponseMetadata.ready(lastUpdate, filter));
            return ApiResult.ready(page, page.metadata());
        }
        ComputeScheduler.startProfileRecords(puuid, shard, filter, false);
        return ApiResult.pending(ResponseMetadata.pending(null, filter));
    }

    public RecordsOverview getGlobalOverview(Filter filter, LeagueShard region) {
        List<ProfileRecord> records = new ArrayList<>();
        for (RecordMetric metric : RecordMetric.values()) {
            records.addAll(MongoDB.findGlobalProfileRecords(filter, metric, region, 5, 0));
        }
        enrich(records);
        long lastUpdate = lastUpdate(records);
        return RecordsOverview.of(records, ResponseMetadata.ready(lastUpdate, filter));
    }

    public RecordPage getGlobalPage(Filter filter, RecordMetric metric, LeagueShard region, int limit, int offset) {
        return getGlobalPage(filter, metric, region, null, limit, offset);
    }

    public RecordPage getGlobalPage(
        Filter filter,
        RecordMetric metric,
        LeagueShard region,
        Integer championId,
        int limit,
        int offset
    ) {
        return globalPage(filter, metric, region, championId, limit, offset, true);
    }

    public RecordPage findGlobalPage(Filter filter, RecordMetric metric, LeagueShard region, Integer championId, int limit, int offset) {
        return globalPage(filter, metric, region, championId, limit, offset, false);
    }

    private RecordPage globalPage(Filter filter, RecordMetric metric, LeagueShard region, Integer championId,
            int limit, int offset, boolean createMissing) {
        int queryLimit = createMissing ? limit : limit + 1;
        List<ProfileRecord> records = MongoDB.findGlobalProfileRecords(filter, metric, region, championId, queryLimit, offset);
        boolean extra = records.size() > limit;
        if (extra)
            records = records.subList(0, limit);
        enrich(records);
        Object[] countScope = { filter.toSummonerKey(), metric.name(), LeagueShardUtils.leaderboardScope(region), championId == null ? "all" : championId };
        Long total = AggregateService.get(RedisKey.RECORD_COUNT, Long.class,
            createMissing ? () -> MongoDB.countGlobalProfileRecords(filter, metric, region, championId) : null, countScope);
        boolean hasMore = total == null ? extra : offset + records.size() < total;
        long lastUpdate = lastUpdate(records);
        ResponseMetadata.Pagination pagination = new ResponseMetadata.Pagination(
            null, null, limit, offset, total, null, hasMore);
        return new RecordPage(metric, records, limit, offset, total == null ? 0 : total, hasMore,
            new ResponseMetadata(pagination, lastUpdate == 0 ? null : lastUpdate, false, filter));
    }

    public boolean generate(String puuid, LeagueShard shard, Filter filter) {
        if (puuid == null || puuid.isBlank() || shard == null || filter == null) return false;
        ProfileRecordAnalyzer.Accumulator accumulator = ProfileRecordAnalyzer.accumulator(puuid, filter);
        MongoDB.forEachProfileStatisticsMatchWithEvents(puuid, shard, filter, 0, 0, accumulator::accept);
        return publish(puuid, shard, filter, accumulator.finish());
    }

    boolean publish(String puuid, LeagueShard shard, Filter filter, List<ProfileRecord> records) {
        List<ProfileRecord> previous = MongoDB.findProfileRecords(puuid, filter);
        boolean saved = MongoDB.upsertProfileRecords(puuid, filter, records);
        if (saved) {
            invalidateCounts(previous, records);
            MongoDB.publishProfileRecords(puuid, shard, filter, records.size());
        }
        return saved;
    }

    public boolean updateMasteries(String puuid, LeagueShard shard, List<Mastery> masteries) {
        if (puuid == null || puuid.isBlank() || shard == null) return false;
        Filter filter = Filter.canonical();
        List<ProfileRecord> previous = MongoDB.findProfileRecords(puuid, filter, RecordMetric.HIGHEST_MASTERY);
        List<ProfileRecord> records = new ArrayList<>();
        long now = System.currentTimeMillis();
        if (masteries != null) for (Mastery mastery : masteries) {
            if (mastery == null || mastery.championId() <= 0 || mastery.points() < 0) continue;
            records.add(ProfileRecord.mastery(puuid, filter.toSummonerKey(), mastery, shard, now));
        }
        boolean saved = MongoDB.upsertProfileMasteryRecords(puuid, filter, records);
        if (saved) invalidateCounts(previous, records);
        return saved;
    }

    public int regenerateMasteries(LeagueShard shard) {
        if (shard == null) return 0;
        int[] refreshed = new int[1];
        MongoDB.forEachMasterySummonerBatch(shard, summoners -> {
            for (com.safjnest.lol.model.summoner.Summoner summoner : summoners)
                if (updateMasteries(summoner.puuid(), shard, summoner.masteries())) refreshed[0]++;
        });
        return refreshed[0];
    }

    public static Map<List<String>, Long> calculateCounts() {
        Map<List<String>, Long> counts = new LinkedHashMap<>();
        MongoDB.forEachRecordCount(row -> {
            org.bson.Document scope = row.get("_id", org.bson.Document.class);
            String filterKey = scope.getString("filterKey");
            RecordMetric metric = RecordMetric.valueOf(scope.getString("metric"));
            String region = scope.getString("region");
            long count = ((Number) row.get("count")).longValue();
            List<String> regions = region == null ? List.of(LeagueShardUtils.leaderboardScope(null))
                : List.of(LeagueShardUtils.leaderboardScope(null), region);
            List<String> champions = metric.championScoped() && scope.get("championId") instanceof Number champion && champion.intValue() > 0
                ? List.of("all", Integer.toString(champion.intValue())) : List.of("all");
            for (String selectedRegion : regions) for (String champion : champions)
                counts.merge(List.of(filterKey, metric.name(), selectedRegion, champion), count, Long::sum);
        });
        return counts;
    }

    // ============================================================================

    private static void enrich(List<ProfileRecord> records) {
        if (records == null || records.isEmpty()) return;
        Set<String> puuids = new HashSet<>();
        for (ProfileRecord record : records) {
            if (record == null) continue;
            if (record.puuid != null && !record.puuid.isBlank()) puuids.add(record.puuid);
        }
        if (puuids.isEmpty()) return;
        try {
            Map<String, Summoner> summoners = MongoDB.findSummonersByPuuids(new ArrayList<>(puuids));
            if (summoners == null || summoners.isEmpty()) return;
            for (ProfileRecord record : records) {
                if (record == null || record.puuid == null) continue;
                Summoner summoner = summoners.get(record.puuid);
                if (summoner == null) continue;
                record.riotId = summoner.riotId();
                record.icon = summoner.icon();
            }
        } catch (RuntimeException ignored) {}
    }

    private static long lastUpdate(List<ProfileRecord> records) {
        long result = 0;
        if (records == null) return result;
        for (ProfileRecord record : records) if (record != null) result = Math.max(result, record.lastUpdate);
        return result;
    }

    private static void invalidateCounts(List<ProfileRecord> previous, List<ProfileRecord> next) {
        Map<String, Integer> changes = new HashMap<>();
        for (int index = 0; index < 2; index++) {
            List<ProfileRecord> records = index == 0 ? previous : next;
            if (records == null) continue;
            for (ProfileRecord record : records) {
                if (record == null || record.metric == null) continue;
                List<String> regions = record.region == null ? List.of(LeagueShardUtils.leaderboardScope(null))
                    : List.of(LeagueShardUtils.leaderboardScope(null), record.region.name());
                List<String> champions = record.metric.championScoped()
                    ? List.of("all", Integer.toString(record.championId)) : List.of("all");
                for (String region : regions) for (String champion : champions)
                    changes.merge(RedisKey.RECORD_COUNT.of(record.filterKey, record.metric.name(), region, champion),
                        index == 0 ? -1 : 1, Integer::sum);
            }
        }
        List<String> keys = new ArrayList<>();
        for (var entry : changes.entrySet()) if (entry.getValue() != 0) keys.add(entry.getKey());
        AggregateService.invalidate(keys);
    }
}
