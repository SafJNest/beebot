package com.safjnest.lol.service;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.json.simple.JSONArray;
import org.json.simple.parser.JSONParser;
import org.json.simple.parser.ParseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.type.TypeReference;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.safjnest.database.redis.RedisClient;
import com.safjnest.database.redis.RedisKey;
import com.safjnest.observability.metrics.CacheMetrics.Lookup;
import com.safjnest.lol.LeagueHandler;
import com.safjnest.lol.model.rune.PageRunes;
import com.safjnest.lol.model.rune.Rune;
import com.safjnest.lol.utils.ChampionUtils;
import com.safjnest.lol.utils.PatchUtils;
import com.safjnest.utils.HttpUtils;
import com.safjnest.utils.JsonCodec;

import no.stelar7.api.r4j.pojo.lol.staticdata.champion.StaticChampion;
import no.stelar7.api.r4j.pojo.lol.staticdata.item.Item;
import no.stelar7.api.r4j.pojo.lol.staticdata.summonerspell.StaticSummonerSpell;

public final class StaticDataService {

    private static final Logger LOG = LoggerFactory.getLogger(StaticDataService.class);
    private static final String VERSIONS_KEY = "versions";
    private static final String VERSIONS_URL = "https://ddragon.leagueoflegends.com/api/versions.json";
    private static final String RUNES_URL = "https://ddragon.leagueoflegends.com/cdn/%s/data/en_US/runesReforged.json";
    private static final int CACHED_RELEASES = 8;
    private static final TypeReference<List<String>> VERSIONS_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<Integer, Item>> ITEMS_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<Integer, StaticChampion>> CHAMPIONS_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<Integer, StaticSummonerSpell>> SUMMONER_SPELLS_TYPE = new TypeReference<>() {};
    private static final Cache<String, Map<Integer, Item>> ITEMS = Caffeine.newBuilder().maximumSize(CACHED_RELEASES).build();
    private static final Cache<String, Map<Integer, StaticChampion>> CHAMPIONS = Caffeine.newBuilder().maximumSize(CACHED_RELEASES).build();
    private static final Cache<String, Map<Integer, StaticSummonerSpell>> SPELLS = Caffeine.newBuilder().maximumSize(CACHED_RELEASES).build();
    private static final Cache<String, JSONArray> RUNES = Caffeine.newBuilder().maximumSize(CACHED_RELEASES).build();

    private StaticDataService() {
    }

    public static void warmUp() {
        try {
            warmUpAndPublish(getVersions());
        } catch (RuntimeException failure) {
            LOG.warn("Could not preload League static data", failure);
        }
    }

    public static void refresh() {
        try {
            synchronized (StaticDataService.class) {
                warmUpAndPublish(fetchVersions());
            }
        } catch (RuntimeException failure) {
            LOG.warn("Could not refresh League static data", failure);
        }
    }

    public static List<String> getVersions() {
        List<String> versions = RedisClient.get(RedisKey.DDRAGON_VERSIONS, VERSIONS_TYPE, VERSIONS_KEY);
        if (versions != null && !versions.isEmpty())
            return versions;

        synchronized (StaticDataService.class) {
            versions = RedisClient.get(RedisKey.DDRAGON_VERSIONS, VERSIONS_TYPE, VERSIONS_KEY);
            if (versions != null && !versions.isEmpty())
                return versions;

            versions = fetchVersions();
            RedisClient.setCached(RedisKey.DDRAGON_VERSIONS, JsonCodec.toJson(versions), VERSIONS_KEY);
            return versions;
        }
    }

    public static String currentVersion() {
        return getVersions().getFirst();
    }

    public static String resolveVersion(String patch) {
        if (patch == null)
            return currentVersion();
        if (!patch.matches("[0-9]+\\.[0-9]+(?:\\.[0-9]+)*"))
            throw new IllegalArgumentException("Valid Data Dragon patch required");
        if (!patch.equals(PatchUtils.patchMajor(patch)))
            return patch;

        for (String version : getVersions())
            if (patch.equals(PatchUtils.patchMajor(version)))
                return version;
        throw new IllegalArgumentException("Unknown Data Dragon patch " + patch);
    }

    public static Map<Integer, Item> getItems() {
        return getItems(null);
    }

    public static Item getItem(int id) {
        return getItems().get(id);
    }

    public static Map<Integer, Item> getItems(String patch) {
        return ITEMS.get(resolveVersion(patch), version -> get(RedisKey.DDRAGON_ITEMS, version, ITEMS_TYPE,
            () -> LeagueHandler.getRiotApi().getDDragonAPI().getItems(version, "en_US")));
    }

