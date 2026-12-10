package com.safjnest.utils.twitch;

import java.time.Instant;
import java.util.List;

import com.github.twitch4j.client.websocket.domain.WebsocketConnectionState;
import com.github.twitch4j.eventsub.events.StreamOnlineEvent;
import com.github.twitch4j.eventsub.socket.TwitchEventSocket;
import com.github.twitch4j.eventsub.socket.events.EventSocketConnectionStateEvent;
import com.github.twitch4j.helix.domain.User;
import com.safjnest.bot.Bot;
import com.safjnest.bot.cache.managers.GuildCache;
import com.safjnest.bot.model.guild.GuildData;
import com.safjnest.bot.model.guild.alert.TwitchData;
import com.safjnest.database.sql.QueryRecord;
import com.safjnest.database.sql.database.BotDB;
import com.safjnest.status.log.BotLogger;
import com.safjnest.observability.Observability;

import io.micrometer.core.instrument.Gauge;
import net.dv8tion.jda.api.requests.RestAction;

import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;

import com.github.twitch4j.helix.domain.Stream;

class TwitchEventsHandler {

    private static volatile TwitchEventSocket socket;

    static void bindMetrics() {
        if (Observability.enabled())
            Gauge.builder("beebot.twitch.connected", TwitchEventsHandler::isConnected)
                .register(Observability.registry());
    }

    public static void onStreamOnlineEvent(StreamOnlineEvent event) {
        Observability.registry().counter("beebot.twitch.events", "type", "stream_online").increment();
        BotLogger.trace("[TWITCH] " + event.getBroadcasterUserName() + " is now live on Twitch!");
        
        List<QueryRecord> result = BotDB.getTwitchSubscriptions(event.getBroadcasterUserId());
        
        User streamer = TwitchClient.getStreamerByName(event.getBroadcasterUserLogin());

        Stream stream = TwitchClient.getStream(event.getBroadcasterUserId());
        if (stream == null) {
            try {Thread.sleep(10000); } 
            catch (InterruptedException e) { }
            
            stream = TwitchClient.getStream(event.getBroadcasterUserId());
            if (stream == null) {
                BotLogger.error("[TWITCH] Stream is null for " + event.getBroadcasterUserName());
            }
        }

        String liveUrl = TwitchClient.getStreamerUrl(streamer.getLogin());

        EmbedBuilder eb = new EmbedBuilder();
        if (stream != null) {
            eb.setTitle(!stream.getTitle().isEmpty() ? stream.getTitle() : "No Title", liveUrl);
            eb.setThumbnail(TwitchClient.getBoxArtUrl(stream.getGameId(), 285, 380));
            eb.addField("Game", stream.getGameName(), true);
            eb.setImage(stream.getThumbnailUrl(400, 225));
        }
        
        eb.setAuthor(streamer.getDisplayName() + " is now live on Twitch!", liveUrl, streamer.getProfileImageUrl());
        eb.setColor(Bot.getColor());
        eb.setTimestamp(Instant.now());

        for (QueryRecord guildRow : result) {
            Guild guild = Bot.getJDA().getGuildById(guildRow.get("guild_id"));
            GuildData g = GuildCache.getGuildOrPut(guild);

            TwitchData twitchData = g.getTwitchdata(streamer.getId());
            if (twitchData == null) {
                BotLogger.error("[TWITCH] TwitchData is null for " + streamer.getDisplayName() + " in " + guild.getName());
                continue;
            }
            
            TextChannel channel = guild.getTextChannelById(twitchData.getChannelId());

            String message = twitchData.getMessage();
            String privateMessage = twitchData.hasPrivateMessage() ? twitchData.getPrivateMessage() : message;

            message = message.replace("#streamer", streamer.getDisplayName());
            privateMessage = privateMessage.replace("#streamer", streamer.getDisplayName());

            Role role = (twitchData.getStreamerRole()!= null && !twitchData.getStreamerRole().isBlank()) ? guild.getRoleById(twitchData.getStreamerRole()) : null;
            

            final String finalMessage = message;
            final String finalPrivateMessage = privateMessage;

            eb.setFooter("Twitch", TwitchClient.getTwitchIconUrl());
            final MessageEmbed finalMessageEmbed = eb.build();

            eb.setFooter("Message sent from " + guild.getName(), guild.getIconUrl());
            final MessageEmbed finalPrivateMessageEmbed = eb.build();

            switch (twitchData.getSendType()) {
                case CHANNEL:
                    channel.sendMessage(finalMessage).addEmbeds(finalMessageEmbed)
                        .queue(sent -> notification("channel", "sent"), failure -> notificationFailed("channel", failure));
                    break;
                case PRIVATE:
                    for (Member member : guild.getMembersWithRoles(role)) {
                        if (member.getUser().isBot()) continue;
                        try {
                            member.getUser().openPrivateChannel()
                                .flatMap(channelPrivate -> channelPrivate.sendMessage(finalPrivateMessage).addEmbeds(finalPrivateMessageEmbed))
                                .queue(sent -> notification("private", "sent"), failure -> notificationFailed("private", failure));
                        } catch (Exception e) {
                            notification("private", "error");
                            BotLogger.error("[TWITCH] Error sending private message to " + member.getUser().getAsTag() + " in " + guild.getName());
                        }
                        
                    }
                    break;
                case BOTH:
                    channel.sendMessage(finalMessage).addEmbeds(finalMessageEmbed)
                        .queue(sent -> notification("channel", "sent"), failure -> notificationFailed("channel", failure));
                    for (Member member : guild.getMembersWithRoles(role)) {
                        if (member.getUser().isBot()) continue;
                        try {
                            member.getUser().openPrivateChannel()
                                .flatMap(channelPrivate -> channelPrivate.sendMessage(finalPrivateMessage).addEmbeds(finalPrivateMessageEmbed))
                                .queue(sent -> notification("private", "sent"), failure -> notificationFailed("private", failure));
                        } catch (Exception e) {
                            notification("private", "error");
                            BotLogger.error("[TWITCH] Error sending private message to " + member.getUser().getAsTag() + " in " + guild.getName());
                        }
                        
                    }
                    break;
            }
        }
    }

    public static void onSocketConnectionStateEvent(EventSocketConnectionStateEvent event) {
        socket = event.getConnection();
        BotLogger.trace("[TWITCH] Socket connection state changed: " + event.getState().name());        
    }

    private static double isConnected() {
        TwitchEventSocket current = socket;
        return current == null ? Double.NaN : current.getState() == WebsocketConnectionState.CONNECTED ? 1 : 0;
    }

    private static void notification(String target, String outcome) {
        Observability.registry().counter("beebot.twitch.notifications", "target", target, "outcome", outcome).increment();
    }

    private static void notificationFailed(String target, Throwable failure) {
        RestAction.getDefaultFailure().accept(failure);
        notification(target, "error");
    }
}
