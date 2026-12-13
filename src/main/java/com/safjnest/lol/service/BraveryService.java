package com.safjnest.lol.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.mongodb.MongoException;
import com.safjnest.database.nosql.MongoDB;
import com.safjnest.exception.Exception;
import com.safjnest.lol.champion.RuneSignature;
import com.safjnest.lol.model.BraveryBuild;
import com.safjnest.lol.model.BraveryBuild.Source;
import com.safjnest.lol.model.Build;
import com.safjnest.lol.model.ChampionIndexable;
import com.safjnest.lol.model.ChaosLevel;
import com.safjnest.lol.model.TrollBuild;
import com.safjnest.lol.utils.PatchUtils;

import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;

public final class BraveryService {

    public static final int ENGINE_VERSION = 6;
    public static final long MAX_SEED = (1L << 53) - 1;

    private static final Logger LOG = LoggerFactory.getLogger(BraveryService.class);
    private static final List<LaneType> ROLES = List.of(LaneType.TOP, LaneType.JUNGLE, LaneType.MID, LaneType.BOT, LaneType.UTILITY);
    private static final List<Integer> BASIC_SKILLS = List.of(1, 2, 3);
    private static final List<String> SKILL_KEYS = List.of("Q", "W", "E", "R");
    private static final List<Integer> SECONDARY_ROWS = List.of(1, 2, 3);
    private static final long GENERATED_SEED_BOUND = 1L << 31;
    private static final int BUILD_SIZE = 6;
    private static final int WORST_POOL_SIZE = 10;
    private static final int ANTI_SYNERGY_SLOTS = 3;
    private static final String THEME = "THEME";
    private static final String TRANSPLANT = "TRANSPLANT";
    private static final String CURATED = "CURATED";
    private static final int MAX_SKILL_POINTS = 5;

    public record Options(Integer championId, LaneType role, ChaosLevel chaos, Long seed, String patch) {}

    private record Pick(int champion, LaneType role) {}

    private record Draft(
        List<Integer> items,
        List<Integer> roleItems,
        Set<Integer> recommendedBoots,
        RuneSignature runes,
        List<Integer> spells,
        List<Integer> skills,
        List<Integer> evolutions,
        BraveryBuild.Troll troll
    ) {

        Draft withTroll(BraveryBuild.Troll value) {
            return new Draft(items, roleItems, recommendedBoots, runes, spells, skills, evolutions, value);
        }
    }

    private record Score(int id, int matches, int wins) {

        double winrate() {
            return matches == 0 ? 0 : (double) wins / matches;
        }
    }

    private final ChampionService championService;

    public BraveryService() {
        this.championService = new ChampionService();
    }

    public BraveryBuild generate(Options options) {
        String patch = options.patch() == null ? PatchUtils.getPatch() : options.patch();
        long seed = options.seed() == null ? ThreadLocalRandom.current().nextLong(GENERATED_SEED_BOUND) : options.seed();
        ChaosLevel chaos = options.chaos();

        Random random = new Random(seed);
        BraveryCatalog catalog = catalog(patch);
        Pick pick = chaos.usesSnapshot() ? pickPlayed(options, patch, random) : pickAny(options, catalog, random);
        if (chaos == ChaosLevel.TROLL && options.role() == null)
            pick = curatedRole(pick, random);

        String key = BraveryBuild.key(patch, ENGINE_VERSION, chaos, pick.champion(), pick.role(), seed);
        BraveryBuild stored = findStored(key);
        if (stored != null)
            return stored;

        Draft draft = switch (chaos) {
            case STANDARD -> standard(draw(variants(pick, patch), random));
            case SPICY -> shuffle(standard(draw(lowestWinrate(variants(pick, patch)), random)), pick, catalog, false, random);
            case EXTREME -> shuffle(worst(variants(pick, patch), pick, catalog, random), pick, catalog, true, random);
            case UNHINGED -> unhinged(pick, catalog, random);
            case TROLL -> troll(pick, patch, catalog, random);
        };
        boolean curated = draft.troll() != null && CURATED.equals(draft.troll().strategy());
        boolean statistical = chaos.usesSnapshot() || draft.troll() != null && TRANSPLANT.equals(draft.troll().strategy());
        Source source = curated ? Source.CURATED : statistical ? Source.STATISTICAL : Source.RANDOM;
        BraveryBuild build = assemble(seed, patch, chaos, pick, enforceRole(draft, pick, catalog, random), catalog, source);

        return saveStored(build);
    }

