package com.safjnest.lol.service;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import com.safjnest.lol.arena.ArenaGameParser;
import com.safjnest.lol.arena.ArenaItemCatalog;
import com.safjnest.lol.arena.ParsedArenaGame;
import com.safjnest.lol.model.ArenaBuildData;
import com.safjnest.lol.model.ArenaBuildData.Option;
import com.safjnest.lol.model.ArenaBuildData.Core;
import com.safjnest.lol.model.ArenaBuildData.FullBuild;
import com.safjnest.lol.utils.BuildUtils;
import com.safjnest.database.nosql.MongoDB.ChampionRawMatch;
import com.safjnest.lol.champion.ChampionBuildProvider;
import com.safjnest.lol.model.Build.SkillOrderOption;
import com.safjnest.lol.utils.ChampionBuildTimelineUtils.ItemEvent;
import org.bson.Document;
import com.safjnest.lol.utils.PatchUtils;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;

public final class ArenaChampionAnalyzer {

    private static final Pattern MATCH_ID_PATTERN = Pattern.compile("[A-Z0-9]+_[0-9]+");

    private ArenaChampionAnalyzer() {}

    public static Accumulator accumulator(int championId, String patch, ArenaItemCatalog catalog) {
        return new Accumulator(championId, patch, catalog);
    }

    static Accumulator restore(int championId, String patch, ArenaItemCatalog catalog, List<Document> parts) {
        return ChampionAccumulatorState.read(parts, input -> {
            Accumulator accumulator = accumulator(championId, patch, catalog);
            accumulator.read(input);
            return accumulator;
        });
    }

    public static final class Accumulator {
        private final int championId;
        private final String patch;
        private final boolean majorPatch;
        private final ArenaItemCatalog catalog;
        private final Map<String, Map<Integer, LongOpenHashSet>> matchesByPlatform = new HashMap<>();
        private final Set<String> oversizedMatchIds = new HashSet<>();
        private final StatsCounter overall = new StatsCounter();
        private final Options options = new Options();
        private final Int2ObjectOpenHashMap<StatsCounter> boots = new Int2ObjectOpenHashMap<>(4);
        private final Long2ObjectOpenHashMap<CoreCounter> cores = new Long2ObjectOpenHashMap<>();
        private long matches;
        private long missingCoreGames;
        private long firstPrismaticFallbackGames;
        private long buildTimelineGames;
        private long orderedItemGames;
        private long coreGamesWithOrderedItems;
        private long coreGamesWithInventoryOnlyItems;

        private Accumulator(int championId, String patch, ArenaItemCatalog catalog) {
            if (championId <= 0 || patch == null || !patch.matches("[0-9]+\\.[0-9]+(?:\\.[0-9]+)*"))
                throw new IllegalArgumentException("Champion and patch required");
            this.championId = championId;
            this.patch = patch;
            this.majorPatch = patch.equals(PatchUtils.patchMajor(patch));
            this.catalog = java.util.Objects.requireNonNull(catalog);
        }

        public boolean accept(ChampionRawMatch raw) {
            if (!inScope(raw))
                return false;
            String id = raw.document().getString("_id");
            MatchIdentity matchId = matchIdentity(id);
            if (containsMatch(matchId))
                throw new IllegalArgumentException("Duplicate match: " + id);
            if (!accept(parse(raw)))
                return false;
            rememberMatch(matchId);
            return true;
        }

        List<ParsedArenaGame> parseUnique(ChampionRawMatch raw) {
            return inScope(raw) ? parse(raw) : List.of();
        }

        private boolean inScope(ChampionRawMatch raw) {
            Document match = raw.document();
            String id = match.getString("_id");
            if (id == null || !MATCH_ID_PATTERN.matcher(id).matches()) {
                throw new IllegalArgumentException("Full match ID required");
            }
            String matchPatch = match.getString("patch");
            boolean patchMatches = patch.equals(majorPatch ? PatchUtils.patchMajor(matchPatch) : matchPatch);
            return GameQueueType.CHERRY.name().equals(match.getString("queue")) && patchMatches;
        }

