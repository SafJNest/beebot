package com.safjnest.bot.commands.lol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

import com.safjnest.bot.Bot;
import com.safjnest.bot.model.customemoji.CustomEmojiHandler;
import com.safjnest.graphql.generated.types.ArenaBuildSummary;
import com.safjnest.graphql.generated.types.Build;
import com.safjnest.graphql.generated.types.BuildAugmentOption;
import com.safjnest.graphql.generated.types.BuildAugmentSlot;
import com.safjnest.graphql.generated.types.BuildBadge;
import com.safjnest.graphql.generated.types.BuildItemOption;
import com.safjnest.graphql.generated.types.BuildItemSlot;
import com.safjnest.graphql.generated.types.BuildPage;
import com.safjnest.graphql.generated.types.BuildSkillUpgrade;
import com.safjnest.graphql.generated.types.BuildStatistics;
import com.safjnest.graphql.generated.types.BuildSummonerSpellOption;
import com.safjnest.graphql.generated.types.ChampionRelation;
import com.safjnest.graphql.generated.types.ChampionStatistics;
import com.safjnest.graphql.generated.types.ChampionStatisticsTotal;
import com.safjnest.graphql.generated.types.RuneConfiguration;
import com.safjnest.lol.LeagueHandler;
import com.safjnest.lol.model.rune.PageRunes;
import com.safjnest.lol.model.rune.Rune;
import com.safjnest.lol.service.StaticDataService;
import com.safjnest.lol.utils.BuildUtils;
import com.safjnest.lol.utils.ChampionUtils;
import com.safjnest.lol.utils.GameQueueTypeUtils;
import com.safjnest.lol.utils.ItemUtils;
import com.safjnest.lol.utils.LaneTypeUtils;
import com.safjnest.lol.utils.PatchUtils;

import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.emoji.RichCustomEmoji;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;
import no.stelar7.api.r4j.pojo.lol.staticdata.champion.StaticChampion;
import no.stelar7.api.r4j.pojo.lol.staticdata.item.Item;

final class ChampionEmbed {

    private static final int STARTER_LIMIT = 3;
    private static final int BOOTS_LIMIT = 3;
    private static final int SLOT_OPTION_LIMIT = 4;
    private static final int FOLLOW_UP_SLOT_LIMIT = 3;
    private static final int SPELL_PAIR_LIMIT = 2;
    private static final int MATCHUP_LIMIT = 3;

    private ChampionEmbed() {}

    static MessageEmbed render(StaticChampion champion, GameQueueType queueType, LaneType lane, ChampionStatistics statistics) {
        String portrait = ChampionUtils.getChampionProfilePic(champion.getId());
        String queue = GameQueueTypeUtils.prettyName(queueType);
        String role = lane == LaneType.BOT ? "ADC"
            : lane == null ? queue : LaneTypeUtils.getPrettyName(lane);
        String patch = statistics == null ? PatchUtils.getPatch() : statistics.getPatch();

        EmbedBuilder embed = new EmbedBuilder();
        embed.setAuthor(champion.getName() + " · " + role, null, portrait);
        embed.setThumbnail(portrait);
        embed.setColor(Bot.getColor());
        embed.setFooter(queue + " · Patch " + patch + " · All ranks");

        BuildPage builds = statistics == null ? null : statistics.getBuilds();
        Build build = builds == null ? null : builds.getDefaultBuild();
        ArenaBuildSummary arena = builds == null ? null : builds.getArena();

        if (arena != null && games(arena.getStatistics()) > 0) {
            addArenaBuild(embed, arena);
        } else if (build != null && games(build.getStatistics()) > 0) {
            embed.setTitle(buildLabel(build));
            embed.setDescription(sample(build.getStatistics()));
            embed.addField("Core Build", formatCore(build.getCore().getItemIds()), false);
            addItemOptions(embed, "Starters", build.getStarters(), STARTER_LIMIT);
            addItemOptions(embed, "Boots", build.getBoots(), BOOTS_LIMIT);
            addSummonerSpells(embed, build);
            addFollowUpItems(embed, build.getSlots());
            addRunes(embed, build);
            addSkillOrder(embed, build);
        } else {
            embed.setTitle("No build data yet");
        }

        if (statistics != null && statistics.getTotal().getGames() != null)
            addChampionStats(embed, statistics, lane);

        return embed.build();
    }

    static String buildLabel(Build build) {
        boolean popular = build.getBadges().contains(BuildBadge.MOST_POPULAR);
        boolean best = build.getBadges().contains(BuildBadge.BEST_ADJUSTED_WINRATE);
        String badge = popular && best ? "Most Played · Best Adjusted WR"
            : popular ? "Most Played" : best ? "Best Adjusted WR" : "";
        String name = build.getName();
        if (name == null || name.isBlank()) {
            return badge.isEmpty() ? "Recommended Build" : badge;
        }
        return badge.isEmpty() ? name : name + " · " + badge;
    }