    public BraveryBuild generateFromRedis(Integer champion, LaneType role, ChaosLevel chaos, long seed, String patch) {
        if (seed < 0 || seed > MAX_SEED || patch == null || !patch.matches("[0-9]+\\.[0-9]+"))
            throw new IllegalArgumentException("Invalid Bravery options");
        return generate(new Options(champion, role, chaos == null ? ChaosLevel.STANDARD : chaos, seed, patch));
    }

    public Object findById(String id) {
        Object build = MongoDB.findBraveryBuildById(id);
        if (build == null)
            throw new Exception(Exception.Type.NOT_FOUND, "bravery_build_not_found", "Bravery build not found");
        return build;
    }

    // ============================================================================

    private Pick pickPlayed(Options options, String patch, Random random) {
        if (options.championId() != null && options.role() != null) {
            random.nextLong();
            return new Pick(options.championId(), options.role());
        }

        List<Pick> pool = new ArrayList<>();
        for (Pick entry : indexed(patch)) {
            if (options.championId() != null && entry.champion() != options.championId())
                continue;
            if (options.role() != null && entry.role() != options.role())
                continue;

            pool.add(entry);
        }

        if (pool.isEmpty())
            throw new Exception(Exception.Type.NOT_FOUND, "bravery_pool_empty",
                "No indexed champion/role matches the request for patch " + patch);
        return draw(pool, random);
    }

    private List<Pick> indexed(String patch) {
        List<ChampionIndexable> indexables = patch.equals(PatchUtils.getPatch())
            ? championService.getIndexables()
            : MongoDB.findChampionIndexables(patch);

        List<Pick> pool = new ArrayList<>();
        for (ChampionIndexable entry : indexables) {
            if (entry.games() > 0 && entry.role() != null && entry.indexable())
                pool.add(new Pick(entry.champion(), entry.role()));
        }
        pool.sort(Comparator.comparingInt(Pick::champion).thenComparing(pick -> pick.role().name()));
        return pool;
    }

    private static Pick pickAny(Options options, BraveryCatalog catalog, Random random) {
        int champion = draw(catalog.champions(), random);
        LaneType role = draw(ROLES, random);

        return new Pick(
            options.championId() == null ? champion : options.championId(),
            options.role() == null ? role : options.role()
        );
    }

    private static Pick curatedRole(Pick pick, Random random) {
        List<LaneType> roles = BraveryCurated.roles(pick.champion());
        if (roles.isEmpty())
            return pick;

        return new Pick(pick.champion(), draw(roles, random));
    }

    private List<Build> variants(Pick pick, String patch) {
        ChampionService.StoredBuilds stored = ChampionService.findBuilds(
            championService.resolveFilter(pick.champion(), patch, null, null, null, pick.role()));
        if (stored == null || stored.snapshot() == null || stored.snapshot().builds().isEmpty())
            throw unavailable(pick, patch);

        List<Build> variants = new ArrayList<>(stored.snapshot().builds());
        variants.sort(Comparator.comparing((Build build) -> build.coreBuilds().getFirst().id()));
        return variants;
    }

