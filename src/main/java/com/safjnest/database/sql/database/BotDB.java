package com.safjnest.database.sql.database;

import com.safjnest.exception.Exception;
import com.safjnest.exception.Exception.Type;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import com.safjnest.bot.audio.PlayerManager;
import com.safjnest.bot.model.guild.GuildData;
import com.safjnest.bot.model.guild.BlacklistData;
import com.safjnest.bot.model.guild.ChannelData;
import com.safjnest.bot.model.guild.alert.AlertData;
import com.safjnest.bot.model.guild.alert.RewardData;
import com.safjnest.bot.model.guild.alert.TwitchData;
import com.safjnest.bot.model.guild.alert.AlertSendType;
import com.safjnest.bot.model.guild.alert.AlertType;
import com.safjnest.database.sql.AbstractDB;
import com.safjnest.database.sql.QueryRecord;
import com.safjnest.database.sql.QueryRecordParser;
import com.safjnest.config.Settings;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;

/**
 * Useless (now usefull) class but {@link <a href="https://github.com/Leon412">Leon412</a>} is one
 * of the biggest caterpies ever made
 */
public class BotDB extends AbstractDB {
    private static final String SHARED_SOUND_TABLE = "`" + SoundDB.CATALOG + "`.`sound`";
    private static final int CACHE_BATCH_SIZE = 500;

    private static BotDB instance;

    private final Supplier<Connection> connections;

    static {
        instance = new BotDB();
    }

    public BotDB() {
        this(null);
    }

    public BotDB(Supplier<Connection> connections) {
        this.connections = connections;
    }

    @Override
    public Connection getConnection() {
        return connections == null ? super.getConnection() : connections.get();
    }

    @Override
	protected String getDatabase() {
		return Settings.get().botDatabaseName();
	}

    String guildTable() {
        return qualifiedTable("guild");
    }

    private String qualifiedTable(String table) {
        return "`" + getDatabase().replace("`", "``") + "`.`" + table + "`";
    }

    public static BotDB get() {
        return instance;
    }

    public static List<QueryRecord> getGuildsData(String filter){
        String query = "SELECT guild_id, prefix, exp_enabled, threshold, blacklist_channel FROM guild WHERE " + filter + ";";
        return instance.query(query);
    }

    public static QueryRecord getDefaultVoice(String guild_id) {
        return instance.lineQuery("SELECT name_tts, language_tts FROM guild WHERE guild_id = '" + guild_id + "';");
    }

    public static List<QueryRecord> getGuildData(){
        String query = "SELECT guild_id, prefix, exp_enabled, name_tts, language_tts, threshold, blacklist_channel, blacklist_enabled, league_shard, overlap_sound FROM guild;";
        return instance.query(query);
    }

    public static QueryRecord getGuildData(String guild_id) {
        String query = "SELECT guild_id, PREFIX, exp_enabled, name_tts, language_tts, threshold, blacklist_channel, blacklist_enabled, league_shard, overlap_sound FROM guild WHERE guild_id = '" + guild_id + "';";
        return instance.lineQuery(query);
    }

    public static List<QueryRecord> getGuildData(Collection<String> guildIds) {
        return instance.readGuildData(guildIds);
    }

    public List<QueryRecord> readGuildData(Collection<String> guildIds) {
        return cacheRows("SELECT guild_id, prefix, exp_enabled, name_tts, language_tts, threshold, blacklist_channel, blacklist_enabled, league_shard, overlap_sound FROM guild WHERE guild_id IN (%s)", guildIds);
    }

    public static List<QueryRecord> getChannelData(Collection<String> guildIds) {
        return instance.readGuildChannels(guildIds);
    }

    public List<QueryRecord> readGuildChannels(Collection<String> guildIds) {
        return cacheRows("SELECT id, channel_id, guild_id, exp_enabled, exp_modifier, stats_enabled, league_shard FROM channel WHERE guild_id IN (%s)", guildIds);
    }

    public static List<QueryRecord> getWarnings(Collection<String> guildIds) {
        return instance.readGuildActions(guildIds);
    }

    public List<QueryRecord> readGuildActions(Collection<String> guildIds) {
        return cacheRows("SELECT id, guild_id, action, action_role, action_time, infractions, infractions_time FROM automated_action WHERE guild_id IN (%s) ORDER BY infractions DESC", guildIds);
    }

    public static List<QueryRecord> getAliases(Collection<String> userIds) {
        return instance.readUserAliases(userIds);
    }

    public List<QueryRecord> readUserAliases(Collection<String> userIds) {
        return cacheRows("SELECT id, user_id, name, command FROM alias WHERE user_id IN (%s)", userIds);
    }

    public int saveUserAlias(String userId, String name, String command) {
        return guildTransaction(false, connection -> guildInsert(connection,
            "INSERT INTO alias(user_id, name, command) VALUES (?, ?, ?)", userId, name, command));
    }

    public boolean deleteUserAlias(String userId, int id) {
        return guildTransaction(false, connection -> guildExecute(connection,
            "DELETE FROM alias WHERE user_id = ? AND id = ?", userId, id) == 1);
    }

    public QueryRecord readMember(String guildId, String userId) {
        return guildTransaction(true, connection -> {
            List<QueryRecord> rows = guildQuery(connection,
                "SELECT id, user_id, guild_id, experience, level, messages, update_time FROM member WHERE guild_id = ? AND user_id = ?",
                guildId, userId);

            return rows.isEmpty() ? new QueryRecord() : rows.get(0);
        });
    }

    public String saveMember(String guildId, String userId, String prefix,
            int experience, int level, int messages, int updateTime) {
        return guildTransaction(false, connection -> {
            lockGuild(connection, guildId, prefix);

            List<QueryRecord> rows = guildQuery(connection,
                "SELECT id FROM member WHERE guild_id = ? AND user_id = ? FOR UPDATE", guildId, userId);
            String id = rows.isEmpty()
                ? String.valueOf(guildInsert(connection, "INSERT INTO member(guild_id, user_id) VALUES (?, ?)", guildId, userId))
                : rows.get(0).get("id");

            guildExecute(connection, "UPDATE member SET experience = ?, level = ?, messages = ?, update_time = ? WHERE id = ?",
                experience, level, messages, updateTime, id);

            return id;
        });
    }

    public static boolean updateVoiceGuild(String guild_id, String language, String voice) {
        String query = "INSERT INTO guild (guild_id, language_tts, name_tts) VALUES ('" + guild_id + "', '" + language + "', '" + voice + "') ON DUPLICATE KEY UPDATE language_tts = '" + language + "', name_tts = '" + voice + "'";
        return instance.defaultQuery(query);
    }

    public static boolean insertGuild(String guild_id, String prefix) {
        String query = "INSERT INTO guild (guild_id, PREFIX, exp_enabled, threshold, blacklist_channel) VALUES ('" + guild_id + "', '" + prefix + "', '1', '0', null) ON DUPLICATE KEY UPDATE prefix = '" + prefix + "';";
        return instance.defaultQuery(query);
    }