    static List<BuildItemOption> visibleOptions(List<BuildItemOption> options, int limit) {
        if (options == null)
            return List.of();

        return options.stream()
            .filter(option -> !option.getItemIds().isEmpty() && !ItemUtils.isUnupgradedBoots(option.getItemIds().getFirst()))
            .sorted(Comparator.comparingLong((BuildItemOption option) -> games(option.getStatistics())).reversed())
            .limit(limit)
            .toList();
    }

    private static void addArenaBuild(EmbedBuilder embed, ArenaBuildSummary arena) {
        embed.setTitle("Arena Build");
        embed.setDescription("Overall · " + sample(arena.getStatistics()));

        List<BuildItemOption> cores = arena.getCoreItems() == null ? List.of() : arena.getCoreItems();
        BuildItemOption core = cores.stream()
            .max(Comparator.comparingLong(option -> games(option.getStatistics())))
            .orElse(null);
        if (core != null) {
            embed.addField("Most Played Core", formatCore(core.getItemIds()) + "\n" + sample(core.getStatistics()), false);
        }
        addItemOptions(embed, "Boots", arena.getBoots(), BOOTS_LIMIT);
        addItemOptions(embed, "Prismatics", arena.getPrismatics(), SLOT_OPTION_LIMIT);
        addAugments(embed, arena.getAugments());
    }

    private static void addAugments(EmbedBuilder embed, List<BuildAugmentSlot> slots) {
        if (slots == null)
            return;

        List<BuildAugmentOption> popular = slots.stream()
            .flatMap(slot -> slot.getOptions().stream())
            .filter(option -> option.getAugmentId() != null)
            .sorted(Comparator.comparingLong((BuildAugmentOption option) -> games(option.getStatistics())).reversed())
            .limit(SLOT_OPTION_LIMIT)
            .toList();

        StringBuilder augments = new StringBuilder();
        for (BuildAugmentOption augment : popular) {
            String name = BuildUtils.toAugmentName(augment.getAugmentId()).replaceFirst(", $", "");
            augments.append(CustomEmojiHandler.getFormattedEmoji("a" + augment.getAugmentId())).append(" ")
                .append(name).append(" · ").append(games(augment.getStatistics())).append(" games\n");
        }
        if (!augments.isEmpty()) {
            embed.addField("Augments", value(augments), true);
        }
    }

    private static void addFollowUpItems(EmbedBuilder embed, List<BuildItemSlot> slots) {
        if (slots == null)
            return;

        for (int i = 0; i < Math.min(slots.size(), FOLLOW_UP_SLOT_LIMIT); i++) {
            addItemOptions(embed, "#" + (i + 1) + " After Core", slots.get(i).getOptions(), SLOT_OPTION_LIMIT);
        }
    }

    private static void addItemOptions(EmbedBuilder embed, String name, List<BuildItemOption> options, int limit) {
        StringBuilder text = new StringBuilder();
        for (BuildItemOption option : visibleOptions(options, limit)) {
            String icon = String.join(" ", option.getItemIds().stream().map(id -> compactIcon(id.toString())).toList());
            text.append(icon).append('\n').append(compactStats(option.getStatistics())).append('\n');
        }
        if (!text.isEmpty()) {
            embed.addField(name, value(text), true);
        }
    }

    private static String formatCore(List<Integer> items) {
        return String.join(" → ", items.stream().map(ChampionEmbed::formatItem).toList());
    }

    private static String formatItem(int id) {
        String name = Integer.toString(id);
        try {
            Item item = StaticDataService.getItem(id);
            if (item != null) {
                name = item.getName();
            }
        } catch (RuntimeException ignored) {
            // The item's ID remains usable when the static catalog is unavailable.
        }
        return CustomEmojiHandler.getFormattedEmoji(id) + " " + name;
    }

    private static void addSummonerSpells(EmbedBuilder embed, Build build) {
        if (build.getSummonerSpells() == null)
            return;

        StringBuilder spells = new StringBuilder();
        for (BuildSummonerSpellOption pair : build.getSummonerSpells().stream().limit(SPELL_PAIR_LIMIT).toList()) {
            int first = Collections.max(pair.getSpellIds());
            int second = Collections.min(pair.getSpellIds());
            spells.append(CustomEmojiHandler.getFormattedEmoji(first + "_")).append(" ")
                .append(CustomEmojiHandler.getFormattedEmoji(second + "_"))
                .append(" · ").append(games(pair.getStatistics())).append(" games\n");
        }
        if (!spells.isEmpty()) {
            embed.addField("Summoner Spells", value(spells), true);
        }
    }

