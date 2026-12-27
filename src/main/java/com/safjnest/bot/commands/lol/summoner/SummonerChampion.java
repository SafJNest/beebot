package com.safjnest.bot.commands.lol.summoner;

import java.util.Arrays;

import com.jagrosh.jdautilities.command.CommandEvent;
import com.jagrosh.jdautilities.command.SlashCommand;
import com.jagrosh.jdautilities.command.SlashCommandEvent;
import com.safjnest.bot.cache.managers.UserCache;
import com.safjnest.lol.LeagueHandler;
import com.safjnest.graphql.generated.types.Summoner;
import com.safjnest.lol.message.LeagueMessage;
import com.safjnest.lol.message.LeagueMessageParameter;
import com.safjnest.lol.message.LeagueMessageType;
import com.safjnest.lol.utils.LeagueShardUtils;
import com.safjnest.utils.BotCommand;
import com.safjnest.utils.CommandsLoader;

import net.dv8tion.jda.api.interactions.InteractionContextType;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;

/**
 * @author <a href="https://github.com/NeutronSun">NeutronSun</a>
 * @since 1.3
 */
public class SummonerChampion extends SlashCommand {
    
    /**
     * Constructor
     */
    public SummonerChampion(String father){
      this.name = this.getClass().getSimpleName().replace("Slash", "").replace(father, "").toLowerCase();

      BotCommand commandData = CommandsLoader.getCommand(father).getChild(this.name);
      
      this.help = commandData.getHelp();
      this.cooldown = commandData.getCooldown();
      this.category = commandData.getCategory();

      this.contexts = new InteractionContextType[]{InteractionContextType.GUILD, InteractionContextType.BOT_DM};

      this.options = Arrays.asList(
          new OptionData(OptionType.STRING, "summoner", "Name and tag of the summoner you want to link", false).setAutoComplete(true),
          LeagueShardUtils.getAsOptions()
      );
      commandData.setThings(this);
    }

  @Override
	protected void execute(SlashCommandEvent event) {
    event.deferReply().queue();
    Summoner summoner = LeagueHandler.getSummonerByArgs(event);
    if (summoner == null) {
      event.getHook().editOriginal("Couldn't find the specified summoner. Remember to specify the tag or link an account using `/summoner link`").queue();
      return;
    }

    String userId = UserCache.getUser(event.getUser().getId()).getRiotAccounts().get(summoner.getPuuid()) != null ? event.getUser().getId() : null;
    LeagueMessage.send(event.getHook(), userId, summoner, summoner.getPuuid(), new LeagueMessageParameter(LeagueMessageType.OVERVIEW_CHAMPIONS));
	}

  @Override
	protected void execute(CommandEvent event) {
    Summoner summoner = LeagueHandler.getSummonerByArgs(event);
    if (summoner == null) {
      event.reply("Couldn't find the specified summoner. Remember to specify the tag or link an account using `/summoner link`");
      return;
    }

    String userId = UserCache.getUser(event.getAuthor().getId()).getRiotAccounts().get(summoner.getPuuid()) != null ? event.getAuthor().getId() : null;
    LeagueMessage.send(event, userId, summoner, summoner.getPuuid(), new LeagueMessageParameter(LeagueMessageType.OVERVIEW_CHAMPIONS));
	}

}