    private static Draft standard(Build variant) {
        List<Integer> items = new ArrayList<>();
        Set<Integer> boots = new LinkedHashSet<>();
        for (Build.Option option : safe(variant.bootOptions()))
            boots.add(option.itemId());

        for (Integer item : variant.coreBuilds().getFirst().items()) {
            if (!items.contains(item) && !boots.contains(item))
                items.add(item);
        }
        for (List<Build.Option> slot : safe(variant.itemSlots())) {
            for (Build.Option option : slot) {
                int item = option.itemId();
                if (item > 0 && !items.contains(item) && !boots.contains(item)) {
                    items.add(item);
                    break;
                }
            }
        }

        Integer selectedBoots = boots.isEmpty() ? null : boots.iterator().next();
        int legendarySlots = selectedBoots == null ? BUILD_SIZE : BUILD_SIZE - 1;
        for (Build.Option option : safe(variant.coreItems())) {
            if (items.size() >= legendarySlots)
                break;
            if (!items.contains(option.itemId()) && !boots.contains(option.itemId()))
                items.add(option.itemId());
        }
        if (items.size() > legendarySlots)
            items = new ArrayList<>(items.subList(0, legendarySlots));
        if (selectedBoots != null)
            items.add(Math.min(1, items.size()), selectedBoots);

        List<Integer> roleItems = new ArrayList<>();
        for (Build.Option option : safe(variant.roleBoundItemOptions()))
            roleItems.add(option.itemId());
        for (Build.Option option : safe(variant.supportItemOptions()))
            roleItems.add(option.itemId());

        RuneSignature runes = variant.runeOptions().getFirst().configuration();
        Build.SummonerSpellOption spells = variant.summonerSpellOptions().getFirst();
        return new Draft(items, roleItems, boots, runes, List.of(spells.getSpell1(), spells.getSpell2()),
            skills(variant), evolutions(variant), null);
    }

    private static Draft worst(List<Build> variants, Pick pick, BraveryCatalog catalog, Random random) {
        Set<Integer> legal = new LinkedHashSet<>(catalog.legendaries());
        legal.addAll(catalog.supportItems());
        Set<Integer> bootSet = catalog.bootSet();

        Map<Integer, Score> items = new HashMap<>();
        Set<Integer> recommendedBoots = new LinkedHashSet<>();
        Build.RuneOption worstRunes = null;
        for (Build variant : variants) {
            for (Build.Option option : safe(variant.coreItems()))
                merge(items, option);
            for (List<Build.Option> slot : safe(variant.itemSlots())) {
                for (Build.Option option : slot)
                    merge(items, option);
            }
            for (Build.Option option : safe(variant.supportItemOptions()))
                merge(items, option);
            if (!safe(variant.bootOptions()).isEmpty())
                recommendedBoots.add(variant.bootOptions().getFirst().itemId());

            for (Build.RuneOption option : safe(variant.runeOptions())) {
                if (worstRunes == null || worse(option.winrate(), option.matches(), option.id(), worstRunes.winrate(), worstRunes.matches(), worstRunes.id()))
                    worstRunes = option;
            }
        }

        List<Score> ranked = new ArrayList<>();
        for (Score score : items.values()) {
            if (legal.contains(score.id()) && !bootSet.contains(score.id()))
                ranked.add(score);
        }
        ranked.sort(Comparator.comparingDouble(Score::winrate).thenComparingInt(Score::matches).thenComparingInt(Score::id));

        List<Integer> pool = new ArrayList<>();
        for (int index = 0; index < Math.min(WORST_POOL_SIZE, ranked.size()); index++)
            pool.add(ranked.get(index).id());

        List<Integer> antiSynergy = catalog.antiSynergy(pick.champion());
        int legendarySlots = BraveryRules.NO_BOOTS_CHAMPIONS.contains(pick.champion()) ? BUILD_SIZE : BUILD_SIZE - 1;
        List<Integer> build = fill(new ArrayList<>(), antiSynergy, ANTI_SYNERGY_SLOTS, catalog, random);
        build = fill(build, pool, legendarySlots, catalog, random);
        build = fill(build, antiSynergy, legendarySlots, catalog, random);
        build = fill(build, catalog.legendaries(), legendarySlots, catalog, random);

        Build first = variants.getFirst();
        RuneSignature runes = worstRunes == null ? first.runeOptions().getFirst().configuration() : worstRunes.configuration();
        return new Draft(build, List.of(), recommendedBoots, runes, randomSpells(catalog, random),
            skills(first), evolutions(first), null);
    }

