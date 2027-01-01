package com.safjnest.bot.audio;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.List;
import java.util.ArrayList;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import com.github.topi314.lavalyrics.LyricsManager;
import com.github.topi314.lavalyrics.lyrics.AudioLyrics;
import com.github.topi314.lavasrc.mirror.DefaultMirroringAudioTrackResolver;
import com.github.topi314.lavasrc.spotify.SpotifySourceManager;
import com.safjnest.App;
import com.safjnest.bot.audio.AudioEffects.Effect;
import com.safjnest.bot.cache.managers.GuildCache;
import com.safjnest.bot.model.guild.GuildData;
import com.safjnest.config.LavalinkSettings;
import com.safjnest.config.PoTokenSettings;
import com.safjnest.config.SpotifySettings;
import com.safjnest.sound.model.Sound;
import com.safjnest.observability.Observability;

import io.micrometer.core.instrument.Gauge;
import com.safjnest.config.Settings;
import com.sedmelluq.discord.lavaplayer.format.StandardAudioDataFormats;
import com.sedmelluq.discord.lavaplayer.container.MediaContainerDetection;
import com.sedmelluq.discord.lavaplayer.container.MediaContainerDetectionResult;
import com.sedmelluq.discord.lavaplayer.container.MediaContainerHints;
import com.sedmelluq.discord.lavaplayer.container.MediaContainerRegistry;
import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.source.AudioSourceManagers;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.tools.io.MessageInput;
import com.sedmelluq.discord.lavaplayer.tools.io.MessageOutput;
import com.sedmelluq.discord.lavaplayer.track.AudioPlaylist;
import com.sedmelluq.discord.lavaplayer.track.AudioReference;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo;
import com.sedmelluq.lava.extensions.youtuberotator.YoutubeIpRotatorSetup;
import com.sedmelluq.lava.extensions.youtuberotator.planner.RotatingNanoIpRoutePlanner;
import com.sedmelluq.lava.extensions.youtuberotator.tools.ip.Ipv6Block;

import dev.lavalink.youtube.clients.Web;
import dev.lavalink.youtube.clients.WebEmbedded;
import net.dv8tion.jda.api.entities.Guild;

/**
 * I really would to know what this class does but i think quantum mechanics its
 * easier to explain.
 * 
 * after 2 years i still dont know what this class does
 * 
 * @author <a href="https://github.com/Leon412">Leon412</a>
 */
public class PlayerManager {
    private static volatile PlayerManager instance;
    private final Map<String, GuildMusicManager> guildMusicManagers = new ConcurrentHashMap<>();
    private final AudioPlayerManager audioPlayerManager = new DefaultAudioPlayerManager();
    LyricsManager lyricsManager;
    //private LavalinkClient lavalink; //i hope we dont have to use this bullshit

    public PlayerManager() {
        //lavalink = new LavalinkClient(Long.parseLong(Bot.getBotId()));
        //lavalink.addNode(new NodeOptions.Builder("beebot", URI.create(settingsLoader.getLavalinkHost()), settingsLoader.getLavalinkPassword(), null, 0).build());

        lyricsManager = new LyricsManager();
        audioPlayerManager.getConfiguration().setOutputFormat(StandardAudioDataFormats.DISCORD_PCM_S16_BE);

        registerYoutube();
        registerSpotify();

        AudioSourceManagers.registerRemoteSources(audioPlayerManager,
            com.sedmelluq.discord.lavaplayer.source.youtube.YoutubeAudioSourceManager.class);
        AudioSourceManagers.registerLocalSource(audioPlayerManager);

        if (Observability.enabled())
            Gauge.builder("beebot.audio.players.active", this, manager -> manager.guildMusicManagers.values()
                .stream().mapToInt(GuildMusicManager::activePlayerCount).sum()).register(Observability.registry());
    }

    private void registerYoutube() {
        LavalinkSettings settings = Settings.get().services().getLavalink();
        PoTokenSettings token = settings.tokenFor(Settings.get().runtime().host());
        YoutubeSource youtube = new YoutubeSource(settings);

        if (!App.isTesting() && settings.isRotorEnabled()) {
            RotatingNanoIpRoutePlanner planner = new RotatingNanoIpRoutePlanner(List.of(ipv6Block(settings.getIpv6block())));
            new YoutubeIpRotatorSetup(planner).forConfiguration(youtube.getHttpInterfaceManager(), false)
                .withMainDelegateFilter(youtube.getContextFilter())
                .setup();
        }

        if (token != null) {
            Web.setPoTokenAndVisitorData(token.getPotoken(), token.getVisitordata());
            WebEmbedded.setPoTokenAndVisitorData(token.getPotoken(), token.getVisitordata());
        }

        audioPlayerManager.registerSourceManager(youtube);
    }

