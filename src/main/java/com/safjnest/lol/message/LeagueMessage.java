package com.safjnest.lol.message;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import com.jagrosh.jdautilities.command.CommandEvent;
import com.safjnest.graphql.GraphQLException;
import com.safjnest.graphql.generated.types.Champion;
import com.safjnest.graphql.generated.types.ChampionRelation;
import com.safjnest.graphql.generated.types.ChampionStatisticsFilter;
import com.safjnest.graphql.generated.types.Competitive;
import com.safjnest.graphql.generated.types.LiveGame;
import com.safjnest.graphql.generated.types.LiveGameBans;
import com.safjnest.graphql.generated.types.LiveGameParticipant;
import com.safjnest.graphql.generated.types.Mastery;
import com.safjnest.graphql.generated.types.Match;
import com.safjnest.graphql.generated.types.MatchLookup;
import com.safjnest.graphql.generated.types.MatchPage;
import com.safjnest.graphql.generated.types.MatchSeason;
import com.safjnest.graphql.generated.types.NamedCount;
import com.safjnest.graphql.generated.types.Participant;
import com.safjnest.graphql.generated.types.ProfileFilter;
import com.safjnest.graphql.generated.types.ProfileMatchup;
import com.safjnest.graphql.generated.types.ProfileMatchupSet;
import com.safjnest.graphql.generated.types.ProfileMatchups;
import com.safjnest.graphql.generated.types.ProfileQueue;
import com.safjnest.graphql.generated.types.ResourceStatus;
import com.safjnest.graphql.generated.types.RiotId;
import com.safjnest.graphql.generated.types.SpellCount;
import com.safjnest.graphql.generated.types.Statistics;
import com.safjnest.graphql.generated.types.StatisticsMetrics;
import com.safjnest.graphql.generated.types.StatisticsScope;
import com.safjnest.graphql.generated.types.Summoner;
import com.safjnest.graphql.generated.types.TierList;
import com.safjnest.graphql.generated.types.TierListEntry;
import com.safjnest.graphql.generated.types.TierListFilter;
import com.safjnest.graphql.generated.types.TierListSelection;
import com.safjnest.graphql.query.ChampionQueries;
import com.safjnest.graphql.query.MatchQueries;
import com.safjnest.graphql.query.SummonerQueries;
import com.safjnest.bot.Bot;
import com.safjnest.bot.model.customemoji.CustomEmojiHandler;
import com.safjnest.lol.LeagueGraph;
import com.safjnest.lol.LeagueHandler;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.utils.ChampionUtils;
import com.safjnest.lol.utils.GameQueueTypeUtils;
import com.safjnest.lol.utils.KdaUtils;
import com.safjnest.lol.utils.LaneTypeUtils;
import com.safjnest.lol.utils.LeagueConstants;
import com.safjnest.lol.utils.LeagueMessageUtils;
import com.safjnest.lol.utils.LeagueShardUtils;
import com.safjnest.lol.utils.RankProgressUtils;
import com.safjnest.lol.utils.SeasonUtils;
import com.safjnest.lol.utils.TierDivisionUtils;
import com.safjnest.status.log.BotLogger;
import com.safjnest.utils.SafJNest;

import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.components.MessageTopLevelComponent;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.buttons.ButtonStyle;
import net.dv8tion.jda.api.components.selections.SelectOption;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.entities.emoji.RichCustomEmoji;
import net.dv8tion.jda.api.interactions.InteractionHook;
import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;
import no.stelar7.api.r4j.basic.constants.types.lol.TeamType;
import no.stelar7.api.r4j.basic.constants.types.lol.TierType;
import no.stelar7.api.r4j.pojo.lol.staticdata.champion.StaticChampion;
import com.safjnest.lol.model.match.RankProgress;

public class LeagueMessage {

    public static final String BUTTON_ID_PREFIX = "lol";
    private static final String UNAVAILABLE = "League data is not available right now. Try again in a few minutes.";
    private static final String PREPARING = "Statistics are being prepared for this filter.";
    private static final int TIER_LIST_PAGE = 100;
    private static final int MATCHUP_PAGE = 100;

    private record ChampionRow(int championId, long games, long wins, double pickrate, Double banrate) {
        private double winrate() {
            return games == 0 ? 0 : wins * 100.0 / games;
        }
    }

    private static Object[] build(String userId, Summoner summoner, String puuid, LeagueMessageParameter parameter) {
        MessageEmbed embed = null;
        List<MessageTopLevelComponent> components = new ArrayList<>();
        switch (parameter.getMessageType()) {
            case PROFILE:
                Summoner profile = getProfile(summoner, parameter);
                embed = getSummonerEmbed(profile, parameter).build();
                components = getSummonerButtons(profile, userId, parameter);
                break;
            case LIVEGAME:
                Summoner player = LeagueGraph.get(SummonerQueries.liveGame(summoner.getPuuid()));
                LiveGame liveGame = player == null ? null : player.getLiveGame();
                List<LiveGameParticipant> users = liveGame == null || liveGame.getParticipants() == null
                    ? List.of() : liveGame.getParticipants();
                StringSelectMenu menu = LeagueMessage.getLivegameMenu(summoner, users);

                embed = LeagueMessage.getLivegameEmbed(summoner, liveGame, users).build();
                components = new ArrayList<>(composeButtons(summoner, userId != null ? userId : null, new LeagueMessageParameter(LeagueMessageType.LIVEGAME)));
                if (menu != null) 
                    components.add(0, ActionRow.of(menu));
                
                break;
            case OPGG:
                List<Match> matches = getOpggMatches(summoner, parameter);
                Match selectedMatch = getSelectedOpggMatch(parameter);
                if (selectedMatch != null)
                    embed = getOpggEmbedMatch(summoner, selectedMatch).build();
                else
                    embed = getOpggEmbed(summoner, matches).build();
                components = getOpggButtons(summoner, userId, parameter, matches, selectedMatch);
                break;
            case OVERVIEW:
            case MATCHUP:
            case OVERVIEW_CHAMPIONS:
            case OVERVIEW_OPGG:
                embed = buildEmbedChampion(userId, summoner, puuid, parameter);
                components = getChampionButtons(userId, summoner, parameter);
                break;
            case CHAMPIONS_BY_WINRATE:
            case CHAMPIONS_BY_PICKRATE:
            case CHAMPIONS_BY_BANRATE:
                embed = buildEmbedChampions(parameter);
                components = getChampionsButtons(parameter);
                break;
            default:
                break;
        }
        return new Object[]{embed, components};     
    }

    private static List<MessageTopLevelComponent> getChampionsButtons(LeagueMessageParameter parameter) {
        List<MessageTopLevelComponent> rows = new ArrayList<>();
    
        Button winrate = Button.primary("lol-type-" + LeagueMessageType.CHAMPIONS_BY_WINRATE,  "Winrate");
        Button pickrate = Button.primary("lol-type-" + LeagueMessageType.CHAMPIONS_BY_PICKRATE, "Pickrate");
        Button banrate = Button.primary("lol-type-" + LeagueMessageType.CHAMPIONS_BY_BANRATE,  "Banrate");
    
        String stateKey = parameter.toFilter().toStateKey();
        Button left = Button.primary(BUTTON_ID_PREFIX + "-leftpage-"  + parameter.getOffset() + "-" + stateKey, " ").withEmoji(CustomEmojiHandler.getRichEmoji("leftarrow"));
        Button right = Button.primary(BUTTON_ID_PREFIX + "-rightpage-" + parameter.getOffset() + "-" + stateKey, " ").withEmoji(CustomEmojiHandler.getRichEmoji("rightarrow"));
        if (parameter.getOffset() <= 0) left = left.asDisabled();
    
        List<SelectOption> tierOptions = new ArrayList<>();
        tierOptions.add(SelectOption.of("All", LeagueConstants.ALL).withDefault(parameter.getRank() == null));
        for (TierType tier : TierType.values()) {
            tierOptions.add(SelectOption.of(tier.name(), tier.name())
                .withEmoji(CustomEmojiHandler.getRichEmoji(tier.name()))
                .withDefault(parameter.getRank() == tier));
        }
    
        List<SelectOption> shardOptions = new ArrayList<>();
        for (LeagueShard shard : LeagueShardUtils.getActives()) {
            RichCustomEmoji emoji = CustomEmojiHandler.getRichEmoji(shard.getRealmValue().toUpperCase() + "_server");
            SelectOption opt = SelectOption.of(shard.name(), shard.name()).withDefault(parameter.getRegion() == shard);
            shardOptions.add(emoji != null ? opt.withEmoji(emoji) : opt);
        }
    
        switch (parameter.getMessageType()) {
            case CHAMPIONS_BY_PICKRATE -> pickrate = pickrate.withStyle(ButtonStyle.SUCCESS);
            case CHAMPIONS_BY_BANRATE -> banrate = banrate.withStyle(ButtonStyle.SUCCESS);
            default -> winrate = winrate.withStyle(ButtonStyle.SUCCESS);
        }
    
        rows.add(LeagueMessageUtils.getOpggQueueTypeButtons(ButtonStyle.SECONDARY, parameter.getQueueType()));
        if (parameter.getQueueType() == null || GameQueueTypeUtils.hasLane(parameter.getQueueType()))
            rows.add(LeagueMessageUtils.getLaneComponents(parameter.getLaneType()));
        rows.add(ActionRow.of(
            StringSelectMenu.create(BUTTON_ID_PREFIX + "-tier")
                .setPlaceholder("Rank")
                .setMaxValues(1)
                .addOptions(tierOptions).build()
            )
        );
        rows.add(ActionRow.of(
            StringSelectMenu.create(BUTTON_ID_PREFIX + "-shard")
                .setPlaceholder("Region")
                .setMinValues(0)
                .setMaxValues(1)
                .addOptions(shardOptions)
                .build()
            )
        );
        rows.add(ActionRow.of(left, right, winrate, pickrate, banrate));
    
        return rows;
    }

