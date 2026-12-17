/**
 * Copyright (c) 22 Giugno anno 0, 2022, SafJNest and/or its affiliates. All rights reserved.
 * SAFJNEST PROPRIETARY/CONFIDENTIAL. Use is subject to license terms.
 * 
 */
package com.safjnest.bot;

import java.util.ArrayList;
import java.util.Collections;
import java.awt.Color;
import java.text.MessageFormat;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.TimeGauge;
import com.safjnest.observability.Observability;
import net.dv8tion.jda.api.audio.AudioModuleConfig;
import net.dv8tion.jda.api.entities.Activity;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.events.GenericEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.utils.ChunkingFilter;
import net.dv8tion.jda.api.utils.cache.CacheFlag;
import net.dv8tion.jda.api.hooks.EventListener;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.utils.MemberCachePolicy;

import com.jagrosh.jdautilities.command.Command;
import com.jagrosh.jdautilities.command.CommandClient;
import com.jagrosh.jdautilities.command.CommandClientBuilder;
import com.jagrosh.jdautilities.command.SlashCommand;

import com.safjnest.App;
import com.safjnest.bot.audio.PlayerManager;
import com.safjnest.bot.commands.audio.Connect;
import com.safjnest.bot.commands.audio.Disconnect;
import com.safjnest.bot.commands.audio.Stop;
import com.safjnest.bot.commands.audio.TTS;
import com.safjnest.bot.commands.audio.greet.Greet;
import com.safjnest.bot.commands.audio.list.List;
import com.safjnest.bot.commands.audio.list.ListUser;
import com.safjnest.bot.commands.audio.play.Play;
import com.safjnest.bot.commands.audio.play.PlaySound;
import com.safjnest.bot.commands.audio.play.PlayYoutube;
import com.safjnest.bot.commands.audio.playlist.Playlist;
import com.safjnest.bot.commands.audio.search.Search;
import com.safjnest.bot.commands.audio.sound.Sound;
import com.safjnest.bot.commands.audio.soundboard.Soundboard;
import com.safjnest.bot.commands.guild.*;
import com.safjnest.bot.commands.lol.*;
import com.safjnest.bot.commands.lol.summoner.Summoner;
import com.safjnest.bot.commands.math.*;
import com.safjnest.bot.commands.members.*;
import com.safjnest.bot.commands.members.move.*;
import com.safjnest.bot.commands.misc.*;
import com.safjnest.bot.commands.misc.omegle.Omegle;
import com.safjnest.bot.commands.misc.spotify.*;
import com.safjnest.bot.commands.misc.twitch.*;
import com.safjnest.bot.commands.owner.*;
import com.safjnest.bot.commands.queue.*;
import com.safjnest.bot.commands.settings.*;
import com.safjnest.bot.cache.managers.GuildCache;
import com.safjnest.bot.events.*;
import com.safjnest.config.BotModules;
import com.safjnest.config.BotSettings;
import com.safjnest.bot.model.customemoji.CustomEmojiHandler;
import com.safjnest.bot.model.guild.GuildData;
import com.safjnest.lol.message.BraveryReviewHandler;
import com.safjnest.lol.message.LeagueEventHandler;
import com.safjnest.lol.service.BraveryTrollService;
import com.safjnest.lol.tracker.TrackerScheduler;
import com.safjnest.status.log.BotLogger;
import com.safjnest.utils.AutomatedActionTimer;
import com.safjnest.config.Settings;

import club.minnced.discord.jdave.interop.JDaveSessionFactory;

/**
 * Main class of the bot.
 * <p>
 * The {@code JDA} is instantiated and his parameters are
 * specified (token, activity, cache, ...). The bot connects to
 * discord and AWS S3. The bot's commands are instantiated.
 * 
 * @author <a href="https://github.com/NeutronSun">NeutronSun</a>
 * @author <a href="https://github.com/Leon412">Leon412</a>
 * 
 * @version 4.0
 */
public class Bot {

    private static final ExecutorService JDA_EVENT_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();
    private static final ExecutorService JDA_CALLBACK_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private static volatile JDA jda;
    private static String botID;
    private static BotSettings settings;
    private static BotModules modules;

    private static CommandClient client;

