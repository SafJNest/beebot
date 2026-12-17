package com.safjnest.bot.commands.audio.soundboard;

import java.io.IOException;
import java.util.ArrayList;

import com.jagrosh.jdautilities.command.SlashCommand;
import com.jagrosh.jdautilities.command.SlashCommandEvent;
import com.safjnest.bot.audio.SoundboardThumbnails;
import com.safjnest.bot.audio.SoundboardThumbnails.Image;
import com.safjnest.database.sql.database.SoundDB.SoundboardAccess;
import com.safjnest.database.sql.database.SoundDB;
import com.safjnest.exception.Exception;
import com.safjnest.utils.BotCommand;
import com.safjnest.utils.CommandsLoader;

import net.dv8tion.jda.api.entities.Message.Attachment;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;

/**
 * @author <a href="https://github.com/NeutronSun">NeutronSun</a>
 * @author <a href="https://github.com/Leon412">Leon412</a>
 * 
 * @since 3.0
 */
public class SoundboardThumbnail extends SlashCommand{

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(SoundboardThumbnail.class);

    public SoundboardThumbnail(String father){
        this.name = this.getClass().getSimpleName().replace("Slash", "").replace(father, "").toLowerCase();

        BotCommand commandData = CommandsLoader.getCommand(father).getChild(this.name);
        
        this.help = commandData.getHelp();
        this.cooldown = commandData.getCooldown();
        this.category = commandData.getCategory();

        this.options = new ArrayList<>();
        this.options.add(new OptionData(OptionType.STRING, "soundboard_name", "Soundboard to add the sound(s) to.", true).setAutoComplete(true));
        this.options.add(new OptionData(OptionType.ATTACHMENT, "thumbnail", "Thumbnail for the soundboard.", true));

        commandData.setThings(this);
    }

    @Override
    protected void execute(SlashCommandEvent event) {
        String id = event.getOption("soundboard_name").getAsString();
        SoundboardAccess access;
        try {
            access = Soundboard.editAccess(event, id);
        } catch (Exception failure) {
            event.deferReply(true).addContent(failure.getMessage()).queue();
            return;
        }

        Attachment attachment = event.getOption("thumbnail").getAsAttachment();
        event.deferReply(false).queue(hook -> Thread.startVirtualThread(
            () -> update(hook, id, access, attachment)));
    }

    /* -------------------------------------------------------------------------- */

    private void update(InteractionHook hook, String id, SoundboardAccess access, Attachment attachment) {
        try {
            Image image = SoundboardThumbnails.download(attachment);
            SoundDB.get().replaceSoundboardThumbnail(id, access, boardId -> SoundboardThumbnails.configured().upload(boardId, image));

            hook.editOriginal("Thumbnail updated correctly.").queue();
        } catch (IllegalArgumentException exception) {
            hook.editOriginal("Invalid thumbnail.").queue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            hook.editOriginal("Error updating thumbnail.").queue();
        } catch (IOException | RuntimeException exception) {
            LOG.warn("Could not update thumbnail for soundboard {}", id, exception);
            hook.editOriginal("Error updating thumbnail.").queue();
        }
    }
}