    private static MessageEmbed buildEmbedChampions(LeagueMessageParameter parameter) {
        EmbedBuilder  eb   = new EmbedBuilder();
        StringBuilder desc = new StringBuilder();
    
        int pageSize  = parameter.getMessageType().getPageItem();
        LaneType lane = parameter.getLaneType();
        int opponent  = parameter.getOpponent();
    
        if (parameter.getPatch()     != null) desc.append("Patch `").append(parameter.getPatch()).append("`\n");
        if (parameter.getRegion()    != null) desc.append(LeagueShardUtils.getRegionFlag(parameter.getRegion())).append(" ").append(parameter.getRegion()).append("\n");
        if (parameter.getRank()      != null) desc.append(CustomEmojiHandler.getFormattedEmoji(parameter.getRank().toString())).append(" ").append(SafJNest.capitalize(parameter.getRank().toString())).append("\n");
        if (parameter.getQueueType() != null) desc.append(GameQueueTypeUtils.getMapEmoji(parameter.getQueueType())).append(" ").append(GameQueueTypeUtils.prettyName(parameter.getQueueType())).append("\n");
        if (parameter.getLaneType()  != null) desc.append(LaneTypeUtils.getLaneTypeEmoji(lane)).append(" ").append(LaneTypeUtils.getPrettyName(lane)).append("\n");
        if (opponent != 0) {
            StaticChampion opponentChampion = ChampionUtils.getChampion(opponent);
            if (opponentChampion != null)
                desc.append("Against ").append(CustomEmojiHandler.getFormattedEmoji(opponentChampion.getName())).append(" ").append(opponentChampion.getName()).append("\n");
        }
    
        desc.append("\n");
    
        TierList tierList = getTierList(parameter);
        List<ChampionRow> champions = opponent != 0 ? getOpponentRows(parameter, tierList) : getChampionRows(tierList);
        Comparator<ChampionRow> comparator = switch (parameter.getMessageType()) {
            case CHAMPIONS_BY_PICKRATE -> Comparator.comparingDouble(row -> opponent != 0 ? row.games() : row.pickrate());
            case CHAMPIONS_BY_BANRATE -> Comparator.comparingDouble(row -> row.banrate() == null ? 0 : row.banrate());
            default -> Comparator.comparingDouble(ChampionRow::winrate);
        };

        List<ChampionRow> filtered = champions.stream()
            .filter(row -> row.games() > 0)
            .sorted(comparator.reversed())
            .toList();

        int offset = Math.max(0, parameter.getOffset());
        if (offset >= filtered.size() && !filtered.isEmpty())
            offset = ((filtered.size() - 1) / pageSize) * pageSize;
        parameter.setOffset(offset);

        filtered.stream()
            .skip(offset)
            .limit(pageSize)
            .forEach(row -> {
                StaticChampion champion = ChampionUtils.getChampion(row.championId());
        
                if (champion == null) {
                    desc.append(row.championId()).append("\n");
                    return;
                }

                desc.append(CustomEmojiHandler.getFormattedEmoji(champion.getName()))
                    .append(" **").append(champion.getName()).append("**: ")
                    .append(row.games()).append(" games\n")
                    .append("`Winrate ").append(String.format("%.2f%%", row.winrate()));

                if (opponent == 0)
                    desc.append(" | Pickrate ").append(String.format("%.2f%%", row.pickrate()));

                desc.append(" | Banrate ").append(row.banrate() == null ? "—" : String.format("%.2f%%", row.banrate()))
                    .append("`\n");
            }
        );

        if (filtered.isEmpty())
            desc.append(tierList != null && tierList.getStatus() != ResourceStatus.READY ? PREPARING : "Not enough data for this filter.");
        
        int total   = filtered.size();
        int pages   = Math.max(1, (int) Math.ceil((double) total / pageSize));
        int curPage = offset / pageSize + 1;
    
        eb.setColor(Bot.getColor());
        eb.setTitle("Champion Tier List");
        eb.setDescription(desc.toString());
        eb.setFooter("Page " + curPage + " / " + pages + " · " + total + " champions");
    
        return eb.build();
    }

    private static TierList getTierList(LeagueMessageParameter parameter) {
        TierListFilter filter = TierListFilter.newBuilder()
            .queue(parameter.getQueueType())
            .patch(parameter.getPatch())
            .rank(parameter.getRank())
            .region(parameter.getRegion())
            .build();
        TierListSelection selection = TierListSelection.newBuilder().lane(parameter.getLaneType()).build();

        TierList list = LeagueGraph.get(ChampionQueries.tierList(filter, selection, 1, TIER_LIST_PAGE));
        if (list == null || list.getChampions() == null) return list;

        List<TierListEntry> entries = new ArrayList<>(list.getChampions().getEntries());
        for (int page = 2; page <= list.getChampions().getTotalPages(); page++) {
            TierList next = LeagueGraph.get(ChampionQueries.tierList(filter, selection, page, TIER_LIST_PAGE));
            if (next == null || next.getChampions() == null) break;
            entries.addAll(next.getChampions().getEntries());
        }
        list.getChampions().setEntries(entries);

        return list;
    }

    private static List<ChampionRow> getChampionRows(TierList list) {
        Map<Integer, ChampionRow> rows = new LinkedHashMap<>();
        if (list == null || list.getChampions() == null) return List.of();

        for (TierListEntry entry : list.getChampions().getEntries()) {
            ChampionRow row = new ChampionRow(entry.getChampionId(), entry.getGames(), entry.getWins(),
                number(entry.getPickrate()), entry.getBanrate());
            rows.merge(row.championId(), row, (left, right) -> new ChampionRow(left.championId(), left.games() + right.games(),
                left.wins() + right.wins(), left.pickrate() + right.pickrate(), left.banrate()));
        }

        return List.copyOf(rows.values());
    }

    private static List<ChampionRow> getOpponentRows(LeagueMessageParameter parameter, TierList list) {
        ChampionStatisticsFilter filter = ChampionStatisticsFilter.newBuilder()
            .queue(parameter.getQueueType())
            .patch(parameter.getPatch())
            .rank(parameter.getRank())
            .region(parameter.getRegion())
            .lane(parameter.getLaneType())
            .build();

        Map<Integer, Double> banrates = new HashMap<>();
        for (ChampionRow row : getChampionRows(list))
            banrates.put(row.championId(), row.banrate());

        Map<Integer, ChampionRow> rows = new LinkedHashMap<>();
        List<ChampionRelation> matchups;
        int offset = 0;
        do {
            Champion champion = LeagueGraph.get(ChampionQueries.matchups(parameter.getOpponent(), filter, offset));
            matchups = champion == null || champion.getStatistics() == null || champion.getStatistics().getMatchups() == null
                ? List.of() : champion.getStatistics().getMatchups();

            for (ChampionRelation matchup : matchups) {
                long games = matchup.getStatistics().getGames();
                long wins = games - matchup.getStatistics().getWins();
                ChampionRow row = new ChampionRow(matchup.getChampionId(), games, wins, 0, banrates.get(matchup.getChampionId()));
                rows.merge(row.championId(), row, (left, right) -> new ChampionRow(left.championId(), left.games() + right.games(),
                    left.wins() + right.wins(), 0, left.banrate()));
            }
            offset += MATCHUP_PAGE;
        } while (matchups.size() == MATCHUP_PAGE);

        return List.copyOf(rows.values());
    }

    private static List<Match> getOpggMatches(Summoner summoner, LeagueMessageParameter parameter) {
        boolean refreshed = summoner.getNextRefreshAt() != null && summoner.getNextRefreshAt() > System.currentTimeMillis();
        if (parameter.getOffset() == 0 && parameter.getSelectedMatchId() == null && !refreshed)
            LeagueGraph.refresh(summoner.getPuuid(), summoner.getRegion());

        ProfileFilter filter = ProfileFilter.newBuilder().queue(parameter.getQueueType()).season(MatchSeason.ALL).build();
        MatchPage page = getMatches(summoner.getPuuid(), filter, parameter);

        return page == null || page.getItems() == null ? List.of() : page.getItems();
    }

    private static MatchPage getMatches(String puuid, ProfileFilter filter, LeagueMessageParameter parameter) {
        int limit = parameter.getMessageType().getPageItem();
        Summoner summoner = LeagueGraph.get(MatchQueries.history(puuid, filter, parameter.getOffset(), limit));

        return summoner == null ? null : summoner.getMatches();
    }

    private static Match getSelectedOpggMatch(LeagueMessageParameter parameter) {
        if (parameter.getSelectedMatchId() == null) return null;
        MatchLookup lookup = LeagueGraph.get(MatchQueries.match(parameter.getSelectedMatchId()));

        return lookup == null ? null : lookup.getMatch();
    }

    private static Summoner getProfile(Summoner summoner, LeagueMessageParameter parameter) {
        Summoner profile = LeagueGraph.get(SummonerQueries.profile(summoner.getPuuid(), profileFilter(parameter)));

        return profile == null ? summoner : profile;
    }

    private static ProfileFilter profileFilter(LeagueMessageParameter parameter) {
        Filter filter = parameter.toFilter();
        ProfileFilter.Builder profile = ProfileFilter.newBuilder()
            .queue(filter.queue())
            .lane(filter.lane())
            .patch(filter.patch())
            .championId(filter.champion() == 0 ? null : filter.champion());

        if (filter.timeStart() == 0 && filter.timeEnd() == 0)
            return profile.season(MatchSeason.ALL).build();

        return profile
            .timeStart(filter.timeStart() == 0 ? null : (double) filter.timeStart())
            .timeEnd(filter.timeEnd() == 0 ? null : (double) filter.timeEnd())
            .build();
    }

    @SuppressWarnings("unchecked")
    public static void send(InteractionHook hook, String userId, Summoner summoner, String puuid, LeagueMessageParameter parameter) {
        Object[] built;
        try {
            built = build(userId, summoner, puuid, parameter);
        } catch (GraphQLException failure) {
            BotLogger.error("GraphQL failed for " + parameter.getMessageType() + ": " + failure.getMessage());
            hook.editOriginal(UNAVAILABLE).queue();
            return;
        }
        MessageEmbed embed = (MessageEmbed) built[0];
        List<MessageTopLevelComponent> components = (List<MessageTopLevelComponent>) built[1];
        hook.editOriginalEmbeds(embed).setContent(null).setComponents(components).queue();
    }

    @SuppressWarnings("unchecked")
    public static void send(CommandEvent event, String userId, Summoner summoner, String puuid, LeagueMessageParameter parameter) {
        Object[] built;
        try {
            built = build(userId, summoner, puuid, parameter);
        } catch (GraphQLException failure) {
            BotLogger.error("GraphQL failed for " + parameter.getMessageType() + ": " + failure.getMessage());
            event.reply(UNAVAILABLE);
            return;
        }
        MessageEmbed embed = (MessageEmbed) built[0];
        List<MessageTopLevelComponent> components = (List<MessageTopLevelComponent>) built[1];
        event.getChannel().sendMessageEmbeds(embed).setComponents(components).queue();
    }

