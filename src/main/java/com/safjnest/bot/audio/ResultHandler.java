package com.safjnest.bot.audio;

import java.util.List;

import com.jagrosh.jdautilities.command.CommandEvent;
import com.jagrosh.jdautilities.command.SlashCommandEvent;
import com.safjnest.bot.audio.types.AudioType;
import com.safjnest.bot.audio.types.EmbedType;
import com.safjnest.bot.audio.types.PlayTiming;
import com.safjnest.bot.audio.types.ReplyType;
import com.safjnest.utils.SafJNest;
import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.track.AudioPlaylist;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;

import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;

public class ResultHandler implements AudioLoadResultHandler {
    private final TrackScheduler ts;

    private final CommandEvent commandEvent;
    private final SlashCommandEvent slashCommandEvent;

    private final Guild guild;
    private final Member author;
    private final String args;

    private final PlayTiming playbackTiming;
    private final int loadSession;

    public ResultHandler(CommandEvent commandEvent, PlayTiming playbackTiming) {
        this.commandEvent = commandEvent;
        this.slashCommandEvent = null;
        this.guild = commandEvent.getGuild();
        this.author = commandEvent.getMember();
        this.args = commandEvent.getArgs();
        this.ts = PlayerManager.get().getGuildMusicManager(guild).getTrackScheduler();
        this.playbackTiming = playbackTiming;
        this.loadSession = ts.getLoadSession();
    }

    public ResultHandler(SlashCommandEvent slashCommandEvent, String args, PlayTiming playbackTiming) {
        this.commandEvent = null;
        this.slashCommandEvent = slashCommandEvent;
        this.guild = slashCommandEvent.getGuild();
        this.author = slashCommandEvent.getMember();
        this.playbackTiming = playbackTiming;
        this.args = args;
        this.ts = PlayerManager.get().getGuildMusicManager(guild).getTrackScheduler();
        this.loadSession = ts.getLoadSession();
    }


    private void sendEmbed() {
        if (commandEvent != null)
            QueueHandler.sendEmbed(commandEvent, EmbedType.PLAYER);
        else
            QueueHandler.sendEmbed(slashCommandEvent, EmbedType.PLAYER, ReplyType.SEPARATED);
    }

    private void reply(String message) {
        if (commandEvent != null)
            commandEvent.reply(message);
        else
            slashCommandEvent.getHook().editOriginal(message).queue();
    }

    private void reply(MessageEmbed embed) {
        if (commandEvent != null)
            commandEvent.reply(embed);
        else
            slashCommandEvent.getHook().editOriginalEmbeds(embed).queue();
    }

    private void start(List<AudioTrack> tracks, MessageEmbed embed) {
        AudioChannel channel = author.getVoiceState().getChannel();
        if (channel == null) {
            reply("You need to be in a voice channel to use this command.");
            return;
        }

        synchronized (ts) {
            if (loadSession != ts.getLoadSession()) {
                reply("Loading cancelled.");
                return;
            }

            queue(tracks);
        }

        reply(embed);
        guild.getAudioManager().openAudioConnection(channel);
        sendEmbed();
    }

    private void queue(List<AudioTrack> tracks) {
        boolean append = playbackTiming == PlayTiming.LAST;
        int first = ts.getQueue().size();
        for (AudioTrack track : append ? tracks : tracks.reversed()) {
            if (append)
                ts.queue(track);
            else
                ts.addTrackToFront(track);
        }

        if (playbackTiming == PlayTiming.NOW)
            ts.play(ts.moveCursor(1), true);
        else if (ts.getIndex() == -1 && ts.canPlay())
            ts.play(ts.moveCursor(append ? first + 1 : 1));
    }

    @Override
    public void trackLoaded(AudioTrack track) {
        int seconds = SafJNest.extractSeconds(args);
        if (seconds > 0)
            track.setPosition(seconds * 1000L);

        track.setUserData(new TrackData(AudioType.AUDIO));
        start(List.of(track), QueueHandler.getTrackEmbed(author, track));
    }

    @Override
    public void playlistLoaded(AudioPlaylist playlist) {
        if (playlist.getTracks().isEmpty()) {
            reply(playlist.isSearchResult() ? "No matches" : "Playlist is empty");
            return;
        }
        if (playlist.isSearchResult()) {
            trackLoaded(playlist.getTracks().getFirst());
            return;
        }

        for (AudioTrack track : playlist.getTracks())
            track.setUserData(new TrackData(AudioType.AUDIO));

        start(playlist.getTracks(), QueueHandler.getPlaylistEmbed(author, playlist, args));
    }

    @Override
    public void noMatches() {
        reply("No matches");
    }

    @Override
    public void loadFailed(FriendlyException failure) {
        reply(failure.getMessage());
    }
}