        private List<ParsedArenaGame> parse(ChampionRawMatch raw) {
            List<Document> participants = ChampionBuildProvider.participants(raw);
            validateParticipants(participants);
            List<ParsedArenaGame> games = new ArrayList<>();
            String matchPatch = raw.document().getString("patch");
            for (Document participant : participants) {
                if (participant.getInteger("champion", 0) == championId)
                    games.add(ArenaGameParser.parse(matchPatch, raw.timeline(), participant, catalog));
            }
            return games;
        }

        boolean accept(List<ParsedArenaGame> games) {
            if (games.isEmpty())
                return false;
            for (ParsedArenaGame game : games)
                add(game);
            matches++;
            return true;
        }

        public ArenaBuildData finish() {
            long games = overall.games;
            List<Core> coreValues = new ArrayList<>(cores.size());
            for (var entry : cores.long2ObjectEntrySet()) {
                coreValues.add(entry.getValue().finish(entry.getLongKey(), games));
            }
            coreValues.sort(Comparator.comparingDouble(Core::winrate).reversed()
                .thenComparing(Comparator.comparingLong(Core::matches).reversed()).thenComparing(Core::id));
            long coreGames = games - missingCoreGames;
            ArenaBuildData.Coverage coverage = new ArenaBuildData.Coverage(matches, coreGames, missingCoreGames,
                firstPrismaticFallbackGames, buildTimelineGames, orderedItemGames, coreGamesWithOrderedItems,
                coreGamesWithInventoryOnlyItems, coreGames - coreGamesWithOrderedItems - coreGamesWithInventoryOnlyItems);
            return new ArenaBuildData(games, overall.wins, coreValues, augmentValues(options.augments, games),
                optionValues(options.prismatics, games), coverage, null, optionValues(options.items, games),
                optionValues(boots, games), overall.averagePlacement(), overall.firstPlaceRate(),
                options.skillOrders(), options.evolutions());
        }

        ArenaItemCatalog catalog() {
            return catalog;
        }

        List<Document> state() {
            return ChampionAccumulatorState.write(this::write);
        }

        private void write(DataOutputStream output) throws IOException {
            output.writeLong(matches);
            output.writeLong(missingCoreGames);
            output.writeLong(firstPrismaticFallbackGames);
            output.writeLong(buildTimelineGames);
            output.writeLong(orderedItemGames);
            output.writeLong(coreGamesWithOrderedItems);
            output.writeLong(coreGamesWithInventoryOnlyItems);
            overall.write(output);
            options.write(output);
            writeIntRows(output, boots);
            output.writeInt(cores.size());
            for (Long2ObjectMap.Entry<CoreCounter> entry : cores.long2ObjectEntrySet()) {
                output.writeLong(entry.getLongKey());
                entry.getValue().write(output);
            }
        }

        private void read(DataInputStream input) throws IOException {
            matches = input.readLong();
            missingCoreGames = input.readLong();
            firstPrismaticFallbackGames = input.readLong();
            buildTimelineGames = input.readLong();
            orderedItemGames = input.readLong();
            coreGamesWithOrderedItems = input.readLong();
            coreGamesWithInventoryOnlyItems = input.readLong();
            overall.read(input);
            options.read(input);
            readIntRows(input, boots);
            long coreGames = 0;
            for (int remaining = ChampionAccumulatorState.count(input); remaining > 0; remaining--) {
                long key = input.readLong();
                CoreCounter core = new CoreCounter();
                core.read(input);
                if (cores.put(key, core) != null)
                    throw new IOException("Duplicate Arena core");
                coreGames += core.stats.games;
            }
            if (matches < 0 || matches > overall.games || missingCoreGames < 0 || coreGames != overall.games - missingCoreGames
                    || firstPrismaticFallbackGames < 0 || firstPrismaticFallbackGames > overall.games
                    || buildTimelineGames < 0 || buildTimelineGames > overall.games
                    || orderedItemGames < 0 || orderedItemGames > overall.games
                    || coreGamesWithOrderedItems < 0 || coreGamesWithInventoryOnlyItems < 0
                    || coreGamesWithOrderedItems + coreGamesWithInventoryOnlyItems > coreGames)
                throw new IOException("Invalid Arena coverage");
        }