    public static List<QueryRecord> getUsersByExp(String guild_id, int limit) {
        if (limit == 0) {
            return instance.query("SELECT user_id, messages, level, experience as exp from member WHERE guild_id = '" + guild_id + "' order by experience DESC;");
        }
        return instance.query("SELECT user_id, messages, level, experience as exp from member WHERE guild_id = '" + guild_id + "' order by experience DESC limit " + limit + ";");
    }



    public static boolean toggleLevelUp(String guild_id, boolean toggle) {
        return instance.defaultQuery("INSERT INTO guild(guild_id, exp_enabled) VALUES ('" + guild_id + "', '" + (toggle ? "1" : "0") + "') ON DUPLICATE KEY UPDATE exp_enabled = '" + (toggle ? "1" : "0") + "';");
    }

    public static boolean toggleBlacklist(String guild_id, boolean toggle) {
        return instance.defaultQuery("UPDATE guild SET blacklist_enabled = " + (toggle ? 1 : 0) + " WHERE guild_id = '" + guild_id + "';");
    }


    public static boolean setPrefix(String guild_id, String prefix) {
        return instance.defaultQuery("INSERT INTO guild(guild_id, prefix)" + "VALUES('" + guild_id + "','" + prefix +"') ON DUPLICATE KEY UPDATE prefix = '" + prefix + "';");
    }

    public static boolean updatePrefix(String guild_id, String prefix) {
        return instance.defaultQuery("UPDATE guild SET prefix = '" + prefix + "' WHERE guild_id = '" + guild_id + "';");
    }

    public static boolean setGreet(String userId, String guildId, String soundId) {
        return com.safjnest.bot.cache.managers.UserCache.withUser(userId,
            user -> user.setGreet(guildId, soundId));
    }

    public static boolean deleteGreet(String userId, String guildId) {
        return com.safjnest.bot.cache.managers.UserCache.withUser(userId,
            user -> user.unsetGreet(guildId));
    }

    public static boolean setBlacklistChannel(String blacklist_channel, String guild_id) {
        return instance.defaultQuery("UPDATE guild SET blacklist_channel = '" + blacklist_channel + "' WHERE guild_id = '" + guild_id +  "';");
    }

    public static boolean setBlacklistThreshold(String threshold, String guild_id) {
        return instance.defaultQuery("UPDATE guild SET threshold = '" + threshold + "' WHERE guild_id = '" + guild_id +  "';");
    }

    public static boolean enableBlacklist(String guild_id, String threshold, String blacklist_channel) {
        return instance.defaultQuery("INSERT INTO guild(guild_id, threshold, blacklist_channel, blacklist_enabled)" + "VALUES('" + guild_id + "','" + threshold +"', '" + blacklist_channel + "', 1) ON DUPLICATE KEY UPDATE threshold = '" + threshold + "', blacklist_channel = '" + blacklist_channel + "', blacklist_enabled = 1;");
    }

    public static boolean insertUserBlacklist(String user_id, String guild_id){
        return instance.defaultQuery("INSERT INTO blacklist VALUES('" + user_id + "', '" + guild_id + "')");
    }

    public static int getBlacklistBan(String user_id){
        return instance.lineQuery("SELECT count(user_id) as times from blacklist WHERE user_id = '" + user_id + "'").getAsInt("times");
    }

    public static boolean deleteBlacklist(String guild_id, String user_id){
        return instance.defaultQuery("DELETE FROM blacklist WHERE guild_id = '" + guild_id + "' AND user_id = '" + user_id + "'");
    }

    public static List<QueryRecord> getGuildByThreshold(int threshold, String guild_id){
        return instance.query("SELECT guild_id, blacklist_channel, threshold FROM guild WHERE blacklist_enabled = 1 AND threshold <= '" + threshold + "' AND blacklist_channel IS NOT NULL AND guild_id != '" + guild_id + "'");
    }

    public static boolean insertCommand(String guild_id, String author_id, String command, String args){
        return instance.defaultQuery("INSERT INTO command(name, time, user_id, guild_id, args) VALUES ('" + command + "', '" + new Timestamp(System.currentTimeMillis()) + "', '" + author_id + "', '"+ guild_id +"', '"+ fixSQL(args) +"');");
    }

    public static int getBannedTimes(String user_id){
        return instance.lineQuery("SELECT count(user_id) as times from blacklist WHERE user_id = '" + user_id + "'").getAsInt("times");
    }

    public static int getBannedTimesInGuild(String guild_id){
        return instance.lineQuery("SELECT count(user_id) as times from blacklist WHERE guild_id = '" + guild_id + "'").getAsInt("times");
    }

    public List<QueryRecord> readGreet(String userId, String scope) {
        return greetTransaction(true, connection -> guildQuery(connection,
            "SELECT g.guild_id, g.sound_id FROM " + qualifiedTable("greeting") + " g JOIN " + SHARED_SOUND_TABLE + " s ON g.sound_id=s.id"
                + " WHERE g.user_id=? AND g.guild_id=?", userId, scope));
    }

    public List<QueryRecord> readGreets(String userId) {
        return greetTransaction(true, connection -> guildQuery(connection,
            "SELECT g.guild_id, g.sound_id FROM " + qualifiedTable("greeting") + " g JOIN " + SHARED_SOUND_TABLE + " s ON g.sound_id=s.id"
                + " WHERE g.user_id=?", userId));
    }

    public String resolveGreet(String userId, String guildId) {
        return greetTransaction(true, connection -> {
            List<QueryRecord> rows = guildQuery(connection,
                "SELECT g.guild_id AS scope, g.sound_id, s.user_id, s.guild_id, s.public"
                    + " FROM " + qualifiedTable("greeting") + " g JOIN " + SHARED_SOUND_TABLE + " s ON g.sound_id=s.id"
                    + " WHERE g.user_id=? AND g.guild_id IN (?, '0')"
                    + " ORDER BY CASE WHEN g.guild_id='0' THEN 1 ELSE 0 END LIMIT 1", userId, guildId);
            if (rows.isEmpty())
                return null;

            QueryRecord greet = rows.getFirst();
            return greetAllowed(greet, userId, greet.get("scope")) ? greet.get("sound_id") : null;
        });
    }

    public void saveGreet(String userId, String guildId, String soundId) {
        greetTransaction(false, connection -> {
            if (soundId == null) {
                guildExecute(connection, "DELETE FROM " + qualifiedTable("greeting") + " WHERE user_id=? AND guild_id=?", userId, guildId);
                return null;
            }

            List<QueryRecord> rows = guildQuery(connection,
                "SELECT user_id, guild_id, public FROM " + SHARED_SOUND_TABLE + " WHERE id=? FOR UPDATE", soundId);
            if (rows.isEmpty())
                throw new Exception(Type.NOT_FOUND, "sound_not_found", "Sound not found");

            if (!greetAllowed(rows.getFirst(), userId, guildId))
                throw new Exception(Type.INVALID_REQUEST, "private_sound_wrong_guild", "Private sound cannot be used in this context");

            guildExecute(connection,
                "INSERT INTO " + qualifiedTable("greeting")
                    + " (user_id,guild_id,sound_id) VALUES (?,?,?) ON DUPLICATE KEY UPDATE sound_id=VALUES(sound_id)",
                userId, guildId, soundId);

            return null;
        });
    }