    public static Map<Integer, StaticChampion> getChampions() {
        return getChampions(currentVersion());
    }

    public static Map<Integer, StaticChampion> getChampions(String version) {
        return CHAMPIONS.get(version, release -> get(RedisKey.DDRAGON_CHAMPIONS, release, CHAMPIONS_TYPE,
            () -> LeagueHandler.getRiotApi().getDDragonAPI().getChampions(release, "en_US")));
    }

    public static StaticChampion getChampion(int id) {
        return getChampions().get(id);
    }

    static String getRuneName(int id) {
        String key = Integer.toString(id);
        for (PageRunes page : LeagueHandler.getRunesHandler().values()) {
            Rune rune = page.getRune(key);
            if (rune != null)
                return rune.getName();
        }
        return null;
    }

    public static Map<Integer, StaticSummonerSpell> getSummonerSpells() {
        return getSummonerSpells(currentVersion());
    }

    public static Map<Integer, StaticSummonerSpell> getSummonerSpells(String version) {
        return SPELLS.get(version, release -> get(RedisKey.DDRAGON_SUMMONER_SPELLS, release, SUMMONER_SPELLS_TYPE,
            () -> LeagueHandler.getRiotApi().getDDragonAPI().getSummonerSpells(release, "en_US")));
    }

    public static StaticSummonerSpell getSummonerSpell(int id) {
        return getSummonerSpells().get(id);
    }

    public static JSONArray getRunePages(String version) {
        return RUNES.get(version, release -> {
            String stored = RedisClient.getForValidation(RedisKey.DDRAGON_RUNES, release);
            if (stored != null) {
                JSONArray cached = parseRunePages(stored);
                RedisClient.recordLookup(RedisKey.DDRAGON_RUNES, cached == null ? Lookup.INVALID : Lookup.HIT);
                if (cached != null)
                    return cached;
            }

            String json = readUrl(RUNES_URL.formatted(release));
            JSONArray pages = parseRunePages(json);
            if (pages == null)
                throw new IllegalStateException("Invalid rune catalog for version " + release);
            RedisClient.setCached(RedisKey.DDRAGON_RUNES, json, release);
            return pages;
        });
    }

    // ============================================================================

    private static void warmUpAndPublish(List<String> versions) {
        String version = versions.getFirst();
        BraveryCatalog.forVersion(version);
        ChampionUtils.getChampions(version);
        LeagueHandler.getRunesHandler(version);
        LeagueHandler.getAugments();

        RedisClient.expire(RedisKey.DDRAGON_ITEMS, version);
        RedisClient.expire(RedisKey.DDRAGON_CHAMPIONS, version);
        RedisClient.expire(RedisKey.DDRAGON_SUMMONER_SPELLS, version);
        RedisClient.expire(RedisKey.DDRAGON_RUNES, version);
        if (!RedisClient.setCached(RedisKey.DDRAGON_VERSIONS, JsonCodec.toJson(versions), VERSIONS_KEY))
            LOG.warn("Could not publish League versions to Redis");
    }

    private static JSONArray parseRunePages(String json) {
        if (json == null)
            return null;

        try {
            if (new JSONParser().parse(json) instanceof JSONArray pages && !pages.isEmpty())
                return pages;
        } catch (ParseException ignored) {
        }
        return null;
    }

    private static List<String> fetchVersions() {
        List<String> versions = JsonCodec.fromJson(readUrl(VERSIONS_URL), VERSIONS_TYPE);
        if (versions == null || versions.isEmpty() || versions.getFirst() == null
                || !versions.getFirst().matches("[0-9]+\\.[0-9]+\\.[0-9]+"))
            throw new IllegalStateException("Data Dragon returned an invalid version list");
        return versions;
    }

    private static String readUrl(String url) {
        try {
            return HttpUtils.readUrl(url);
        } catch (IOException failure) {
            throw new IllegalStateException("Could not read " + url, failure);
        }
    }

    private static <T> Map<Integer, T> get(RedisKey key, String version, TypeReference<Map<Integer, T>> type,
            Supplier<Map<Integer, T>> loader) {
        Map<Integer, T> cached = RedisClient.get(key, type, version);
        if (cached != null && !cached.isEmpty())
            return Map.copyOf(cached);

        Map<Integer, T> data = loader.get();
        if (data == null || data.isEmpty())
            throw new IllegalStateException("Missing Data Dragon catalog for " + key + " and version " + version);

        RedisClient.setCached(key, JsonCodec.toJson(data), version);
        return Map.copyOf(data);
    }
}
