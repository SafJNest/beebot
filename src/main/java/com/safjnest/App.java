package com.safjnest;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import com.safjnest.bot.Bot;
import com.safjnest.bot.Chronos;
import com.safjnest.bot.audio.SoundFiles;
import com.safjnest.config.BotModules;
import com.safjnest.config.R2Settings;
import com.safjnest.config.Settings;
import com.safjnest.database.R2;
import com.safjnest.database.nosql.MongoDB;
import com.safjnest.lol.events.RedisEventHandler;
import com.safjnest.lol.queue.QueueHandler;
import com.safjnest.lol.queue.scheduler.ComputeScheduler;
import com.safjnest.lol.queue.scheduler.RiotScheduler;
import com.safjnest.lol.queue.scheduler.SyncScheduler;
import com.safjnest.lol.service.LeaderboardService;
import com.safjnest.lol.service.MatchService;
import com.safjnest.lol.service.StaticDataService;
import com.safjnest.observability.Observability;
import com.safjnest.spring.SpringServer;
import com.safjnest.status.LeagueMetricsStore;
import com.safjnest.status.log.BotLogger;
import com.safjnest.utils.SafJNest;
import com.safjnest.utils.twitch.TwitchClient;

public final class App {

    private static Bot bot;
    private static SpringServer springServer;
    private static ScheduledFuture<?> staticDataRefresh;
    private static ScheduledFuture<?> leagueMetricsRefresh;
    private static RedisEventHandler lolEvents;

    private App() { }

    static void main() {
        SafJNest.bee();
        new BotLogger("Beebot", null);

        Settings settings = Settings.get();
        Observability.start(settings.runtime());
        try {
            start(settings);
        } catch (RuntimeException | Error failure) {
            Observability.close();
            throw failure;
        }
    }

    private static void start(Settings settings) {
        BotModules modules = settings.modules();
        if (modules.sounds() || modules.api()) {
            R2Settings r2 = settings.services().getR2();
            R2.configure(r2);
            SoundFiles.configure(r2);
        }

        if (modules.lol()) {
            StaticDataService.warmUp();
            staticDataRefresh = Chronos.scheduleWithFixedDelay(StaticDataService::refresh, 1, 1, TimeUnit.HOURS);
            QueueHandler.start();
            if (modules.leagueJobs()) {
                if (!settings.runtime().testing())
                    LeagueMetricsStore.refresh();
                leagueMetricsRefresh = Chronos.scheduleAtFixedRate(LeagueMetricsStore::refresh, 10, 10, TimeUnit.SECONDS);
                ComputeScheduler.startChampionRefresh(settings.runtime());
                LeaderboardService.warmupIndexAsync();
            }
        }

        if (modules.api())
            springServer = startSpring(settings.api());
        if (modules.alerts())
            TwitchClient.init();

        bot = new Bot();
        bot.il_risveglio_della_bestia();
        if (modules.leagueJobs()) {
            lolEvents = new RedisEventHandler();
            lolEvents.start();
        }
    }

    private static SpringServer startSpring(Settings.Api api) {
        try {
            var server = SpringServer.start(api);
            BotLogger.info("Spring API started on port " + api.port());

            return server;
        } catch (Exception e) {
            BotLogger.error("Failed to start Spring API: " + e.getMessage());

            return null;
        }
    }

    public static void shutdown() {
        BotLogger.trace("Shutting down the bot");

        try {
            stop();
        } finally {
            Observability.close();
        }
    }

    private static void stop() {
        if (staticDataRefresh != null)
            staticDataRefresh.cancel(false);

        if (leagueMetricsRefresh != null)
            leagueMetricsRefresh.cancel(false);

        if (springServer != null) {
            try {
                springServer.stop();
            } catch (Exception e) {
                BotLogger.error("Failed to stop Spring API: " + e.getMessage());
            }
        }

        if (lolEvents != null)
            lolEvents.close();
        if (bot != null) bot.distruzione_demoniaca();

        BotModules modules = Settings.get().modules();
        if (modules.lol()) {
            MatchService.shutdownHistoryImports();
            QueueHandler.shutdown();
            SyncScheduler.shutdown();
            ComputeScheduler.shutdown();
            RiotScheduler.shutdown();
            MongoDB.close();
        }

        if (modules.sounds() || modules.api())
            R2.getInstance().close();
    }

    public static void restart() {
        BotLogger.trace("Restarting the bot");

        bot.distruzione_demoniaca();
        bot.il_risveglio_della_bestia();
    }

    public static String getAuthAllowedRedirectUris() {
        var discord = Settings.get().api().discord();

        return discord != null ? discord.allowedRedirectUris() : null;
    }

    public static boolean isTesting() {
        return Settings.get().runtime().testing();
    }
}
