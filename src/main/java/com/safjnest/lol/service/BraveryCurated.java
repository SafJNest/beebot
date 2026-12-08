package com.safjnest.lol.service;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.safjnest.database.R2;
import com.safjnest.lol.champion.RuneSignature;

import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;

public final class BraveryCurated {

    private static final Logger LOG = LoggerFactory.getLogger(BraveryCurated.class);
    private static final String PREFIX = "bravery/";
    private static final String EXTENSION = ".json";
    private static final long TTL = Duration.ofMinutes(10).toMillis();
    private static final int BUILD_SIZE = 6;
    private static final int SPELL_COUNT = 2;
    private static final int SKILL_COUNT = 3;
    private static final Set<String> EXCLUDED = Set.of("REJECTED", "ARCHIVED");
    private static final ObjectMapper MAPPER = JsonMapper.builder()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        .build();
    private static final Map<String, Entry> CACHE = new ConcurrentHashMap<>();

    public record Runes(
        int primaryTree,
        int keystone,
        List<Integer> primaryRunes,
        int secondaryTree,
        List<Integer> secondaryRunes,
        List<Integer> statShards
    ) {

        public RuneSignature signature() {
            return new RuneSignature(primaryTree, keystone, primaryRunes, secondaryTree, secondaryRunes, statShards);
        }
    }

    public record RoleOverride(List<Integer> items, Runes runes, List<Integer> summonerSpells, List<String> skillOrder) {}

    public record CuratedBuild(
        String id,
        String name,
        String status,
        String primaryRole,
        List<String> optionalRoles,
        List<Integer> items,
        Runes runes,
        List<Integer> summonerSpells,
        List<String> skillOrder,
        List<String> evolutionOrder,
        Map<String, RoleOverride> roleOverrides
    ) {

        public List<String> roles() {
            List<String> roles = new ArrayList<>();
            if (primaryRole != null)
                roles.add(primaryRole);
            if (optionalRoles != null)
                roles.addAll(optionalRoles);
            return roles;
        }

        public CuratedBuild forRole(LaneType role) {
            RoleOverride override = roleOverrides == null ? null : roleOverrides.get(role.name());
            if (override == null)
                return this;

            return new CuratedBuild(id, name, status, primaryRole, optionalRoles,
                override.items() == null ? items : override.items(),
                override.runes() == null ? runes : override.runes(),
                override.summonerSpells() == null ? summonerSpells : override.summonerSpells(),
                override.skillOrder() == null ? skillOrder : override.skillOrder(),
                evolutionOrder, roleOverrides);
        }

        boolean valid() {
            return id != null && name != null && !EXCLUDED.contains(status) && !roles().isEmpty()
                && items != null && items.size() == BUILD_SIZE && runes != null
                && summonerSpells != null && summonerSpells.size() == SPELL_COUNT
                && skillOrder != null && skillOrder.size() == SKILL_COUNT;
        }
    }

    private record Entry(List<CuratedBuild> builds, long expiresAt) {}

    private BraveryCurated() {}

    public static List<CuratedBuild> forRole(String patch, int champion, LaneType role) {
        List<CuratedBuild> result = new ArrayList<>();
        for (CuratedBuild build : forChampion(patch, champion)) {
            if (build.roles().contains(role.name()))
                result.add(build.forRole(role));
        }
        return result;
    }

    public static List<LaneType> roles(String patch, int champion) {
        List<LaneType> result = new ArrayList<>();
        for (CuratedBuild build : forChampion(patch, champion)) {
            for (String name : build.roles()) {
                LaneType role = role(name);
                if (role != null && !result.contains(role))
                    result.add(role);
            }
        }
        result.sort(Comparator.comparing(LaneType::name));
        return result;
    }

    public static List<CuratedBuild> forChampion(String patch, int champion) {
        String key = patch + "|" + champion;
        long now = System.currentTimeMillis();

        Entry cached = CACHE.get(key);
        if (cached != null && cached.expiresAt() > now)
            return cached.builds();

        List<CuratedBuild> builds = load(patch, champion);
        CACHE.put(key, new Entry(builds, now + TTL));
        return builds;
    }

    // ============================================================================

    private static List<CuratedBuild> load(String patch, int champion) {
        R2 storage = R2.getInstance();
        if (!storage.canUpload() || storage.bucket() == null)
            return List.of();

        String prefix = PREFIX + patch + "/" + champion + "/";
        List<CuratedBuild> builds = new ArrayList<>();
        try {
            for (String key : storage.list(storage.bucket(), prefix)) {
                if (!key.endsWith(EXTENSION))
                    continue;

                CuratedBuild build = parse(storage, key);
                if (build != null)
                    builds.add(build);
            }
        } catch (RuntimeException failure) {
            LOG.warn("[Bravery] curated list prefix=" + prefix + " reason=" + failure.getMessage());
            return List.of();
        }

        builds.sort(Comparator.comparing(CuratedBuild::id));
        return List.copyOf(builds);
    }

    private static CuratedBuild parse(R2 storage, String key) {
        try {
            CuratedBuild build = MAPPER.readValue(storage.read(storage.bucket(), key), CuratedBuild.class);
            if (build.valid())
                return build;

            LOG.warn("[Bravery] curated skip key=" + key + " reason=invalid or excluded");
            return null;
        } catch (IOException | RuntimeException failure) {
            LOG.warn("[Bravery] curated read key=" + key + " reason=" + failure.getMessage());
            return null;
        }
    }

    private static LaneType role(String name) {
        try {
            return LaneType.valueOf(name);
        } catch (IllegalArgumentException failure) {
            return null;
        }
    }
}