    public static List<MessageTopLevelComponent> composeButtons(Summoner s, String user_id, LeagueMessageParameter parameter) {
        Button left = Button.primary(BUTTON_ID_PREFIX + "-left", " ").withEmoji(CustomEmojiHandler.getRichEmoji("leftarrow"));
        Button right = Button.primary(BUTTON_ID_PREFIX + "-right", " ").withEmoji(CustomEmojiHandler.getRichEmoji("rightarrow"));
        Button refresh = Button.primary(BUTTON_ID_PREFIX + "-refresh", " ").withEmoji(CustomEmojiHandler.getRichEmoji("refresh"));

        Button profile = Button.primary(BUTTON_ID_PREFIX + "-type-profile", " ").withEmoji(CustomEmojiHandler.getRichEmoji("user"));
        Button opgg = Button.primary(BUTTON_ID_PREFIX + "-type-opgg", " ").withEmoji(CustomEmojiHandler.getRichEmoji("list2"));
        Button livegame = Button.primary(BUTTON_ID_PREFIX + "-type-livegame", " ").withEmoji(CustomEmojiHandler.getRichEmoji("game"));
        Button champ = Button.primary(BUTTON_ID_PREFIX + "-type-overview", " ").withEmoji(CustomEmojiHandler.getRichEmoji("graph"));

        switch (parameter.getMessageType()) {
            case PROFILE:
                profile = profile.asDisabled().withStyle(ButtonStyle.SUCCESS);
                break;
            case OPGG:
                opgg = opgg.withStyle(ButtonStyle.SUCCESS);
                break;
            case LIVEGAME:
                livegame = livegame.asDisabled().withStyle(ButtonStyle.SUCCESS);
                break;
            default:
                break;
        }

        String centerName = parameter.getMessageType() == LeagueMessageType.OPGG
            ? getRiotId(s)
            : getGameName(s);
        Button center = Button.primary(BUTTON_ID_PREFIX + "-center-" + s.getPuuid() + "#" + s.getRegion().name(), centerName);
        center = center.asDisabled();

        if (user_id != null && LeagueHandler.getNumberOfProfile(user_id) > 1) 
            return List.of(ActionRow.of(profile, opgg, livegame, champ), ActionRow.of(left, center, right, refresh));
        return List.of(ActionRow.of(profile, opgg, livegame, champ), ActionRow.of(center, refresh));
    }

//     ▄████████ ███    █▄    ▄▄▄▄███▄▄▄▄     ▄▄▄▄███▄▄▄▄    ▄██████▄  ███▄▄▄▄      ▄████████    ▄████████
//    ███    ███ ███    ███ ▄██▀▀▀███▀▀▀██▄ ▄██▀▀▀███▀▀▀██▄ ███    ███ ███▀▀▀██▄   ███    ███   ███    ███
//    ███    █▀  ███    ███ ███   ███   ███ ███   ███   ███ ███    ███ ███   ███   ███    █▀    ███    ███
//    ███        ███    ███ ███   ███   ███ ███   ███   ███ ███    ███ ███   ███  ▄███▄▄▄      ▄███▄▄▄▄██▀
//  ▀███████████ ███    ███ ███   ███   ███ ███   ███   ███ ███    ███ ███   ███ ▀▀███▀▀▀     ▀▀███▀▀▀▀▀
//           ███ ███    ███ ███   ███   ███ ███   ███   ███ ███    ███ ███   ███   ███    █▄  ▀███████████
//     ▄█    ███ ███    ███ ███   ███   ███ ███   ███   ███ ███    ███ ███   ███   ███    ███   ███    ███
//   ▄████████▀  ████████▀   ▀█   ███   █▀   ▀█   ███   █▀   ▀██████▀   ▀█   █▀    ██████████   ███    ███
//                                                                                              ███    ███

    public static EmbedBuilder getSummonerEmbed(Summoner s, LeagueMessageParameter parameter) {
        String authorName = getRiotId(s);

        EmbedBuilder builder = new EmbedBuilder();
        builder.setAuthor(authorName, null, LeagueHandler.getSummonerProfilePic(s));
        builder.setColor(Bot.getColor());
        builder.setThumbnail(LeagueHandler.getSummonerProfilePic(s));

        String description = "Summoner is level **" + s.getLevel() + "** on " + LeagueShardUtils.getRegionFlag(s.getRegion()) + s.getRegion().getRealmValue() + " server.";
        builder.setDescription(description);

        builder.addField("Solo/duo", LeagueHandler.getRankStats(s, GameQueueType.RANKED_SOLO_5X5), true);
        builder.addField("Flex", LeagueHandler.getRankStats(s, GameQueueType.RANKED_FLEX_SR), true);

        String masteryString = "";
        for(int i = 1; i < 4; i++)
            masteryString += LeagueHandler.getMastery(s, i) + "\n";

        builder.addField("Highest Masteries", masteryString, false);
        Statistics statistics = getStatistics(s);
        
        if (statistics == null)  builder.addField("Statistics", PREPARING, false);
        else builder = addLegacyProfileStats(builder, statistics, s, parameter);
        
        builder = LeagueHandler.getActivity(builder, s);

        return builder;
    }

    public static List<MessageTopLevelComponent> getSummonerButtons(Summoner s, String user_id, LeagueMessageParameter parameter) {
        int index = 0;

        List<MessageTopLevelComponent> buttons = new ArrayList<>(composeButtons(s, user_id, parameter));
        if (parameter.getOpggMenu() != null) {
            buttons.add(index, ActionRow.of(parameter.getOpggMenu()));
            index++;
        }
        if (parameter.getLivegameMenu() != null) {
            buttons.add(index, ActionRow.of(parameter.getLivegameMenu()));
            return buttons;
        }

        long[] time = SeasonUtils.getCurrentSplitRange();
        long[] previousTime = SeasonUtils.getPreviousSplitRange();

        Button soloQ = Button.secondary("lol-queue-" + GameQueueType.TEAM_BUILDER_RANKED_SOLO, "Solo/Duo");
        Button flex = Button.secondary("lol-queue-" + GameQueueType.RANKED_FLEX_SR, "Flex");
        Button draft = Button.secondary("lol-queue-" + GameQueueType.TEAM_BUILDER_DRAFT_UNRANKED_5X5, "Draft");
        Button currentModeButton = Button.secondary("lol-queue-" + GameQueueType.CHERRY, "Arena");

        if (parameter.getQueueType() != null) {
            switch (parameter.getQueueType()) {
                case TEAM_BUILDER_RANKED_SOLO:
                    soloQ = soloQ.withStyle(ButtonStyle.SUCCESS);
                    break;
                case RANKED_FLEX_SR:
                    flex = flex.withStyle(ButtonStyle.SUCCESS);
                    break;
                case TEAM_BUILDER_DRAFT_UNRANKED_5X5:
                    draft = draft.withStyle(ButtonStyle.SUCCESS);
                    break;
                case CHERRY:
                case ULTBOOK:
                case SWIFTPLAY:
                    currentModeButton = currentModeButton.withStyle(ButtonStyle.SUCCESS);
                    break;
                default:
                    break;
            }
        }
            
        Button allSeason = Button.secondary("lol-season-all", "General");
        Button currentSplit = Button.secondary("lol-season-current", "Current Split");
        Button previousSplit = Button.secondary("lol-season-previous", "Previous Split");

        if (parameter.getTimeStart() == 0) allSeason = allSeason.withStyle(ButtonStyle.SUCCESS);
        else if (parameter.getTimeStart() == time[0]) currentSplit = currentSplit.withStyle(ButtonStyle.SUCCESS);
        else if (parameter.getTimeStart() == previousTime[0] && parameter.getTimeEnd() == previousTime[1]) previousSplit = previousSplit.withStyle(ButtonStyle.SUCCESS);

        buttons.add(index, ActionRow.of(soloQ, flex, draft, currentModeButton));
        index++;
        buttons.add(index, ActionRow.of(allSeason, currentSplit, previousSplit));
        index++;
        

        return buttons;
    }

//   ▄██████▄     ▄███████▄    ▄██████▄     ▄██████▄
//  ███    ███   ███    ███   ███    ███   ███    ███
//  ███    ███   ███    ███   ███    █▀    ███    █▀
//  ███    ███   ███    ███  ▄███         ▄███
//  ███    ███ ▀█████████▀  ▀▀███ ████▄  ▀▀███ ████▄
//  ███    ███   ███          ███    ███   ███    ███
//  ███    ███   ███          ███    ███   ███    ███
//   ▀██████▀   ▄████▀        ████████▀    ████████▀
//

    private static StringSelectMenu getOpggMenu(Summoner summoner, List<Match> matches, LeagueMessageParameter parameter) {
        ArrayList<SelectOption> options = new ArrayList<>();
        for (Match match : matches) {
            try {
                Participant me = getParticipant(match, summoner);
                if (me == null) continue;

                Emoji icon = ChampionUtils.getEmojiByChampion(me.getChampionId());
                String queueName = GameQueueTypeUtils.prettyName(match.getQueue());
                String label = Math.max(0L, match.getDurationMs().longValue() / 60000L) + " minutes " + queueName;
                StaticChampion champion = ChampionUtils.getChampion(me.getChampionId());
                String championName = champion == null ? String.valueOf(me.getChampionId()) : champion.getName();
                String description = "As " + championName
                        + " (" + me.getKda() + " " + me.getCs() + " CS)";
                String fullGameId = match.getGameId();
                boolean isDefault = parameter.getSelectedMatchId() != null
                        && parameter.getSelectedMatchId().equals(fullGameId);
                SelectOption option = SelectOption.of(label, fullGameId + "#" + summoner.getPuuid())
                        .withDescription(description)
                        .withDefault(isDefault);
                options.add(icon == null ? option : option.withEmoji(icon));
            } catch (Exception ignored) {
            }
        }

        if (options.isEmpty()) return null;
        return StringSelectMenu.create(LeagueMessage.BUTTON_ID_PREFIX + "-opggselect")
                .setPlaceholder("Select a game")
                .setMaxValues(1)
                .addOptions(options)
                .build();
    }

    private static Participant getParticipant(Match match, Summoner summoner) {
        for (Participant participant : getParticipants(match)) {
            if (summoner.getPuuid().equals(participant.getPuuid())) return participant;
        }
        return null;
    }

    private static List<Participant> getParticipants(Match match) {
        return match.getParticipants() == null || match.getParticipants().getNodes() == null
            ? List.of() : match.getParticipants().getNodes();
    }

