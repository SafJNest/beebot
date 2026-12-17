package com.safjnest.bot.events;

import java.util.Collections;

import com.safjnest.App;
import com.safjnest.bot.Bot;
import com.safjnest.config.BotModules;
import com.safjnest.bot.chat.ChatHandler;
import com.safjnest.bot.model.UserData;
import com.safjnest.bot.model.guild.GuildData;
import com.safjnest.bot.model.guild.alert.AlertType;
import com.safjnest.database.sql.database.BotDB;
import com.safjnest.bot.cache.managers.GuildCache;
import com.safjnest.bot.cache.managers.UserCache;

import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;
import net.dv8tion.jda.api.events.channel.ChannelCreateEvent;
import net.dv8tion.jda.api.events.channel.ChannelDeleteEvent;
import net.dv8tion.jda.api.events.guild.GuildBanEvent;
import net.dv8tion.jda.api.events.guild.GuildJoinEvent;
import net.dv8tion.jda.api.events.guild.GuildUnbanEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberJoinEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberRemoveEvent;
import net.dv8tion.jda.api.events.guild.member.update.GuildMemberUpdateBoostTimeEvent;
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.role.RoleDeleteEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;

/**
 * This class handles all events that could occur during the listening:
 * <ul>
 * <li>On update of a voice channel (to make the bot leave an empty voice
 * channel)</li>
 * <li>On join of a user (to make the bot welcome the new member)</li>
 * 
 * @author <a href="https://github.com/NeutronSun">NeutronSun</a>
 * 
 * @since 1.2
 */
public class EventHandler extends ListenerAdapter {

    @Override
    public void onGuildVoiceUpdate(GuildVoiceUpdateEvent e) {
        BotModules modules = Bot.getModules();
        if (!modules.audio())
            return;

        Guild guild = e.getGuild();
        User self = e.getJDA().getSelfUser();
        User userJoined = e.getMember().getUser();
        

        AudioChannel channelJoined = e.getChannelJoined();
        AudioChannel channelLeft = e.getChannelLeft();
        AudioChannel connectChannel = guild.getAudioManager().getConnectedChannel();
        VoiceChannel afkChannel = guild.getAfkChannel();

        if(e.getMember().getId().equals(self.getId()) && channelJoined == null)
            Functions.handleBotLeave(guild);

        if (Functions.isBotAlone(connectChannel, channelLeft))
            Functions.handleBotLeave(guild);
        
        if (modules.sounds() && !App.isTesting() && channelJoined != null && (afkChannel != null && channelJoined.getIdLong() != afkChannel.getIdLong()) &&
            (connectChannel == null || channelJoined.getId().equals(connectChannel.getId())) && !userJoined.isBot()) {
            Functions.handleGreetSound(channelJoined, userJoined, guild);
        }
    }


    @Override
    public void onMessageReceived(MessageReceivedEvent e) {
        BotModules modules = Bot.getModules();
        if ((!modules.alerts() && !modules.utility()) || e.getAuthor().isBot())
            return;

        if (e.isFromType(ChannelType.PRIVATE)) {
            if (modules.utility() && e.getJDA().getTextChannelById("1294052017815158804") != null)
                e.getJDA().getTextChannelById("1294052017815158804").sendMessage(e.getAuthor().getName() + "(" + e.getAuthor().getId() + "): " + e.getMessage().getContentDisplay()).queue();
            return;
        }

        GuildData guildData = GuildCache.getGuildOrPut(e.getGuild().getId());
        if (modules.utility()) {
            UserData userData = UserCache.getUser(e.getAuthor().getId());
            Functions.handleAlias(guildData, userData, e);
            ChatHandler.relayMessage(e);
        }
        if (modules.alerts())
            Functions.handleExperience(guildData, e);
    }

    @Override
    public void onGuildJoin(GuildJoinEvent event){
        GuildCache.getGuildOrPut(event.getGuild().getId());
    }

    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
        Functions.updateCommandStatitics(event);
    }

    @Override
    public void onGuildMemberJoin(GuildMemberJoinEvent event) {
        User newGuy = event.getUser();
        Guild guild = event.getGuild();

        if (Bot.getModules().alerts())
            Functions.handleAlert(newGuy, guild, AlertType.WELCOME);
        if (Bot.getModules().moderation())
            Functions.handleBlacklist(newGuy, guild);
    }

    @Override
    public void onGuildMemberRemove(GuildMemberRemoveEvent event){
        if (!Bot.getModules().alerts())
            return;

        User oldGuy = event.getUser();
        Guild guild = event.getGuild();

        Functions.handleAlert(oldGuy, guild, AlertType.LEAVE);
    }

    @Override
    public void onGuildBan(GuildBanEvent event) {
        if (!Bot.getModules().moderation())
            return;

        User theGuy = event.getUser();
        Guild guild = event.getGuild();

        Functions.handleBlacklistAlert(theGuy, guild);
    }

    @Override
    public void onGuildUnban(GuildUnbanEvent event) {
        if (!Bot.getModules().moderation())
            return;

        User theGuy = event.getUser();
        BotDB.deleteBlacklist(event.getGuild().getId(), theGuy.getId());
    }

    @Override
    public void onGuildMemberUpdateBoostTime(GuildMemberUpdateBoostTimeEvent event) {
        if (!Bot.getModules().alerts())
            return;

        User theGuy = event.getUser();
        Guild guild = event.getGuild();

        Functions.handleAlert(theGuy, guild, AlertType.BOOST);
    }

    @Override
    public void onChannelDelete(ChannelDeleteEvent event){
        if (!Bot.getModules().alerts())
            return;

        if(!event.getChannelType().isAudio()){
            Functions.handleChannelDeleteAlert(event.getGuild(), event.getChannel().getId());
        }
    }

    @Override
    public void onRoleDelete(RoleDeleteEvent event){
        if (!Bot.getModules().alerts())
            return;

        Functions.handleRoleDeleteAlert(event.getGuild(), event.getRole().getId());
    }

    @Override
    public void onChannelCreate(ChannelCreateEvent event){      
        if (!Bot.getModules().moderation())
            return;

        if (GuildCache.getGuildOrPut(event.getGuild()).hasMutedRole()) {
            Role role = event.getGuild().getRoleById(GuildCache.getGuildOrPut(event.getGuild()).getMutedRoleId());
            switch (event.getChannelType()) {
                case TEXT:
                    event.getChannel().asTextChannel().getManager().putRolePermissionOverride(role.getIdLong(), null, Collections.singleton(Permission.MESSAGE_SEND)).queue();
                    break;
                case VOICE:
                    event.getChannel().asVoiceChannel().getManager().putPermissionOverride(role, null, Collections.singleton(Permission.VOICE_SPEAK)).queue();
                    break;
                default:
                    break;
            }
        }
    }
}
