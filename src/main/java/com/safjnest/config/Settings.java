package com.safjnest.config;

import java.nio.file.Path;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonProperty;

public record Settings(Runtime runtime, Api api, BotSettings bot, ServiceSettings services) {
    public Settings {
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(bot, "bot");
        Objects.requireNonNull(services, "services");

        if (api == null)
            api = new Api(null, null, null, null, null);
    }

    public static Settings get() {
        return Loaded.instance;
    }

    public String botDatabaseName() {
        DatabaseSettings database = runtime.testing() ? services.getTestDatabase() : null;
        if (database == null)
            database = services.getDatabase();

        return database.getDatabaseName();
    }

    public record Runtime(boolean testing, String host, String bot, ChampionRefresh championRefresh) {
        public Runtime(boolean testing, String host, String bot) {
            this(testing, host, bot, null);
        }

        public Runtime {
            if (championRefresh == null)
                championRefresh = new ChampionRefresh(null, null, null);
        }
    }

    public record ChampionRefresh(Boolean enabled, String time, String zone) {
        public ChampionRefresh {
            time = time == null ? "23:00" : LocalTime.parse(time).toString();
            zone = zone == null ? ZoneId.systemDefault().getId() : ZoneId.of(zone).getId();
        }

        public boolean enabledIn(boolean testing) {
            return enabled == null ? !testing : enabled;
        }
    }

    public record Api(Integer port, String cdnUrl, Discord discord,
            @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String lolBearerToken, Mcp mcp, boolean lolCloudflareCache) {
        public Api(Integer port, String cdnUrl, Discord discord, String lolBearerToken, Mcp mcp) {
            this(port, cdnUrl, discord, lolBearerToken, mcp, false);
        }

        public Api {
            if (port == null)
                port = 8080;
            if (port < 0 || port > 65535)
                throw new IllegalArgumentException("Invalid API port");
        }

        @Override
        public String toString() {
            return "Api[port=" + port + ", cdnUrl=" + cdnUrl + ", discord=" + discord + "]";
        }
    }

    public record Mcp(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String bearerToken) {
        @Override
        public String toString() {
            return "Mcp[]";
        }
    }

    public record Discord(String clientId,
            @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String clientSecret,
            @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String encryptionKey,
            String allowedRedirectUris) {
        @Override
        public String toString() {
            return "Discord[clientId=" + clientId + "]";
        }
    }

    private static final class Loaded {
        private static final Settings instance = SettingsLoader.load(Path.of("."), System.getenv());
    }
}
