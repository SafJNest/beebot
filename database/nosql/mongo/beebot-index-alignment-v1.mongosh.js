// Beebot's secondary indexes from the December 2 MongoDB export and the new read paths.
{
    const collections = new Set(db.getCollectionNames());
    if (!collections.has("summoner") || !collections.has("match")) {
        throw new Error("Select an initialized Beebot database");
    }

    const indexes = [
        ["analytics_match_changes", [
            [{championScopes: 1, _id: 1}, {name: "analytics_changes_champion_scope_sequence"}]
        ]],
        ["champion_stats", [
            [{filterKey: 1, championId: 1}, {name: "champion_stats_filter_champion"}],
            [{previousPatch: 1}, {name: "previousPatch_1"}]
        ]],
        ["competitive", [
            [{queue: 1, mmr: -1, score: -1}, {name: "competitive_queue_mmr"}],
            [{queue: 1, region: 1, mmr: -1, score: -1}, {name: "competitive_queue_region_mmr"}],
            [{queue: 1, primary: 1, mmr: -1, score: -1}, {name: "competitive_queue_primary_mmr"}],
            [{queue: 1, region: 1, primary: 1, mmr: -1, score: -1}, {name: "competitive_queue_region_primary_mmr"}],
            [{queue: 1, otpChampionId: 1, mmr: -1, score: -1}, {name: "competitive_queue_otp_mmr"}],
            [{queue: 1, region: 1, otpChampionId: 1, mmr: -1, score: -1}, {name: "competitive_queue_region_otp_mmr"}],
            [{queue: 1, primary: 1, otpChampionId: 1, mmr: -1, score: -1}, {name: "competitive_queue_primary_otp_mmr"}],
            [{queue: 1, region: 1, primary: 1, otpChampionId: 1, mmr: -1, score: -1}, {name: "competitive_queue_region_primary_otp_mmr"}]
        ]],
        ["match", [
            [{"participants.puuid": 1, region: 1, timeStart: -1, "participants.champion": 1, "participants.lane": 1, queue: 1, patchMajor: 1, rank: 1, timeEnd: 1}, {name: "match_player_search_v3"}],
            [{region: 1, timeStart: -1}, {name: "match_region_time_v3"}],
            [{patchMajor: 1, region: 1, timeStart: -1}, {name: "match_patch_region_time_v3"}],
            [{queue: 1, patchMajor: 1, region: 1, rank: 1, patch: 1}, {name: "match_queue_patch_scope_v3"}],
            [{queue: 1, patchMajor: 1, timeStart: 1}, {name: "match_queue_patch_time"}],
            [{"participants.champion": 1, "participants.lane": 1, patchMajor: 1, queue: 1, region: 1, rank: 1, patch: 1}, {name: "match_champion_scope_v3"}]
        ]],
        ["match_index", [
            [{puuid: 1, region: 1, timeStart: 1}, {name: "facets_player_region_time"}],
            [{puuid: 1, region: 1, timeStart: 1, timeEnd: 1, queue: 1, lane: 1, champion: 1, patchMajor: 1}, {name: "facets_player_region_cover"}],
            [{gameId: 1}, {name: "gameId_1"}],
            [{patchMajor: 1}, {name: "patchMajor_1"}]
        ]],
        ["profile_activity", [
            [{_id: 1, filterKey: 1}, {name: "_id_1_filterKey_1"}],
            [{puuid: 1, filterKey: 1}, {name: "puuid_1_filterKey_1"}]
        ]],
        ["profile_matchups", [
            [{puuid: 1, filterKey: 1}, {name: "puuid_1_filterKey_1"}]
        ]],
        ["profile_records", [
            [{puuid: 1, filterKey: 1, metric: 1, championId: 1}, {name: "profile_record_identity", unique: true}],
            [{filterKey: 1, metric: 1, region: 1, championId: 1}, {name: "profile_records_aggregate_counts"}],
            [{filterKey: 1, metric: 1, value: -1, occurredAt: 1}, {name: "profile_records_value_global"}],
            [{filterKey: 1, metric: 1, region: 1, value: -1, occurredAt: 1}, {name: "profile_records_value_regional"}],
            [{filterKey: 1, metric: 1, championId: 1, value: -1, occurredAt: 1}, {name: "profile_records_mastery_value_global"}],
            [{filterKey: 1, metric: 1, championId: 1, region: 1, value: -1, occurredAt: 1}, {name: "profile_records_mastery_value_regional"}],
            [{filterKey: 1, metric: 1, value: 1, occurredAt: 1}, {name: "profile_records_earliest_global", partialFilterExpression: {metric: {"$in": ["FIRST_KILL_TIME", "FIRST_BLOOD_TIME", "FIRST_DRAKE_TIME", "FIRST_BARON_TIME", "FIRST_ELDER_TIME"]}}}],
            [{filterKey: 1, metric: 1, region: 1, value: 1, occurredAt: 1}, {name: "profile_records_earliest_regional", partialFilterExpression: {metric: {"$in": ["FIRST_KILL_TIME", "FIRST_BLOOD_TIME", "FIRST_DRAKE_TIME", "FIRST_BARON_TIME", "FIRST_ELDER_TIME"]}}}]
        ]],
        ["profile_statistics", [
            [{puuid: 1, filterKey: 1}, {name: "profile_statistics_identity", unique: true}],
            [{puuid: 1, timeEnd: -1, timeStart: 1}, {name: "profile_statistics_period"}]
        ]],
        ["summoner", [
            [{region: 1, riotSearch: 1, riotId: 1}, {name: "summoner_search_prefix"}],
            [{region: 1, riotId: 1}, {name: "summoner_riot_id"}],
            [{tracking: 1}, {name: "summoner_tracking_true", partialFilterExpression: {tracking: true}}],
            [{userId: 1}, {name: "userId_1"}],
            [{riotId: 1}, {name: "riotId_1"}],
            [{indexable: 1, region: 1, riotId: 1}, {name: "summoner_indexable_region_riot_id", partialFilterExpression: {indexable: true}}]
        ]]
    ];

    for (const [collection, definitions] of indexes) {
        if (!collections.has(collection) && collection !== "analytics_match_changes") {
            continue;
        }
        for (const [key, options] of definitions) {
            print(db.getCollection(collection).createIndex(key, options));
        }
    }
}
