package com.safjnest.lol.service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.json.simple.parser.ParseException;

import com.safjnest.database.redis.RedisKey;
import com.safjnest.lol.utils.ItemUtils;
import com.safjnest.utils.HttpUtils;
import com.safjnest.utils.ParseUtils;

import no.stelar7.api.r4j.pojo.lol.staticdata.champion.Info;
import no.stelar7.api.r4j.pojo.lol.staticdata.champion.StaticChampion;
import no.stelar7.api.r4j.pojo.lol.staticdata.item.Item;
import no.stelar7.api.r4j.pojo.lol.staticdata.summonerspell.StaticSummonerSpell;

public record BraveryCatalog(
    String patch,
    List<Integer> champions,
    Map<Integer, String> championNames,
    List<Integer> legendaries,
    List<Integer> boots,
    List<Integer> upgradedBoots,
    List<Integer> supportItems,
    List<Integer> jungleItems,
    Set<Integer> bootSet,
    Set<Integer> upgradedBootSet,
    Set<Integer> supportSet,
    Set<Integer> jungleSet,
    List<Integer> spells,
    Map<Integer, RuneStyle> runeStyles,
    List<Integer> styles,
    List<String> themeNames,
    Map<String, List<Integer>> themes,
    Map<String, List<Integer>> themeBoots,
    Map<Integer, List<Integer>> antiSynergy
) {

    private static final String SUMMONERS_RIFT = "11";
    private static final String CLASSIC = "CLASSIC";
    private static final String SPELL_BLOCK = "SpellBlock";
    private static final String ARMOR = "Armor";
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

    public List<Integer> antiSynergy(int champion) {
        return antiSynergy.getOrDefault(champion, legendaries);
    }

    // ============================================================================

    private static BraveryCatalog load(String patch) {
        Map<Integer, Item> items = StaticDataService.getItems(patch);
        Map<Integer, StaticChampion> staticChampions = StaticDataService.getChampions();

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
        legendaries = sorted(legendaries);
        boots = sorted(boots);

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

        Map<Integer, String> championNames = new HashMap<>();
        for (Map.Entry<Integer, StaticChampion> entry : staticChampions.entrySet())
            championNames.put(entry.getKey(), entry.getValue().getName());

        Map<String, List<Integer>> themes = new HashMap<>();
        Map<String, List<Integer>> themeBoots = new HashMap<>();
        for (Map.Entry<String, Set<String>> theme : BraveryRules.TAG_THEMES.entrySet()) {
            themes.put(theme.getKey(), filter(legendaries, items, item -> hasAny(item, theme.getValue())));
            themeBoots.put(theme.getKey(), filter(boots, items, item -> hasAny(item, theme.getValue())));
        }
        themes.put(BraveryRules.FORTRESS, filter(legendaries, items, BraveryCatalog::isDefensive));
        themes.put(BraveryRules.GLASS_CANNON, filter(legendaries, items,
            item -> (hasAny(item, BraveryRules.PHYSICAL_TAGS) || hasAny(item, BraveryRules.MAGIC_TAGS))
                && !hasAny(item, BraveryRules.DEFENSE_TAGS)));
        themes.put(BraveryRules.BUDGET, cheapest(legendaries, items));
        themes.values().removeIf(pool -> pool.size() < BraveryRules.MIN_THEME_SIZE);

        List<Integer> physical = filter(legendaries, items, BraveryCatalog::isPhysical);
        List<Integer> magical = filter(legendaries, items, BraveryCatalog::isMagical);
        List<Integer> defensive = filter(legendaries, items, BraveryCatalog::isDefensive);
        List<Integer> magicResist = filter(legendaries, items, item -> hasAny(item, Set.of(SPELL_BLOCK)) && !hasAny(item, Set.of(ARMOR)));

        Map<Integer, List<Integer>> antiSynergy = new HashMap<>();
        for (Map.Entry<Integer, StaticChampion> entry : staticChampions.entrySet()) {
            Info info = entry.getValue().getInfo();
            boolean magic = info != null && info.getMagic() > info.getAttack();
            boolean tanky = info != null && info.getDefense() >= BraveryRules.TANKY_DEFENSE;

            Set<Integer> pool = new HashSet<>(magic ? physical : magical);
            pool.addAll(tanky ? magicResist : defensive);
            antiSynergy.put(entry.getKey(), sorted(pool));
        }

        Map<Integer, RuneStyle> runeStyles = loadRunes(patch);

        return new BraveryCatalog(
            patch,
            sorted(staticChampions.keySet()),
            Map.copyOf(championNames),
            legendaries,
            boots,
            sorted(upgradedBoots),
            sorted(supportItems),
            sorted(jungleItems),
            union(boots, upgradedBoots),
            Set.copyOf(upgradedBoots),
            Set.copyOf(supportItems),
            Set.copyOf(jungleItems),
            sorted(spells),
            Map.copyOf(runeStyles),
            sorted(runeStyles.keySet()),
            themes.keySet().stream().sorted().toList(),
            Map.copyOf(themes),
            Map.copyOf(themeBoots),
            Map.copyOf(antiSynergy)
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

    private static boolean isPhysical(Item item) {
        return hasAny(item, BraveryRules.PHYSICAL_TAGS) && !hasAny(item, BraveryRules.MAGIC_TAGS);
    }

    private static boolean isMagical(Item item) {
        return hasAny(item, BraveryRules.MAGIC_TAGS) && !hasAny(item, BraveryRules.PHYSICAL_TAGS);
    }

    private static boolean isDefensive(Item item) {
        return hasAny(item, BraveryRules.DEFENSE_TAGS) && !hasAny(item, BraveryRules.PHYSICAL_TAGS)
            && !hasAny(item, BraveryRules.MAGIC_TAGS);
    }

    private static boolean hasAny(Item item, Set<String> tags) {
        if (item.getTags() == null)
            return false;

        for (String tag : item.getTags()) {
            if (tags.contains(tag))
                return true;
        }
        return false;
    }

    private static List<Integer> filter(List<Integer> ids, Map<Integer, Item> items, Predicate<Item> predicate) {
        List<Integer> result = new ArrayList<>();
        for (Integer id : ids) {
            Item item = items.get(id);
            if (item != null && predicate.test(item))
                result.add(id);
        }
        return List.copyOf(result);
    }

    private static List<Integer> cheapest(List<Integer> legendaries, Map<Integer, Item> items) {
        List<Integer> ordered = new ArrayList<>(legendaries);
        ordered.sort(Comparator.comparingInt((Integer id) -> items.get(id).getGold().getTotal()).thenComparingInt(id -> id));
        return sorted(ordered.subList(0, Math.min(BraveryRules.BUDGET_SIZE, ordered.size())));
    }

    private static Set<Integer> union(List<Integer> first, List<Integer> second) {
        Set<Integer> result = new HashSet<>(first);
        result.addAll(second);
        return Set.copyOf(result);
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
            Map<Integer, RuneStyle> styles = new HashMap<>();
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