    private static EmbedBuilder getOpggEmbedMatch(
            EmbedBuilder eb,
            Match match,
            Summoner summoner) {
        Participant me = getParticipant(match, summoner);
        if (me == null) return eb;

        String kda = me.getKda();
        String content = "";
        String date = "<t:" + ((match.getTimeStart().longValue()/1000) + (match.getDurationMs().longValue()/1000)) + ":R>";
        HashMap<Participant, HashMap<String, String>> totalStats = new HashMap<>();
        HashMap<TeamType, HashMap<String, String>> teamStats = new HashMap<>();
        teamStats.put(TeamType.BLUE, new HashMap<>());
        teamStats.put(TeamType.RED, new HashMap<>());
        switch (match.getQueue()){
            case STRAWBERRY:
                content = CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getChampionId())) + " Level: " + 
                        (me.getChampionLevel() != null && me.getChampionLevel() > 0 ? me.getChampionLevel() : 1) +
                        " | " + CustomEmojiHandler.getFormattedEmoji("golds") + me.getGoldEarned() + "\n"
                        + date + " | ** " + LeagueMessageUtils.getFormattedDuration(match.getDurationMs().longValue()) + "**\n"
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getItem0())) + " " 
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getItem1())) + " " 
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getItem2())) + " " 
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getItem3())) + " " 
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getItem4())) + " " 
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getItem5())) + " " 
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getItem6()));
                
                eb.addField("Swarm" + ": " + (me.getWin() ? "WIN" : "LOSE"), content, true);

                String swarmTeam = "";
                for(Participant mt : getParticipants(match))
                    swarmTeam += CustomEmojiHandler.getFormattedEmoji(String.valueOf(mt.getChampionId())) + " Level: " +  
                            (mt.getChampionLevel() != null && mt.getChampionLevel() > 0 ? mt.getChampionLevel() : 1) +
                            " | " + CustomEmojiHandler.getFormattedEmoji("golds") + mt.getGoldEarned() + "\n";

                eb.addField("Swarm Team", swarmTeam, true);
                eb.addBlankField(true);
                break;

            case CHERRY:
                content = CustomEmojiHandler.getFormattedEmoji(ChampionUtils.getChampion(me.getChampionId()).getName()) + kda + "\n"
                        + date + " | **" + LeagueMessageUtils.getFormattedDuration(match.getDurationMs().longValue()) + "**\n"
                        + CustomEmojiHandler.getFormattedEmoji(me.getSummonerSpell1() + "_")
                        + CustomEmojiHandler.getFormattedEmoji("a" + (me.getAugments().size() > 0 ? me.getAugments().get(0) : "0")) + " " 
                        + CustomEmojiHandler.getFormattedEmoji("a" + (me.getAugments().size() > 1 ? me.getAugments().get(1) : "0")) + "\n"
                        + CustomEmojiHandler.getFormattedEmoji(me.getSummonerSpell2() + "_")
                        + CustomEmojiHandler.getFormattedEmoji("a" + (me.getAugments().size() > 2 ? me.getAugments().get(2) : "0")) + " " 
                        + CustomEmojiHandler.getFormattedEmoji("a" + (me.getAugments().size() > 3 ? me.getAugments().get(3) : "0")) + "\n"
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getItem0())) + " " 
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getItem1())) + " " 
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getItem2())) + " " 
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getItem3())) + " " 
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getItem4())) + " " 
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getItem5()));

                eb.addField("ARENA: " + (me.getWin() ? "WIN" : "LOSE"), content, true);

                HashMap<String, ArrayList<String>> prova = new HashMap<>();
                prova.put("teamscuttles", new ArrayList<>());
                prova.put("teamporos", new ArrayList<>());
                prova.put("teamkrugs", new ArrayList<>());
                prova.put("teamminions", new ArrayList<>());
                prova.put("teamsentinels", new ArrayList<>());
                prova.put("teamgromps", new ArrayList<>());
                prova.put("teamraptors", new ArrayList<>());
                prova.put("teamwolves", new ArrayList<>());

                HashMap<Integer, String> positions = new HashMap<>();

                for(Participant mt : getParticipants(match)){
                    StaticChampion champion = ChampionUtils.getChampion(mt.getChampionId());
                    String championName = champion == null ? String.valueOf(mt.getChampionId()) : champion.getName();
                    String name = " **" + getName(mt) + "**";
                    name += getOpggRankIcon(mt);
                    String team = "";
                    switch (mt.getSubTeam()) {
                        case 1:
                            team = "teamporos";
                        break;
                        case 2:
                            team = "teamminions";
                        break;
                        case 3:
                            team = "teamscuttles";
                        break;
                        case 4:
                            team = "teamkrugs";
                        break;
                        case 5:
                            team = "teamraptors";
                        break;
                        case 6:
                            team = "teamsentinels";
                        break;
                        case 7:
                            team = "teamwolves";
                        break;
                        case 8:
                            team = "teamgromps";
                        break;
                    }
                    if (prova.containsKey(team)) prova.get(team).add(CustomEmojiHandler.getFormattedEmoji(championName) + name);
                    positions.put(mt.getSubTeamPlacement(), team);

                    HashMap<String, String> stats = new HashMap<>();
                    stats.put("damageDealt", String.valueOf(mt.getDamage()));
                    if (mt.getDamageTaken() != null) stats.put("damageTaken", String.valueOf(mt.getDamageTaken()));
                    totalStats.put(mt, stats);

                    TeamType currentTeam = me.getSubTeam().equals(mt.getSubTeam()) ? TeamType.BLUE : TeamType.RED;
                    HashMap<String, String> currentStats = teamStats.get(currentTeam);
                    currentStats.put("kills", String.valueOf(KdaUtils.value(mt.getKda(), 0) + getTeamValue(currentStats, "kills")));
                    currentStats.put("damageDealt", String.valueOf(mt.getDamage() + getTeamValue(currentStats, "damageDealt")));
                    if (mt.getDamageTaken() != null)
                        currentStats.put("damageTaken", String.valueOf(mt.getDamageTaken() + getTeamValue(currentStats, "damageTaken")));
                }
                
                String blueTeam = "";
                String redTeam = "";
                for (int j = 1; j <= 8; j++) {
                    String team = positions.get(j);
                    if (team != null && prova.get(team) != null && prova.get(team).size() >= 2) {
                        String space = j % 2 == 0 ? "\n\n" : "\n";
                        if (j <= 4)
                            blueTeam += CustomEmojiHandler.getFormattedEmoji(team) + prova.get(team).get(0) + prova.get(team).get(1) + space;
                        else
                            redTeam += CustomEmojiHandler.getFormattedEmoji(team) + prova.get(team).get(0) + prova.get(team).get(1) + space;
                    }
                }
                HashMap<String, String> arenaPersonalStats = totalStats.get(me);
                int arenaTeamKills = Math.max(1, getTeamValue(teamStats.get(TeamType.BLUE), "kills"));
                String arenaKillParticipation = String.format("%.1f", (double) (KdaUtils.value(me.getKda(), 0) + KdaUtils.value(me.getKda(), 2)) / arenaTeamKills * 100);
                String arenaPersonalStatsText = "**KDA**: " + me.getKda() + " (" + arenaKillParticipation + "% kill participation)\n"
                        + "**Damage Dealt to champion**: " + LeagueMessageUtils.formatNumber(arenaPersonalStats.get("damageDealt")) + " (" + LeagueMessageUtils.getPosition(totalStats, arenaPersonalStats, "damageDealt") + "th in the game)\n"
                        + "**Damage Taken**: " + (arenaPersonalStats.containsKey("damageTaken")
                            ? LeagueMessageUtils.formatNumber(arenaPersonalStats.get("damageTaken")) + " (" + LeagueMessageUtils.getPosition(totalStats, arenaPersonalStats, "damageTaken") + "th in the game)"
                            : "Unavailable") + "\n";
                eb.addField("Personal Stats", arenaPersonalStatsText, false);

                eb.addField("Build", content, false);
                eb.addField("Top 4", blueTeam, true);
                eb.addField("Others", redTeam, true);
                break;

            default:
                if (match.getBans() != null) {
                    teamStats.get(TeamType.BLUE).put("bans", getBans(match.getBans().getBlue()));
                    teamStats.get(TeamType.RED).put("bans", getBans(match.getBans().getRed()));
                }
                for (TeamType team : List.of(TeamType.BLUE, TeamType.RED)) {
                    teamStats.get(team).putIfAbsent("bans", "**Bans**\n");
                    teamStats.get(team).putIfAbsent("champions", "**Picks**\n");
                }

                for (Participant participant : getParticipants(match)) {
                    if (!teamStats.containsKey(participant.getTeam())) continue;

                    HashMap<String, String> currentStats = teamStats.get(participant.getTeam());
                    currentStats.put("kills", String.valueOf(KdaUtils.value(participant.getKda(), 0) + getTeamValue(currentStats, "kills")));
                    currentStats.put("towers", String.valueOf(participant.getTurretKills() + getTeamValue(currentStats, "towers")));
                    currentStats.put("gold", String.valueOf(participant.getGoldEarned() + getTeamValue(currentStats, "gold")));

                    StaticChampion champion = ChampionUtils.getChampion(participant.getChampionId());
                    String championName = champion == null ? String.valueOf(participant.getChampionId()) : champion.getName();
                    String participantName = getName(participant);
                    String participantKda = participant.getKda() + " (" + participant.getCs() + " CS)";
                    String championText = currentStats.get("champions")
                            + CustomEmojiHandler.getFormattedEmoji(championName) + " **" + participantName + "** "
                            + getOpggRankIcon(participant) + "\n" + participantKda + "\n";
                    currentStats.put("champions", championText);

                    HashMap<String, String> stats = new HashMap<>();
                    stats.put("damageDealt", String.valueOf(participant.getDamage()));
                    if (participant.getDamageTaken() != null) stats.put("damageTaken", String.valueOf(participant.getDamageTaken()));
                    stats.put("heal", String.valueOf(participant.getHealing()));
                    stats.put("vision", String.valueOf(participant.getVisionScore()));
                    totalStats.put(participant, stats);
                }

                String blueSide = CustomEmojiHandler.getFormattedEmoji("kda") + getTeamValue(teamStats.get(TeamType.BLUE), "kills")
                        + " ∙ " + CustomEmojiHandler.getFormattedEmoji("tower") + getTeamValue(teamStats.get(TeamType.BLUE), "towers")
                        + " ∙ " + CustomEmojiHandler.getFormattedEmoji("golds2") + " "
                        + LeagueMessageUtils.formatNumber(String.valueOf(getTeamValue(teamStats.get(TeamType.BLUE), "gold"))) + "\n"
                        + teamStats.get(TeamType.BLUE).get("bans") + "\n\n"
                        + teamStats.get(TeamType.BLUE).get("champions");
                String redSide = CustomEmojiHandler.getFormattedEmoji("kda") + getTeamValue(teamStats.get(TeamType.RED), "kills")
                        + " ∙ " + CustomEmojiHandler.getFormattedEmoji("tower") + getTeamValue(teamStats.get(TeamType.RED), "towers")
                        + " ∙ " + CustomEmojiHandler.getFormattedEmoji("golds2") + " "
                        + LeagueMessageUtils.formatNumber(String.valueOf(getTeamValue(teamStats.get(TeamType.RED), "gold"))) + "\n"
                        + teamStats.get(TeamType.RED).get("bans") + "\n\n"
                        + teamStats.get(TeamType.RED).get("champions");

                eb.setDescription((me.getWin() ? "Win" : "Lose") + " as " + CustomEmojiHandler.getFormattedEmoji(getChampionName(me.getChampionId()))
                        + " " + getChampionName(me.getChampionId()) + " in " + (match.getDurationMs().longValue() / 60000) + " minutes\n"
                        + getOpggMatchTitle(match, me));
                eb.addField("Blue Side", blueSide, true);
                eb.addField("Red Side", redSide, true);

                HashMap<String, String> personalStats = totalStats.get(me);
                if (personalStats == null) {
                    personalStats = new HashMap<>();
                    personalStats.put("damageDealt", String.valueOf(me.getDamage()));
                }
                int totalCreeps = me.getCs();
                int defaultTeamKills = Math.max(1, getTeamValue(teamStats.get(me.getTeam()), "kills"));
                String killParticipation = String.format("%.1f", (double) (KdaUtils.value(me.getKda(), 0) + KdaUtils.value(me.getKda(), 2)) / defaultTeamKills * 100);
                String personalStatsText = "**KDA**: " + me.getKda() + " (" + killParticipation + "% kill participation)\n"
                        + "**CS**: " + totalCreeps + " (" + String.format("%.1f", totalCreeps / Math.max(1.0, match.getDurationMs().longValue() / 60000.0)) + " CS/min)\n"
                        + "**Vision Score**: " + me.getVisionScore() + " (" + me.getWard() + " wards placed)\n"
                        + "**Damage Dealt to champion**: " + LeagueMessageUtils.formatNumber(personalStats.get("damageDealt"))
                        + " (" + LeagueMessageUtils.getPosition(totalStats, personalStats, "damageDealt") + "th in the game)\n";
                eb.addField("Personal Stats", personalStatsText, false);

                content = CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getSummonerSpell1()) + "_") + getFormattedPrimaryRunes(me) + "\n"
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getSummonerSpell2()) + "_") + getFormattedSecondaryRunes(me) + "\n"
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getRoleQuestId())) + " "
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getItem6())) + " | "
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getItem0())) + " "
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getItem1())) + " "
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getItem2())) + " "
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getItem3())) + " "
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getItem4())) + " "
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getItem5()));
                eb.addField("Build", content, false);
                break;
        }
        return eb;
    }

    private static EmbedBuilder getOpggEmbedMatchPreview(EmbedBuilder eb, Match match, Summoner summoner) {
        Participant me = getParticipant(match, summoner);
        if (me == null) return eb;

        List<String> blue = new ArrayList<>();
        List<String> red = new ArrayList<>();
        for (Participant participant : getParticipants(match)) {
            String participantString = CustomEmojiHandler.getFormattedEmoji(getChampionName(participant.getChampionId()))
                    + " " + participant.getKda();
            if (participant.getTeam() == TeamType.BLUE) blue.add(participantString);
            else if (participant.getTeam() == TeamType.RED) red.add(participantString);
        }

        String kda = me.getKda();
        String date = "<t:" + ((match.getTimeStart().longValue() / 1000) + (match.getDurationMs().longValue() / 1000)) + ":R>";
        switch (match.getQueue()) {
            case STRAWBERRY:
                String swarmContent = CustomEmojiHandler.getFormattedEmoji(getChampionName(me.getChampionId()))
                        + " Level: " + (me.getChampionLevel() != null && me.getChampionLevel() > 0 ? me.getChampionLevel() : 1)
                        + " | " + CustomEmojiHandler.getFormattedEmoji("golds") + me.getGoldEarned() + "\n"
                        + date + " | ** " + LeagueMessageUtils.getFormattedDuration(match.getDurationMs().longValue()) + "**\n"
                        + getSwarmItemsLine(me);
                eb.addField("Swarm: " + (me.getWin() ? "WIN" : "LOSE"), swarmContent, true);

                StringBuilder swarmTeam = new StringBuilder();
                for (Participant participant : getParticipants(match)) {
                    swarmTeam.append(CustomEmojiHandler.getFormattedEmoji(getChampionName(participant.getChampionId())))
                            .append(" Level: ").append(participant.getChampionLevel() != null && participant.getChampionLevel() > 0 ? participant.getChampionLevel() : 1)
                            .append(" | ").append(CustomEmojiHandler.getFormattedEmoji("golds"))
                            .append(participant.getGoldEarned()).append("\n");
                }
                eb.addField("Swarm Team", swarmTeam.toString(), true);
                eb.addBlankField(true);
                break;
            case CHERRY:
                String arenaContent = CustomEmojiHandler.getFormattedEmoji(getChampionName(me.getChampionId())) + kda + "\n"
                        + date + " | **" + LeagueMessageUtils.getFormattedDuration(match.getDurationMs().longValue()) + "**\n"
                        + CustomEmojiHandler.getFormattedEmoji(me.getSummonerSpell1() + "_")
                        + CustomEmojiHandler.getFormattedEmoji("a" + getAugment(me, 0)) + " "
                        + CustomEmojiHandler.getFormattedEmoji("a" + getAugment(me, 1)) + "\n"
                        + CustomEmojiHandler.getFormattedEmoji(me.getSummonerSpell2() + "_")
                        + CustomEmojiHandler.getFormattedEmoji("a" + getAugment(me, 2)) + " "
                        + CustomEmojiHandler.getFormattedEmoji("a" + getAugment(me, 3)) + "\n"
                        + getItemsLine(me);

                Map<String, List<String>> teams = new HashMap<>();
                Map<Integer, String> positions = new HashMap<>();
                for (Participant participant : getParticipants(match)) {
                    String team = getArenaTeam(participant.getSubTeam());
                    if (team.isEmpty()) continue;
                    teams.computeIfAbsent(team, ignored -> new ArrayList<>())
                            .add(CustomEmojiHandler.getFormattedEmoji(getChampionName(participant.getChampionId())));
                    positions.put(participant.getSubTeamPlacement(), team);
                }

                boolean is3v3 = teams.getOrDefault("teamporos", List.of()).size() == 3;
                int spacing = is3v3 ? 3 : 2;
                int teamCount = is3v3 ? 3 : 4;
                StringBuilder blueTeam = new StringBuilder();
                StringBuilder redTeam = new StringBuilder();
                for (int position = 1; position <= 8; position++) {
                    String team = positions.get(position);
                    List<String> champions = teams.get(team);
                    if (champions == null || champions.size() < spacing) continue;
                    String value = String.join("", champions.subList(0, spacing));
                    String space = is3v3 ? "\n" : position % 2 == 0 ? "\n\n" : "\n";
                    if (position <= teamCount) blueTeam.append(CustomEmojiHandler.getFormattedEmoji(team)).append(value).append(space);
                    else redTeam.append(CustomEmojiHandler.getFormattedEmoji(team)).append(value).append(space);
                }

                String cherryTitle = is3v3 ? "ARENA 3v3" : "ARENA";
                eb.addField(cherryTitle + ": " + (me.getWin() ? "WIN" : "LOSE"), arenaContent, true);
                eb.addField(is3v3 ? "Top 3" : "Top 4", blueTeam.toString(), true);
                eb.addField("Others", redTeam.toString(), true);
                break;
            default:
                String matchTitle = getOpggMatchTitle(match, me);
                String normalContent = CustomEmojiHandler.getFormattedEmoji(getChampionName(me.getChampionId())) + kda
                        + " | **Vision: **" + me.getVisionScore() + "\n"
                        + date + " | ** " + LeagueMessageUtils.getFormattedDuration(match.getDurationMs().longValue()) + "**\n"
                        + CustomEmojiHandler.getFormattedEmoji(me.getSummonerSpell1() + "_") + getFormattedPrimaryRunes(me) + "\n"
                        + CustomEmojiHandler.getFormattedEmoji(me.getSummonerSpell2() + "_") + getFormattedSecondaryRunes(me) + "\n"
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getRoleQuestId())) + " "
                        + CustomEmojiHandler.getFormattedEmoji(String.valueOf(me.getItem6())) + " | "
                        + getItemsLine(me);
                eb.addField(matchTitle, normalContent, true);
                eb.addField("Blue Side", String.join("\n", blue), true);
                eb.addField("Red Side", String.join("\n", red), true);
                break;
        }
        return eb;
    }

    private static String getItemsLine(Participant participant) {
        return CustomEmojiHandler.getFormattedEmoji(String.valueOf(participant.getItem0())) + " "
                + CustomEmojiHandler.getFormattedEmoji(String.valueOf(participant.getItem1())) + " "
                + CustomEmojiHandler.getFormattedEmoji(String.valueOf(participant.getItem2())) + " "
                + CustomEmojiHandler.getFormattedEmoji(String.valueOf(participant.getItem3())) + " "
                + CustomEmojiHandler.getFormattedEmoji(String.valueOf(participant.getItem4())) + " "
                + CustomEmojiHandler.getFormattedEmoji(String.valueOf(participant.getItem5()));
    }

    private static String getSwarmItemsLine(Participant participant) {
        return getItemsLine(participant) + " "
                + CustomEmojiHandler.getFormattedEmoji(String.valueOf(participant.getItem6()));
    }

    private static int getAugment(Participant participant, int index) {
        return participant.getAugments() != null && index < participant.getAugments().size() ? participant.getAugments().get(index) : 0;
    }

    private static String getArenaTeam(int subTeam) {
        return switch (subTeam) {
            case 1 -> "teamporos";
            case 2 -> "teamminions";
            case 3 -> "teamscuttles";
            case 4 -> "teamkrugs";
            case 5 -> "teamraptors";
            case 6 -> "teamsentinels";
            case 7 -> "teamwolves";
            case 8 -> "teamgromps";
            default -> "";
        };
    }

    private static String getChampionName(int championId) {
        StaticChampion champion = ChampionUtils.getChampion(championId);
        return champion == null ? String.valueOf(championId) : champion.getName();
    }

    private static String getBans(List<Integer> champions) {
        String banText = "**Bans**\n";
        if (champions != null) for (Integer championId : champions) {
            if (championId == null || championId < 0) banText += CustomEmojiHandler.getFormattedEmoji("0") + " ";
            else banText += ChampionUtils.getFormattedEmojiByChampion(championId) + " ";
        }
        return banText;
    }

    private static String getName(Participant participant) {
        String riotId = getRiotId(participant.getRiotId());
        if (riotId != null) return riotId;
        return participant.getPuuid() == null ? "Unknown" : participant.getPuuid();
    }

    private static String getOpggRankIcon(Participant participant) {
        RankProgress progress = RankProgressUtils.of(participant.getRankProgress());
        if (progress != null && progress.rank != null) return TierDivisionUtils.getFormattedRank(progress.rank, true);
        return LeagueHandler.getRankIcon(LeagueHandler.getRank(participant.getSummoner(), GameQueueType.RANKED_SOLO_5X5));
    }

    private static int getTeamValue(Map<String, String> values, String key) {
        if (values == null) return 0;
        try {
            return Integer.parseInt(values.getOrDefault(key, "0"));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static String getFormattedLpGain(int gain) {
        return (gain > 0 ? "+" : "") + gain + " LP";
    }

    private static boolean isRankedSolo(Match match) {
        return match != null && GameQueueTypeUtils.isRankedSolo(match.getQueue());
    }

    private static String getOpggMatchTitle(Match match, Participant participant) {
        String result = participant.getWin() ? "WIN" : "LOSE";
        String title = GameQueueTypeUtils.prettyName(match.getQueue()) + ": " + result;
        RankProgress progress = RankProgressUtils.of(participant.getRankProgress());
        boolean rankedSolo = isRankedSolo(match);

        if (!RankProgressUtils.hasCurrentSnapshot(progress)) return rankedSolo ? title + " ? LP" : title;
        if (!rankedSolo && progress.gain == null) return title;
        if (RankProgressUtils.isPlacement(progress)) return "Placement: " + result;
        if (rankedSolo && RankProgressUtils.isPromotion(progress))
            return "Promoted to " + TierDivisionUtils.getFormattedRank(progress.rank, true) + " " + progress.lp + "LP";
        if (rankedSolo && RankProgressUtils.isDemotion(progress))
            return "Demoted to " + TierDivisionUtils.getFormattedRank(progress.rank, true) + " " + progress.lp + "LP";
        if (progress.gain == null || progress.gain == 0 && !RankProgressUtils.hasPreviousSnapshot(progress)) return title + " ? LP";
        if (!participant.getWin() && progress.gain == 0) return title + " -0 LP";
        return title + " " + getFormattedLpGain(progress.gain);
    }

    private static String getFormattedPrimaryRunes(Participant p) {
        if (p.getPrimaryRunes() == null || p.getPrimaryRunes().isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        sb.append(CustomEmojiHandler.getFormattedEmoji(LeagueHandler.getFatherRuneById(p.getPrimaryRunes().get(0))));
        for (int i = 1; i < p.getPrimaryRunes().size(); i++) {
            sb.append(CustomEmojiHandler.getFormattedEmoji(String.valueOf(p.getPrimaryRunes().get(i))));
            if (i < 1) sb.append(" ");
        }
        return sb.toString();
    }

    private static String getFormattedSecondaryRunes(Participant p) {
        if (p.getSecondaryRunes() == null || p.getSecondaryRunes().isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        sb.append(CustomEmojiHandler.getFormattedEmoji(LeagueHandler.getFatherRuneById(p.getSecondaryRunes().get(0))));
        for (int i = 1; i < p.getSecondaryRunes().size(); i++) {
            sb.append(CustomEmojiHandler.getFormattedEmoji(String.valueOf(p.getSecondaryRunes().get(i))));
            if (i < 1) sb.append(" ");
        }
        return sb.toString();
    }

    private static EmbedBuilder getOpggEmbed(Summoner summoner, List<Match> matches) {
        LeagueShard shard = summoner.getRegion();
        EmbedBuilder embed = new EmbedBuilder();
        embed.setAuthor(getOpggRiotId(summoner, matches), null, LeagueHandler.getSummonerProfilePic(summoner));
        embed.setColor(Bot.getColor());
        embed.setTitle("Showing matches from " + LeagueShardUtils.getRegionFlag(shard) + " " + shard.getRealmValue());

        for (Match match : matches) {
            try {
                if (getParticipants(match).isEmpty()) continue;
                embed = getOpggEmbedMatchPreview(embed, match, summoner);
            } catch (Exception exception) {
                BotLogger.error("OPGG match rendering failed for " + match.getGameId() + ": " + exception.getMessage());
            }
        }

        if (embed.getFields().isEmpty()) embed.setDescription("No games found");
        return embed;
    }

    private static EmbedBuilder getOpggEmbedMatch(Summoner summoner, Match match) {
        EmbedBuilder embed = new EmbedBuilder();
        embed.setAuthor(getOpggRiotId(summoner, List.of(match)), null, LeagueHandler.getSummonerProfilePic(summoner));
        embed.setColor(Bot.getColor());
        embed.setTitle(GameQueueTypeUtils.prettyName(match.getQueue()));
        return getOpggEmbedMatch(embed, match, summoner);
    }

    private static String getOpggRiotId(Summoner summoner, List<Match> matches) {
        for (Match match : matches) {
            Participant participant = getParticipant(match, summoner);
            String riotId = participant == null ? null : getRiotId(participant.getRiotId());
            if (riotId != null) return riotId;
        }
        return getRiotId(summoner);
    }

    private static String getRiotId(Summoner summoner) {
        String riotId = getRiotId(summoner.getRiotId());
        return riotId == null ? summoner.getPuuid() : riotId;
    }

    private static String getRiotId(RiotId riotId) {
        return riotId == null ? null : riotId.getGameName() + "#" + riotId.getTagLine();
    }

    private static String getGameName(Summoner summoner) {
        return summoner.getRiotId() == null ? summoner.getPuuid() : summoner.getRiotId().getGameName();
    }

    private static List<MessageTopLevelComponent> getOpggButtons(
            Summoner summoner,
            String userId,
            LeagueMessageParameter parameter,
            List<Match> matches,
            Match selected) {
        int index = parameter.getOffset();
        GameQueueType queue = parameter.getQueueType();
        int order = 0;
        Button left = Button.primary(BUTTON_ID_PREFIX + "-leftpage-" + index, " ").withEmoji(CustomEmojiHandler.getRichEmoji("leftarrow"));
        if (index == 0) left = left.asDisabled();
        Button page = Button.primary(BUTTON_ID_PREFIX + "-index-" + index, "Match " + ((index / 5) + 1)).asDisabled();
        Button right = Button.primary(BUTTON_ID_PREFIX + "-rightpage-" + index, " ").withEmoji(CustomEmojiHandler.getRichEmoji("rightarrow"));

        List<MessageTopLevelComponent> buttons = new ArrayList<>(composeButtons(summoner, userId, parameter));
        StringSelectMenu menu = getOpggMenu(summoner, matches, parameter);
        if (menu != null) {
            buttons.add(0, ActionRow.of(menu));
            order++;
        }

        if (parameter.getSelectedMatchId() != null) {
            StringSelectMenu selectedMenu = selected == null ? null : getSelectedMatchMenu(selected);
            if (selectedMenu != null) buttons.add(1, ActionRow.of(selectedMenu));
        } else {
            buttons.add(order, LeagueMessageUtils.getOpggQueueTypeButtons(queue));
        }
        order++;
        buttons.add(order, ActionRow.of(left, page, right));
        return buttons;
    }

    private static StringSelectMenu getSelectedMatchMenu(Match match) {
        ArrayList<SelectOption> options = new ArrayList<>();
        for (Participant participant : getParticipants(match)) {
            if (participant.getPuuid() == null || participant.getPuuid().isBlank() || match.getRegion() == null) continue;
            SelectOption option = SelectOption.of(getName(participant), participant.getPuuid() + "#" + match.getRegion().name());
            Emoji icon = ChampionUtils.getEmojiByChampion(participant.getChampionId());
            options.add(icon == null ? option : option.withEmoji(icon));
        }
        return StringSelectMenu.create(LeagueMessage.BUTTON_ID_PREFIX + "-rankselect")
                .setPlaceholder("Select a summoner")
                .setMaxValues(1)
                .addOptions(options)
                .build();
    }

    public static EmbedBuilder getLivegameEmbed(Summoner summoner, LiveGame game, List<LiveGameParticipant> spectators) {
        String riotId = getRiotId(summoner);
        String gameName = getGameName(summoner);
        if (game == null || Boolean.TRUE.equals(game.getNotInGame()) || spectators == null || spectators.isEmpty()) {
            EmbedBuilder empty = new EmbedBuilder();
            empty.setTitle(gameName + "'s Game");
            empty.setColor(Bot.getColor());
            empty.setThumbnail(LeagueHandler.getSummonerProfilePic(summoner));
            empty.setDescription("This user is not in a game.");
            return empty;
        }
        try {
            EmbedBuilder builder = new EmbedBuilder();
            builder.setAuthor(riotId, null, LeagueHandler.getSummonerProfilePic(summoner));
            builder.setDescription("Currently playing a **" + GameQueueTypeUtils.prettyName(game.getQueue()) + "** started <t:" + (game.getStartedAt().longValue() / 1000) + ":R>");
            builder.setColor(Bot.getColor());
            builder.setThumbnail(LeagueHandler.getSummonerProfilePic(summoner));

            switch (game.getQueue()) {
                case CHERRY:
                    String field1 = "";
                    String field2 = "";
                    int i = 0;

                    for (LiveGameParticipant participant : spectators) {
                        Summoner s = participant.getSummoner();
                        String mastery = LeagueHandler.getMasteryByChamp(s, participant.getChampionId());
                        String stats = LeagueHandler.getRankIcon(LeagueHandler.getRank(s, GameQueueType.RANKED_SOLO_5X5));
                        String sum = " **" + getName(participant) + "**";

                        if (i < 8) field1 += mastery + " " + sum + " " + stats + "\n";
                        else if (i < 16) field2 += mastery + " " + sum + " " + stats + "\n";
                        i++;
                    }
                    builder.addField("1 - 8 Players", field1, false);
                    builder.addField("8 - 16 Players", field2, false);
                    break;

                default:
                    String blueSide = "", redSide = "";
                    String blueBans = "", redBans = "";
                    String entryName = "";

                    if (game.getBans() != null) for (LiveGameBans bans : game.getBans()) {
                        String icons = "";
                        for (int championId : bans.getChampionIds())
                            icons += ChampionUtils.getFormattedEmojiByChampion(championId) + " ";
                        if (bans.getTeam() == TeamType.BLUE) blueBans += icons;
                        else redBans += icons;
                    }

                    for (LiveGameParticipant participant : spectators) {
                        String championIcon = ChampionUtils.getFormattedEmojiByChampion(participant.getChampionId());

                        String stats = CustomEmojiHandler.getFormattedEmoji("unranked") + "\n`Unranked`";
                        Competitive rank = LeagueHandler.getGameRank(participant.getSummoner(), game.getQueue());
                        if (rank != null) {
                            int wins = rank.getWins() == null ? 0 : rank.getWins();
                            int losses = rank.getLosses() == null ? 0 : rank.getLosses();
                            double winrate = wins + losses == 0 ? 0 : wins * 100.0 / (wins + losses);
                            stats = CustomEmojiHandler.getFormattedEmoji(rank.getTier().name()) + "\n`" + TierDivisionUtils.getFormattedRank(TierDivisionUtils.getDivision(rank.getTier(), rank.getDivision()), false) + " " + rank.getLeaguePoints() + "LP \n" + wins + "W/" + losses + "L " + "(" + Math.ceil(winrate) + " WR%)`";
                            entryName = GameQueueTypeUtils.prettyName(rank.getQueue());
                        }

                        String field = championIcon + "**" + getName(participant) + "**" + stats + "\n";

                        if (participant.getTeam() == TeamType.BLUE) blueSide += field;
                        else redSide += field;

                    }

                    builder.addField("Rank queue", "Showing ranks about " + entryName, false);

                    builder.addField("**BLUE SIDE**", "**Bans\n**" + blueBans + "\n\n**Picks**\n" + blueSide, true);
                    builder.addField("**RED SIDE**", "**Bans\n**" + redBans + "\n\n**Picks**\n" + redSide, true);
                    break;
            }

            builder.setFooter("For every gamemode would be use the SoloQ ranked data. Flex would be shown only if the game is a Flex game.");
            return builder;

        } catch (Exception e) {
            EmbedBuilder builder = new EmbedBuilder();
            builder.setTitle(gameName + "'s Game");
            builder.setColor(Bot.getColor());
            builder.setThumbnail(LeagueHandler.getSummonerProfilePic(summoner));
            builder.setDescription("This user is not in a game.");
            return builder;
        }
    }

    public static StringSelectMenu getLivegameMenu(Summoner summoner, List<LiveGameParticipant> spectators) {
        if (spectators == null || spectators.size() == 0) return null;

        ArrayList<SelectOption> options = new ArrayList<>();
        for (LiveGameParticipant participant : spectators) {
            if (participant.getPuuid() == null) continue;
            Emoji icon = ChampionUtils.getEmojiByChampion(participant.getChampionId());
            options.add(SelectOption.of(getName(participant), participant.getPuuid() + "#" + summoner.getRegion().name()).withEmoji(icon));
        }

        return StringSelectMenu.create("rank-select")
                .setPlaceholder("Select a summoner")
                .setMaxValues(1)
                .addOptions(options)
                .build();
    }

    private static String getName(LiveGameParticipant participant) {
        String riotId = getRiotId(participant.getRiotId());
        if (riotId != null) return riotId;
        return participant.getDisplayName() == null ? "Unknown" : participant.getDisplayName();
    }

    private static MessageEmbed buildEmbedChampion(String userId, Summoner summoner, String puuid, LeagueMessageParameter parameter) {
        String riotId = getRiotId(summoner);
        EmbedBuilder eb = new EmbedBuilder();
        if (parameter.isShowChampion()) eb.setThumbnail(ChampionUtils.getChampionProfilePic(parameter.getChampion().getId()));
        else eb.setThumbnail(LeagueHandler.getSummonerProfilePic(summoner));

        eb.setAuthor(riotId, null, LeagueHandler.getSummonerProfilePic(summoner));
        eb.setColor(Bot.getColor());
        switch (parameter.getMessageType()) {
            case OVERVIEW, MATCHUP, OVERVIEW_CHAMPIONS -> {
                Summoner profile = getProfile(summoner, parameter);
                Statistics statistics = getStatistics(profile);
                if (statistics == null) {
                    eb.setDescription(PREPARING);
                } else {
                    switch (parameter.getMessageType()) {
                        case OVERVIEW -> eb = getGenericStats(eb, statistics, profile, parameter);
                        case MATCHUP -> eb = getLegacyMatchups(eb, statistics, profile, parameter);
                        case OVERVIEW_CHAMPIONS -> eb = getLegacyChampions(eb, statistics, profile, parameter);
                        default -> { }
                    }
                }
            }
            case OVERVIEW_OPGG -> {
                eb = getChampionOPGG(eb, summoner, puuid, parameter);
            }
            default -> {
            }
        }
        return eb.build();
    }

    private static List<MessageTopLevelComponent> getChampionButtons(String userId, Summoner summoner, LeagueMessageParameter parameter) {
        StaticChampion champion = parameter.getChampion();
        
        Button left = Button.primary("lol-left", " ").withEmoji(CustomEmojiHandler.getRichEmoji("leftarrow"));
        Button right = Button.primary("lol-right", " ").withEmoji(CustomEmojiHandler.getRichEmoji("rightarrow"));

        Button center = Button.primary("lol-center-" + summoner.getPuuid() + "#" + summoner.getRegion().name(), getGameName(summoner));
        center = center.asDisabled();

        Button settings = Button.primary("lol-change-" + parameter.getChampionId(), " ").withEmoji(CustomEmojiHandler.getRichEmoji("shuffle"));


        Button championButton = Button.secondary("lol-champion-0", " ").withEmoji(CustomEmojiHandler.getRichEmoji("blank")).asDisabled();
        if (champion != null) {
            championButton = Button.secondary("lol-champion-" + champion.getId(), champion.getName()).withEmoji(CustomEmojiHandler.getRichEmoji(champion.getName()));
            championButton = parameter.isShowChampion() ? championButton.withStyle(ButtonStyle.SUCCESS) : championButton;
        }

        Button generic = Button.primary("lol-type-" + LeagueMessageType.OVERVIEW, "Overview");
        Button profile = Button.primary("lol-type-" + LeagueMessageType.PROFILE, " ").withEmoji(CustomEmojiHandler.getRichEmoji("leftarrow"));
        Button matchups = Button.primary("lol-type-" + LeagueMessageType.MATCHUP, "Matchups");
        Button champions = Button.primary("lol-type-" + LeagueMessageType.OVERVIEW_CHAMPIONS, "Champions");
        Button opgg = Button.primary("lol-type-" + LeagueMessageType.OVERVIEW_OPGG, "Opgg");

        switch (parameter.getMessageType()) {
            case OVERVIEW:
                generic = generic.withStyle(ButtonStyle.SUCCESS).asDisabled();
                break;
            case MATCHUP:
                matchups = matchups.withStyle(ButtonStyle.SUCCESS).asDisabled();
                break;
            case OVERVIEW_CHAMPIONS:
                champions = champions.withStyle(ButtonStyle.SUCCESS).asDisabled();
                break;
            case OVERVIEW_OPGG:
                opgg = opgg.withStyle(ButtonStyle.SUCCESS).asDisabled();
                break;
            case PROFILE:
                profile = profile.withStyle(ButtonStyle.SUCCESS).asDisabled();
                break;
            default:
                break;
        }

        Button allSeason = Button.secondary("lol-season-all", "General");
        Button currentSplit = Button.secondary("lol-season-current", "Current Split");
        Button previousSplit = Button.secondary("lol-season-previous", "Previous Split");

        long[] time = SeasonUtils.getCurrentSplitRange();
        long[] previousTime = SeasonUtils.getPreviousSplitRange();

        if (parameter.getTimeStart() == 0) allSeason = allSeason.withStyle(ButtonStyle.SUCCESS);
        else if (parameter.getTimeStart() == time[0]) currentSplit = currentSplit.withStyle(ButtonStyle.SUCCESS);
        else if (parameter.getTimeStart() == previousTime[0] && parameter.getTimeEnd() == previousTime[1]) previousSplit = previousSplit.withStyle(ButtonStyle.SUCCESS);

        List<MessageTopLevelComponent> rows = new ArrayList<>();
        if (parameter.getQueueType() == null || GameQueueTypeUtils.hasLane(parameter.getQueueType())) rows.add(LeagueMessageUtils.getLaneComponents(parameter.getLaneType()));

        rows.add(LeagueMessageUtils.getOpggQueueTypeButtons(ButtonStyle.SECONDARY, parameter.getQueueType()));
        rows.add(ActionRow.of(allSeason, currentSplit, previousSplit));
        rows.add(ActionRow.of(profile, generic, opgg, champions, matchups));


        if (parameter.getMessageType().hasPageButtons()) {
            Button leftPage = Button.secondary("lol-leftpage-" + parameter.getOffset(), "Previous Page");
            Button rightPage = Button.secondary("lol-rightpage-" + parameter.getOffset(), "Next Page");

            if (parameter.getOffset() == 0) 
                leftPage = leftPage.asDisabled();
            
            if (parameter.getMessageType() == LeagueMessageType.OVERVIEW_OPGG) {
                if (userId != null && LeagueHandler.getNumberOfProfile(userId) > 1)
                    center = center.withStyle(ButtonStyle.SUCCESS).asEnabled();
                rows.add(ActionRow.of(center, championButton, settings, leftPage, rightPage));
            }
            else {
                if (userId != null && LeagueHandler.getNumberOfProfile(userId) > 1)
                    rows.add(ActionRow.of(left, center, right, leftPage, rightPage));
                else 
                    rows.add(ActionRow.of(center, leftPage, rightPage));
            }
            return rows;
        }

        if (userId != null && LeagueHandler.getNumberOfProfile(userId) > 1)
            rows.add(ActionRow.of(left, center, right, championButton, settings));
        else 
            rows.add(ActionRow.of(center, championButton, settings));

        return rows;
    }

    private static Statistics getStatistics(Summoner summoner) {
        Statistics statistics = summoner.getStatistics();
        return statistics == null || statistics.getStatus() != ResourceStatus.READY ? null : statistics;
    }

    private static EmbedBuilder addLegacyProfileStats(
        EmbedBuilder builder,
        Statistics statistics,
        Summoner summoner,
        LeagueMessageParameter parameter
    ) {
        if (isEmpty(statistics)) return builder;

        String laneString = formatLegacyLaneStats(statistics.getLanes());
        if (parameter.getQueueType() == null) {
            builder.addField("Games", formatLegacyQueueStats(statistics.getQueues()), true);
            builder.addField("Roles", laneString, true);
        } else {
            builder.addField("Games", laneString, false);
        }

        List<StatisticsScope> champions = sortedStatistics(statistics.getChampions());
        Map<Integer, Mastery> masteries = LeagueHandler.getMastery(summoner);
        StringBuilder championString = new StringBuilder();
        for (int index = 0; index < Math.min(6, champions.size()); index++) {
            championString.append(formatLegacyChampionStat(champions.get(index), masteries.get(champions.get(index).getChampionId())));
        }
        builder.addField("Champions", championString.toString(), false);
        return builder;
    }

    private static String formatLegacyLaneStats(List<StatisticsScope> values) {
        StringBuilder result = new StringBuilder();
        for (StatisticsScope stat : sortedStatistics(values)) {
            LaneType lane = stat.getLane();
            if (lane == null || lane == LaneType.NONE) continue;
            result.append(LaneTypeUtils.getLaneTypeEmoji(lane)).append(" ")
                .append(LaneTypeUtils.getPrettyName(lane)).append(" ")
                .append(formatGames(stat.getTotal()));
        }
        return result.toString();
    }

    private static String formatLegacyQueueStats(List<StatisticsScope> values) {
        StringBuilder result = new StringBuilder();
        List<StatisticsScope> sorted = sortedStatistics(values);
        long otherWins = 0;
        long otherLosses = 0;
        for (int index = 0; index < sorted.size(); index++) {
            StatisticsScope stat = sorted.get(index);
            if (index >= 4) {
                otherWins += stat.getTotal().getWins();
                otherLosses += stat.getTotal().getLosses();
                continue;
            }
            GameQueueType q = displayQueue(stat.getQueue());
            result.append(GameQueueTypeUtils.getMapEmoji(q)).append(" ")
                .append(GameQueueTypeUtils.prettyName(q)).append(" ")
                .append(formatGames(stat.getTotal()));
        }
        if (otherWins > 0 || otherLosses > 0) {
            long otherGames = otherWins + otherLosses;
            result.append(CustomEmojiHandler.getFormattedEmoji("special_mode"))
                .append("Others ").append(otherGames).append(" games\n`(")
                .append(otherWins).append("W/").append(otherLosses).append("L) - ")
                .append(String.format("%.2f", (double) otherWins * 100 / otherGames)).append("% WR`\n");
        }
        return result.toString();
    }

    private static GameQueueType displayQueue(ProfileQueue queue) {
        return switch (queue) {
            case RANKED_SOLO_5X5 -> GameQueueType.TEAM_BUILDER_RANKED_SOLO;
            case RANKED_FLEX_SR -> GameQueueType.RANKED_FLEX_SR;
            case NORMAL_DRAFT -> GameQueueType.TEAM_BUILDER_DRAFT_UNRANKED_5X5;
            case NORMAL_BLIND -> GameQueueType.NORMAL_5V5_BLIND_PICK;
            case ARAM -> GameQueueType.ARAM;
            case CHERRY -> GameQueueType.CHERRY;
            case SWIFTPLAY -> GameQueueType.SWIFTPLAY;
            case URF -> GameQueueType.URF;
            case ULTBOOK -> GameQueueType.ULTBOOK;
            case NEXUS_BLITZ -> GameQueueType.NEXUS_BLITZ;
            case STRAWBERRY -> GameQueueType.STRAWBERRY;
            case SPECIAL -> GameQueueType.ONEFORALL_5X5;
            case OTHER -> GameQueueType.CUSTOM;
        };
    }

    private static List<StatisticsScope> sortedStatistics(List<StatisticsScope> values) {
        List<StatisticsScope> sorted = new ArrayList<>();
        if (values != null) for (StatisticsScope value : values) {
            if (value.getTotal() != null && value.getTotal().getGames() != null && value.getTotal().getGames() > 0) sorted.add(value);
        }
        sorted.sort((left, right) -> {
            int games = Long.compare(right.getTotal().getGames(), left.getTotal().getGames());
            return games != 0 ? games : Double.compare(number(right.getTotal().getWinrate()), number(left.getTotal().getWinrate()));
        });
        return sorted;
    }

    private static boolean isEmpty(Statistics statistics) {
        StatisticsMetrics total = statistics.getTotal();
        return total == null || total.getGames() == null || total.getGames() == 0;
    }

    private static String formatGames(StatisticsMetrics stats) {
        return stats.getGames() + " games\n`(" + stats.getWins() + "W/" + stats.getLosses() + "L) - "
            + format(stats.getWinrate()) + "% WR`\n";
    }

    private static String format(Double value) {
        return String.format("%.2f", number(value));
    }

    private static double number(Double value) {
        return value == null ? 0 : value;
    }

    private static String formatLegacyChampionStat(StatisticsScope stat, Mastery mastery) {
        StaticChampion champion = ChampionUtils.getChampion(stat.getChampionId());
        if (champion == null) return stat.getChampionId() + "\n";
        StatisticsMetrics total = stat.getTotal();
        int level = mastery == null ? 0 : mastery.getLevel();
        return CustomEmojiHandler.getFormattedEmoji("mastery" + Math.min(10, level)) + " "
            + CustomEmojiHandler.getFormattedEmoji(champion.getName()) + " **["
            + level + "]** " + champion.getName() + ": "
            + total.getGames() + " games (" + total.getWins() + "W/" + total.getLosses() + "L) | " + total.getLpGain() + "LP\n"
            + "`Avg. KDA " + format(total.getAverageKills()) + "/"
            + format(total.getAverageDeaths()) + "/" + format(total.getAverageAssists()) + "`\n";
    }

    private static EmbedBuilder getGenericStats(
        EmbedBuilder eb,
        Statistics statistics,
        Summoner summoner,
        LeagueMessageParameter parameter
    ) {
        StatisticsMetrics total = statistics.getTotal();
        if (isEmpty(statistics)) {
            eb.setDescription("Not enough games");
            eb.addField("Last update", formatLastUpdate(statistics.getLastUpdate()), false);
            return eb;
        }

        boolean arena = GameQueueTypeUtils.isCherry(parameter.getQueueType());
        String championString = " with " + sortedStatistics(statistics.getChampions()).size() + " different champions";
        if (parameter.isShowChampion()) {
            StaticChampion champion = ChampionUtils.getChampion(parameter.getChampionId());
            championString = champion == null ? " with " + parameter.getChampionId()
                : " with " + CustomEmojiHandler.getFormattedEmoji(champion.getName()) + " " + champion.getName();
        }
        eb.setDescription(
            "Summoner has played **" + total.getGames() + "** games" + championString
            + "\nA total of **" + SafJNest.getFormattedDurationWithUnits(total.getPlaytime()) + "**\n"
            + formatDate("Oldest game", statistics.getOldestMatchAt())
            + formatDate("Newest game", statistics.getNewestMatchAt() == null ? total.getLastPlayedAt() : statistics.getNewestMatchAt())
        );

        if (!arena) {
            eb.addField("Games", formatLegacyQueueStats(statistics.getQueues()), true);
            eb.addField("Roles", formatLegacyLaneStats(statistics.getLanes()), true);
        }

        if (!parameter.isShowChampion()) {
        List<StatisticsScope> champions = sortedStatistics(statistics.getChampions());
            Map<Integer, Mastery> masteries = LeagueHandler.getMastery(summoner);
            String championStats = champions.stream()
                .limit(6)
                .map(stat -> formatLegacyChampionStat(stat, masteries.get(stat.getChampionId())))
                .collect(Collectors.joining(""));
            eb.addField("Champions", championStats, false);
        }

        String kda = format(total.getAverageKills()) + "/" + format(total.getAverageDeaths())
            + "/" + format(total.getAverageAssists());
        String visionScore = format(total.getAverageVision()) + " VS ("
            + format(total.getAverageWard()) + " placed / " + format(total.getAverageWardKilled()) + " destroyed)";
        String cs = format(total.getAverageCs()) + " (" + format(total.getCsPerMinute()) + " / min)";
        String damage = format(total.getAverageDamage()) + " to champ / "
            + format(total.getAverageDamageBuilding()) + " to buildings";
        String arenaPlacement = "";
        if (arena) {
            arenaPlacement = "1. " + total.getArenaFirst() + " times\n"
                + "2. " + total.getArenaSecond() + " times\n"
                + "3. " + total.getArenaThird() + " times\n"
                + "avg. " + format(total.getAverageArenaPlacement()) + " placement";
        }

        StringBuilder streak = new StringBuilder();
        if (total.getPentas() > 0) streak.append("Pentakills: ").append(total.getPentas()).append("\n");
        if (total.getQuadruples() > 0) streak.append("Quadrakills: ").append(total.getQuadruples()).append("\n");
        if (total.getTriples() > 0) streak.append("Triplakills: ").append(total.getTriples()).append("\n");
        if (total.getDoubles() > 0) streak.append("Doublekills: ").append(total.getDoubles()).append("\n");
        String streakString = streak.toString().trim();
        String performance = (arena ? "**Placement**\n`" + arenaPlacement + "`\n" : "")
            + "**KDA**\n`" + kda + " (" + format(total.getKillParticipation()) + "% kp & "
            + format(total.getDeathShare()) + "% dp)\n"
            + (!streakString.isEmpty() ? streakString + "`\n" : "`")
            + (!arena ? "**Vision Score**\n`" + visionScore + "`\n**CS**\n`" + cs + "`\n" : "")
            + "**Damage**\n`" + damage + "`\n"
            + (!arena ? "**Gold Earned**\n`" + format(total.getAverageGold()) + "`\n" : "");
        eb.addField("Average Performance", performance, false);
        eb.addField("Spell Performance", legacyAbilityStats(total), true);
        eb.addField(" ", legacySpellStats(statistics.getSpellOne() == null ? total.getSpellDCasts() : statistics.getSpellOne(), "d_", "Spell 1"), true);
        eb.addField(" ", legacySpellStats(statistics.getSpellTwo() == null ? total.getSpellFCasts() : statistics.getSpellTwo(), "f_", "Spell 2"), true);
        if (statistics.getPings() != null) addLegacyPingFields(eb, statistics.getPings());
        eb.addField("Last update", formatLastUpdate(statistics.getLastUpdate()), false);
        return eb;
    }

    private static String formatDate(String name, Double time) {
        return time == null ? "" : name + ": <t:" + time.longValue() / 1000 + ":R>\n";
    }

    private static String legacyAbilityStats(StatisticsMetrics total) {
        return CustomEmojiHandler.getFormattedEmoji("q_") + " Ability 1\n`" + total.getQ() + " times`\n"
            + CustomEmojiHandler.getFormattedEmoji("w_") + " Ability 2\n`" + total.getW() + " times`\n"
            + CustomEmojiHandler.getFormattedEmoji("e_") + " Ability 3\n`" + total.getE() + " times`\n"
            + CustomEmojiHandler.getFormattedEmoji("r_") + " Ultimate\n`" + total.getR() + " times`\n";
    }

    private static String legacySpellStats(List<SpellCount> values, String emoji, String name) {
        List<SpellCount> spells = values == null ? List.of() : values;
        long total = spells.stream().mapToLong(SpellCount::getCount).sum();
        List<SpellCount> top = spells.stream()
            .filter(spell -> spell.getSpellId() != 0)
            .sorted(Comparator.comparingLong(SpellCount::getCount).reversed())
            .limit(3)
            .toList();

        StringBuilder result = new StringBuilder(CustomEmojiHandler.getFormattedEmoji(emoji) + " " + name + "\n`");
        result.append(total).append(" times`\n");
        for (SpellCount spell : top) result.append(CustomEmojiHandler.getFormattedEmoji(spell.getSpellId() + "_")).append(" ")
            .append(LeagueHandler.getSpellName(spell.getSpellId())).append("\n`").append(spell.getCount()).append(" times`\n");
        return result.toString();
    }

    private static void addLegacyPingFields(EmbedBuilder eb, List<NamedCount> values) {
        List<NamedCount> sorted = values.stream()
            .filter(ping -> !ping.getName().equals("basic"))
            .sorted(Comparator.comparingLong(NamedCount::getCount).reversed())
            .limit(9)
            .toList();
        StringBuilder[] columns = {new StringBuilder(), new StringBuilder(), new StringBuilder()};
        for (int index = 0; index < sorted.size(); index++) {
            NamedCount ping = sorted.get(index);
            String pingName = "command".equals(ping.getName()) ? "Generic Ping" : Arrays.stream(ping.getName().replace("_", " ").split(" "))
                .map(word -> word.isEmpty() ? "" : Character.toUpperCase(word.charAt(0)) + word.substring(1).toLowerCase())
                .collect(Collectors.joining(" "));
            columns[index / 3].append(CustomEmojiHandler.getFormattedEmoji(ping.getName() + "_ping"))
                .append(" ").append(pingName).append("\n`").append(ping.getCount()).append(" total`\n");
        }
        eb.addField("Pings Usage", columns[0].toString(), true);
        eb.addField(" ", columns[1].toString(), true);
        eb.addField(" ", columns[2].toString(), true);
    }

    private static EmbedBuilder getLegacyMatchups(
        EmbedBuilder eb,
        Statistics statistics,
        Summoner summoner,
        LeagueMessageParameter parameter
    ) {
        if (isEmpty(statistics)) {
            eb.setDescription("Not enough games");
            return eb;
        }
        eb.setDescription("Summoner has played **" + statistics.getTotal().getGames() + "** games with "
            + sortedStatistics(statistics.getChampions()).size() + " different champions");
        ProfileMatchups matchups = LeagueGraph.get(SummonerQueries.matchups(summoner.getPuuid(), profileFilter(parameter), 1)).getMatchups();
        if (matchups != null && matchups.getCombinations() != null)
            eb = LeagueMessageUtils.buildMatchups("matchups", eb, getMatchupResults(matchups));
        return eb;
    }

    private static EmbedBuilder getLegacyChampions(
        EmbedBuilder eb,
        Statistics statistics,
        Summoner summoner,
        LeagueMessageParameter parameter
    ) {
        if (isEmpty(statistics)) {
            eb.setDescription("Not enough games");
            return eb;
        }
        List<StatisticsScope> champions = sortedStatistics(statistics.getChampions());
        int offset = Math.min(Math.max(0, parameter.getOffset()), champions.size());
        Map<Integer, Mastery> masteries = LeagueHandler.getMastery(summoner);
        String championString = champions.stream()
            .skip(offset)
            .limit(10)
            .map(stat -> formatLegacyChampionStat(stat, masteries.get(stat.getChampionId())).trim())
            .collect(Collectors.joining("\n"));
        eb.setDescription("Summoner has played **" + statistics.getTotal().getGames() + "** games with "
            + champions.size() + " different champions\n\n" + championString);
        int pages = (int) Math.ceil((double) champions.size() / 10);
        eb.setFooter("Page " + (parameter.getOffset() / 10 + 1) + " / " + pages);
        return eb;
    }

    private static HashMap<Integer, long[]> getMatchupResults(ProfileMatchups matchups) {
        HashMap<Integer, long[]> result = new HashMap<>();
        for (ProfileMatchupSet combination : matchups.getCombinations()) {
            for (ProfileMatchup matchup : combination.getMatchups()) {
                if (matchup.getChampionId() == null || matchup.getOther()) continue;
                long[] games = result.computeIfAbsent(matchup.getChampionId(), ignored -> new long[2]);
                games[0] += matchup.getStatistics().getWins();
                games[1] += matchup.getStatistics().getLosses();
            }
        }
        return result;
    }

    private static String formatLastUpdate(Double value) {
        if (value == null || value <= 0) return "not available";
        long timestamp = value.longValue() / 1000;
        return "<t:" + timestamp + ":F> (<t:" + timestamp + ":R>)";
    }

    private static EmbedBuilder getChampionOPGG(EmbedBuilder eb, Summoner summoner, String puuid, LeagueMessageParameter parameter) {
        MatchPage page = getMatches(puuid, profileFilter(parameter), parameter);
        if (page != null && page.getItems() != null) for (Match match : page.getItems())
            eb = getOpggEmbedMatchPreview(eb, match, summoner);

        int total = page == null || page.getTotal() == null ? 0 : page.getTotal();
        int pages = (int) Math.ceil((double) total / 5);
        int currentPage = (parameter.getOffset() / 5) + 1;
        eb.setFooter("Page " + currentPage + " / " + pages);
        eb.setThumbnail(null);
        return eb;
    }
}