    static Ipv6Block ipv6Block(String cidr) {
        if (cidr != null && cidr.contains("/") && Ipv6Block.isIpv6CidrBlock(cidr)) {
            Ipv6Block block = new Ipv6Block(cidr);
            if (block.getSize().compareTo(Ipv6Block.BLOCK64_IPS) >= 0)
                return block;
        }

        throw new IllegalStateException("services.lavalink.ipv6block requires an IPv6 CIDR with prefix length <= 64");
    }

    private void registerSpotify() {
        SpotifySettings spotifySettings = Settings.get().services().getSpotify();
        SpotifySourceManager spotify = new SpotifySourceManager(
                spotifySettings.getClientId(),
                spotifySettings.getClientSecret(),
                spotifySettings.getSpdc(),
                spotifySettings.getCountryCode(),
                (Void v) -> audioPlayerManager,
                new DefaultMirroringAudioTrackResolver(null));

        lyricsManager.registerLyricsManager(spotify);

        audioPlayerManager.registerSourceManager(spotify);
    }

    public static synchronized PlayerManager get() {
        if (instance == null)
            instance = new PlayerManager();

        return instance;
    }

    public static void resetGuildPlayback() {
        PlayerManager manager = instance;
        if (manager == null)
            return;

        for (GuildMusicManager music : manager.guildMusicManagers.values())
            music.resetPlayback();

        manager.guildMusicManagers.clear();
    }

    public GuildMusicManager getGuildMusicManager(Guild guild) {
        return guildMusicManagers.computeIfAbsent(guild.getId(), (identifier) -> {
            GuildMusicManager musicManager = new GuildMusicManager(audioPlayerManager,
                () -> GuildCache.withGuild(identifier, GuildData::isOverlapSound));
            guild.getAudioManager().setSendingHandler(musicManager.getAudioForwarder());
            return musicManager;
        });
    }

    public AudioPlayerManager getAudioPlayerManager() {
        return audioPlayerManager;
    }

    public void loadSound(Guild guild, Sound sound, AudioLoadResultHandler handler) {
        if (sound == null) {
            handler.noMatches();
            return;
        }

        GuildMusicManager music = getGuildMusicManager(guild);
        AudioLoadResultHandler playback = withSoundEffect(music.getSoundEffect(), handler);

        Thread.startVirtualThread(() -> {
            try {
                String file = SoundFiles.getInstance().resolve(sound).toString();
                audioPlayerManager.loadItemOrdered(music, file, playback);
            } catch (IOException | IllegalArgumentException exception) {
                handler.loadFailed(new FriendlyException("Sound file is unavailable.", FriendlyException.Severity.COMMON, exception));
            }
        });
    }

    public Future<Void> loadItemOrdered(Guild guild, String trackURL, AudioLoadResultHandler resultHandler) {
        GuildMusicManager guildMusicManager = getGuildMusicManager(guild);
        return audioPlayerManager.loadItemOrdered(guildMusicManager, YoutubeSource.playQuery(trackURL), resultHandler);
    }

    private AudioTrack createTrackFromBytes(byte[] mp3Data, String title) throws IOException {
        ByteArraySeekableInputStream seekable = new ByteArraySeekableInputStream(mp3Data);

        // Build detection with the default registry (Mp3, OGG, etc.)
        MediaContainerDetection detection = new MediaContainerDetection(
            MediaContainerRegistry.DEFAULT_REGISTRY,
            new AudioReference("in-memory", null), // "virtual identifier"
            seekable,
            MediaContainerHints.from(null, null)
        );

        MediaContainerDetectionResult result = detection.detectContainer();

        if (!result.isContainerDetected()) {
            throw new IOException("Could not detect media container from provided bytes");
        }

        AudioTrackInfo info = new AudioTrackInfo(
            title != null ? title : "Unknown",
            "TTS",
            seekable.getContentLength() / 16,
            "in-memory-" + System.currentTimeMillis(),
            false,
            null
        );

        return result.getContainerDescriptor().createTrack(info, seekable);
    }

    public Future<Void> loadItemOrdered(Guild guild, byte[] trackData, AudioLoadResultHandler resultHandler) {
        try {
            AudioTrack track = createTrackFromBytes(trackData, "TTS Audio");
            if (track != null) {
                withSoundEffect(getGuildMusicManager(guild).getSoundEffect(), resultHandler).trackLoaded(track);
            } else {
                resultHandler.noMatches();
            }
        } catch (Exception e) {
            resultHandler.loadFailed(new FriendlyException("Failed to load from byte[]", FriendlyException.Severity.FAULT, e));
        }

        return CompletableFuture.completedFuture(null);
    }