        public void clear() {
            matchesByPlatform.clear();
            oversizedMatchIds.clear();
            boots.clear();
            cores.clear();
            options.clear();
            overall.clear();
            matches = 0;
            missingCoreGames = 0;
            firstPrismaticFallbackGames = 0;
            buildTimelineGames = 0;
            orderedItemGames = 0;
            coreGamesWithOrderedItems = 0;
            coreGamesWithInventoryOnlyItems = 0;
        }

        // ============================================================================

        private void add(ParsedArenaGame game) {
            overall.add(game);
            options.add(game);
            if (game.firstPrismaticFallback()) firstPrismaticFallbackGames++;
            if (game.buildTimeline()) buildTimelineGames++;
            if (game.orderedItemCount() > 0) orderedItemGames++;
            if (game.boots() != null) {
                recordItem(boots, game.boots(), game);
            }

            if (game.boots() == null || game.firstPrismatic() == null) {
                missingCoreGames++;
                return;
            }

            if (game.orderedItemCount() > 0) {
                coreGamesWithOrderedItems++;
            } else if (!game.fallbackBuildItems().isEmpty()) {
                coreGamesWithInventoryOnlyItems++;
            }
            long key = longKey(game.boots().itemId(), game.firstPrismatic().itemId());
            cores.computeIfAbsent(key, ignored -> new CoreCounter()).add(game);
        }

        private boolean containsMatch(MatchIdentity matchId) {
            if (matchId.overflowId() != null) return oversizedMatchIds.contains(matchId.overflowId());
            Map<Integer, LongOpenHashSet> idsByLength = matchesByPlatform.get(matchId.platform());
            LongOpenHashSet ids = idsByLength == null ? null : idsByLength.get(matchId.digits());
            return ids != null && ids.contains(matchId.numericId());
        }

        private void rememberMatch(MatchIdentity matchId) {
            if (matchId.overflowId() != null) {
                oversizedMatchIds.add(matchId.overflowId());
                return;
            }
            matchesByPlatform.computeIfAbsent(matchId.platform(), ignored -> new HashMap<>())
                .computeIfAbsent(matchId.digits(), ignored -> new LongOpenHashSet())
                .add(matchId.numericId());
        }

        private static void validateParticipants(List<Document> participants) {
            Set<Integer> ids = new HashSet<>();
            Set<String> puuids = new HashSet<>();
            for (Document participant : participants) {
                int id = participant.getInteger("id", 0);
                String puuid = participant.getString("puuid");
                if (id <= 0 || puuid == null || puuid.isBlank() || !ids.add(id) || !puuids.add(puuid)) {
                    throw new IllegalArgumentException("Invalid or duplicate participant identity");
                }
            }
        }
    }

    private static long longKey(int high, int low) {
        return ((long) high << Integer.SIZE) | (low & 0xffff_ffffL);
    }

    private static int highInt(long key) {
        return (int) (key >>> Integer.SIZE);
    }

    private static int lowInt(long key) {
        return (int) key;
    }

    private static MatchIdentity matchIdentity(String value) {
        int separator = value.lastIndexOf('_');
        String platform = value.substring(0, separator);
        String numeric = value.substring(separator + 1);
        try {
            return new MatchIdentity(platform, numeric.length(), Long.parseUnsignedLong(numeric), null);
        } catch (NumberFormatException exception) {
            return new MatchIdentity(null, 0, 0, value);
        }
    }

    private record MatchIdentity(String platform, int digits, long numericId, String overflowId) {}

    private static final class CoreCounter {
        private final StatsCounter stats = new StatsCounter();
        private final StatsCounter boots = new StatsCounter();
        private final Options options = new Options();
        private final Map<FullBuildKey, StatsCounter> builds = new HashMap<>();
        private final Long2ObjectOpenHashMap<StatsCounter> slots = new Long2ObjectOpenHashMap<>(4);
        private int slotCount;