    private static Draft shuffle(Draft source, Pick pick, BraveryCatalog catalog, boolean rerollKeystone, Random random) {
        RuneSignature original = source.runes();
        BraveryCatalog.RuneStyle primary = catalog.runeStyles().get(original.primaryTree());
        BraveryCatalog.RuneStyle secondary = catalog.runeStyles().get(original.secondaryTree());
        int keystone = rerollKeystone ? draw(primary.rows().getFirst(), random) : original.keystone();
        RuneSignature runes = new RuneSignature(original.primaryTree(), keystone, primaryRunes(primary, random),
            original.secondaryTree(), secondaryRunes(secondary, random), shards(random));

        Set<Integer> bootSet = catalog.bootSet();
        Integer boots = null;
        if (!BraveryRules.NO_BOOTS_CHAMPIONS.contains(pick.champion())) {
            List<Integer> pool = new ArrayList<>();
            for (Integer item : bootPool(pick, catalog)) {
                if (!source.recommendedBoots().contains(item))
                    pool.add(item);
            }
            boots = draw(pool.isEmpty() ? bootPool(pick, catalog) : pool, random);
        }

        List<Integer> legendaries = new ArrayList<>();
        for (Integer item : source.items()) {
            if (!bootSet.contains(item))
                legendaries.add(item);
        }
        List<Integer> items = withBoots(permute(legendaries, random), boots, random);

        return new Draft(items, source.roleItems(), source.recommendedBoots(), runes, source.spells(),
            permute(source.skills(), random), source.evolutions() == null ? null : permute(source.evolutions(), random), source.troll());
    }

    private static Draft unhinged(Pick pick, BraveryCatalog catalog, Random random) {
        Integer boots = BraveryRules.NO_BOOTS_CHAMPIONS.contains(pick.champion()) ? null : draw(bootPool(pick, catalog), random);
        List<Integer> legendaries = fill(new ArrayList<>(), catalog.legendaries(), boots == null ? BUILD_SIZE : BUILD_SIZE - 1, catalog, random);

        RuneSignature runes = randomRunes(catalog, random);
        List<Integer> spells = randomSpells(catalog, random);

        List<Integer> items = withBoots(legendaries, boots, random);
        return new Draft(items, List.of(), Set.of(), runes, spells, permute(BASIC_SKILLS, random), null, null);
    }

    private Draft troll(Pick pick, String patch, BraveryCatalog catalog, Random random) {
        List<TrollBuild> curated = BraveryCurated.forRole(pick.champion(), pick.role());
        if (!curated.isEmpty())
            return curated(draw(curated, random));

        List<String> strategies = new ArrayList<>();
        if (!catalog.themeNames().isEmpty())
            strategies.add(THEME);
        strategies.add(TRANSPLANT);

        return switch (draw(strategies, random)) {
            case THEME -> theme(pick, catalog, random);
            default -> transplant(pick, patch, catalog, random);
        };
    }

    private static Draft curated(TrollBuild build) {
        List<Integer> evolutions = build.evolutionOrder() == null ? null : slots(build.evolutionOrder());

        return new Draft(build.items(), build.roleItems(), Set.of(), build.runes(), build.summonerSpells(),
            slots(build.skillOrder()), evolutions, new BraveryBuild.Troll(CURATED, build.name()));
    }

    private static Draft theme(Pick pick, BraveryCatalog catalog, Random random) {
        String theme = draw(catalog.themeNames(), random);
        List<Integer> themeBoots = catalog.themeBoots().getOrDefault(theme, List.of());

        Integer boots = null;
        if (!BraveryRules.NO_BOOTS_CHAMPIONS.contains(pick.champion()))
            boots = draw(themeBoots.isEmpty() ? bootPool(pick, catalog) : themeBoots, random);

        int legendarySlots = boots == null ? BUILD_SIZE : BUILD_SIZE - 1;
        List<Integer> legendaries = fill(new ArrayList<>(), catalog.themes().get(theme), legendarySlots, catalog, random);
        legendaries = fill(legendaries, catalog.legendaries(), legendarySlots, catalog, random);

        RuneSignature runes = randomRunes(catalog, random);
        List<Integer> spells = randomSpells(catalog, random);

        List<Integer> items = withBoots(permute(legendaries, random), boots, random);
        return new Draft(items, List.of(), Set.of(), runes, spells, permute(BASIC_SKILLS, random), null,
            new BraveryBuild.Troll(THEME, theme));
    }