    public AudioTrack createTrack(Guild guild, String uri) {
        GuildMusicManager guildMusicManager = getGuildMusicManager(guild);
        List<AudioTrack> tracks = new ArrayList<>();
        try {
            audioPlayerManager.loadItemOrdered(guildMusicManager, uri, new AudioLoadResultHandler() {
                @Override
                public void trackLoaded(AudioTrack track) {
                    System.out.println("Loaded track: " + track.getInfo().title);
                    tracks.add(track);
                }

                @Override
                public void playlistLoaded(AudioPlaylist playlist) {
                    System.out.println("Loaded playlist: " + playlist.getName());
                    tracks.addAll(playlist.getTracks());
                }

                @Override
                public void noMatches() {
                }

                @Override
                public void loadFailed(FriendlyException exception) {
                    System.err.println("Failed to load audio item.");
                }
            }).get();
        } catch (InterruptedException | ExecutionException e) {
            e.printStackTrace();
        }

        return tracks.size() > 0 ? tracks.get(0) : null;
    }

    public String encodeTrack(AudioTrack track) {
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        MessageOutput output = new MessageOutput(outputStream);
        try {
            output.startMessage();
            audioPlayerManager.encodeTrack(output, track);
            //output.commitMessage(); //non so se serve mi mette la track due volte se lo uso

            output.finish();
        } catch (IOException e) {
            e.printStackTrace();
        }

        String encodedTrack = Base64.getEncoder().encodeToString(outputStream.toByteArray());

        return encodedTrack;
    }

    public AudioTrack decodeTrack(String encodedTrack) {
        ByteArrayInputStream inputStream = new ByteArrayInputStream(Base64.getDecoder().decode(encodedTrack));
        MessageInput input = new MessageInput(inputStream);
        AudioTrack decodedTrack = null;
        try {
            decodedTrack = audioPlayerManager.decodeTrack(input).decodedTrack;
        } catch (IOException e) {
            e.printStackTrace();
        }

        return decodedTrack;
    }

    public List<AudioTrack> decodeTracks(List<String> encodedTracks) {
        List<AudioTrack> decodedTracks = new ArrayList<>();
        
        for (String encodedTrack : encodedTracks) {
            ByteArrayInputStream inputStream = new ByteArrayInputStream(Base64.getDecoder().decode(encodedTrack));
            MessageInput input = new MessageInput(inputStream);
            
            try {
                AudioTrack decodedTrack = audioPlayerManager.decodeTrack(input).decodedTrack;
                if (decodedTrack != null) {
                    decodedTracks.add(decodedTrack);
                }
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
        
        return decodedTracks;
    }

    public void loadPlaylist(Guild guild, List<String> uris, AudioLoadResultHandler resultHandler) {
        GuildMusicManager guildMusicManager = getGuildMusicManager(guild);
        List<AudioTrack> tracks = new ArrayList<>();
        CountDownLatch latch = new CountDownLatch(uris.size());
    
        for (String uri : uris) {
            audioPlayerManager.loadItemOrdered(guildMusicManager, uri, new AudioLoadResultHandler() {
                @Override
                public void trackLoaded(AudioTrack track) {
                    tracks.add(track);
                    System.out.println("Loaded track: " + track.getInfo().title);
                    latch.countDown();
                }
    
                @Override
                public void playlistLoaded(AudioPlaylist playlist) {
                    System.out.println("Loaded playlist: " + playlist.getName());
                    tracks.addAll(playlist.getTracks());
                    latch.countDown();
                }
    
                @Override
                public void noMatches() {
                    latch.countDown();
                }
    
                @Override
                public void loadFailed(FriendlyException exception) {
                    System.err.println("Failed to load audio item.");
                    latch.countDown();
                }
            });
        }
    
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            e.printStackTrace();
        }
    
        SafjAudioPlaylist playlist = new SafjAudioPlaylist("Custom Playlist", tracks, null);
        resultHandler.playlistLoaded(playlist);
    }

    public AudioLyrics loadLyrics(AudioTrack track) {
        return lyricsManager.loadLyrics(track);
    }

    /* -------------------------------------------------------------------------- */

    private AudioLoadResultHandler withSoundEffect(Effect effect, AudioLoadResultHandler handler) {
        if (effect == Effect.NONE)
            return handler;

        return new AudioLoadResultHandler() {
            @Override
            public void trackLoaded(AudioTrack track) {
                AudioTrack rendered;
                try {
                    rendered = AudioEffects.apply(audioPlayerManager, track, effect);
                } catch (FriendlyException exception) {
                    handler.loadFailed(exception);
                    return;
                }

                handler.trackLoaded(rendered);
            }

            @Override
            public void playlistLoaded(AudioPlaylist playlist) {
                handler.playlistLoaded(playlist);
            }

            @Override
            public void noMatches() {
                handler.noMatches();
            }

            @Override
            public void loadFailed(FriendlyException exception) {
                handler.loadFailed(exception);
            }
        };
    }

}
