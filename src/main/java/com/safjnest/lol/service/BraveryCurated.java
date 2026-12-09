package com.safjnest.lol.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.mongodb.MongoException;
import com.safjnest.database.nosql.MongoDB;
import com.safjnest.lol.model.TrollBuild;

import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;

public final class BraveryCurated {

    private static final Logger LOG = LoggerFactory.getLogger(BraveryCurated.class);
    private static final long TTL = Duration.ofMinutes(10).toMillis();
    private static final Map<Integer, Entry> CACHE = new ConcurrentHashMap<>();

    private record Entry(List<TrollBuild> builds, long expiresAt) {}

    private BraveryCurated() {}

    public static List<TrollBuild> forRole(int champion, LaneType role) {
        List<TrollBuild> result = new ArrayList<>();
        for (TrollBuild build : forChampion(champion)) {
            if (build.roles().contains(role.name()))
                result.add(build.forRole(role));
        }
        return result;
    }

    public static List<LaneType> roles(int champion) {
        List<LaneType> result = new ArrayList<>();
        for (TrollBuild build : forChampion(champion)) {
            for (String name : build.roles()) {
                LaneType role = role(name);
                if (role != null && !result.contains(role))
                    result.add(role);
            }
        }
        result.sort(Comparator.comparing(LaneType::name));
        return result;
    }

    public static List<TrollBuild> forChampion(int champion) {
        long now = System.currentTimeMillis();

        Entry cached = CACHE.get(champion);
        if (cached != null && cached.expiresAt() > now)
            return cached.builds();

        List<TrollBuild> builds = load(champion);
        CACHE.put(champion, new Entry(builds, now + TTL));
        return builds;
    }

    public static void invalidate(int champion) {
        CACHE.remove(champion);
    }

    // ============================================================================

    private static List<TrollBuild> load(int champion) {
        List<TrollBuild> builds = new ArrayList<>();
        try {
            for (TrollBuild build : MongoDB.findTrollBuilds(champion)) {
                if (build.playable())
                    builds.add(build);
                else
                    LOG.warn("[Bravery] troll skip id=" + build.id() + " reason=invalid or excluded");
            }
        } catch (MongoException failure) {
            LOG.warn("[Bravery] troll lookup champion=" + champion + " reason=" + failure.getMessage());
            return List.of();
        }

        return List.copyOf(builds);
    }

    private static LaneType role(String name) {
        try {
            return LaneType.valueOf(name);
        } catch (IllegalArgumentException failure) {
            return null;
        }
    }
}
