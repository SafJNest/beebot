package com.safjnest.bot.commands.audio.play;

import java.util.ArrayList;

import com.jagrosh.jdautilities.command.SlashCommand;
import com.jagrosh.jdautilities.command.SlashCommandEvent;
import com.safjnest.utils.BotCommand;
import com.safjnest.utils.CommandsLoader;

/**
 * @author <a href="https://github.com/NeutronSun">NeutronSun</a>
 * 
 * @since 1.1
 */
public class Play extends SlashCommand{

    public Play(boolean music, boolean sounds) {
        this.name = this.getClass().getSimpleName().replace("Slash", "").toLowerCase();

        BotCommand commandData = CommandsLoader.getCommand(this.name);
        
        this.aliases = commandData.getAliases();
        this.help = commandData.getHelp();
        this.cooldown = commandData.getCooldown();
        this.category = commandData.getCategory();
        this.arguments = commandData.getArguments();


        String father = this.getClass().getSimpleName().replace("Slash", "");
        ArrayList<SlashCommand> commands = new ArrayList<>();
        if (sounds)
            commands.add(new PlaySound(father));
        if (music)
            commands.add(new PlayYoutube(father));
        this.children = commands.toArray(new SlashCommand[0]);

        commandData.getChildren().removeIf(child -> !child.isSlash());
        commandData.setThings(this);
    }

	@Override
	public void execute(SlashCommandEvent event) {
        
    }
}