    /**
     * Where the magic happens <3.
     *
     */
    public void il_risveglio_della_bestia() {
        // fastest way to compile
        // ctrl c ctrl v
        // assembly:assembly -DdescriptorId=jar-with-dependencies

        //fastest way to comment
        //https://patorjk.com/software/taag/#p=display&c=c%2B%2B&f=Delta%20Corps%20Priest%201

        settings = Settings.get().bot();
        modules = Settings.get().modules();

        BotLogger.warning(settings.getInfo());

        JDABuilder discord = JDABuilder
            .createLight(settings.getDiscordToken(), GatewayIntent.MESSAGE_CONTENT, GatewayIntent.GUILD_MESSAGES,
                GatewayIntent.DIRECT_MESSAGES, GatewayIntent.GUILD_VOICE_STATES, GatewayIntent.GUILD_MEMBERS,
                GatewayIntent.GUILD_EXPRESSIONS, GatewayIntent.GUILD_PRESENCES, GatewayIntent.GUILD_MODERATION)
            .setMemberCachePolicy(MemberCachePolicy.ALL)
            .setChunkingFilter(ChunkingFilter.ALL)
            .enableCache(CacheFlag.VOICE_STATE, CacheFlag.EMOJI, CacheFlag.STICKER, CacheFlag.ACTIVITY)
            .setEventPool(JDA_EVENT_EXECUTOR)
            .setCallbackPool(JDA_CALLBACK_EXECUTOR);
        if (modules.audio())
            discord.setAudioModuleConfig(new AudioModuleConfig().withDaveSessionFactory(new JDaveSessionFactory()));
        jda = discord.build();

        if (Observability.enabled()) {
            MeterRegistry registry = Observability.registry();
            Gauge.builder("beebot.discord.guilds", () -> jda.getGuildCache().size()).register(registry);
            Gauge.builder("beebot.discord.users.cached", () -> jda.getUserCache().size()).register(registry);
            Gauge.builder("beebot.discord.connected", () -> jda.getStatus() == JDA.Status.CONNECTED ? 1 : 0)
                .register(registry);
            TimeGauge.builder("beebot.discord.gateway.ping", this, java.util.concurrent.TimeUnit.MILLISECONDS,
                bot -> gatewayPing())
                .register(registry);
            Gauge.builder("beebot.discord.voice.connections",
                () -> jda.getAudioManagerCache().stream().filter(audio -> audio.isConnected()).count())
                .register(registry);
        }

        botID = jda.getSelfUser().getId();

        CommandClientBuilder builder = new CommandClientBuilder();
        builder.setHelpWord(settings.getHelpWord());
        builder.setOwnerId(settings.getOwnerId());
        builder.setCoOwnerIds(settings.getCoOwnersIds().toArray(new String[0]));

        Activity activity = Activity.listening(MessageFormat.format(settings.getActivity().replace("{0}", settings.getPrefix()), settings.getPrefix()));
        builder.setActivity(activity);
        //builder.setScheduleExecutor(null);
        //builder.forceGuildOnly("876606568412639272"); //server di leon
        //builder.forceGuildOnly("1150154886005133492"); //guitarrin
        //builder.forceGuildOnly("474935164451946506"); //safj
        
        jda.addEventListener(new ListenerAdapter() {
            @Override
            public void onReady(ReadyEvent event) {
                CustomEmojiHandler.loadEmoji();
                if (modules.moderation())
                    AutomatedActionTimer.init();
                if (modules.tracker())
                    TrackerScheduler.start();
                BotLogger.info("Bot ready");
            }
        });

        builder.setPrefixFunction(event -> {
            if (event.getChannelType() == ChannelType.PRIVATE)
                return "";
            if (event.isFromGuild()) {
                GuildData gd = GuildCache.getGuildOrPut(event.getGuild());
                return gd == null ? settings.getPrefix() : gd.getPrefix();
            }
            return null;
        });

        if (App.isTesting()) {
            builder.setPrefixFunction(event -> {
                return settings.getPrefix();
            });
        }

        ArrayList<Command> commandsList = prefixCommands();
        ArrayList<SlashCommand> slashCommandsList = slashCommands();
        builder.addCommands(commandsList.toArray(new Command[0]));
        builder.addSlashCommands(slashCommandsList.toArray(new SlashCommand[0]));

        client = builder.build();
        
        CommandEventHandler commands = new CommandEventHandler((EventListener) client, commandsList, slashCommandsList,
            settings.getHelpWord() != null && !settings.getHelpWord().isBlank());
        client.setListener(commands);

        jda.addEventListener(commands);
        jda.addEventListener(new EventHandler());
        if (modules.moderation())
            jda.addEventListener(new EventHandlerBeebot());
        jda.addEventListener(new EventButtonHandler());
        jda.addEventListener(new EventAutoCompleteInteractionHandler(slashCommandsList));
        jda.addEventListener(new EventModalInteractionHandler());
        jda.addEventListener(new EventComponentsHandler());
        if (modules.lol()) {
            jda.addEventListener(new LeagueEventHandler());
            BraveryReviewHandler bravery = new BraveryReviewHandler();
            jda.addEventListener(bravery);
            BraveryTrollService.notifier(bravery);
        }
    }