        private void write(DataOutputStream output) throws IOException {
            stats.write(output);
            boots.write(output);
            options.write(output);
            output.writeInt(slotCount);
            writeLongRows(output, slots);
            output.writeInt(builds.size());
            for (Map.Entry<FullBuildKey, StatsCounter> entry : builds.entrySet()) {
                ChampionAccumulatorState.writeInts(output, entry.getKey().items());
                output.writeBoolean(entry.getKey().inventoryFallback());
                entry.getValue().write(output);
            }
        }

        private void read(DataInputStream input) throws IOException {
            stats.read(input);
            boots.read(input);
            options.read(input);
            slotCount = ChampionAccumulatorState.count(input);
            readLongRows(input, slots);
            if (slotCount > slots.size())
                throw new IOException("Invalid Arena slot count");
            for (long key : slots.keySet())
                if (highInt(key) < 0 || highInt(key) >= slotCount)
                    throw new IOException("Invalid Arena build slot");
            for (int remaining = ChampionAccumulatorState.count(input); remaining > 0; remaining--) {
                FullBuildKey key = new FullBuildKey(ChampionAccumulatorState.readInts(input), input.readBoolean());
                if (builds.put(key, StatsCounter.restore(input)) != null)
                    throw new IOException("Duplicate Arena full build");
            }
        }

        private void add(ParsedArenaGame game) {
            stats.add(game);
            boots.add(game);
            long bootTime = game.boots().timestampMillis();
            long prismaticTime = game.firstPrismatic().timestampMillis();
            boots.time(bootTime);
            if (bootTime >= 0 && prismaticTime >= 0) {
                stats.time(Math.max(bootTime, prismaticTime));
            }
            options.add(game);

            int ordered = game.orderedItemCount();
            if (ordered == 0) {
                if (!game.fallbackBuildItems().isEmpty()) {
                    FullBuildKey key = new FullBuildKey(List.copyOf(game.fallbackBuildItems()), true);
                    builds.computeIfAbsent(key, ignored -> new StatsCounter()).add(game);
                }
                return;
            }

            IntArrayList path = new IntArrayList(ordered);
            for (int slot = 0; slot < ordered; slot++) {
                ItemEvent item = game.items().get(slot);
                path.add(item.itemId());
                long key = longKey(slot, item.itemId());
                StatsCounter row = slots.computeIfAbsent(key, ignored -> new StatsCounter());
                row.add(game);
                row.time(item.timestampMillis());
            }
            slotCount = Math.max(slotCount, ordered);
            FullBuildKey key = new FullBuildKey(path, false);
            builds.computeIfAbsent(key, ignored -> new StatsCounter()).add(game);
        }

        private Core finish(long key, long totalGames) {
            long games = stats.games;
            List<FullBuild> values = new ArrayList<>(builds.size());
            for (var entry : builds.entrySet()) {
                FullBuildKey build = entry.getKey();
                StatsCounter row = entry.getValue();
                values.add(new FullBuild(build.items(), row.games, row.wins, null, row.pickrate(games),
                    row.averagePlacement(), row.firstPlaceRate(), build.inventoryFallback()));
            }
            values.sort(Comparator.comparingDouble(FullBuild::winrate).reversed()
                .thenComparing(Comparator.comparingLong(FullBuild::matches).reversed())
                .thenComparing(value -> BuildUtils.joinInts(value.items())).thenComparing(FullBuild::inventoryFallback));
            List<List<Option>> slotValues = new ArrayList<>(slotCount);
            for (int slot = 0; slot < slotCount; slot++) {
                slotValues.add(new ArrayList<>());
            }
            for (var entry : slots.long2ObjectEntrySet()) {
                long slotKey = entry.getLongKey();
                slotValues.get(highInt(slotKey)).add(entry.getValue().option(lowInt(slotKey), games));
            }
            for (List<Option> slot : slotValues) {
                slot.sort(optionOrder());
            }
            List<Integer> items = List.of(highInt(key), lowInt(key));
            return new Core(BuildUtils.joinInts(items), items, games, stats.wins, stats.pickrate(totalGames),
                values, augmentValues(options.augments, games), optionValues(options.prismatics, games),
                stats.averagePlacement(), stats.firstPlaceRate(), optionValues(options.items, games), slotValues,
                boots.option(highInt(key), games), stats.averageSeconds(), stats.timedMatches(),
                options.skillOrders(), options.evolutions(), null, List.of());
        }
    }

