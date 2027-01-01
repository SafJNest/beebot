package com.safjnest.bot.commands.audio.search;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.jagrosh.jdautilities.command.SlashCommand;
import com.jagrosh.jdautilities.command.SlashCommandEvent;
import com.safjnest.bot.audio.PlayerManager;
import com.safjnest.bot.audio.ResultHandler;
import com.safjnest.bot.audio.types.PlayTiming;
import com.safjnest.bot.Bot;
import com.safjnest.utils.BotCommand;
import com.safjnest.utils.CommandsLoader;
import com.safjnest.utils.PermissionHandler;
import com.safjnest.utils.SafJNest;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.track.AudioItem;
import com.sedmelluq.discord.lavaplayer.track.AudioPlaylist;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo;

import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;

/**
 * @author <a href="https://github.com/Leon412">Leon412</a>
 * 
 * @since 8.0
 */
public class SearchYoutube extends SlashCommand {
    private static final int MAX_RESULTS = 10;

    public SearchYoutube(String father) {
        this.name = this.getClass().getSimpleName().replace("Slash", "").replace(father, "").toLowerCase();

        BotCommand commandData = CommandsLoader.getCommand(father).getChild(this.name);
        
        this.help = commandData.getHelp();
        this.cooldown = commandData.getCooldown();
        this.category = commandData.getCategory();
        this.arguments = commandData.getArguments();

        this.options = Arrays.asList(
            new OptionData(OptionType.STRING, "query", "Video name", true)
        );

        commandData.setThings(this);
    }

    public List<AudioTrackInfo> search(String query) {
        AudioItem item = PlayerManager.get().getAudioPlayerManager().loadItemSync("ytsearch:" + query);
        List<AudioTrackInfo> results = new ArrayList<>();
        if (item instanceof AudioPlaylist playlist) {
            for (AudioTrack track : playlist.getTracks()) {
                results.add(track.getInfo());
                if (results.size() == MAX_RESULTS)
                    break;
            }
        } else if (item instanceof AudioTrack track) {
            results.add(track.getInfo());
        }

        return results;
    }

    private EmbedBuilder getSearchEmbed(Member author, String query, List<AudioTrackInfo> searchResultList) {
        EmbedBuilder eb = new EmbedBuilder();

        eb.setAuthor("Search by" + author.getEffectiveName(), "https://discord.com/users/" + author.getId(), author.getEffectiveAvatarUrl());
        eb.setTitle("Search for: " + query);

        for(int i = 0; i < searchResultList.size(); i++) {
            eb.appendDescription("`" + (i+1) + "` " + searchResultList.get(i).title + "\n");
        }

        eb.setColor(Bot.getColor());

        return eb;
    }

    private StringSelectMenu.Builder getMenu(Member author, List<AudioTrackInfo> searchResultList) {
        String menuId = "menu:" + author.getId() + "-" + SafJNest.getJSalt(4);
        StringSelectMenu.Builder mb = StringSelectMenu.create(menuId);

        for(int i = 0; i < searchResultList.size(); i++) {
            String label = (i+1) + " - " + searchResultList.get(i).title;
            label = PermissionHandler.ellipsis(label, 100);
            mb.addOption(label, searchResultList.get(i).identifier);
        }
        
        return mb;
    }

    @Override
    protected void execute(SlashCommandEvent event) {
        String query = event.getOption("query").getAsString();
        event.deferReply().queue(hook -> Thread.startVirtualThread(() -> {
            List<AudioTrackInfo> results;
            try {
                results = search(query);
            } catch (FriendlyException failure) {
                hook.editOriginal("YouTube search failed.").queue();
                return;
            }

            if (results.isEmpty()) {
                hook.editOriginal("No matches").queue();
                return;
            }

            StringSelectMenu menu = getMenu(event.getMember(), results).build();
            MenuListener listener = new MenuListener(event, menu.getCustomId());
            event.getJDA().addEventListener(listener);
            hook.editOriginalEmbeds(getSearchEmbed(event.getMember(), query, results).build())
                .setComponents(ActionRow.of(menu)).queue(null, failure -> event.getJDA().removeEventListener(listener));
        }));
    }

    private class MenuListener extends ListenerAdapter {
    
        private SlashCommandEvent slashEvent;
        private String menuID;
    
        public MenuListener(SlashCommandEvent slashEvent, String menuID) {
            this.slashEvent = slashEvent;
            this.menuID = menuID;
        }
    
        @Override
        public void onStringSelectInteraction(StringSelectInteractionEvent event) {
            if (event.getComponentId().equals(menuID)) {
                Guild guild = event.getGuild();
            
                AudioChannel myChannel = event.getMember().getVoiceState().getChannel();
                AudioChannel botChannel = guild.getSelfMember().getVoiceState().getChannel();
    
                if(myChannel == null){
                    event.deferReply(true).addContent("You need to be in a voice channel to use this command.").queue();
                    return;
                }
        
                if(botChannel != null && (myChannel != botChannel)){
                    event.deferReply(true).addContent("The bot is already being used in another voice channel.").queue();
                    return;
                }
    
                String selected = event.getValues().getFirst();
                event.getJDA().removeEventListener(this);
                event.editComponents().queue(hook -> PlayerManager.get().loadItemOrdered(guild, selected,
                    new ResultHandler(slashEvent, selected, PlayTiming.LAST)));
            }
        }
    }
}
