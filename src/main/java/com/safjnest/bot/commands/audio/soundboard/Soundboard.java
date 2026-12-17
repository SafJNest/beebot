package com.safjnest.bot.commands.audio.soundboard;

import java.util.ArrayList;
import java.util.Collections;

import com.jagrosh.jdautilities.command.CommandEvent;
import com.jagrosh.jdautilities.command.SlashCommand;
import com.jagrosh.jdautilities.command.SlashCommandEvent;
import com.safjnest.bot.audio.SoundEmbed;
import com.safjnest.database.sql.database.SoundDB;
import com.safjnest.database.sql.database.SoundDB.SoundboardAccess;
import com.safjnest.exception.Exception;
import com.safjnest.utils.ValidationUtils;

import net.dv8tion.jda.api.Permission;
import com.safjnest.utils.BotCommand;
import com.safjnest.utils.CommandsLoader;

/**
 * @author <a href="https://github.com/NeutronSun">NeutronSun</a>
 * 
 * @since 1.1
 */
public class Soundboard extends SlashCommand{

    public Soundboard(){
        this.name = this.getClass().getSimpleName().replace("Slash", "").toLowerCase();

        BotCommand commandData = CommandsLoader.getCommand(this.name);
        
        this.help = commandData.getHelp();
        this.cooldown = commandData.getCooldown();
        this.category = commandData.getCategory();
        this.aliases = commandData.getAliases();


        String father = this.getClass().getSimpleName().replace("Slash", "");

        ArrayList<SlashCommand> slashCommandsList = new ArrayList<SlashCommand>();
        Collections.addAll(slashCommandsList, new SoundboardCreate(father), new SoundboardPlay(father), new SoundboardAdd(father), new SoundboardRemove(father), new SoundboardDelete(father), new SoundboardThumbnail(father));
        this.children = slashCommandsList.toArray(new SlashCommand[slashCommandsList.size()]);
        
        commandData.setThings(this);
    }

    public static SoundboardAccess editAccess(SlashCommandEvent event, String id) {
        if (!ValidationUtils.isDecimalId(id) || id.startsWith("0"))
            throw Exception.invalidRequest("Invalid soundboard ID");

        return SoundDB.get().soundboardEditAccess(id, event.getUser().getId(), event.getGuild().getId(),
            event.getMember().hasPermission(Permission.ADMINISTRATOR));
    }

	@Override
	public void execute(SlashCommandEvent event) {
        
    }

    @Override
    public void execute(CommandEvent event) {
        String soundboardID = SoundDB.get().searchSoundboard(event.getArgs(), event.getGuild().getId(), event.getAuthor().getId()).get("id");
        if(soundboardID == null || soundboardID.isEmpty() || !SoundDB.get().soundboardExists(soundboardID, event.getGuild().getId(), event.getAuthor().getId())) {
            event.reply("Soundboard does not exist or you dont have permission to play the selected one.");
            return;
        }
        SoundEmbed.composeSoundboard(event, soundboardID);
    }
}