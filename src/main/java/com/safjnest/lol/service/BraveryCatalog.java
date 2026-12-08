package com.safjnest.lol.service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.json.simple.parser.ParseException;

import com.safjnest.database.redis.RedisKey;
import com.safjnest.lol.utils.ItemUtils;
import com.safjnest.utils.HttpUtils;
import com.safjnest.utils.ParseUtils;

import no.stelar7.api.r4j.pojo.lol.staticdata.item.Item;
import no.stelar7.api.r4j.pojo.lol.staticdata.summonerspell.StaticSummonerSpell;

public record BraveryCatalog(
    String patch,
    List<Integer> champions,
    List<Integer> legendaries,
    List<Integer> boots,
    List<Integer> upgradedBoots,
    List<Integer> supportItems,
    List<Integer> jungleItems,
    List<Integer> spells,
    Map<Integer, RuneStyle> runeStyles,
    List<Integer> styles
) {

    private static final String SUMMONERS_RIFT = "11";
    private static final String CLASSIC = "CLASSIC";
    private static final String RUNES_URL = "https://ddragon.leagueoflegends.com/cdn/%s.1/data/en_US/runesReforged.json";
    private static final Map<String, BraveryCatalog> CATALOGS = new ConcurrentHashMap<>();

    public record RuneStyle(int id, List<List<Integer>> rows) {

        public RuneStyle {
            rows = List.copyOf(rows);
        }
    }

    public static BraveryCatalog forPatch(String patch) {
        return CATALOGS.computeIfAbsent(patch, BraveryCatalog::load);
    }

    public Set<Integer> bootSet() {
        Set<Integer> result = new HashSet<>(boots);
        result.addAll(upgradedBoots);
        return Set.copyOf(result);
    }

    public Set<Integer> supportSet() {
        return Set.copyOf(supportItems);
    }

    public Set<Integer> jungleSet() {
        return Set.copyOf(jungleItems);
    }

    // ============================================================================

    private static BraveryCatalog load(String patch) {
        Map<Integer, Item> items = StaticDataService.getItems(patch);

        List<Integer> champions = sorted(StaticDataService.getChampions().keySet());
        List<Integer> legendaries = new ArrayList<>();
        List<Integer> boots = new ArrayList<>();
        List<Integer> upgradedBoots = new ArrayList<>();
        List<Integer> supportItems = new ArrayList<>();

        for (Map.Entry<Integer, Item> entry : items.entrySet()) {
            int id = entry.getKey();
            Item item = entry.getValue();
            if (!isLegal(id, item))
                continue;

            if (ItemUtils.isSupportItem(item)) {
                if (item.getInto() == null || item.getInto().isEmpty())
                    supportItems.add(id);
            } else if (ItemUtils.isBoots(item, items)) {
                if (isUpgradedBoots(item, items))
                    upgradedBoots.add(id);
                else if (!ItemUtils.isUnupgradedBoots(id) && isPurchasable(item))
                    boots.add(id);
            } else if (ItemUtils.isCoreItem(item, items)) {
                legendaries.add(id);
            }
        }

        List<Integer> jungleItems = new ArrayList<>();
        for (Integer id : BraveryRules.JUNGLE_PETS) {
            if (items.containsKey(id))
                jungleItems.add(id);
        }

        List<Integer> spells = new ArrayList<>();
        for (StaticSummonerSpell spell : StaticDataService.getSummonerSpells().values()) {
            if (spell.getModes() != null && spell.getModes().contains(CLASSIC))
                spells.add(spell.getId());
        }

        Map<Integer, RuneStyle> runeStyles = loadRunes(patch);

        return new BraveryCatalog(
            patch,
            champions,
            sorted(legendaries),
            sorted(boots),
            sorted(upgradedBoots),
            sorted(supportItems),
            sorted(jungleItems),
            sorted(spells),
            Map.copyOf(runeStyles),
            sorted(runeStyles.keySet())
        );
    }

    private static boolean isLegal(int id, Item item) {
        if (item == null || BraveryRules.EXCLUDED.contains(id))
            return false;

        Map<String, Boolean> maps = item.getMaps();
        boolean onRift = maps != null && Boolean.TRUE.equals(maps.get(SUMMONERS_RIFT));
        boolean championBound = item.getRequiredChampion() != null && !item.getRequiredChampion().isBlank();
        return onRift && !championBound && !item.isHideFromAll();
    }

    private static boolean isUpgradedBoots(Item item, Map<Integer, Item> items) {
        if (item.getFrom() == null)
            return false;

        for (String component : item.getFrom()) {
            Item from = items.get(ParseUtils.parseInt(component));
            if (from != null && ItemUtils.isBoots(from, items) && !ItemUtils.isUnupgradedBoots(from.getId()))
                return true;
        }
        return false;
    }

    private static boolean isPurchasable(Item item) {
        return item.getGold() != null && item.getGold().getPurchasable() && item.getGold().getTotal() > 0;
    }

    private static Map<Integer, RuneStyle> loadRunes(String patch) {
        String json = StaticDataService.getText(RedisKey.DDRAGON_RUNES, patch, () -> {
            try {
                return HttpUtils.readUrl(RUNES_URL.formatted(patch));
            } catch (IOException exception) {
                throw new IllegalStateException(exception);
            }
        });
        if (json == null)
            throw new IllegalStateException("Missing rune catalog for patch " + patch);

        try {
            Map<Integer, RuneStyle> styles = new ConcurrentHashMap<>();
            JSONArray pages = (JSONArray) new JSONParser().parse(json);
            for (Object pageValue : pages) {
                JSONObject page = (JSONObject) pageValue;
                int styleId = ((Number) page.get("id")).intValue();
                JSONArray slots = (JSONArray) page.get("slots");

                List<List<Integer>> rows = new ArrayList<>();
                for (Object slotValue : slots) {
                    JSONArray runes = (JSONArray) ((JSONObject) slotValue).get("runes");
                    List<Integer> row = new ArrayList<>();
                    for (Object runeValue : runes)
                        row.add(((Number) ((JSONObject) runeValue).get("id")).intValue());
                    rows.add(sorted(row));
                }
                styles.put(styleId, new RuneStyle(styleId, rows));
            }
            return styles;
        } catch (ParseException exception) {
            throw new IllegalStateException("Invalid rune catalog for patch " + patch, exception);
        }
    }

    private static List<Integer> sorted(Iterable<Integer> values) {
        List<Integer> result = new ArrayList<>();
        for (Integer value : values)
            result.add(value);
        Collections.sort(result);
        return List.copyOf(result);
    }
}
