package com.safjnest.bot.commands.lol.summoner;

import java.util.ArrayList;
import java.util.Collections;

import com.jagrosh.jdautilities.command.CommandEvent;
import com.jagrosh.jdautilities.command.SlashCommand;
import com.jagrosh.jdautilities.command.SlashCommandEvent;
import com.safjnest.lol.LeagueHandler;
import com.safjnest.lol.message.LeagueMessage;
import com.safjnest.lol.message.LeagueMessageParameter;
import com.safjnest.lol.message.LeagueMessageType;
import com.safjnest.utils.BotCommand;
import com.safjnest.utils.CommandsLoader;

import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.interactions.InteractionContextType;

/**
 * @author <a href="https://github.com/NeutronSun">NeutronSun</a>
 * @since 1.3
 */
public class Summoner extends SlashCommand {
 
    public Summoner(){
        this.name = this.getClass().getSimpleName().replace("Slash", "").toLowerCase();

        BotCommand commandData = CommandsLoader.getCommand(this.name);
        
        this.aliases = commandData.getAliases();
        this.help = commandData.getHelp();
        this.cooldown = commandData.getCooldown();
        this.category = commandData.getCategory();
        this.arguments = commandData.getArguments();

        this.contexts = new InteractionContextType[]{InteractionContextType.GUILD, InteractionContextType.BOT_DM};


        String father = this.getClass().getSimpleName().replace("Slash", "");
        
        ArrayList<SlashCommand> slashCommandsList = new ArrayList<SlashCommand>();
        Collections.addAll(slashCommandsList, new SummonerLink(father), new SummonerProfile(father), new SummonerUnlink(father), new SummonerTrack(father), new SummonerChampion(father), new SummonerOverview(father));
        this.children = slashCommandsList.toArray(new SlashCommand[slashCommandsList.size()]);

        commandData.setThings(this);
    }

	@Override
	protected void execute(SlashCommandEvent event) {

	}

    @Override
    protected void execute(CommandEvent event) {
        String args = event.getArgs();
        com.safjnest.graphql.generated.types.Summoner s = null;
        User theGuy = null;

        if (args.equals("")) theGuy = event.getAuthor();
        else if (event.getMessage().getMentions().getMembers().size() != 0) theGuy = event.getMessage().getMentions().getUsers().get(0);

        s = LeagueHandler.getSummonerByArgs(event);
        if (s == null) {
            event.reply("Couldn't find the specified summoner. Remember to specify the tag or link an account using `/summoner link`");
            return;
        }

        LeagueMessage.send(event, theGuy != null ? theGuy.getId() : null, s, s.getPuuid(), new LeagueMessageParameter(LeagueMessageType.PROFILE));
    }

}