    public static boolean setAlertMessage(String ID, String message) {
        Connection c = instance.getConnection();
        if(c == null) return false;

        try (PreparedStatement pstmt = c.prepareStatement("UPDATE alert SET message = ? WHERE ID = ?")) {
            pstmt.setString(1, message);
            pstmt.setString(2, ID);
            int affectedRows = pstmt.executeUpdate();
            c.commit();
            return affectedRows > 0;
        } catch (SQLException ex) {
            if (c != null) {
                try {
                    c.rollback();
                } catch (SQLException rollbackEx) {
                    System.out.println("Rollback failed: " + rollbackEx.getMessage());
                }
            }
            System.out.println("Query execution failed: " + ex.getMessage());
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (SQLException closeEx) {
                    System.out.println("Failed to close connection: " + closeEx.getMessage());
                }
            }
        }
        return false;
    }

    public static boolean setAlertPrivateMessage(String ID, String message) {
        Connection c = instance.getConnection();
        if(c == null) return false;

        try (PreparedStatement pstmt = c.prepareStatement("UPDATE alert SET private_message = ? WHERE ID = ?")) {
            pstmt.setString(1, message);
            pstmt.setString(2, ID);
            int affectedRows = pstmt.executeUpdate();
            c.commit();
            return affectedRows > 0;
        } catch (SQLException ex) {
            if (c != null) {
                try {
                    c.rollback();
                } catch (SQLException rollbackEx) {
                    System.out.println("Rollback failed: " + rollbackEx.getMessage());
                }
            }
            System.out.println("Query execution failed: " + ex.getMessage());
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (SQLException closeEx) {
                    System.out.println("Failed to close connection: " + closeEx.getMessage());
                }
            }
        }
        return false;
    }

    public static boolean setAlertChannel(String ID, String channel) {
        return instance.defaultQuery("UPDATE alert SET channel = '" + channel + "' WHERE ID = '" + ID + "';");
    }

    public static boolean setAlertEnabled(String ID, boolean toggle) {
        return instance.defaultQuery("UPDATE alert SET enabled = '" + (toggle ? 1 : 0) + "' WHERE ID = '" + ID + "';");
    }

    public static List<QueryRecord> getAlertsRoles(String guild_id) {
        return instance.query("SELECT r.id as row_id, a.id as alert_id, r.role_id as role_id  FROM alert_role as r JOIN alert as a ON r.alert_id = a.id WHERE a.guild_id = '" + guild_id + "';");
    }

    public static int createAlert(String guild_id, String message, String privateMessage, String channelId, AlertSendType sendType, AlertType type) {
        int id = 0;
        String query = "INSERT INTO alert(guild_id, message, private_message, channel, enabled, send_type, type) VALUES(?, ?, ?, ?, 1, ?, ?);";

        Connection c = instance.getConnection();
        if(c == null) return id;

        try (PreparedStatement pstmt = c.prepareStatement(query, Statement.RETURN_GENERATED_KEYS)) {
            pstmt.setString(1, guild_id);
            pstmt.setString(2, message);
            if (privateMessage != null) {
                pstmt.setString(3, privateMessage);
            } else {
                pstmt.setNull(3, Types.VARCHAR);
            }
            pstmt.setString(4, channelId);
            pstmt.setInt(5, sendType.ordinal());
            pstmt.setInt(6, type.ordinal());

            pstmt.executeUpdate();

            try (ResultSet generatedKeys = pstmt.getGeneratedKeys()) {
                if (generatedKeys.next()) {
                    id = generatedKeys.getInt(1);
                }
            }
            c.commit();
        } catch (SQLException ex) {
            if (c != null) {
                try {
                    c.rollback();
                } catch (SQLException rollbackEx) {
                    System.out.println("Rollback failed: " + rollbackEx.getMessage());
                }
            }
            System.out.println("Query execution failed: " + ex.getMessage());
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (SQLException closeEx) {
                    System.out.println("Failed to close connection: " + closeEx.getMessage());
                }
            }
        }
        return id;
    }

    public static boolean createRewardData(String alertID, int level, boolean temporary) {
        return instance.defaultQuery("INSERT INTO alert_reward(alert_id, level, temporary) VALUES('" + alertID + "', '" + level + "', '" + (temporary ? 1 : 0) + "');");
    }

    public static boolean createTwitchData(String alertId, String streamerId, String roleId) {
        String query = "INSERT INTO alert_twitch (alert_id, streamer_id, role_id) VALUES (?, ?, ?);";
        try (Connection conn = instance.getConnection(); PreparedStatement pstmt = conn.prepareStatement(query)) {
            pstmt.setString(1, alertId);
            pstmt.setString(2, streamerId);
            if (roleId != null) {
                pstmt.setString(3, roleId);
            } else {
                pstmt.setNull(3, java.sql.Types.VARCHAR);
            }
            int affectedRows = pstmt.executeUpdate();
            conn.commit();
            return affectedRows > 0;
        } catch (SQLException e) {
            e.printStackTrace();
            return false;
        }
    }

    public static boolean updateTwitchRole(int alertId, String roleId) {
        return instance.defaultQuery("UPDATE alert_twitch SET role_id = '" + roleId + "' WHERE alert_id = '" + alertId + "';");
    }

    public static List<QueryRecord> getAlerts(String guild_id) {
        String query = "SELECT " +
                       "a.id AS alert_id, " +
                       "a.message, " +
                       "a.private_message, " +
                       "a.channel, " +
                       "a.enabled, " +
                       "a.send_type, " +
                       "a.type, " +
                       "r.id AS reward_id, " +
                       "r.level AS level, " +
                       "r.temporary AS temporary, " +
                       "t.id AS twitch_id, " +
                       "t.streamer_id, " +
                       "t.role_id " +
                       "FROM alert AS a " +
                       "LEFT JOIN alert_reward AS r ON a.id = r.alert_id " +
                       "LEFT JOIN alert_twitch AS t ON a.id = t.alert_id " +
                       "WHERE a.guild_id = '" + guild_id + "';";
        return instance.query(query);
    }

    public static boolean deleteAlert(String valueOf) {
        return instance.defaultQuery("DELETE FROM alert WHERE id = '" + valueOf + "';");
    }

    public static boolean deleteAlertRoles(String valueOf) {
        return instance.defaultQuery("DELETE FROM alert_role WHERE alert_id = '" + valueOf + "';");
    }

    public static boolean alertUpdateSendType(String valueOf, AlertSendType sendType) {
        return instance.defaultQuery("UPDATE alert SET send_type = '" + sendType.ordinal() + "' WHERE id = '" + valueOf + "';");
    }

    public static HashMap<Integer, String> createRolesAlert(String valueOf, String[] roles) {

        String values = "";
        for(String role : roles) {
            if(role != null) {
                values += "('" + valueOf + "', '" + role + "'), ";
            }
        }

        if (values.isEmpty()) {
            return null;
        }

        values = values.substring(0, values.length() - 2);
        if (deleteAlertRoles(valueOf) && instance.defaultQuery("INSERT INTO alert_role(alert_id, role_id) VALUES " + values + ";")) {
            HashMap<Integer, String> roleMap = new HashMap<>();
            List<QueryRecord> result = instance.query("SELECT id, role_id FROM alert_role WHERE alert_id = '" + valueOf + "';");
            for(QueryRecord row : result) {
                roleMap.put(row.getAsInt("id"), row.get("role_id"));
            }
            return roleMap;
        }

        return null;

    }


    public static String insertChannelData(String guild_id, String channel_id) {
        String id = "0";

        Connection c = instance.getConnection();
        if(c == null) return id;

        try (Statement stmt = c.createStatement()) {
            instance.query(stmt, "INSERT INTO channel(guild_id, channel_id) VALUES('" + guild_id + "','" + channel_id + "');");
            id = instance.lineQuery(stmt, "SELECT LAST_INSERT_ID() AS id; ").get("id");
            c.commit();
        } catch (SQLException ex) {
            if (c != null) {
                try {
                    c.rollback();
                } catch (SQLException rollbackEx) {
                    System.out.println("Rollback failed: " + rollbackEx.getMessage());
                }
            }
            System.out.println("Query execution failed: " + ex.getMessage());
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (SQLException closeEx) {
                    System.out.println("Failed to close connection: " + closeEx.getMessage());
                }
            }
        }
        return id;
    }

    public static List<QueryRecord> getChannelData(String guild_id) {
        return instance.query("SELECT id, channel_id, guild_id, exp_enabled, exp_modifier, stats_enabled, league_shard FROM channel WHERE guild_id = '" + guild_id + "';");
    }

    public static boolean setChannelExpModifier(String ID, double exp_modifier) {
        return instance.defaultQuery("UPDATE channel SET exp_modifier = '" + exp_modifier + "' WHERE id = '" + ID + "';");
    }

    public static boolean setChannelExpEnabled(String ID, boolean toggle) {
        return instance.defaultQuery("UPDATE channel SET exp_enabled = '" + (toggle ? 1 : 0) + "' WHERE id = '" + ID + "';");
    }

    public static boolean setChannelCommandEnabled(String ID, boolean toggle) {
        return instance.defaultQuery("UPDATE channel SET stats_enabled = '" + (toggle ? 1 : 0) + "' WHERE id = '" + ID + "';");
    }

    public static boolean deleteChannelData(String ID) {
        return instance.defaultQuery("DELETE FROM channel WHERE id = '" + ID + "';");
    }


    public static String insertUserData(String guild_id, String user_id) {
        String id = "0";

        Connection c = instance.getConnection();
        if(c == null) return id;

        try (Statement stmt = c.createStatement()) {
            instance.query(stmt, "INSERT INTO member(guild_id, user_id) VALUES('" + guild_id + "','" + user_id + "');");
            id = instance.lineQuery(stmt, "SELECT LAST_INSERT_ID() AS id; ").get("id");
            c.commit();
        } catch (SQLException ex) {
            if (c != null) {
                try {
                    c.rollback();
                } catch (SQLException rollbackEx) {
                    System.out.println("Rollback failed: " + rollbackEx.getMessage());
                }
            }
            System.out.println("Query execution failed: " + ex.getMessage());
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (SQLException closeEx) {
                    System.out.println("Failed to close connection: " + closeEx.getMessage());
                }
            }
        }
        return id;
    }

    public static QueryRecord getUserData(String guild_id, String user_id) {
        return instance.lineQuery("SELECT id, user_id, guild_id, experience, level, messages, update_time FROM member WHERE user_id = '"+ user_id +"' AND guild_id = '" + guild_id + "';");
    }

    public static boolean updateUserDataExperience(String ID, int experience, int level, int messages) {
        return instance.defaultQuery("UPDATE member SET experience = '" + experience + "', level = '" + level + "', messages = '" + messages + "' WHERE id = '" + ID + "';");
    }

    public static boolean updateUserDataUpdateTime(String ID, int updateTime) {
        return instance.defaultQuery("UPDATE member SET update_time = '" + updateTime + "' WHERE id = '" + ID + "';");
    }

    public static QueryRecord getUserExp(String id, String id2) {
        return instance.lineQuery("SELECT experience, level, messages FROM member WHERE user_id = '" + id + "' AND guild_id = '" + id2 + "'");
    }


    public static List<QueryRecord> getAliases(String user_id) {
        return instance.query("SELECT id, name, command FROM alias WHERE user_id = '" + user_id + "';");
    }

    public static int createAlias(String user_id, String name, String command) {
        int id = 0;

        Connection c = instance.getConnection();
        if(c == null) return id;

        try (Statement stmt = c.createStatement()) {
            instance.query(stmt, "INSERT INTO alias(user_id, name, command) VALUES('" + user_id + "','" + name + "','" + command + "');");
            id = instance.lineQuery(stmt, "SELECT LAST_INSERT_ID() AS id; ").getAsInt("id");
            c.commit();
        } catch (SQLException ex) {
            if (c != null) {
                try {
                    c.rollback();
                } catch (SQLException rollbackEx) {
                    System.out.println("Rollback failed: " + rollbackEx.getMessage());
                }
            }
            System.out.println("Query execution failed: " + ex.getMessage());
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (SQLException closeEx) {
                    System.out.println("Failed to close connection: " + closeEx.getMessage());
                }
            }
        }
        return id;
    }

    public static boolean deleteAlias(String toDelete) {
        return instance.defaultQuery("DELETE FROM alias WHERE id = '" + toDelete + "';");
    }



    public static HashMap<String, List<QueryRecord>> getCustomCommandData(String guild_id) {
        HashMap<String, List<QueryRecord>> commandData = new HashMap<>();
        List<QueryRecord> result = instance.query("SELECT ID,name,description,slash FROM commands WHERE guild_id = " + guild_id);

        if (result.isEmpty()) {
            return null;
        }
        commandData.put("commands", result);

        String ids = String.join(", ", columnValues(result, "ID"));

        List<QueryRecord> optionResult = instance.query("SELECT ID,command_id,`key`,description,required,type FROM command_option WHERE command_id IN (" + ids + ")");
        commandData.put("options", optionResult);

        List<QueryRecord> valueResult = null;
        if (!optionResult.isEmpty()) {
            String optionIds = String.join(", ", columnValues(optionResult, "ID"));
            valueResult = instance.query("SELECT ID,option_id,`key`,value FROM command_option_value WHERE option_id IN (" + optionIds + ")");
            commandData.put("values", valueResult);
        }

        List<QueryRecord> taskResult = instance.query("SELECT ID,command_id,type,`order` FROM command_task WHERE command_id IN (" + ids + ") order by `order`");
        commandData.put("tasks", taskResult);

        String taskIds = String.join(", ", columnValues(taskResult, "ID"));
        List<QueryRecord> taskValueResult = instance.query("SELECT ID,task_id,value,from_option FROM command_task_value WHERE task_id IN (" + taskIds + ")");
        commandData.put("task_values", taskValueResult);

        String taskValueIds = String.join(", ", columnValues(taskValueResult, "ID"));
        List<QueryRecord> taskMessage = instance.query("SELECT ID,task_value_id,message FROM command_task_message WHERE task_value_id IN (" + taskValueIds + ")");
        if (!taskMessage.isEmpty()) {
            commandData.put("task_messages", taskMessage);
        }
        return commandData;
    }

    public static boolean updateShard(String valueOf, LeagueShard shard) {
        return instance.defaultQuery("UPDATE guild SET league_shard = '" + shard.ordinal() + "' WHERE guild_id = '" + valueOf + "';");
    }

    public static boolean updateShardChannel(String valueOf, LeagueShard shard) {
        return instance.defaultQuery("UPDATE channel SET league_shard = '" + shard.ordinal() + "' WHERE id = '" + valueOf + "';");
    }

    public static List<QueryRecord> getTwitchSubscriptions(String streamer_id) {
        return instance.guildTransaction(true, connection -> instance.guildQuery(connection, """
            SELECT a.guild_id FROM alert_twitch t JOIN alert a ON a.id = t.alert_id WHERE t.streamer_id = ?
            """, streamer_id));
    }

    public static int createPlaylist(String name, String user_id) {
        int id = 0;

        Connection c = instance.getConnection();
        if(c == null) return id;

        try (Statement stmt = c.createStatement()) {
            instance.query(stmt, "INSERT INTO playlist(name, user_id) VALUES('" + name + "','" + user_id + "');");
            id = instance.lineQuery(stmt, "SELECT LAST_INSERT_ID() AS id; ").getAsInt("id");
            c.commit();
        } catch (SQLException ex) {
            if (c != null) {
                try {
                    c.rollback();
                } catch (SQLException rollbackEx) {
                    System.out.println("Rollback failed: " + rollbackEx.getMessage());
                }
            }
            System.out.println("Query execution failed: " + ex.getMessage());
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (SQLException closeEx) {
                    System.out.println("Failed to close connection: " + closeEx.getMessage());
                }
            }
        }
        return id;
    }

    public static List<QueryRecord> getPlaylists(String user_id) {
        return instance.query("SELECT id, name, created_at FROM playlist WHERE user_id = '" + user_id + "';");
    }

    public static QueryRecord getPlaylist(String user_id, int playlist_id) {
        return instance.lineQuery("SELECT id, name, created_at FROM playlist WHERE user_id = '" + user_id + "' AND id = " + playlist_id + ";");
    }

    public static List<QueryRecord> getPlaylistsWithSize(String user_id) {
        return instance.query("SELECT id, name, created_at, (select count(*) as size from playlist_track where playlist_id = p.id) as size FROM playlist p WHERE user_id = '" + user_id + "';");
    }

    public static QueryRecord getPlaylistByIdWithSize(int playlist_id) {
        return instance.lineQuery("SELECT id, name, user_id, created_at, (select count(*) as size from playlist_track where playlist_id = p.id) as size FROM playlist p WHERE id = '" + playlist_id + "';");
    }

    public static int deletePlaylist(int playlist_id, String user_id) {

        Connection c = instance.getConnection();
        if(c == null) return -2;

        try (Statement stmt = c.createStatement()) {
            QueryRecord search = instance.lineQuery("SELECT user_id FROM playlist WHERE id = '" + playlist_id + "';");

            if(search.isEmpty()) {
                return 0;
            }

            if(!search.get("user_id").equals(user_id)) {
                return -1;
            }

            instance.query(stmt, "DELETE FROM playlist WHERE id = '" + playlist_id + "';");
            c.commit();

            return 1;
        } catch (SQLException ex) {
            if (c != null) {
                try {
                    c.rollback();
                } catch (SQLException rollbackEx) {
                    System.out.println("Rollback failed: " + rollbackEx.getMessage());
                }
            }
            System.out.println("Query execution failed: " + ex.getMessage());
            return -2;
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (SQLException closeEx) {
                    System.out.println("Failed to close connection: " + closeEx.getMessage());
                }
            }
        }
    }

    public static int deletePlaylistSong(int playlist_id, int song_id, String user_id) {
        Connection c = instance.getConnection();
        if(c == null) return -2;

        try (Statement stmt = c.createStatement()) {
            QueryRecord search = instance.lineQuery("SELECT user_id FROM playlist WHERE id = '" + playlist_id + "';");

            if(search.isEmpty()) {
                return 0;
            }

            if(!search.get("user_id").equals(user_id)) {
                return -1;
            }

            instance.query(stmt, "DELETE FROM playlist_track WHERE id = '" + song_id + "';");
            c.commit();
            return 1;
        } catch (SQLException ex) {
            if (c != null) {
                try {
                    c.rollback();
                } catch (SQLException rollbackEx) {
                    System.out.println("Rollback failed: " + rollbackEx.getMessage());
                }
            }
            System.out.println("Query execution failed: " + ex.getMessage());
            return -2;
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (SQLException closeEx) {
                    System.out.println("Failed to close connection: " + closeEx.getMessage());
                }
            }
        }
    }

    public static int updatePlaylistOrder(int playlist_id, String user_id, List<String> song_ids) {
        Connection c = instance.getConnection();
        if(c == null) return -2;

        try (Statement stmt = c.createStatement()) {
            QueryRecord search = instance.lineQuery("SELECT user_id FROM playlist WHERE id = '" + playlist_id + "';");

            if(search.isEmpty()) {
                return 0;
            }

            if(!search.get("user_id").equals(user_id)) {
                return -1;
            }

            int order = 0;
            for(String song_id : song_ids) {
                instance.query(stmt, "UPDATE playlist_track SET `order` = '" + order + "' WHERE id = '" + song_id + "';");
                order++;
            }
            c.commit();
            return 1;
        } catch (SQLException ex) {
            if (c != null) {
                try {
                    c.rollback();
                } catch (SQLException rollbackEx) {
                    System.out.println("Rollback failed: " + rollbackEx.getMessage());
                }
            }
            System.out.println("Query execution failed: " + ex.getMessage());
            return -2;
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (SQLException closeEx) {
                    System.out.println("Failed to close connection: " + closeEx.getMessage());
                }
            }
        }
    }


    public static boolean playlistExixtes(String name, String user_id) {
        return !instance.query("SELECT 1 FROM playlist WHERE name = '" + name + "' AND user_id = '" + user_id + "'").isEmpty();
    }

    public static List<QueryRecord> getPlaylistTracks(int playlist_id, Integer limit, Integer page) {
        String limitString = limit != null ? " LIMIT " + limit + " " : "";
        limitString += page != null ? " OFFSET " + (page * limit) + " " : "";
        return instance.query("SELECT * FROM playlist_track WHERE playlist_id = " + playlist_id + " ORDER BY `order` ASC" + limitString);
    }

    public static boolean addTrackToPlaylist(int playlist_id, String uri, String encoded_track, Integer order) {
        if(order == null) {
            return instance.defaultQuery("SET @max_order = (SELECT COALESCE(MAX(`order`), 0) FROM playlist_track WHERE playlist_id = " + playlist_id + ")", "INSERT INTO playlist_track (playlist_id, uri, encoded_track, `order`) VALUES (" + playlist_id + ", '" + uri + "', '" + encoded_track + "', @max_order + 1);");
        } else {
            return instance.defaultQuery("INSERT INTO playlist_track (playlist_id, uri, encoded_track, `order`) VALUES (" + playlist_id + ", '" + uri + "', '" + encoded_track + "', " + order + ")");
        }
    }

    public static boolean addTrackToPlaylist(int playlist_id, List<AudioTrack> tracks, Integer order) {
        StringBuilder queryBuilder = new StringBuilder("INSERT INTO playlist_track (playlist_id, uri, encoded_track, `order`) VALUES ");

        Connection c = instance.getConnection();
        if(c == null) return false;

        try (Statement stmt = c.createStatement()) {
            int currentOrder = order != null ? order : instance.lineQuery(stmt, "SELECT COALESCE(MAX(`order`), 0) AS max_order FROM playlist_track WHERE playlist_id = " + playlist_id).getAsInt("max_order");
            for (AudioTrack track : tracks) {
                queryBuilder.append("(")
                    .append(playlist_id).append(", '")
                    .append(track.getInfo().uri).append("', '")
                    .append(PlayerManager.get().encodeTrack(track)).append("', ")
                    .append(currentOrder++).append("),");
            }
            queryBuilder.setLength(queryBuilder.length() - 1);
            queryBuilder.append(";");
            instance.query(stmt, queryBuilder.toString());

            c.commit();
            return true;
        } catch (SQLException ex) {
            if (c != null) {
                try {
                    c.rollback();
                } catch (SQLException rollbackEx) {
                    System.out.println("Rollback failed: " + rollbackEx.getMessage());
                }
            }
            System.out.println("Query execution failed: " + ex.getMessage());
            return false;
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (SQLException closeEx) {
                    System.out.println("Failed to close connection: " + closeEx.getMessage());
                }
            }
        }
    }

    public static boolean addTrackToPlaylist(String playlist_name, String user_id, List<AudioTrack> tracks, Integer order) {
        StringBuilder queryBuilder = new StringBuilder("INSERT INTO playlist_track (playlist_id, uri, encoded_track, `order`) VALUES ");

        Connection c = instance.getConnection();
        if(c == null) return false;

        try (Statement stmt = c.createStatement()) {
            int playlist_id = instance.lineQuery("SELECT id FROM playlist WHERE name = '" + playlist_name + "' AND user_id = '" + user_id + "'").getAsInt("id");
            int currentOrder = order != null ? order : instance.lineQuery(stmt, "SELECT COALESCE(MAX(`order`), 0) AS max_order FROM playlist_track WHERE playlist_id = " + playlist_id).getAsInt("max_order");
            for (AudioTrack track : tracks) {
                queryBuilder.append("(")
                    .append(playlist_id).append(", '")
                    .append(track.getInfo().uri).append("', '")
                    .append(PlayerManager.get().encodeTrack(track)).append("', ")
                    .append(currentOrder++).append("),");
            }
            queryBuilder.setLength(queryBuilder.length() - 1);
            queryBuilder.append(";");
            instance.query(stmt, queryBuilder.toString());

            c.commit();
            return true;
        } catch (SQLException ex) {
            if (c != null) {
                try {
                    c.rollback();
                } catch (SQLException rollbackEx) {
                    System.out.println("Rollback failed: " + rollbackEx.getMessage());
                }
            }
            System.out.println("Query execution failed: " + ex.getMessage());
            return false;
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (SQLException closeEx) {
                    System.out.println("Failed to close connection: " + closeEx.getMessage());
                }
            }
        }
    }

    public static int createAutomatedAction(String guildId, int action, String role, Integer actionTime, int infractions, Integer infractionsTime) {
        String query = "INSERT INTO automated_action (guild_id, action, action_role, action_time, infractions, infractions_time) VALUES(?, ?, ?, ?, ?, ?);";
        int id = 0;
        Connection c = instance.getConnection();
        try (PreparedStatement pstmt = c.prepareStatement(query, PreparedStatement.RETURN_GENERATED_KEYS)) {
            pstmt.setString(1, guildId);
            pstmt.setInt(2, action);

            if (role != null) {
                pstmt.setString(3, role);
            } else {
                pstmt.setNull(3, Types.VARCHAR);
            }

            if (actionTime != null) {
                pstmt.setInt(4, actionTime);
            } else {
                pstmt.setNull(4, Types.INTEGER);
            }

            pstmt.setInt(5, infractions);

            if (infractionsTime != null) {
                pstmt.setInt(6, infractionsTime);
            } else {
                pstmt.setNull(6, Types.INTEGER);
            }

            pstmt.execute();
            try (ResultSet generatedKeys = pstmt.getGeneratedKeys()) {
                if (generatedKeys.next()) {
                    id = generatedKeys.getInt(1);
                }
            }
            c.commit();
            return id;
        } catch (SQLException ex) {
            if (c != null) {
                try {
                    c.rollback();
                } catch (SQLException rollbackEx) {
                    System.out.println("Rollback failed: " + rollbackEx.getMessage());
                }
            }
            System.out.println("Query execution failed: " + ex.getMessage());
            return -1;
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (SQLException closeEx) {
                    System.out.println("Failed to close connection: " + closeEx.getMessage());
                }
            }
        }
    }

    public static int insertWarn(String memberId, String description) {
        Connection c = instance.getConnection();
        if(c == null) return -1;

        int id = -1;
        try (Statement stmt = c.createStatement()) {
            instance.query(stmt, "INSERT INTO warning (member_id, reason) VALUES('" + memberId + "','" + description + "');");
            id = instance.lineQuery(stmt, "SELECT LAST_INSERT_ID() AS id; ").getAsInt("id");
            c.commit();
        } catch (SQLException ex) {
            if (c != null) {
                try {
                    c.rollback();
                } catch (SQLException rollbackEx) {
                    System.out.println("Rollback failed: " + rollbackEx.getMessage());
                }
            }
            System.out.println("Query execution failed: " + ex.getMessage());
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (SQLException closeEx) {
                    System.out.println("Failed to close connection: " + closeEx.getMessage());
                }
            }
        }
        return id;
    }

    public static int getMemberWarnings(String memberId, int infractionsTime) {
        return instance.lineQuery("SELECT COUNT(*) AS warning_count FROM warning WHERE member_id = " + memberId + " AND `time` >= NOW() - INTERVAL " + infractionsTime + " SECOND " +  "GROUP BY member_id").getAsInt("warning_count");
    }

    public static int getMemberWarnings(String memberId) {
        return instance.lineQuery("SELECT COUNT(*) AS warning_count FROM warning WHERE member_id = " + memberId + " GROUP BY member_id").getAsInt("warning_count");
    }

    public static List<QueryRecord> getWarnings(String valueOf) {
        return instance.query("SELECT id, action, action_role, action_time, infractions, infractions_time FROM automated_action WHERE guild_id = '" + valueOf + "' ORDER BY infractions DESC");
    }

    public static List<QueryRecord> getAutomatedActionsExpiring() {
        String query = "SELECT aae.*, u.user_id, u.guild_id " + "FROM automated_action_expiration aae " + "JOIN `member` u ON aae.member_id = u.id " + "WHERE aae.time BETWEEN NOW() AND DATE_ADD(NOW(), INTERVAL 2 HOUR)";
        return instance.query(query);
    }

    public static String insertAutomatedActionExpiring(String member_id, int action, long time) {
        Connection c = instance.getConnection();
        if(c == null) return "-1";;

        String id = "-1";
        try (Statement stmt = c.createStatement()) {
            instance.query(stmt, "INSERT INTO automated_action_expiration (member_id, action_id, time) VALUES('" + member_id + "','" + action + "','" + new Timestamp(time) + "');");
            id = instance.lineQuery(stmt, "SELECT LAST_INSERT_ID() AS id; ").get("id");
            c.commit();
        } catch (SQLException ex) {
            if (c != null) {
                try {
                    c.rollback();
                } catch (SQLException rollbackEx) {
                    System.out.println("Rollback failed: " + rollbackEx.getMessage());
                }
            }
            System.out.println("Query execution failed: " + ex.getMessage());
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (SQLException closeEx) {
                    System.out.println("Failed to close connection: " + closeEx.getMessage());
                }
            }
        }
        return id;
    }

    public static String getMutedRole(String valueOf) {
        return instance.lineQuery("SELECT action_role FROM automated_action WHERE action = 1 AND guild_id = '" + valueOf + "';").get("action_role");
    }




    /**
     * @deprecated
     * deprecated this shit and use querySafe
     * @param s
     * @return
     */
    public static String fixSQL(String s){
        s = s.replace("\"", "\\\"");
        s = s.replace("\'", "\\\'");
        return s;
    }

    public static String normalize(String string) {
        String[] parts = string.split(",");

        List<Integer> list = new ArrayList<>();
        for (String part : parts) {
            list.add(Integer.parseInt(part.trim()));
        }

        Collections.sort(list);

        StringBuilder sortedString = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            sortedString.append(list.get(i));
            if (i < list.size() - 1) {
                sortedString.append(",");
            }
        }

        return sortedString.toString();
    }

    public List<AlertData> readGuildAlerts(String guildId) {
        return guildTransaction(true, connection -> readGuildAlerts(connection, guildId));
    }

    public record SavedAlert(int id, Map<Integer, String> roles) {}

    public void saveGeneral(GuildData edit) {
        guildTransaction(false, connection -> {
            lockGuild(connection, edit.getId(), edit.getPrefix());

            guildExecute(connection,
                "UPDATE guild SET prefix = ?, exp_enabled = ?, name_tts = ?, language_tts = ?, league_shard = ?, overlap_sound = ? WHERE guild_id = ?",
                edit.getPrefix(), edit.isExperienceEnabled(), edit.getVoice(), edit.getLanguage(),
                edit.getLeagueShard().ordinal(), edit.isOverlapSound(), edit.getId());

            return null;
        });
    }

    public void saveBlacklist(String guildId, String defaultPrefix, BlacklistData edit) {
        guildTransaction(false, connection -> {
            lockGuild(connection, guildId, defaultPrefix);

            guildExecute(connection,
                "UPDATE guild SET blacklist_enabled = ?, threshold = ?, blacklist_channel = ? WHERE guild_id = ?",
                edit.isBlacklistEnabled(), edit.getThreshold(), edit.getBlackChannelId(), guildId);

            return null;
        });
    }

    public int saveChannel(String guildId, String defaultPrefix, ChannelData edit) {
        return guildTransaction(false, connection -> {
            lockGuild(connection, guildId, defaultPrefix);

            List<QueryRecord> rows = guildQuery(connection,
                "SELECT id FROM channel WHERE guild_id = ? AND channel_id = ?", guildId, edit.getRoomId());
            int id;

            if (rows.isEmpty()) {
                id = guildInsert(connection,
                    "INSERT INTO channel (guild_id, channel_id, exp_enabled, exp_modifier, stats_enabled, league_shard) VALUES (?, ?, ?, ?, ?, ?)",
                    guildId, edit.getRoomId(), edit.isExpSystemEnabled(), edit.getExperienceModifier(),
                    edit.getCommand(), edit.getLeagueShard() == null ? 0 : edit.getLeagueShard().ordinal());
            } else {
                id = rows.get(0).getAsInt("id");

                guildExecute(connection,
                    "UPDATE channel SET exp_enabled = ?, exp_modifier = ?, stats_enabled = ?, league_shard = ? WHERE id = ?",
                    edit.isExpSystemEnabled(), edit.getExperienceModifier(), edit.getCommand(),
                    edit.getLeagueShard() == null ? 0 : edit.getLeagueShard().ordinal(), id);
            }

            return id;
        });
    }

    public SavedAlert saveAlert(AlertData edit) {
        return guildTransaction(false, connection -> {
            lockGuild(connection, edit.getGuildId(), edit.getDefaultPrefix());

            int id = edit.getID();

            if (id == 0) {
                id = guildInsert(connection,
                    "INSERT INTO alert (guild_id, message, private_message, channel, enabled, send_type, type) VALUES (?, ?, ?, ?, ?, ?, ?)",
                    edit.getGuildId(), edit.getMessage(), edit.getPrivateMessage(), edit.getChannelId(),
                    edit.isEnabled(), edit.getSendType().ordinal(), edit.getType().ordinal());
            } else {
                if (guildQuery(connection, "SELECT id FROM alert WHERE id = ? AND guild_id = ? FOR UPDATE", id, edit.getGuildId()).isEmpty())
                    throw new IllegalStateException("Alert no longer exists");

                guildExecute(connection,
                    "UPDATE alert SET message = ?, private_message = ?, channel = ?, enabled = ?, send_type = ? WHERE id = ? AND guild_id = ?",
                    edit.getMessage(), edit.getPrivateMessage(), edit.getChannelId(), edit.isEnabled(),
                    edit.getSendType().ordinal(), id, edit.getGuildId());
            }

            if (edit instanceof TwitchData twitch) {
                if (edit.getID() == 0)
                    guildExecute(connection,
                        "INSERT INTO alert_twitch (alert_id, streamer_id, role_id) VALUES (?, ?, ?)",
                        id, twitch.getStreamer(), twitch.getStreamerRole());
                else
                    guildExecute(connection,
                        "UPDATE alert_twitch SET role_id = ? WHERE alert_id = ?",
                        twitch.getStreamerRole(), id);
            }

            if (edit instanceof RewardData reward) {
                if (!guildQuery(connection,
                        "SELECT a.id FROM alert a JOIN alert_reward r ON r.alert_id = a.id WHERE a.guild_id = ? AND r.level = ? AND a.id <> ?",
                        edit.getGuildId(), reward.getLevel(), id).isEmpty())
                    throw new IllegalStateException("A reward already exists for this level");

                if (edit.getID() == 0)
                    guildExecute(connection,
                        "INSERT INTO alert_reward (alert_id, level, temporary) VALUES (?, ?, ?)",
                        id, reward.getLevel(), reward.isTemporary());
                else
                    guildExecute(connection,
                        "UPDATE alert_reward SET level = ?, temporary = ? WHERE alert_id = ?",
                        reward.getLevel(), reward.isTemporary(), id);
            }

            guildExecute(connection, "DELETE FROM alert_role WHERE alert_id = ?", id);

            Map<Integer, String> roles = new LinkedHashMap<>();

            for (String role : edit.getRolesAsArray()) {
                int roleId = guildInsert(connection, "INSERT INTO alert_role (alert_id, role_id) VALUES (?, ?)", id, role);
                roles.put(roleId, role);
            }

            return new SavedAlert(id, roles);
        });
    }

    public void ensureGuild(String guildId, String defaultPrefix) {
        guildTransaction(false, connection -> {
            lockGuild(connection, guildId, defaultPrefix);

            return null;
        });
    }

    public boolean deleteGuildAlert(String guildId, int alertId, String defaultPrefix) {
        return guildTransaction(false, connection -> {
            lockGuild(connection, guildId, defaultPrefix);

            if (guildQuery(connection, "SELECT id FROM alert WHERE id = ? AND guild_id = ?", alertId, guildId).isEmpty())
                return false;

            guildExecute(connection, "DELETE FROM alert_role WHERE alert_id = ?", alertId);
            guildExecute(connection, "DELETE FROM alert_twitch WHERE alert_id = ?", alertId);
            guildExecute(connection, "DELETE FROM alert_reward WHERE alert_id = ?", alertId);

            return guildExecute(connection, "DELETE FROM alert WHERE id = ? AND guild_id = ?", alertId, guildId) == 1;
        });
    }

    public boolean deleteGuildChannel(String guildId, String channelId, String defaultPrefix) {
        return guildTransaction(false, connection -> {
            lockGuild(connection, guildId, defaultPrefix);

            return guildExecute(connection, "DELETE FROM channel WHERE guild_id = ? AND channel_id = ?", guildId, channelId) != 0;
        });
    }

    static List<QueryRecord> cacheRows(Connection connection, String query, Collection<String> ids) throws SQLException {
        List<String> keys = new ArrayList<>(new LinkedHashSet<>(ids));
        List<QueryRecord> result = new ArrayList<>();

        for (int offset = 0; offset < keys.size(); offset += CACHE_BATCH_SIZE) {
            List<String> batch = keys.subList(offset, Math.min(keys.size(), offset + CACHE_BATCH_SIZE));
            String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));

            try (PreparedStatement statement = connection.prepareStatement(String.format(query, placeholders))) {
                for (int index = 0; index < batch.size(); index++)
                    statement.setString(index + 1, batch.get(index));

                try (ResultSet rows = statement.executeQuery()) {
                    result.addAll(QueryRecordParser.fromRows(rows));
                }
            }
        }

        return result;
    }

    /* -------------------------------------------------------------------------- */

    private static boolean greetAllowed(QueryRecord sound, String userId, String scope) {
        return sound.getAsBoolean("public")
            || (scope.equals("0") ? userId.equals(sound.get("user_id")) : scope.equals(sound.get("guild_id")));
    }

    private <T> T greetTransaction(boolean readOnly, GuildWork<T> work) {
        try {
            return guildTransaction(readOnly, work);
        } catch (IllegalStateException failure) {
            throw new Exception(Type.UNAVAILABLE, "sound_storage_unavailable", "Sound storage is unavailable", failure.getCause(), null);
        }
    }

    private <T> T guildTransaction(boolean readOnly, GuildWork<T> work) {
        try (Connection connection = getConnection()) {
            if (connection == null)
                throw new SQLException("No database connection");

            connection.setAutoCommit(false);
            connection.setReadOnly(readOnly);

            if (readOnly)
                connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);

            try {
                T value = work.run(connection);

                connection.commit();

                return value;
            } catch (SQLException | RuntimeException exception) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackException) {
                    exception.addSuppressed(rollbackException);
                }

                throw exception;
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("Guild settings storage is unavailable", exception);
        }
    }

    private void lockGuild(Connection connection, String guildId, String defaultPrefix) throws SQLException {
        guildExecute(connection, "INSERT INTO guild (guild_id, prefix) VALUES (?, ?) ON DUPLICATE KEY UPDATE guild_id = guild_id", guildId, defaultPrefix);
        guildQuery(connection, "SELECT guild_id FROM guild WHERE guild_id = ? FOR UPDATE", guildId);
    }

    private List<AlertData> readGuildAlerts(Connection connection, String guildId) throws SQLException {
        List<QueryRecord> rows = guildQuery(connection,
            "SELECT a.id AS alert_id, a.guild_id, a.message, a.private_message, a.channel, a.enabled, a.send_type, a.type, "
                + "r.level, r.temporary, t.streamer_id, t.role_id FROM alert a "
                + "LEFT JOIN alert_reward r ON r.alert_id = a.id LEFT JOIN alert_twitch t ON t.alert_id = a.id "
                + "WHERE a.guild_id = ? ORDER BY a.id", guildId);

        Map<Integer, HashMap<Integer, String>> roles = new HashMap<>();

        for (QueryRecord row : guildQuery(connection,
                "SELECT r.id, r.alert_id, r.role_id FROM alert_role r JOIN alert a ON a.id = r.alert_id WHERE a.guild_id = ? ORDER BY r.id", guildId)) {
            roles.computeIfAbsent(row.getAsInt("alert_id"), ignored -> new LinkedHashMap<>())
                .put(row.getAsInt("id"), row.get("role_id"));
        }

        List<AlertData> alerts = new ArrayList<>();

        for (QueryRecord row : rows) {
            HashMap<Integer, String> alertRoles = roles.get(row.getAsInt("alert_id"));
            alerts.add(switch (AlertType.getFromOrdinal(row.getAsInt("type"))) {
                case REWARD -> new RewardData(row, alertRoles, this);
                case TWITCH -> new TwitchData(row, this);
                default -> new AlertData(row, alertRoles, this);
            });
        }

        return alerts;
    }

    private int guildInsert(Connection connection, String sql, Object... parameters) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            bindGuild(statement, parameters);
            statement.executeUpdate();

            try (ResultSet keys = statement.getGeneratedKeys()) {
                if (!keys.next())
                    throw new SQLException("Missing generated ID");

                return keys.getInt(1);
            }
        }
    }

    private int guildExecute(Connection connection, String sql, Object... parameters) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bindGuild(statement, parameters);

            return statement.executeUpdate();
        }
    }

    private List<QueryRecord> guildQuery(Connection connection, String sql, Object... parameters) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bindGuild(statement, parameters);

            try (ResultSet rows = statement.executeQuery()) {
                return QueryRecordParser.fromRows(rows);
            }
        }
    }

    private void bindGuild(PreparedStatement statement, Object... parameters) throws SQLException {
        for (int index = 0; index < parameters.length; index++)
            statement.setObject(index + 1, parameters[index]);
    }

    @FunctionalInterface
    private interface GuildWork<T> {
        T run(Connection connection) throws SQLException;
    }

    private List<QueryRecord> cacheRows(String query, Collection<String> ids) {
        if (ids.isEmpty())
            return List.of();

        try (Connection connection = getConnection()) {
            if (connection == null)
                throw new SQLException("Connection to the database failed");

            try {
                List<QueryRecord> rows = cacheRows(connection, query, ids);

                connection.commit();

                return rows;
            } catch (SQLException | RuntimeException exception) {
                try {
                    connection.rollback();
                }
                catch (SQLException rollbackException) {
                    exception.addSuppressed(rollbackException);
                }

                throw exception;
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("Failed to load cache data", exception);
        }
    }

    private static List<String> columnValues(List<QueryRecord> rows, String column) {
        List<String> values = new ArrayList<>();

        if (rows == null)
            return values;

        for (QueryRecord row : rows)
            values.add(row.get(column));

        return values;
    }
}
