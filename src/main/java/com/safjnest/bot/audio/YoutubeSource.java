package com.safjnest.bot.audio;

import static com.safjnest.config.LavalinkSettings.YoutubeProvider.NATIVE;
import static com.safjnest.config.LavalinkSettings.YoutubeProvider.YTDLP;

import java.io.DataInput;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.regex.Pattern;

import org.apache.http.HttpHost;
import org.apache.http.impl.conn.DefaultProxyRoutePlanner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.topi314.lavasrc.ytdlp.BoundedYtdlpSource;
import com.github.topi314.lavasrc.ytdlp.YtdlpAudioTrack;
import com.safjnest.config.LavalinkSettings;
import com.safjnest.config.LavalinkSettings.YoutubeProvider;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.tools.JsonBrowser;
import com.sedmelluq.discord.lavaplayer.track.AudioItem;
import com.sedmelluq.discord.lavaplayer.track.AudioPlaylist;
import com.sedmelluq.discord.lavaplayer.track.AudioReference;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo;
import com.sedmelluq.discord.lavaplayer.track.TrackMarker;
import com.sedmelluq.discord.lavaplayer.track.TrackMarkerHandler.MarkerState;
import com.sedmelluq.discord.lavaplayer.track.playback.LocalAudioTrackExecutor;

import dev.lavalink.youtube.AllClientsFailedException;
import dev.lavalink.youtube.ClientException;
import dev.lavalink.youtube.YoutubeAudioSourceManager;
import dev.lavalink.youtube.clients.skeleton.Client;
import dev.lavalink.youtube.track.YoutubeAudioTrack;

final class YoutubeSource extends YoutubeAudioSourceManager {
    private static final Logger log = LoggerFactory.getLogger(YoutubeSource.class);
    private static final Pattern VIDEO_ID = Pattern.compile("[a-zA-Z0-9_-]{11}");
    private static final Pattern PLAYLIST_ID = Pattern.compile("(?:PL|UU)[a-zA-Z0-9_-]+");
    private static final Pattern URL = Pattern.compile(
        "(?:https?://)?(?:(?:www\\.|m\\.|music\\.)?youtube\\.com/(?:watch\\?|playlist\\?|shorts/|live/|embed/|watch_videos\\?)|(?:www\\.)?youtu\\.be/).+");
    // Explicit URLs, source prefixes such as scsearch: and links pasted without a scheme.
    private static final Pattern PROVIDER = Pattern.compile(
        "^(?:[a-zA-Z][a-zA-Z0-9+.-]*://|[a-z]+search:|sp(?:otify|rec|prev):|(?:[a-zA-Z0-9-]+\\.)+[a-zA-Z]{2,}/\\S)");

    private final class Ytdlp extends BoundedYtdlpSource {
        Ytdlp(LavalinkSettings settings) {
            super(settings.getYtdlpPath());
            int port = settings.getYtdlpProxyPort();
            HttpHost proxy = new HttpHost("127.0.0.1", port, "http");
            if (port > 0)
                configureBuilder(builder -> builder.setRoutePlanner(new DefaultProxyRoutePlanner(proxy)));

            List<String> args = new ArrayList<>(List.of("--ignore-config", "--socket-timeout", "10",
                "--proxy", port == 0 ? "" : proxy.toURI()));
            String node = settings.getYtdlpNodePath();
            if (node != null && !node.isBlank())
                args.addAll(List.of("--no-js-runtimes", "--js-runtimes", "node:" + node));

            List<String> load = new ArrayList<>(List.of(getCustomLoadArgs()));
            load.addAll(args);
            load.addAll(List.of("--playlist-end", Integer.toString(getPlaylistLoadLimit())));
            setCustomLoadArgs(load.toArray(String[]::new));

            List<String> playback = new ArrayList<>(List.of(getCustomPlaybackArgs()));
            playback.addAll(args);
            playback.add("--no-playlist");
            setCustomPlaybackArgs(playback.toArray(String[]::new));
        }

        @Override
        public AudioTrack parseVideo(JsonBrowser json) {
            String id = json.get("id").text();
            if (id == null || !VIDEO_ID.matcher(id).matches())
                return null;

            // Flat search and playlist entries report live_status instead of is_live.
            boolean live = json.get("is_live").asBoolean(false) || "is_live".equals(json.get("live_status").text());

            // Persist only the native YouTube codec and canonical watch URL.
            return buildAudioTrack(new AudioTrackInfo(json.get("title").textOrDefault(id),
                json.get("uploader").textOrDefault("unknown"), json.get("duration").asLong(0) * 1000,
                id, live, Client.WATCH_URL + id, json.get("thumbnail").text(), null));
        }
    }

    private final class Track extends YoutubeAudioTrack {
        Track(AudioTrackInfo info) {
            super(info, YoutubeSource.this);
        }

        @Override
        protected AudioTrack makeShallowClone() {
            return buildAudioTrack(trackInfo);
        }

        @Override
        public void process(LocalAudioTrackExecutor executor) throws Exception {
            for (YoutubeProvider provider : providers) {
                if (getActiveExecutor() != executor || Thread.currentThread().isInterrupted())
                    throw new InterruptedException();

                TrackMarker started = new TrackMarker(executor.getPosition() + 1, state -> {
                    if (state == MarkerState.REACHED)
                        log.info("YouTube playback started provider={}", provider);
                });
                executor.addMarker(started);

                try {
                    if (provider == NATIVE)
                        super.process(executor);
                    else
                        processDelegate(new YtdlpAudioTrack(trackInfo, ytdlp), executor);
                    return;
                } catch (Exception failure) {
                    if (getActiveExecutor() != executor || interrupted(failure))
                        throw new InterruptedException();

                    if (executor.getAudioBuffer().hasReceivedFrames())
                        throw new Failure("YouTube playback interrupted.");

                    executor.removeMarker(started);
                    if (!retry(provider, "playback", failure))
                        throw new Failure("YouTube playback failed.");
                }
            }
        }
    }