    private static final class Options {
        private final Int2ObjectOpenHashMap<StatsCounter> items = new Int2ObjectOpenHashMap<>(4);
        private final Int2ObjectOpenHashMap<StatsCounter> prismatics = new Int2ObjectOpenHashMap<>(4);
        private final Long2ObjectOpenHashMap<StatsCounter> augments = new Long2ObjectOpenHashMap<>(4);
        private SkillOrder skills;
        private SkillOrder evolutions;

        private void write(DataOutputStream output) throws IOException {
            writeIntRows(output, items);
            writeIntRows(output, prismatics);
            writeLongRows(output, augments);
            writeSkill(output, skills);
            writeSkill(output, evolutions);
        }

        private void read(DataInputStream input) throws IOException {
            readIntRows(input, items);
            readIntRows(input, prismatics);
            readLongRows(input, augments);
            skills = readSkill(input);
            evolutions = readSkill(input);
        }

        private static void writeSkill(DataOutputStream output, SkillOrder order) throws IOException {
            output.writeBoolean(order != null);
            if (order != null)
                order.write(output);
        }

        private static SkillOrder readSkill(DataInputStream input) throws IOException {
            if (!input.readBoolean())
                return null;
            SkillOrder order = SkillOrder.arena();
            order.read(input);
            return order;
        }

        private void add(ParsedArenaGame game) {
            for (ItemEvent item : game.items()) {
                recordItem(items, item, game);
            }
            for (ItemEvent item : game.prismatics()) {
                recordItem(prismatics, item, game);
            }
            for (ParsedArenaGame.Augment augment : game.augments()) {
                long key = longKey(augment.position() - 1, augment.id());
                augments.computeIfAbsent(key, ignored -> new StatsCounter()).add(game);
            }
            if (!game.skills().upgrades().isEmpty() || !game.fallbackSkillOrder().isEmpty()) {
                if (skills == null) {
                    skills = SkillOrder.arena();
                }
                skills.accept(game.fallbackSkillOrder(), game.skills().upgrades());
            }
            if (!game.skills().evolutions().isEmpty()) {
                if (evolutions == null) {
                    evolutions = SkillOrder.arena();
                }
                evolutions.accept(List.of(), game.skills().evolutions());
            }
        }

        private List<SkillOrderOption> skillOrders() {
            SkillOrderOption order = skills == null ? null : skills.recommended(SkillOrder.Selection.PREFIX);
            return order == null ? List.of() : List.of(order);
        }

        private SkillOrderOption evolutions() {
            return evolutions == null ? null : evolutions.recommended(SkillOrder.Selection.MOST_PLAYED);
        }

        private void clear() {
            items.clear();
            prismatics.clear();
            augments.clear();
            skills = null;
            evolutions = null;
        }
    }

    private static void writeIntRows(DataOutputStream output, Int2ObjectOpenHashMap<StatsCounter> rows) throws IOException {
        output.writeInt(rows.size());
        for (Int2ObjectMap.Entry<StatsCounter> entry : rows.int2ObjectEntrySet()) {
            output.writeInt(entry.getIntKey());
            entry.getValue().write(output);
        }
    }

    private static void readIntRows(DataInputStream input, Int2ObjectOpenHashMap<StatsCounter> rows) throws IOException {
        for (int remaining = ChampionAccumulatorState.count(input); remaining > 0; remaining--)
            if (rows.put(input.readInt(), StatsCounter.restore(input)) != null)
                throw new IOException("Duplicate Arena item row");
    }

    private static void writeLongRows(DataOutputStream output, Long2ObjectOpenHashMap<StatsCounter> rows) throws IOException {
        output.writeInt(rows.size());
        for (Long2ObjectMap.Entry<StatsCounter> entry : rows.long2ObjectEntrySet()) {
            output.writeLong(entry.getLongKey());
            entry.getValue().write(output);
        }
    }

    private static void readLongRows(DataInputStream input, Long2ObjectOpenHashMap<StatsCounter> rows) throws IOException {
        for (int remaining = ChampionAccumulatorState.count(input); remaining > 0; remaining--)
            if (rows.put(input.readLong(), StatsCounter.restore(input)) != null)
                throw new IOException("Duplicate Arena option row");
    }