    private Draft transplant(Pick pick, String patch, BraveryCatalog catalog, Random random) {
        List<Pick> donors = new ArrayList<>();
        for (Pick entry : indexed(patch)) {
            if (entry.champion() != pick.champion())
                donors.add(entry);
        }
        if (donors.isEmpty())
            throw new Exception(Exception.Type.NOT_FOUND, "bravery_pool_empty",
                "No indexed champion is available as transplant donor for patch " + patch);

        Pick donor = draw(donors, random);
        Draft source = standard(draw(variants(donor, patch), random));
        String name = catalog.championNames().getOrDefault(donor.champion(), String.valueOf(donor.champion())) + " " + donor.role();
        return new Draft(source.items(), source.roleItems(), source.recommendedBoots(), source.runes(), source.spells(),
            source.skills(), null, new BraveryBuild.Troll(TRANSPLANT, name));
    }


    private static Draft enforceRole(Draft draft, Pick pick, BraveryCatalog catalog, Random random) {
        Set<Integer> support = catalog.supportSet();
        Set<Integer> jungle = catalog.jungleSet();
        Set<Integer> boots = catalog.bootSet();
        boolean jungler = pick.role() == LaneType.JUNGLE;

        List<Integer> items = new ArrayList<>(draft.items());
        items.removeIf(item -> support.contains(item) && pick.role() != LaneType.UTILITY || jungle.contains(item) && !jungler);
        if (pick.role() != LaneType.MID) {
            for (int index = 0; index < items.size(); index++) {
                if (catalog.upgradedBootSet().contains(items.get(index)))
                    items.set(index, draw(catalog.boots(), random));
            }
        }

        List<Integer> required = switch (pick.role()) {
            case UTILITY -> catalog.supportItems();
            case JUNGLE -> catalog.jungleItems();
            default -> List.of();
        };
        if (!required.isEmpty() && !containsAny(items, required)) {
            if (items.size() >= BUILD_SIZE) {
                List<Integer> replaceable = new ArrayList<>();
                for (Integer item : items) {
                    if (!boots.contains(item))
                        replaceable.add(item);
                }
                items.remove(draw(replaceable, random));
            }
            items.add(0, roleItem(draft.roleItems(), required, random));
        }
        items = fill(items, catalog.legendaries(), BUILD_SIZE, catalog, random);

        List<Integer> spells = new ArrayList<>(draft.spells());
        if (jungler && !spells.contains(BraveryRules.SMITE)) {
            spells.set(index(spells.size(), random), BraveryRules.SMITE);
        } else if (!jungler && spells.contains(BraveryRules.SMITE)) {
            List<Integer> pool = new ArrayList<>();
            for (Integer spell : catalog.spells()) {
                if (spell != BraveryRules.SMITE && !spells.contains(spell))
                    pool.add(spell);
            }
            spells.set(spells.indexOf(BraveryRules.SMITE), draw(pool, random));
        }

        return new Draft(items, draft.roleItems(), draft.recommendedBoots(), draft.runes(), spells, draft.skills(), draft.evolutions(), draft.troll());
    }

    private static int roleItem(List<Integer> preferred, List<Integer> required, Random random) {
        for (Integer item : preferred) {
            if (required.contains(item))
                return item;
        }
        return draw(required, random);
    }

    private static boolean containsAny(List<Integer> items, List<Integer> candidates) {
        for (Integer item : items) {
            if (candidates.contains(item))
                return true;
        }
        return false;
    }

    private static BraveryBuild assemble(long seed, String patch, ChaosLevel chaos, Pick pick, Draft draft,
            BraveryCatalog catalog, Source source) {
        RuneSignature signature = draft.runes();
        RuneSignature runes = new RuneSignature(
            signature.primaryTree(),
            signature.keystone(),
            byRow(signature.primaryRunes(), catalog.runeStyles().get(signature.primaryTree())),
            signature.secondaryTree(),
            byRow(signature.secondaryRunes(), catalog.runeStyles().get(signature.secondaryTree())),
            signature.statShards()
        );

        return new BraveryBuild(ENGINE_VERSION, seed, patch, chaos, pick.champion(), pick.role(), draft.items(), runes,
            draft.spells(), keys(draft.skills()), draft.evolutions() == null ? null : keys(draft.evolutions()), source,
            draft.troll(), null);
    }