    static final class Failure extends FriendlyException {
        Failure(String message) {
            super(message, Severity.COMMON, null);
        }
    }

    private final List<YoutubeProvider> providers;
    private final Ytdlp ytdlp;

    YoutubeSource(LavalinkSettings settings) {
        YoutubeProvider primary = settings.getYoutubeProvider();
        if (primary == null || primary == YTDLP && !settings.isYtdlpEnabled())
            throw new IllegalStateException("Select NATIVE or enable ytdlpEnabled for YTDLP");
        if (settings.getYtdlpProxyPort() < 0 || settings.getYtdlpProxyPort() > 65535)
            throw new IllegalStateException("services.lavalink.ytdlpProxyPort must be 0..65535");

        providers = settings.isYoutubeFallbackEnabled() && settings.isYtdlpEnabled()
            ? List.of(primary, primary == NATIVE ? YTDLP : NATIVE) : List.of(primary);
        ytdlp = providers.contains(YTDLP) ? new Ytdlp(settings) : null;
        log.info("YouTube providers={} yt-dlp proxy={}", providers, ytdlp != null && settings.getYtdlpProxyPort() > 0);
    }

    static String playQuery(String input) {
        String query = input.trim();
        if (PROVIDER.matcher(query).find() || URL.matcher(query).matches() || VIDEO_ID.matcher(query).matches()
                || PLAYLIST_ID.matcher(query).matches() || query.startsWith("/") || query.startsWith("./"))
            return query;

        return SEARCH_PREFIX + query;
    }

    @Override
    public AudioItem loadItem(AudioPlayerManager manager, AudioReference reference) {
        String input = reference.identifier;
        if (input.startsWith(SEARCH_PREFIX) || input.startsWith(MUSIC_SEARCH_PREFIX)) {
            String query = input.substring(input.indexOf(':') + 1).trim();
            if (query.isEmpty())
                return AudioReference.NO_TRACK;
            input = SEARCH_PREFIX + query;
        } else if (VIDEO_ID.matcher(input).matches()) {
            input = Client.WATCH_URL + input;
        } else if (PLAYLIST_ID.matcher(input).matches()) {
            input = "https://www.youtube.com/playlist?list=" + input;
        } else if (URL.matcher(input).matches()) {
            if (!input.startsWith("http"))
                input = "https://" + input;
        } else {
            return null;
        }

        for (YoutubeProvider provider : providers) {
            if (Thread.currentThread().isInterrupted())
                throw new Failure("YouTube request cancelled.");

            try {
                AudioItem item = provider == NATIVE ? super.loadItem(manager, reference)
                    : ytdlp.loadItem(manager, new AudioReference(input, reference.title));
                if (item instanceof AudioTrack || item instanceof AudioPlaylist playlist && !playlist.getTracks().isEmpty()) {
                    log.info("YouTube metadata resolved provider={}", provider);
                    return item;
                }
                retry(provider, "metadata", null);
            } catch (RuntimeException failure) {
                if (interrupted(failure)) {
                    Thread.currentThread().interrupt();
                    throw new Failure("YouTube request cancelled.");
                }
                if (!retry(provider, "metadata", failure))
                    throw new Failure("YouTube request failed.");
            }
        }
        return AudioReference.NO_TRACK;
    }

    @Override
    public YoutubeAudioTrack buildAudioTrack(AudioTrackInfo info) {
        return new Track(info);
    }

    @Override
    public AudioTrack decodeTrack(AudioTrackInfo info, DataInput input) {
        if (!VIDEO_ID.matcher(info.identifier).matches())
            return null;

        return buildAudioTrack(new AudioTrackInfo(info.title, info.author, info.length, info.identifier,
            info.isStream, Client.WATCH_URL + info.identifier, info.artworkUrl, info.isrc));
    }

    @Override
    public void shutdown() {
        if (ytdlp != null)
            ytdlp.shutdown();
        super.shutdown();
    }

    private boolean retry(YoutubeProvider provider, String operation, Exception failure) {
        boolean retry = provider != providers.getLast();
        log.warn("YouTube {} provider={} cause={} fallback={}", operation, provider,
            cause(failure), retry ? providers.getLast() : "none");
        return retry;
    }

    // Messages can contain signed URLs, so only the reason or the exception type is logged.
    private static String cause(Exception failure) {
        if (failure == null)
            return "empty";

        Throwable root = failure;
        while (root.getCause() != null && !(root instanceof BoundedYtdlpSource.Failure))
            root = root.getCause();

        return root instanceof BoundedYtdlpSource.Failure ytdlp ? ytdlp.getReason().name() : root.getClass().getSimpleName();
    }

    private static boolean interrupted(Throwable failure) {
        if (Thread.currentThread().isInterrupted())
            return true;
        if (failure instanceof AllClientsFailedException clients) {
            for (ClientException client : clients.getClientExceptions())
                if (interrupted(client))
                    return true;
        }
        for (Throwable cause = failure; cause != null; cause = cause.getCause())
            if (cause instanceof InterruptedException || cause instanceof CancellationException
                    || cause instanceof InterruptedIOException && !(cause instanceof SocketTimeoutException))
                return true;

        return false;
    }
}