    private static ArrayList<Command> prefixCommands() {
        ArrayList<Command> commands = new ArrayList<>();
        Collections.addAll(commands, new Ping(), new Help(), new Prefix());

        if (modules.owner())
            Collections.addAll(commands, new PrintCache(), new Ram(), new Shutdown(), new Restart(), new Query(),
                new Test(), new ListGuild());
        if (modules.lol()) {
            Collections.addAll(commands, new Summoner(), new Augment(), new Livegame(), new Opgg(),
                new UltimateBravery());
            if (modules.owner() && modules.leagueJobs())
                Collections.addAll(commands, new ChampionStats(), new TrackerStatus());
        }
        if (modules.alerts())
            commands.add(new Leaderboard());
        if (modules.moderation())
            Collections.addAll(commands, new Clear(), new Ban(), new Unban(), new Kick(), new Mute(), new UnMute(),
                new Nickname(), new RandomMove(), new VandalizeServer(), new Warn());
        if (modules.utility())
            Collections.addAll(commands, new ChannelInfo(), new ServerInfo(), new MemberInfo(), new EmojiInfo(),
                new InviteBot(), new Image(), new Permissions(), new Calculator(), new Dice(), new Jelly(), new Alias(),
                new QRCode(), new Chat(), new Omegle());
        if (modules.audio())
            Collections.addAll(commands, new Connect(), new Disconnect(), new Stop(), new Pause(), new Resume(),
                new Player(), new Queue(), new Skip(), new Previous(), new JumpTo());
        if (modules.music())
            Collections.addAll(commands, new PlayYoutube(), new PlayYoutubeForce(), new TTS());
        if (modules.sounds())
            Collections.addAll(commands, new List(), new ListUser(), new PlaySound(), new Soundboard());

        return commands;
    }

    private static ArrayList<SlashCommand> slashCommands() {
        ArrayList<SlashCommand> commands = new ArrayList<>();
        Collections.addAll(commands, new Ping(), new Help(), new Prefix());

        if (modules.lol())
            Collections.addAll(commands, new Summoner(), new Augment(), new Livegame(), new Champion(), new Opgg(),
                new Region(), new UltimateBravery(), new Item(), new Champions());
        if (modules.moderation())
            Collections.addAll(commands, new Clear(), new Ban(), new Unban(), new Kick(), new Move(), new Mute(),
                new UnMute(), new Nickname(), new Blacklist(), new AutomatedAction(), new Warn());
        if (modules.alerts())
            Collections.addAll(commands, new Welcome(), new Leave(), new Boost(), new Twitch(), new Reward(), new LevelUp(),
                new Leaderboard());
        if (modules.utility())
            Collections.addAll(commands, new Bug(), new ChannelInfo(), new Msg(), new ServerInfo(), new MemberInfo(),
                new EmojiInfo(), new InviteBot(), new Image(), new Permissions(), new Omegle(), new Calculator(),
                new Dice(), new Weather(), new APOD(), new SpecialChar(), new QRCode(), new Prime(settings.getMaxPrime()));
        if (modules.audio())
            Collections.addAll(commands, new Disconnect(), new Play(modules.music(), modules.sounds()),
                new Search(modules.music(), modules.sounds()), new Stop(), new Pause(), new Resume(), new Player(),
                new Queue(), new Skip(), new Previous(), new JumpTo());
        if (modules.music())
            Collections.addAll(commands, new Playlist(), new TTS(), new Voice(), new Spotify());
        if (modules.sounds())
            Collections.addAll(commands, new List(), new Sound(), new Soundboard(), new Greet());

        return commands;
    }

    public void distruzione_demoniaca() {
        jda.shutdown();
        try {
            jda.awaitShutdown();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        JDA_EVENT_EXECUTOR.close();
        JDA_CALLBACK_EXECUTOR.close();
        if (modules.audio())
            PlayerManager.resetGuildPlayback();
    }

    public static JDA getJDA() {
        return jda;
    }

    private static double gatewayPing() {
        long ping = jda.getGatewayPing();
        return ping < 0 ? Double.NaN : ping;
    }

    public static BotSettings getSettings() {
        return settings;
    }

    public static BotModules getModules() {
        return modules;
    }

    public static String getPrefix() {
        return settings.getPrefix();
    }
    
    public static String getBotId() {
        return botID;
    }

    public static Color getColor() {
        return settings.getEmbedColor();
    }

    public static CommandClient getClient() {
        return client;
    }

    public static void handleEvent(GenericEvent event) {
        jda.getEventManager().handle(event);
    }
}
