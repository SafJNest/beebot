package com.safjnest.config;

import java.util.Map;
import lombok.Data;

@Data
public class LavalinkSettings {
    public enum YoutubeProvider {
        NATIVE, YTDLP
    }

    private Map<String, PoTokenSettings> tokens;

    private String ipv6block;
    private boolean potokenEnabled;
    private boolean rotorEnabled;
    private YoutubeProvider youtubeProvider = YoutubeProvider.NATIVE;
    private boolean youtubeFallbackEnabled = true;
    private boolean ytdlpEnabled;
    private String ytdlpPath = "yt-dlp";
    private String ytdlpNodePath;
    private int ytdlpProxyPort;

    public PoTokenSettings tokenFor(String host) {
        if (!potokenEnabled)
            return null;

        PoTokenSettings token = tokens == null || host == null || host.isBlank() ? null : tokens.get(host);
        if (token == null || token.getPotoken() == null || token.getPotoken().isBlank()
                || token.getVisitordata() == null || token.getVisitordata().isBlank())
            throw new IllegalStateException("services.lavalink.tokens[runtime.host] requires both potoken and visitordata");

        return token;
    }
}