    private static void addRunes(EmbedBuilder embed, Build build) {
        if (build.getRunes() == null || build.getRunes().isEmpty())
            return;

        RuneConfiguration runes = build.getRunes().getFirst().getConfiguration();
        List<Integer> primary = new ArrayList<>();
        if (runes.getKeystoneId() != null)
            primary.add(runes.getKeystoneId());
        primary.addAll(runes.getPrimaryRuneIds());
        addRuneTree(embed, runes.getPrimaryTreeId(), primary, "Primary Runes");
        addRuneTree(embed, runes.getSecondaryTreeId(), runes.getSecondaryRuneIds(), "Secondary Runes");

        List<Integer> statShards = runes.getStatShardIds();
        if (statShards.size() >= 3) {
            String shards = CustomEmojiHandler.getFormattedEmoji(statShards.get(0)) + " Offense\n"
                + CustomEmojiHandler.getFormattedEmoji(statShards.get(1)) + " Flex\n"
                + CustomEmojiHandler.getFormattedEmoji(statShards.get(2)) + " Defense";
            embed.addField("Shards", shards, true);
        }
    }

    private static void addRuneTree(EmbedBuilder embed, Integer treeId, List<Integer> runes, String title) {
        if (runes.isEmpty()) {
            return;
        }
        PageRunes tree = LeagueHandler.getRunesHandler().get(String.valueOf(treeId));
        StringBuilder text = new StringBuilder();
        for (int id : runes) {
            String key = Integer.toString(id);
            Rune rune = tree == null ? null : tree.getRune(key);
            text.append(CustomEmojiHandler.getFormattedEmoji(key)).append(" ")
                .append(rune == null ? key : rune.getName()).append("\n");
        }
        embed.addField(title, value(text), true);
    }

    private static void addSkillOrder(EmbedBuilder embed, Build build) {
        if (build.getSkillOrders() == null || build.getSkillOrders().isEmpty())
            return;

        List<String> steps = build.getSkillOrders().getFirst().getOrder().stream()
            .map(BuildSkillUpgrade::getSlot)
            .filter(slot -> slot >= 1 && slot <= 4)
            .map(slot -> CustomEmojiHandler.getFormattedEmoji("qwer".charAt(slot - 1) + "_")).toList();
        if (!steps.isEmpty()) {
            embed.addField("Skill Order", String.join(" → ", steps), false);
        }
    }

    private static void addChampionStats(EmbedBuilder embed, ChampionStatistics statistics, LaneType lane) {
        ChampionStatisticsTotal total = statistics.getTotal();
        String overview = total.getGames() + " picks · " + percent(total.getWinrate()) + " WR · "
            + percent(total.getPickrate()) + " pick · " + percent(total.getBanrate()) + " ban";
        embed.addField("Champion Overview", overview, false);

        if (lane == null || statistics.getMatchups() == null)
            return;

        List<ChampionRelation> matchups = statistics.getMatchups();
        double averageGames = matchups.stream().mapToLong(matchup -> games(matchup.getStatistics())).average().orElse(0);
        List<ChampionRelation> relevant = matchups.stream()
            .filter(matchup -> games(matchup.getStatistics()) > averageGames)
            .sorted(Comparator.comparingDouble(matchup -> winrate(matchup.getStatistics())))
            .toList();

        addMatchups(embed, "Weak Against", relevant);
        addMatchups(embed, "Strong Against", relevant.reversed());
        addMatchups(embed, "Popular Matchups", matchups.stream()
            .sorted(Comparator.comparingLong((ChampionRelation matchup) -> games(matchup.getStatistics())).reversed())
            .toList());
    }

    private static void addMatchups(EmbedBuilder embed, String title, List<ChampionRelation> matchups) {
        StringBuilder text = new StringBuilder();
        for (ChampionRelation matchup : matchups.stream().limit(MATCHUP_LIMIT).toList()) {
            StaticChampion champion = ChampionUtils.getChampion(matchup.getChampionId());
            if (champion == null) {
                continue;
            }
            String icon = compactIcon(champion.getName());
            text.append(icon).append(' ').append(champion.getName()).append('\n')
                .append(compactStats(matchup.getStatistics())).append('\n');
        }
        if (!text.isEmpty()) {
            embed.addField(title, value(text), true);
        }
    }

    private static String compactIcon(String key) {
        RichCustomEmoji emoji = CustomEmojiHandler.getRichEmoji(key);
        return emoji != null ? emoji.getFormatted() : "▫️";
    }

    private static String compactStats(BuildStatistics statistics) {
        return String.format(Locale.ITALY, "`%dg · %.2f%% WR`", games(statistics), winrate(statistics));
    }

    private static String sample(BuildStatistics statistics) {
        return String.format(Locale.US, "%,d games · %.1f%% WR", games(statistics), winrate(statistics));
    }

    private static String percent(Double value) {
        return value == null ? "—" : String.format("%.2f", value) + "%";
    }

    private static long games(BuildStatistics statistics) {
        return statistics == null || statistics.getGames() == null ? 0 : statistics.getGames();
    }

    private static double winrate(BuildStatistics statistics) {
        return statistics == null || statistics.getWinrate() == null ? 0 : statistics.getWinrate();
    }

    static String value(StringBuilder builder) {
        int limit = MessageEmbed.VALUE_MAX_LENGTH;
        if (builder.length() <= limit) {
            return builder.toString();
        }
        int lineEnd = builder.lastIndexOf("\n", limit);
        return builder.substring(0, lineEnd > 0 ? lineEnd : limit);
    }
}