    private static List<Build> lowestWinrate(List<Build> variants) {
        List<Build> ordered = new ArrayList<>(variants);
        ordered.sort(Comparator.comparingDouble(Build::winrate).thenComparing((Build build) -> build.coreBuilds().getFirst().id()));
        return ordered.subList(0, (ordered.size() + 1) / 2);
    }

    private static RuneSignature randomRunes(BraveryCatalog catalog, Random random) {
        int primaryId = draw(catalog.styles(), random);
        List<Integer> secondaryStyles = new ArrayList<>(catalog.styles());
        secondaryStyles.remove(Integer.valueOf(primaryId));
        int secondaryId = draw(secondaryStyles, random);

        BraveryCatalog.RuneStyle primary = catalog.runeStyles().get(primaryId);
        int keystone = draw(primary.rows().getFirst(), random);
        return new RuneSignature(primaryId, keystone, primaryRunes(primary, random), secondaryId,
            secondaryRunes(catalog.runeStyles().get(secondaryId), random), shards(random));
    }

    private static List<Integer> randomSpells(BraveryCatalog catalog, Random random) {
        List<Integer> pool = new ArrayList<>();
        for (Integer spell : catalog.spells()) {
            if (spell != BraveryRules.SMITE)
                pool.add(spell);
        }
        int first = pool.remove(index(pool.size(), random));
        return List.of(first, draw(pool, random));
    }

    private static List<Integer> withBoots(List<Integer> legendaries, Integer boots, Random random) {
        List<Integer> items = new ArrayList<>(legendaries);
        if (boots == null)
            return items;

        if (items.size() >= BUILD_SIZE)
            items = new ArrayList<>(items.subList(0, BUILD_SIZE - 1));
        items.add(index(items.size() + 1, random), boots);
        return items;
    }

    private static List<Integer> bootPool(Pick pick, BraveryCatalog catalog) {
        if (pick.role() != LaneType.MID || catalog.upgradedBoots().isEmpty())
            return catalog.boots();

        List<Integer> pool = new ArrayList<>(catalog.boots());
        pool.addAll(catalog.upgradedBoots());
        pool.sort(Integer::compare);
        return pool;
    }

    private static List<Integer> primaryRunes(BraveryCatalog.RuneStyle style, Random random) {
        List<Integer> runes = new ArrayList<>();
        for (int row = 1; row < style.rows().size(); row++)
            runes.add(draw(style.rows().get(row), random));
        return runes;
    }

    private static List<Integer> byRow(List<Integer> runes, BraveryCatalog.RuneStyle style) {
        if (style == null)
            return runes;

        List<Integer> ordered = new ArrayList<>(runes);
        ordered.sort(Comparator.comparingInt((Integer rune) -> rowOf(style, rune)));
        return ordered;
    }

    private static int rowOf(BraveryCatalog.RuneStyle style, int rune) {
        for (int row = 0; row < style.rows().size(); row++) {
            if (style.rows().get(row).contains(rune))
                return row;
        }
        return Integer.MAX_VALUE;
    }

    private static List<Integer> secondaryRunes(BraveryCatalog.RuneStyle style, Random random) {
        List<Integer> rows = new ArrayList<>(SECONDARY_ROWS);
        int firstRow = rows.remove(index(rows.size(), random));
        int secondRow = draw(rows, random);

        int upper = Math.min(firstRow, secondRow);
        int lower = Math.max(firstRow, secondRow);
        return List.of(draw(style.rows().get(upper), random), draw(style.rows().get(lower), random));
    }

    private static List<Integer> shards(Random random) {
        List<Integer> shards = new ArrayList<>();
        for (List<Integer> row : BraveryRules.SHARDS)
            shards.add(draw(row, random));
        return shards;
    }

    private static List<Integer> skills(Build variant) {
        if (variant.skillOrders() == null || variant.skillOrders().isEmpty())
            return BASIC_SKILLS;

        List<Integer> order = variant.skillOrders().getFirst().order();
        int[] points = new int[SKILL_KEYS.size() + 1];
        List<Integer> priority = new ArrayList<>();
        for (Integer slot : order) {
            if (slot == null || !BASIC_SKILLS.contains(slot))
                continue;

            points[slot]++;
            if (points[slot] == MAX_SKILL_POINTS && !priority.contains(slot))
                priority.add(slot);
        }

        List<Integer> remaining = new ArrayList<>();
        for (Integer slot : BASIC_SKILLS) {
            if (!priority.contains(slot))
                remaining.add(slot);
        }
        remaining.sort(Comparator.comparingInt((Integer slot) -> -points[slot]).thenComparingInt(order::indexOf));
        priority.addAll(remaining);
        return priority;
    }