    private static void recordItem(Int2ObjectOpenHashMap<StatsCounter> options, ItemEvent item, ParsedArenaGame game) {
        StatsCounter row = options.computeIfAbsent(item.itemId(), ignored -> new StatsCounter());
        row.add(game);
        row.time(item.timestampMillis());
    }

    private static List<Option> optionValues(Int2ObjectOpenHashMap<StatsCounter> source, long games) {
        List<Option> result = new ArrayList<>(source.size());
        for (var entry : source.int2ObjectEntrySet()) {
            result.add(entry.getValue().option(entry.getIntKey(), games));
        }
        result.sort(optionOrder());
        return result;
    }

    private record FullBuildKey(List<Integer> items, boolean inventoryFallback) {}

    private static List<List<Option>> augmentValues(Long2ObjectOpenHashMap<StatsCounter> source, long games) {
        List<List<Option>> result = new ArrayList<>(ArenaBuildData.MAX_AUGMENTS);
        for (int position = 0; position < ArenaBuildData.MAX_AUGMENTS; position++) {
            result.add(new ArrayList<>());
        }
        for (var entry : source.long2ObjectEntrySet()) {
            long key = entry.getLongKey();
            result.get(highInt(key)).add(entry.getValue().option(lowInt(key), games));
        }
        for (List<Option> slot : result) {
            slot.sort(optionOrder());
        }
        return result;
    }

    private static Comparator<Option> optionOrder() {
        return Comparator.comparingDouble(Option::winrate).reversed()
            .thenComparing(Comparator.comparingLong(Option::matches).reversed()).thenComparingInt(Option::id);
    }

    private static final class StatsCounter {
        private long games;
        private long wins;
        private long placed;
        private long placementTotal;
        private long firsts;
        private long timed;
        private long timeMillis;

        private static StatsCounter restore(DataInputStream input) throws IOException {
            StatsCounter result = new StatsCounter();
            result.read(input);
            return result;
        }

        private void write(DataOutputStream output) throws IOException {
            output.writeLong(games);
            output.writeLong(wins);
            output.writeLong(placed);
            output.writeLong(placementTotal);
            output.writeLong(firsts);
            output.writeLong(timed);
            output.writeLong(timeMillis);
        }

        private void read(DataInputStream input) throws IOException {
            games = input.readLong();
            wins = input.readLong();
            placed = input.readLong();
            placementTotal = input.readLong();
            firsts = input.readLong();
            timed = input.readLong();
            timeMillis = input.readLong();
            if (games < 0 || wins < 0 || wins > games || placed < 0 || placed > games
                    || placementTotal < placed || firsts < 0 || firsts > placed || timed < 0 || timed > games || timeMillis < 0)
                throw new IOException("Invalid Arena counts");
        }

        private void add(ParsedArenaGame game) {
            games++;
            if (game.win()) wins++;
            int placement = game.placement();
            if (placement > 0) {
                placed++;
                placementTotal += placement;
                if (placement == 1) firsts++;
            }
        }

        private void time(long timestampMillis) {
            if (timestampMillis >= 0) {
                timed++;
                timeMillis += timestampMillis;
            }
        }

        private double pickrate(long total) {
            return total == 0 ? 0 : (double) games / total;
        }

        private Double averagePlacement() {
            return placed == 0 ? null : (double) placementTotal / placed;
        }

        private Double firstPlaceRate() {
            return placed == 0 ? null : (double) firsts / placed;
        }

        private Double averageSeconds() {
            return timed == 0 ? null : timeMillis / 1000.0 / timed;
        }

        private Long timedMatches() {
            return timed == 0 ? null : timed;
        }

        private Option option(int id, long total) {
            return new Option(id, games, wins, pickrate(total), averagePlacement(), firstPlaceRate(),
                averageSeconds(), timedMatches());
        }

        private void clear() {
            games = 0;
            wins = 0;
            placed = 0;
            placementTotal = 0;
            firsts = 0;
            timed = 0;
            timeMillis = 0;
        }
    }
}
