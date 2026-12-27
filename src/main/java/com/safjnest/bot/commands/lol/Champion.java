package com.safjnest.bot.commands.lol;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jagrosh.jdautilities.command.SlashCommand;
import com.jagrosh.jdautilities.command.SlashCommandEvent;
import com.safjnest.graphql.GraphQLException;
import com.safjnest.graphql.generated.types.ChampionStatistics;
import com.safjnest.graphql.generated.types.ChampionStatisticsFilter;
import com.safjnest.graphql.query.ChampionQueries;
import com.safjnest.lol.LeagueGraph;
import com.safjnest.lol.utils.ChampionUtils;
import com.safjnest.lol.utils.GameQueueTypeUtils;
import com.safjnest.utils.BotCommand;
import com.safjnest.utils.CommandsLoader;
import com.safjnest.utils.SafJNest;

import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.interactions.InteractionContextType;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;
import no.stelar7.api.r4j.pojo.lol.staticdata.champion.StaticChampion;

/**
 * @author <a href="https://github.com/NeutronSun">NeutronSun</a>
 * @since 1.3
 */
public class Champion extends SlashCommand {

    private static final Logger LOG = LoggerFactory.getLogger(Champion.class);

    public Champion() {
        this.name = this.getClass().getSimpleName().replace("Slash", "").toLowerCase();

        BotCommand commandData = CommandsLoader.getCommand(this.name);
        
        this.help = commandData.getHelp();
        this.cooldown = commandData.getCooldown();
        this.category = commandData.getCategory();

        this.contexts = new InteractionContextType[]{InteractionContextType.GUILD, InteractionContextType.BOT_DM};
        
        this.options = List.of(
            new OptionData(OptionType.STRING, "champion", "Champion Name", true).setAutoComplete(true),
            new OptionData(OptionType.STRING, "role", "Champion Role", false)
                .addChoice("Top", LaneType.TOP.name())
                .addChoice("Jungle", LaneType.JUNGLE.name())
                .addChoice("Mid", LaneType.MID.name())
                .addChoice("ADC", LaneType.BOT.name())
                .addChoice("Support", LaneType.UTILITY.name()),
            new OptionData(OptionType.STRING, "queue", "Queue", false)
                .addChoice("Ranked Solo/Duo", GameQueueType.TEAM_BUILDER_RANKED_SOLO.name())
                .addChoice("Ranked Flex", GameQueueType.RANKED_FLEX_SR.name())
                .addChoice("Draft Pick", GameQueueType.TEAM_BUILDER_DRAFT_UNRANKED_5X5.name())
                .addChoice("ARAM", GameQueueType.ARAM.name())
                .addChoice("Arena", GameQueueType.CHERRY.name())
        );

        commandData.setThings(this);
    }

    @Override
    protected void execute(SlashCommandEvent event) {
        event.deferReply(false).queue();

        StaticChampion champion = getChampion(event.getOption("champion").getAsString());
        if (champion == null) {
            event.getHook().editOriginal("Cannot find the champion you are looking for.").queue();
            return;
        }

        GameQueueType queue = event.getOption("queue", GameQueueType.TEAM_BUILDER_RANKED_SOLO,
            option -> GameQueueType.valueOf(option.getAsString()));
        LaneType role = event.getOption("role", option -> LaneType.valueOf(option.getAsString()));

        try {
            if (!GameQueueTypeUtils.hasLane(queue))
                role = null;
            else if (role == null)
                role = getPrimaryRole(champion.getId(), queue);

            ChampionStatisticsFilter filter = ChampionStatisticsFilter.newBuilder().queue(queue).lane(role).build();
            ChampionStatistics statistics = getStatistics(LeagueGraph.get(ChampionQueries.build(champion.getId(), filter)));
            MessageEmbed embed = ChampionEmbed.render(champion, queue, role, statistics);

            event.getHook().editOriginalEmbeds(embed).queue(null,
                failure -> replyFailure(event, champion.getId(), queue, "send_embed", failure));
        } catch (GraphQLException failure) {
            replyFailure(event, champion.getId(), queue, failure.getType().name().toLowerCase(Locale.ROOT), failure);
        } catch (RuntimeException failure) {
            replyFailure(event, champion.getId(), queue, "render_embed", failure);
        }
    }

    private LaneType getPrimaryRole(int championId, GameQueueType queue) {
        ChampionStatisticsFilter filter = ChampionStatisticsFilter.newBuilder().queue(queue).build();
        ChampionStatistics statistics = getStatistics(LeagueGraph.get(ChampionQueries.lanes(championId, filter)));
        if (statistics == null || statistics.getLanes() == null)
            return null;

        LaneType primary = null;
        long mostGames = 0;
        for (ChampionStatistics lane : statistics.getLanes()) {
            Long games = lane.getTotal().getGames();
            if (games == null || games <= mostGames)
                continue;

            primary = lane.getLane();
            mostGames = games;
        }

        return primary;
    }

    private ChampionStatistics getStatistics(com.safjnest.graphql.generated.types.Champion champion) {
        return champion == null ? null : champion.getStatistics();
    }

    private void replyFailure(SlashCommandEvent event, int champion, GameQueueType queue, String code, Throwable failure) {
        LOG.warn("[ChampionDiscord] champion={} queue={} code={}", champion, queue, code, failure);
        event.getHook().editOriginal("Champion data could not be loaded (" + code + ").").queue();
    }

    private StaticChampion getChampion(String name) {
        String championName = SafJNest.findSimilarWord(name, new ArrayList<>(ChampionUtils.getChampionsNames()));
        return ChampionUtils.getChampion(championName);
    }
}
