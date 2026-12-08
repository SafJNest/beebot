package com.safjnest.lol.service;

import java.util.List;
import java.util.Map;
import java.util.Set;

public final class BraveryRules {

    public static final int SMITE = 11;
    public static final int CASSIOPEIA = 69;

    public static final List<List<Integer>> SHARDS = List.of(
        List.of(5005, 5007, 5008),
        List.of(5001, 5008, 5010),
        List.of(5001, 5011, 5013)
    );

    public static final List<Integer> JUNGLE_PETS = List.of(1101, 1102, 1103);

    public static final Set<Integer> NO_BOOTS_CHAMPIONS = Set.of(CASSIOPEIA);

    public static final String FORTRESS = "Fortress";
    public static final String GLASS_CANNON = "Glass Cannon";
    public static final String BUDGET = "Budget";
    public static final int BUDGET_SIZE = 8;
    public static final int MIN_THEME_SIZE = 5;
    public static final int TANKY_DEFENSE = 6;

    public static final Set<String> PHYSICAL_TAGS = Set.of("Damage", "CriticalStrike", "AttackSpeed", "ArmorPenetration", "OnHit");
    public static final Set<String> MAGIC_TAGS = Set.of("SpellDamage", "MagicPenetration");
    public static final Set<String> DEFENSE_TAGS = Set.of("Health", "Armor", "SpellBlock");

    public static final Map<String, Set<String>> TAG_THEMES = Map.of(
        "Full Vampire", Set.of("LifeSteal", "SpellVamp"),
        "All On-Hit", Set.of("OnHit"),
        "Active Only", Set.of("Active"),
        "Tenacity God", Set.of("Tenacity"),
        "Full MR", Set.of("SpellBlock"),
        "Full Armor", Set.of("Armor"),
        "Mana Hungry", Set.of("Mana"),
        "Slow Everything", Set.of("Slow")
    );

    public static final Set<Integer> EXCLUDED = Set.of();

    private static final Map<String, Set<Integer>> EXCLUSIVE_GROUPS = Map.of(
        "HYDRA", Set.of(3074, 3748, 6698),
        "LIFELINE", Set.of(3053, 3156, 6673),
        "MANA_CHARGE", Set.of(3003, 3004, 3119),
        "LAST_WHISPER", Set.of(3033, 3036, 6694),
        "BLIGHT", Set.of(3135, 3137),
        "QUICKSILVER", Set.of(3139, 6035)
    );

    private BraveryRules() {
    }

    public static boolean canAdd(List<Integer> build, int item, BraveryCatalog catalog) {
        if (build.contains(item))
            return false;
        if (conflicts(build, item, catalog.bootSet()) || conflicts(build, item, catalog.supportSet())
                || conflicts(build, item, catalog.jungleSet()))
            return false;

        for (Set<Integer> group : EXCLUSIVE_GROUPS.values()) {
            if (conflicts(build, item, group))
                return false;
        }
        return true;
    }

    // ============================================================================

    private static boolean conflicts(List<Integer> build, int item, Set<Integer> group) {
        if (!group.contains(item))
            return false;

        for (Integer owned : build) {
            if (group.contains(owned))
                return true;
        }
        return false;
    }
}