    private static List<Integer> evolutions(Build variant) {
        if (variant.skillEvolutions() == null || variant.skillEvolutions().order().isEmpty())
            return null;

        List<Integer> order = new ArrayList<>();
        for (Integer slot : variant.skillEvolutions().order()) {
            if (slot != null && slot >= 1 && slot <= SKILL_KEYS.size() && !order.contains(slot))
                order.add(slot);
        }
        return order.isEmpty() ? null : order;
    }

    private static List<String> keys(List<Integer> slots) {
        List<String> keys = new ArrayList<>();
        for (Integer slot : slots)
            keys.add(SKILL_KEYS.get(slot - 1));
        return keys;
    }

    private static List<Integer> slots(List<String> keys) {
        List<Integer> slots = new ArrayList<>();
        for (String key : keys)
            slots.add(SKILL_KEYS.indexOf(key) + 1);
        return slots;
    }

    private static List<Integer> fill(List<Integer> build, List<Integer> pool, int size, BraveryCatalog catalog, Random random) {
        List<Integer> remaining = new ArrayList<>(pool);
        while (build.size() < size && !remaining.isEmpty()) {
            int item = remaining.remove(index(remaining.size(), random));
            if (BraveryRules.canAdd(build, item, catalog))
                build.add(item);
        }
        return build;
    }

    private static void merge(Map<Integer, Score> scores, Build.Option option) {
        int id = option.itemId();
        if (id <= 0)
            return;

        Score current = scores.get(id);
        scores.put(id, current == null
            ? new Score(id, option.matches(), option.wins())
            : new Score(id, current.matches() + option.matches(), current.wins() + option.wins()));
    }

    private static boolean worse(double winrate, int matches, String id, double otherWinrate, int otherMatches, String otherId) {
        if (winrate != otherWinrate)
            return winrate < otherWinrate;
        if (matches != otherMatches)
            return matches < otherMatches;
        return id.compareTo(otherId) < 0;
    }

    private static <T> List<T> permute(List<T> values, Random random) {
        List<T> result = new ArrayList<>(values);
        for (int index = result.size() - 1; index > 0; index--) {
            int swap = index(index + 1, random);
            T value = result.get(index);
            result.set(index, result.get(swap));
            result.set(swap, value);
        }
        return result;
    }

    private static <T> T draw(List<T> pool, Random random) {
        return pool.get(index(pool.size(), random));
    }

    private static int index(int size, Random random) {
        return (int) Math.floorMod(random.nextLong(), (long) size);
    }

    private static <T> List<T> safe(List<T> values) {
        return values == null ? List.of() : values;
    }

    private static BraveryCatalog catalog(String patch) {
        try {
            return BraveryCatalog.forPatch(patch);
        } catch (RuntimeException failure) {
            throw new Exception(Exception.Type.UNAVAILABLE, "bravery_catalog_unavailable",
                "Static data for patch " + patch + " is unavailable", failure, null);
        }
    }

    private static BraveryBuild findStored(String key) {
        try {
            return MongoDB.findBraveryBuild(key);
        } catch (MongoException failure) {
            LOG.warn("[Bravery] lookup key=" + key + " reason=" + failure.getMessage());
            return null;
        }
    }

    private static BraveryBuild saveStored(BraveryBuild build) {
        try {
            return MongoDB.saveBraveryBuild(build);
        } catch (MongoException failure) {
            LOG.warn("[Bravery] save key=" + build.key() + " reason=" + failure.getMessage());
            throw new Exception(Exception.Type.UNAVAILABLE, "bravery_store_unavailable",
                "Unable to save the generated build", failure, null);
        }
    }

    private static Exception unavailable(Pick pick, String patch) {
        return new Exception(Exception.Type.NOT_FOUND, "bravery_build_unavailable",
            "No published build for champion " + pick.champion() + " " + pick.role() + " on patch " + patch);
    }
}
