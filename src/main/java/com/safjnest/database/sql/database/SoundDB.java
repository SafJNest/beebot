package com.safjnest.database.sql.database;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.safjnest.bot.audio.types.AudioType;
import com.safjnest.database.sql.AbstractDB;
import com.safjnest.database.sql.QueryRecord;
import com.safjnest.exception.Exception;
import com.safjnest.exception.Exception.Type;
import com.safjnest.sound.model.Sound;
import com.safjnest.sound.model.SoundCatalog;
import com.safjnest.sound.model.SoundComment;
import com.safjnest.sound.model.SoundVote;
import com.safjnest.sound.model.SoundTarget;
import com.safjnest.sound.model.Soundboard.Edit;
import com.safjnest.sound.model.Soundboard.SortMode;
import com.safjnest.sound.model.Tag;
import com.safjnest.utils.ParseUtils;

public final class SoundDB extends AbstractDB {

    static final String CATALOG = "sounds";
    public static final int MAX_SOUNDBOARD_SOUNDS = 25;

    private static final String BOARD_COUNT = "(SELECT COUNT(*) FROM soundboard_sounds ss WHERE ss.id=b.id) AS sound_count";
    private static final Logger SOUND_LOG = LoggerFactory.getLogger(SoundDB.class);
    private static final int SOUND_BATCH_SIZE = 500;
    private static final int SOUND_HISTORY_FETCH_SIZE = 256;
    private static final SoundDB instance = new SoundDB();

    private final Supplier<Connection> connections;
    private final ThreadLocal<SoundSession> soundReadSession = new ThreadLocal<>();

    public record Position(long rank, long score, long id) {}

    public record CommentChange(QueryRecord row, long commentCount, String previousPinnedId) {}

    private SoundDB() {
        this(null);
    }

    public SoundDB(Supplier<Connection> connections) {
        this.connections = connections;
    }

    public static SoundDB get() {
        return instance;
    }

    @Override
    public Connection getConnection() {
        return connections == null ? super.getConnection() : connections.get();
    }

    @Override
    protected String getDatabase() {
        return CATALOG;
    }


    public QueryRecord visibleSound(String id, String viewerId) {
        QueryRecord sound = soundRow(id);
        requireVisibility(sound, viewerId);

        return sound;
    }

    public List<QueryRecord> search(SoundCatalog.Search filter, String viewer, Position after, int limit) {
        List<Object> values = new ArrayList<>();
        String rank = "0";
        if (!filter.q().isEmpty() && filter.sort() == SoundCatalog.Sort.RELEVANCE) {
            rank = "CASE WHEN LOWER(s.name) = ? THEN 2 WHEN LOWER(s.name) LIKE ? ESCAPE '!' THEN 1 ELSE 0 END";
            values.add(filter.q());
            values.add(escapeSoundQuery(filter.q()) + "%");
        }

        String score = switch (filter.sort()) {
            case NEWEST -> "COALESCE(TIMESTAMPDIFF(MICROSECOND, TIMESTAMP '1970-01-01 00:00:00', s.time), 0)";
            case MOST_LIKED -> "s.likes";
            case MOST_DISLIKED -> "s.dislikes";
            case POPULAR, RELEVANCE -> "s.plays";
        };

        StringBuilder sql = new StringBuilder("SELECT * FROM (SELECT s.*, ")
            .append(rank).append(" AS sort_rank, ").append(score).append(" AS sort_score FROM sound s WHERE ");
        sql.append("(s.public=1");
        if (viewer != null) {
            sql.append(" OR s.user_id=?");
            values.add(viewer);
        }
        sql.append(")");

        if (!filter.q().isEmpty())
            sql.append(" AND ").append(soundText(filter.q(), values));

        appendSoundFilters(sql, values, filter);

        return rankedPage(sql, values, after, limit);
    }

    public List<QueryRecord> privateBoardGuilds(String viewer) {
        return readSoundRows("""
            SELECT DISTINCT guild_id FROM soundboard WHERE public=0 AND user_id=? AND guild_id IS NOT NULL
            """, viewer);
    }

    public List<QueryRecord> searchBoards(SoundCatalog.Search filter, String viewer, Set<String> guilds, Position after, int limit) {
        List<Object> args = new ArrayList<>();
        String q = filter.q();
        String nameMatch = "LOWER(b.name) LIKE ? ESCAPE '!'";
        String rank = "0";
        if (!q.isEmpty() && filter.sort() == SoundCatalog.Sort.RELEVANCE) {
            rank = "CASE WHEN LOWER(b.name)=? THEN 3 WHEN " + nameMatch + " THEN 2 WHEN " + nameMatch + " THEN 1 ELSE 0 END";
            args.add(q);
            args.add(escapeSoundQuery(q) + "%");
            args.add(contains(q));
        }

        String score = switch (filter.sort()) {
            case MOST_LIKED -> "b.likes";
            case NEWEST -> "0";
            default -> "b.plays";
        };
        StringBuilder sql = new StringBuilder("""
            SELECT * FROM (SELECT b.id,b.guild_id,b.user_id,b.name,b.thumbnail,b.public,b.sort_mode,b.likes,b.plays,b.comments,
            """).append(rank).append(" AS sort_rank, ").append(score)
            .append(" AS sort_score FROM soundboard b WHERE (b.public=1");
        if (viewer != null) {
            sql.append(" OR b.user_id=?");
            args.add(viewer);
        }
        sql.append(")");

        boolean hasFilters = filter.hasSoundFilters();
        if (!q.isEmpty() || hasFilters) {
            sql.append(" AND (");
            if (!q.isEmpty() && !hasFilters) {
                sql.append(nameMatch).append(" OR ");
                args.add(contains(q));
            }

            sql.append("""
                EXISTS (SELECT 1 FROM soundboard_sounds bs JOIN sound s ON s.id=bs.sound_id
                WHERE bs.id=b.id AND (s.public=1
                """);
            if (viewer != null) {
                sql.append(" OR (b.public=0 AND (s.user_id=?");
                args.add(viewer);
                if (!guilds.isEmpty()) {
                    sql.append(" OR (s.guild_id=b.guild_id AND b.guild_id IN (")
                        .append(String.join(",", Collections.nCopies(guilds.size(), "?"))).append("))");
                    args.addAll(guilds);
                }
                sql.append("))");
            }
            sql.append(")");
            appendSoundFilters(sql, args, filter);

            if (!q.isEmpty()) {
                sql.append(" AND (");
                if (hasFilters) {
                    sql.append(nameMatch).append(" OR ");
                    args.add(contains(q));
                }
                sql.append(soundText(q, args)).append(")");
            }
            sql.append("))");
        }

        return rankedPage(sql, args, after, limit);
    }

    public List<QueryRecord> searchTags(SoundCatalog.Search filter, String viewer, Position after, int limit) {
        List<Object> args = new ArrayList<>();
        String q = filter.q();
        String rank = "0";
        if (!q.isEmpty()) {
            rank = "CASE WHEN LOWER(t.name)=? THEN 2 WHEN LOWER(t.name) LIKE ? ESCAPE '!' THEN 1 ELSE 0 END";
            args.add(q);
            args.add(escapeSoundQuery(q) + "%");
        }

        StringBuilder sql = new StringBuilder("SELECT * FROM (SELECT t.id,t.name,COUNT(DISTINCT s.id) AS sound_count, ")
            .append(rank).append(" AS sort_rank, COUNT(DISTINCT s.id) AS sort_score")
            .append(" FROM tag t JOIN tag_sounds ts ON ts.tag_id=t.id JOIN sound s ON s.id=ts.sound_id WHERE (s.public=1");
        if (viewer != null) {
            sql.append(" OR s.user_id=?");
            args.add(viewer);
        }
        sql.append(")");
        if (!q.isEmpty()) {
            sql.append(" AND LOWER(t.name) LIKE ? ESCAPE '!'");
            args.add(contains(q));
        }
        if (!filter.tag().isEmpty()) {
            sql.append(" AND LOWER(t.name)=?");
            args.add(filter.tag());
        }
        appendSoundMetadata(sql, args, filter);
        sql.append(" GROUP BY t.id,t.name");

        return rankedPage(sql, args, after, limit);
    }

    public List<QueryRecord> suggestions(String q, String viewer, int limit) {
        String escaped = escapeSoundQuery(q);

        return readSoundRows("""
            SELECT s.* FROM sound s
            WHERE (s.public=1 OR s.user_id=?) AND LOWER(s.name) LIKE ? ESCAPE '!'
            ORDER BY CASE WHEN LOWER(s.name) LIKE ? ESCAPE '!' THEN 0 ELSE 1 END,
                s.plays DESC, s.id DESC LIMIT ?
            """, viewer, "%" + escaped + "%", escaped + "%", limit);
    }

    public SoundTarget commentTarget(String commentId) {
        List<QueryRecord> rows = readSoundRows("SELECT sound_id,soundboard_id FROM sound_comment WHERE id=?", commentId);
        if (rows.isEmpty())
            throw commentMissing();

        QueryRecord row = rows.getFirst();
        String board = row.get("soundboard_id");

        return board == null ? SoundTarget.sound(row.get("sound_id")) : SoundTarget.soundboard(board);
    }

    public List<QueryRecord> tags(String prefix, String viewerId, int limit) {
        List<Object> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
            SELECT t.id, t.name, COUNT(DISTINCT s.id) AS sound_count
            FROM tag t JOIN tag_sounds ts ON ts.tag_id=t.id JOIN sound s ON s.id=ts.sound_id
            WHERE (s.public=1
            """);

        if (viewerId != null) {
            sql.append(" OR s.user_id=?");
            args.add(viewerId);
        }

        sql.append(")");
        if (prefix != null) {
            sql.append(" AND LOWER(t.name) LIKE ? ESCAPE '!'");
            args.add(escapeSoundQuery(prefix) + "%");
        }

        sql.append(" GROUP BY t.id, t.name ORDER BY sound_count DESC, t.name, t.id LIMIT ?");
        args.add(limit);

        return readSoundRows(sql.toString(), args.toArray());
    }

    public List<QueryRecord> trending(Instant since, int limit) {
        return readSoundRows("""
            SELECT s.* FROM sound s JOIN (
                SELECT sound_id, COUNT(*) AS recent_plays FROM sound_play
                WHERE time >= ? GROUP BY sound_id
            ) recent ON recent.sound_id=s.id
            WHERE s.public=1 ORDER BY recent.recent_plays DESC, s.plays DESC, s.id DESC LIMIT ?
            """, Timestamp.from(since), limit);
    }

    public QueryRecord creator(String userId) {
        return readSoundRows("""
            SELECT COUNT(*) AS sound_count, MIN(time) AS first_upload,
                SUM(plays) AS plays, SUM(likes) AS likes, SUM(dislikes) AS dislikes, SUM(comments) AS comments
            FROM sound WHERE public=1 AND user_id=?
            """, userId).getFirst();
    }

    public QueryRecord pinned(SoundTarget resource, String viewerId) {
        List<QueryRecord> rows = readSoundRows(commentProjection(resource) + " WHERE c." + column(resource)
            + "=? AND c.parent_id IS NULL AND c.pinned=1 AND c.deleted_at IS NULL", viewerId, resource.id());

        return rows.isEmpty() ? null : rows.getFirst();
    }

    public List<QueryRecord> comments(SoundTarget resource, String parentId, String viewerId, String excludeId,
            SoundComment.Sort sort, Position after, int limit) {
        List<Object> args = new ArrayList<>();
        args.add(viewerId);
        args.add(resource.id());

        StringBuilder sql = new StringBuilder(commentProjection(resource)).append("WHERE c.").append(column(resource)).append("=? AND ");
        if (parentId == null) {
            sql.append("c.parent_id IS NULL AND c.pinned=0");
        } else {
            sql.append("c.parent_id=?");
            args.add(parentId);
        }

        if (excludeId != null) {
            sql.append(" AND c.id<>?");
            args.add(excludeId);
        }

        String rank = switch (sort) {
            case TOP -> "c.likes";
            case MOST_DISLIKED -> "c.dislikes";
            case NEWEST, OLDEST -> null;
        };
        boolean oldest = sort == SoundComment.Sort.OLDEST;
        String comparison = oldest ? " > ?" : " < ?";

        if (after != null) {
            sql.append(" AND (");
            if (rank != null) {
                sql.append(rank).append(" < ? OR (").append(rank).append(" = ? AND (");
                args.add(after.rank());
                args.add(after.rank());
            }

            sql.append("c.created_at").append(comparison)
                .append(" OR (c.created_at = ? AND c.id").append(comparison).append("))");
            Timestamp time = timeFromMicros(after.score());
            args.add(time);
            args.add(time);
            args.add(after.id());

            if (rank != null)
                sql.append("))");
        }

        sql.append(" ORDER BY ");
        if (rank != null)
            sql.append(rank).append(" DESC, ");

        sql.append(oldest ? "c.created_at ASC, c.id ASC" : "c.created_at DESC, c.id DESC").append(" LIMIT ?");
        args.add(limit);

        return readSoundRows(sql.toString(), args.toArray());
    }

    public void requireParent(SoundTarget resource, String parentId) {
        if (readSoundRows("SELECT id FROM sound_comment WHERE " + column(resource) + "=? AND id=?", resource.id(), parentId).isEmpty())
            throw commentMissing();
    }

    public CommentChange addComment(SoundTarget resource, String authorId, String parentId, String text, Set<String> guilds) {
        return writeSound(connection -> {
            QueryRecord sound = lockResource(connection, resource, authorId, guilds);
            if (parentId != null && comment(connection, resource, parentId).get("deleted_at") != null)
                throw commentMissing();

            String id = insertComment(connection, resource, authorId, parentId, text);
            soundExecute(connection, "UPDATE " + table(resource) + " SET comments=comments+1 WHERE id=?", resource.id());

            if (parentId != null)
                soundExecute(connection, "UPDATE sound_comment SET replies=replies+1 WHERE id=?", parentId);

            return new CommentChange(commentForViewer(connection, resource, id, authorId), sound.getAsLong("comments") + 1, null);
        });
    }

    public CommentChange editComment(SoundTarget resource, String id, String viewer, SoundComment.Edit edit, Set<String> guilds) {
        return writeSound(connection -> {
            QueryRecord sound = lockResource(connection, resource, viewer, guilds);
            QueryRecord current = comment(connection, resource, id);
            if (current.get("deleted_at") != null)
                throw commentMissing();

            if (edit.text() != null && !viewer.equals(current.get("user_id")))
                throw commentForbidden();
            if ((edit.pinned() != null || edit.hearted() != null) && !viewer.equals(sound.get("user_id")))
                throw commentForbidden();
            if (Boolean.TRUE.equals(edit.pinned()) && current.get("parent_id") != null)
                throw Exception.invalidRequest("Only a root comment can be pinned");

            if (edit.text() != null && !edit.text().equals(current.get("body")))
                soundExecute(connection, "UPDATE sound_comment SET body=?, edited_at=CURRENT_TIMESTAMP(6) WHERE id=?", edit.text(), id);
            if (edit.hearted() != null)
                soundExecute(connection, "UPDATE sound_comment SET hearted=? WHERE id=?", edit.hearted(), id);

            String previous = null;
            if (edit.pinned() != null)
                previous = setPin(connection, resource, id, edit.pinned());

            return new CommentChange(commentForViewer(connection, resource, id, viewer), sound.getAsLong("comments"), previous);
        });
    }

    public CommentChange deleteComment(SoundTarget resource, String id, String viewer, Set<String> guilds) {
        return writeSound(connection -> {
            QueryRecord sound = lockResource(connection, resource, viewer, guilds);
            QueryRecord current = comment(connection, resource, id);
            if (current.get("deleted_at") != null)
                throw commentMissing();
            if (!viewer.equals(current.get("user_id")))
                throw commentForbidden();

            soundExecute(connection, "UPDATE " + table(resource) + " SET comments=comments-1 WHERE id=?", resource.id());
            QueryRecord placeholder = null;

            if (current.getAsLong("replies") == 0) {
                deleteEmptyBranch(connection, resource, current);
            } else {
                soundExecute(connection, """
                    UPDATE sound_comment SET body=NULL, deleted_at=CURRENT_TIMESTAMP(6), pinned=0, hearted=0, likes=0, dislikes=0
                    WHERE id=?
                    """, id);
                soundExecute(connection, "DELETE FROM sound_vote WHERE comment_id=?", id);
                placeholder = commentForViewer(connection, resource, id, viewer);
            }

            return new CommentChange(placeholder, sound.getAsLong("comments") - 1, null);
        });
    }

    public SoundVote.Result vote(String soundId, String commentId, String viewer, SoundVote vote) {
        return vote(SoundTarget.sound(soundId), commentId, viewer, vote, Set.of());
    }

    public SoundVote.Result vote(SoundTarget resource, String commentId, String viewer, SoundVote vote, Set<String> guilds) {
        return writeSound(connection -> {
            QueryRecord sound = lockResource(connection, resource, viewer, guilds);
            QueryRecord target = commentId == null ? sound : comment(connection, resource, commentId);

            if (target.get("deleted_at") != null)
                throw commentMissing();

            return writeVote(connection, resource, commentId, target, viewer,
                vote == null ? 0 : vote.getValue(), null);
        });
    }

    public int recordWebPlay(String soundId, String viewer, UUID playbackId, String boardId, Set<String> guilds) {
        return writeSound(connection -> {
            QueryRecord board = lockSoundboardPlayback(connection, boardId, soundId, viewer, guilds);
            QueryRecord sound = lockSound(connection, soundId);
            if (board == null)
                requireVisibility(sound, viewer);
            else
                requireSoundboardSoundVisibility(board, sound, viewer, guilds);

            return insertSoundPlay(connection, sound, viewer, null, null, AudioType.WEB.ordinal(), playbackId.toString(), boardId);
        });
    }

    public String saveImage(String soundId, String viewer, String key) {
        return writeSound(connection -> {
            QueryRecord sound = lockVisible(connection, soundId, viewer);
            if (!viewer.equals(sound.get("user_id")))
                throw new Exception(Type.FORBIDDEN, "sound_forbidden", "Only the uploader can edit this sound");

            soundExecute(connection, "UPDATE sound SET thumbnail=? WHERE id=?", key, soundId);

            return sound.get("thumbnail");
        });
    }

    /* -------------------------------------------------------------------------- */

    private Sound.Vote setSoundVote(Connection connection, QueryRecord sound,
            String viewer, int value, boolean enabled) throws SQLException {
        if (SoundVote.fromValue(value) == null)
            throw Exception.invalidRequest("Invalid vote");

        String id = sound.get("id");
        SoundVote.Result saved = writeVote(connection, SoundTarget.sound(id), null, sound, viewer, enabled ? value : 0, enabled ? null : value);

        return new Sound.Vote(id, saved.likes(), saved.dislikes(), saved.vote() == SoundVote.LIKE, saved.vote() == SoundVote.DISLIKE);
    }

    /* -------------------------------------------------------------------------- */

    static String soundText(String query, List<Object> args) {
        String pattern = contains(query);
        args.add(pattern);
        args.add(pattern);

        return """
            (LOWER(s.name) LIKE ? ESCAPE '!' OR EXISTS (
                SELECT 1 FROM tag_sounds st JOIN tag term ON term.id=st.tag_id
                WHERE st.sound_id=s.id AND LOWER(term.name) LIKE ? ESCAPE '!'
            ))
            """;
    }

    private static String contains(String value) {
        return "%" + escapeSoundQuery(value) + "%";
    }

    private static void appendSoundFilters(StringBuilder sql, List<Object> values, SoundCatalog.Search filter) {
        if (!filter.tag().isEmpty()) {
            sql.append(" AND EXISTS (SELECT 1 FROM tag_sounds ts JOIN tag t ON t.id=ts.tag_id")
                .append(" WHERE ts.sound_id=s.id AND LOWER(t.name)=?)");
            values.add(filter.tag());
        }

        appendSoundMetadata(sql, values, filter);
    }

    private static void appendSoundMetadata(StringBuilder sql, List<Object> values, SoundCatalog.Search filter) {
        if (filter.uploaderId() != null) {
            sql.append(" AND s.user_id=?");
            values.add(filter.uploaderId());
        }

        if (filter.minDurationMs() != null) {
            sql.append(" AND s.duration_ms>=?");
            values.add(filter.minDurationMs());
        }

        if (filter.maxDurationMs() != null) {
            sql.append(" AND s.duration_ms<=?");
            values.add(filter.maxDurationMs());
        }
    }

    private List<QueryRecord> rankedPage(StringBuilder sql, List<Object> values, Position after, int limit) {
        sql.append(") ranked");
        if (after != null) {
            sql.append(" WHERE (sort_rank < ? OR (sort_rank = ? AND (sort_score < ? OR (sort_score = ? AND id < ?))))");
            values.add(after.rank());
            values.add(after.rank());
            values.add(after.score());
            values.add(after.score());
            values.add(after.id());
        }

        sql.append(" ORDER BY sort_rank DESC, sort_score DESC, id DESC LIMIT ?");
        values.add(limit);

        return readSoundRows(sql.toString(), values.toArray());
    }

    private QueryRecord soundRow(String id) {
        List<QueryRecord> rows = readSounds(List.of(id));
        if (rows.isEmpty())
            throw soundMissing();

        return rows.getFirst();
    }

    private SoundVote.Result writeVote(Connection connection, SoundTarget resource,
            String commentId, QueryRecord target, String viewer, int value, Integer removeOnly) throws SQLException {
        String column = commentId == null ? column(resource) : "comment_id";
        String id = commentId == null ? resource.id() : commentId;
        List<QueryRecord> rows = soundQuery(connection,
            "SELECT value FROM sound_vote WHERE " + column + "=? AND user_id=?", id, viewer);
        int old = rows.isEmpty() ? 0 : rows.getFirst().getAsInt("value");
        int next = removeOnly != null && old != removeOnly ? old : value;
        long likes = target.getAsLong("likes");
        long dislikes = target.getAsLong("dislikes");

        if (old == next)
            return voteResult(resource, commentId, likes, dislikes, next);

        if (next == 0) {
            soundExecute(connection, "DELETE FROM sound_vote WHERE " + column + "=? AND user_id=?", id, viewer);
        } else if (old == 0) {
            soundExecute(connection, "INSERT INTO sound_vote(" + column + ",user_id,value) VALUES (?,?,?)", id, viewer, next);
        } else {
            soundExecute(connection, "UPDATE sound_vote SET value=? WHERE " + column + "=? AND user_id=?", next, id, viewer);
        }

        likes += delta(old, next, 1);
        dislikes += delta(old, next, -1);
        String table = commentId == null ? table(resource) : "sound_comment";
        if (resource.soundboard() && commentId == null)
            soundExecute(connection, "UPDATE soundboard SET likes=? WHERE id=?", likes, id);
        else
            soundExecute(connection, "UPDATE " + table + " SET likes=?, dislikes=? WHERE id=?", likes, dislikes, id);

        return voteResult(resource, commentId, likes, dislikes, next);
    }

    private static SoundVote.Result voteResult(SoundTarget resource, String commentId, long likes, long dislikes, int vote) {
        return new SoundVote.Result(resource.soundboard() ? null : resource.id(), resource.soundboard() ? resource.id() : null,
            commentId, likes, !resource.soundboard() && commentId == null ? dislikes : null, SoundVote.fromValue(vote));
    }

    private static String table(SoundTarget target) {
        return target.soundboard() ? "soundboard" : "sound";
    }

    private static String column(SoundTarget target) {
        return target.soundboard() ? "soundboard_id" : "sound_id";
    }

    private QueryRecord lockResource(Connection connection, SoundTarget target, String viewer, Set<String> guilds) throws SQLException {
        if (target.soundboard())
            return lockVisibleSoundboard(connection, target.id(), viewer, guilds);

        return lockVisible(connection, target.id(), viewer);
    }

    private static int delta(int old, int next, int expected) {
        return (next == expected ? 1 : 0) - (old == expected ? 1 : 0);
    }

    private QueryRecord lockVisible(Connection connection, String id, String viewer) throws SQLException {
        QueryRecord sound = lockSound(connection, id);
        requireVisibility(sound, viewer);

        return sound;
    }

    private static void requireVisibility(QueryRecord sound, String viewer) {
        if (!isSoundVisible(sound, viewer, Set.of()))
            throw soundMissing();
    }

    private static String commentProjection(SoundTarget resource) {
        return "SELECT c.*, s.user_id AS uploader_id, v.value AS vote FROM sound_comment c JOIN "
            + table(resource) + " s ON s.id=c." + column(resource)
            + " LEFT JOIN sound_vote v ON v.comment_id=c.id AND v.user_id=? ";
    }

    private QueryRecord commentForViewer(Connection connection, SoundTarget resource, String id, String viewer) throws SQLException {
        return soundQuery(connection, commentProjection(resource) + "WHERE c." + column(resource) + "=? AND c.id=?", viewer, resource.id(), id).getFirst();
    }

    private QueryRecord comment(Connection connection, SoundTarget resource, String id) throws SQLException {
        List<QueryRecord> rows = soundQuery(connection, "SELECT * FROM sound_comment WHERE " + column(resource) + "=? AND id=?", resource.id(), id);
        if (rows.isEmpty())
            throw commentMissing();

        return rows.getFirst();
    }

    private String insertComment(Connection connection, SoundTarget resource, String author, String parent, String text) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO sound_comment(" + column(resource) + ",user_id,parent_id,body) VALUES (?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
            bindSound(statement, new Object[]{resource.id(), author, parent, text});
            statement.executeUpdate();

            try (ResultSet keys = statement.getGeneratedKeys()) {
                if (!keys.next())
                    throw new SQLException("Missing generated comment ID");

                return keys.getString(1);
            }
        }
    }

    private String setPin(Connection connection, SoundTarget resource, String id, boolean pinned) throws SQLException {
        String previous = null;
        if (pinned) {
            List<QueryRecord> rows = soundQuery(connection,
                "SELECT id FROM sound_comment WHERE " + column(resource) + "=? AND pinned=1 AND id<>?", resource.id(), id);
            if (!rows.isEmpty()) {
                previous = rows.getFirst().get("id");
                soundExecute(connection, "UPDATE sound_comment SET pinned=0 WHERE " + column(resource) + "=? AND pinned=1 AND id<>?", resource.id(), id);
            }
        }

        soundExecute(connection, "UPDATE sound_comment SET pinned=? WHERE id=?", pinned, id);

        return previous;
    }

    private void deleteEmptyBranch(Connection connection, SoundTarget resource, QueryRecord current) throws SQLException {
        while (true) {
            soundExecute(connection, "DELETE FROM sound_comment WHERE id=?", current.get("id"));
            String parent = current.get("parent_id");
            if (parent == null)
                return;

            soundExecute(connection, "UPDATE sound_comment SET replies=replies-1 WHERE id=?", parent);
            current = comment(connection, resource, parent);
            if (current.get("deleted_at") == null || current.getAsLong("replies") > 0)
                return;
        }
    }

    private static Timestamp timeFromMicros(long micros) {
        return Timestamp.from(Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000), Math.floorMod(micros, 1_000_000) * 1_000));
    }

    private static Exception soundMissing() {
        return new Exception(Type.NOT_FOUND, "sound_not_found", "Sound not found");
    }

    private static Exception commentMissing() {
        return new Exception(Type.NOT_FOUND, "comment_not_found", "Comment not found");
    }

    private static Exception commentForbidden() {
        return new Exception(Type.FORBIDDEN, "comment_forbidden", "This user cannot edit the comment");
    }

    public List<QueryRecord> getlistGuildSounds(String guildId) {
        return getlistGuildSounds(guildId, "name");
    }

    public List<QueryRecord> getlistGuildSounds(String guildId, int limit) {
        return readSoundRows("SELECT id, name, guild_id, user_id, extension, public FROM sound WHERE guild_id=? ORDER BY name ASC LIMIT ?",
            guildId, limit);
    }

    public List<QueryRecord> getlistGuildSounds(String guildId, String orderBy) {
        String sort = "time".equals(orderBy) ? "time" : "name";
        return readSoundRows("SELECT id, name, guild_id, user_id, extension, public FROM sound WHERE guild_id=? ORDER BY " + sort + " ASC",
            guildId);
    }

    public List<QueryRecord> getUserSound(String userId) {
        return readSoundRows("SELECT name, id, guild_id, extension FROM sound WHERE user_id=?", userId);
    }

    public List<QueryRecord> getlistUserSounds(String userId) {
        return readSoundRows("SELECT id, name, guild_id, user_id, extension, public FROM sound WHERE user_id=? ORDER BY name ASC", userId);
    }

    public List<QueryRecord> getlistUserSoundsTime(String userId) {
        return readSoundRows("SELECT id, name, guild_id, user_id, extension, public FROM sound WHERE user_id=? ORDER BY time ASC", userId);
    }

    public List<QueryRecord> getlistUserSounds(String userId, String guildId) {
        return readSoundRows("""
            SELECT id, name, guild_id, user_id, extension, public FROM sound
            WHERE user_id=? AND (guild_id=? OR public=1) ORDER BY name ASC
            """, userId, guildId);
    }

    public List<QueryRecord> getlistUserSoundsTime(String userId, String guildId) {
        return readSoundRows("""
            SELECT id, name, guild_id, user_id, extension, public FROM sound
            WHERE user_id=? AND (guild_id=? OR public=1) ORDER BY time ASC
            """, userId, guildId);
    }

    public List<QueryRecord> getFocusedUserSound(String userId, String query) {
        String prefix = query + "%";
        return readSoundRows("""
            SELECT name, id, guild_id FROM sound WHERE (name LIKE ? OR id LIKE ?) AND user_id=? ORDER BY RAND() LIMIT 25
            """, prefix, prefix, userId);
    }

    public List<QueryRecord> getUserGuildSounds(String userId, String guildId) {
        return readSoundRows("""
            SELECT id, name, guild_id, user_id, extension, public FROM sound WHERE user_id=? OR guild_id=? ORDER BY name ASC
            """, userId, guildId);
    }

    public List<QueryRecord> getFocusedListUserSounds(String userId, String guildId, String query) {
        String prefix = query + "%";
        return readSoundRows("""
            SELECT name, id, guild_id, extension FROM sound
            WHERE (name LIKE ? OR id LIKE ?) AND (user_id=? OR guild_id=?) ORDER BY RAND() LIMIT 25
            """, prefix, prefix, userId, guildId);
    }

    public List<String> findSoundIds(String lookup, String guildId, String userId) {
        if (lookup == null || lookup.isBlank())
            return List.of();

        boolean byId = lookup.matches("[0-9]+");
        List<Object> arguments = new ArrayList<>();
        if (byId) {
            int id = ParseUtils.parseInt(lookup);
            if (id <= 0)
                return List.of();

            arguments.add(id);
        } else {
            arguments.add(lookup);
        }
        String visibility = soundVisibility(userId, Set.of(guildId), arguments);
        String column = byId ? "s.id" : "s.name";

        return soundIds(readSoundRows("SELECT s.id FROM sound s WHERE " + column + " = ? AND " + visibility
            + " ORDER BY s.id", arguments.toArray()));
    }

    public List<String> searchSoundIds(String query, String author, String guildId, String userId) {
        if (query == null || query.isBlank())
            return List.of();

        List<Object> arguments = new ArrayList<>();
        String match = soundText(query.strip().toLowerCase(Locale.ROOT), arguments);
        String visibility = soundVisibility(userId, Set.of(guildId), arguments);
        String owner = "";
        if (author != null) {
            owner = " AND s.user_id = ?";
            arguments.add(author);
        }

        return soundIds(readSoundRows("SELECT s.id FROM sound s WHERE " + match + " AND " + visibility + owner
            + " ORDER BY s.plays DESC, s.likes DESC, s.id LIMIT 25", arguments.toArray()));
    }

    public String insertSound(String name, String description, String guildId, String userId, String extension, boolean isPublic,
            long durationMs, List<String> tags, Function<Sound, String> storeFile) {
        String sql = "INSERT INTO sound(name, description, guild_id, user_id, extension, public, time, duration_ms) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        String id;

        try (SoundSession session = connectSound()) {
            Connection connection = session.connection();
            connection.setAutoCommit(false);

            try (PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                if (!soundQuery(connection, "SELECT id FROM sound WHERE name = ? AND (guild_id = ? OR user_id = ?)",
                        name, guildId, userId).isEmpty())
                    throw new Exception(Type.INVALID_REQUEST, "duplicate_sound_name", "Sound name is already in use");

                bindSound(statement, new Object[] {name, description, guildId, userId, extension, isPublic, Timestamp.from(Instant.now()), durationMs});
                if (statement.executeUpdate() != 1)
                    throw new SQLException("Sound insert did not create one row");

                try (ResultSet keys = statement.getGeneratedKeys()) {
                    if (!keys.next() || keys.getLong(1) <= 0)
                        throw new SQLException("Sound insert did not return an ID");

                    id = keys.getString(1);
                }

                List<Tag> savedTags = saveSoundTags(connection, id, tags);
                String key = storeFile.apply(new Sound(lockSound(connection, id), savedTags));
                if (key != null)
                    soundExecute(connection, "UPDATE sound SET url=? WHERE id=?", key, id);

                connection.commit();
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }

                throw failure;
            }
        } catch (SQLException exception) {
            throw soundUnavailable(exception);
        }

        com.safjnest.bot.cache.managers.SoundCache.catalogChanged(id);
        return id;
    }

    public String getSoundsUploadedByUserCount(String userId) {
        return readSoundRows("SELECT COUNT(name) AS count FROM sound WHERE user_id=?", userId).getFirst().get("count");
    }

    public String getSoundsUploadedByUserCount(String userId, String guildId) {
        return readSoundRows("SELECT COUNT(name) AS count FROM sound WHERE guild_id=? AND user_id=?", guildId, userId).getFirst().get("count");
    }

    public String getTotalPlays(String userId) {
        return readSoundRows("SELECT COUNT(id) AS sum FROM sound_play WHERE user_id=?", userId).getFirst().get("sum");
    }

    public QueryRecord searchSoundboard(String lookup, String guildId, String userId) {
        String column = lookup.matches("[1-9][0-9]*") ? "id" : "name";
        List<QueryRecord> rows = readSoundRows("SELECT id FROM soundboard WHERE " + column
            + "=? AND (public=1 OR guild_id=? OR user_id=?) ORDER BY id LIMIT 1", lookup, guildId, userId);

        return rows.isEmpty() ? new QueryRecord() : rows.getFirst();
    }

    public boolean soundboardExists(String name, String guildId) {
        return !readSoundRows("SELECT id FROM soundboard WHERE name=? AND guild_id=?", name, guildId).isEmpty();
    }

    public boolean soundboardExists(String id, String guildId, String userId) {
        return !readSoundRows("SELECT id FROM soundboard WHERE id=? AND "
            + "(public=1 OR guild_id=? OR user_id=?)", id, guildId, userId).isEmpty();
    }

    public record SoundboardData(String name, String thumbnailKey) {}

    public record SoundboardAccess(String guildId, String userId, boolean administrator) {}

    public List<QueryRecord> readSoundboards(String guildId) {
        return readSoundRows("SELECT b.*, " + BOARD_COUNT
            + " FROM soundboard b WHERE b.guild_id=? ORDER BY b.name,b.id", guildId);
    }

    public List<QueryRecord> readOwnedSoundboards(String userId) {
        return readSoundRows("SELECT b.*, " + BOARD_COUNT
            + " FROM soundboard b WHERE b.user_id=? ORDER BY b.name,b.id", userId);
    }

    public QueryRecord readSoundboard(String guildId, String id) {
        QueryRecord row = readSoundboard(id, null, false);
        if (!Objects.equals(guildId, row.get("guild_id")))
            throw soundboardMissing();

        return row;
    }

    public QueryRecord readSoundboard(String id, String viewer, boolean includeVote) {
        List<QueryRecord> rows;
        if (includeVote && viewer != null) {
            rows = readSoundRows("SELECT b.*, " + BOARD_COUNT + ", v.value AS vote FROM soundboard b "
                + "LEFT JOIN sound_vote v ON v.soundboard_id=b.id AND v.user_id=? WHERE b.id=?", viewer, id);
        } else {
            rows = readSoundRows("SELECT b.*, " + BOARD_COUNT + " FROM soundboard b WHERE b.id=?", id);
        }

        if (rows.isEmpty())
            throw soundboardMissing();

        return rows.getFirst();
    }

    public QueryRecord visibleSoundboard(String id, String viewer, Set<String> guilds) {
        QueryRecord row = readSoundboard(id, viewer, false);
        requireSoundboardVisibility(row, viewer, guilds);

        return row;
    }

    public SoundboardAccess soundboardEditAccess(String id, String userId, String currentGuild, boolean administrator) {
        QueryRecord row = readSoundboard(id, null, false);
        String guildId = row.get("guild_id");
        boolean canAdminister = administrator && guildId != null && guildId.equals(currentGuild);
        if (!canAdminister && !userId.equals(row.get("user_id")))
            throw new Exception(Type.FORBIDDEN, "soundboard_forbidden", "Only the uploader or a guild administrator may edit this soundboard");

        return new SoundboardAccess(guildId, userId, canAdminister);
    }

    public List<String> readSoundboardSoundIds(String id) {
        return soundIds(readSoundRows("SELECT sound_id AS id FROM soundboard_sounds WHERE id=? ORDER BY position,sound_id", id));
    }

    public List<QueryRecord> readSoundboardSounds(String id) {
        return readSoundRows("""
            SELECT s.*, s.id AS sound_id FROM soundboard_sounds ss
            JOIN soundboard b ON b.id=ss.id JOIN sound s ON s.id=ss.sound_id
            WHERE b.id=?
            ORDER BY CASE WHEN b.sort_mode='MANUAL' THEN ss.position END,
                CASE WHEN b.sort_mode='NAME_ASC' THEN s.name END ASC,
                CASE WHEN b.sort_mode='NAME_DESC' THEN s.name END DESC, s.id
            """, id);
    }

    public List<QueryRecord> discordSoundboards(String guildId, String userId, boolean edit, boolean administrator, String query) {
        String visibility = edit ? "(user_id=? OR (guild_id=? AND ?=TRUE))" : "(user_id=? OR guild_id=? OR public=1)";
        List<Object> args = new ArrayList<>(List.of(userId, guildId));
        if (edit)
            args.add(administrator);

        String sql = "SELECT name,id,guild_id FROM soundboard WHERE " + visibility;
        if (query != null && !query.isBlank()) {
            sql += " AND name LIKE ? ESCAPE '!'";
            args.add(escapeSoundQuery(query) + "%");
        }

        return readSoundRows(sql + " ORDER BY name,id LIMIT 25", args.toArray());
    }

    public String insertSoundBoard(String name, String guildId, String userId, Function<String, String> uploadThumbnail,
            String... soundIds) {
        return insertSoundboard(new Edit(name, false, SortMode.NAME_ASC, List.of(soundIds)),
            new SoundboardAccess(guildId, userId, false), uploadThumbnail);
    }

    public String createSoundboard(Edit edit, SoundboardAccess access) {
        return insertSoundboard(edit, access, null);
    }

    public void editSoundboard(String id, SoundboardAccess access, Edit edit) {
        soundTransaction(connection -> {
            String guildId = access.guildId();
            if (edit.name() != null && guildId != null)
                lockSoundboardGuild(connection, guildId);

            QueryRecord current = lockSoundboard(connection, id, access);
            String owner = current.get("user_id");
            String name = edit.name() == null ? current.get("name") : edit.name();
            boolean isPublic = edit.isPublic() == null ? current.getAsBoolean("public") : edit.isPublic();
            String sort = edit.sortMode() == null ? current.get("sort_mode") : edit.sortMode().name();
            if (!name.equals(current.get("name")))
                requireUniqueSoundboardName(connection, name, guildId, owner, id);

            List<String> ids = edit.soundIds();
            if (ids == null && isPublic && !current.getAsBoolean("public"))
                ids = boardSoundIds(connection, id);

            if (ids != null)
                requireSoundboardSounds(connection, ids, guildId, owner, isPublic);

            try {
                soundExecute(connection, "UPDATE soundboard SET name=?,public=?,sort_mode=? WHERE id=?", name, isPublic, sort, id);
            } catch (SQLException failure) {
                if (failure.getErrorCode() == 1062)
                    throw duplicateSoundboard();

                throw failure;
            }
            if (edit.soundIds() != null)
                replaceSoundboardSounds(connection, id, edit.soundIds());
        });
    }

    public void addSoundToBoard(String id, SoundboardAccess access, String soundId) {
        addSoundsToBoard(id, access, List.of(soundId));
    }

    public void addSoundsToBoard(String id, SoundboardAccess access, Collection<String> soundIds) {
        soundTransaction(connection -> {
            QueryRecord board = lockSoundboard(connection, id, access);
            List<String> current = new ArrayList<>(boardSoundIds(connection, id));
            List<String> added = new ArrayList<>();
            for (String soundId : soundIds) {
                if (!current.contains(soundId)) {
                    current.add(soundId);
                    added.add(soundId);
                }
            }

            if (added.isEmpty())
                return;
            if (current.size() > MAX_SOUNDBOARD_SOUNDS)
                throw new Exception(Type.CONFLICT, "soundboard_full", "Soundboard is full");

            requireSoundboardSounds(connection, added, board.get("guild_id"), board.get("user_id"), board.getAsBoolean("public"));
            replaceSoundboardSounds(connection, id, current);
        });
    }

    public void removeSoundFromBoard(String id, SoundboardAccess access, String soundId) {
        changeSoundboard(id, access, connection ->
            soundExecute(connection, "DELETE FROM soundboard_sounds WHERE id=? AND sound_id=?", id, soundId));
    }

    public void removeSoundboard(String id, SoundboardAccess access) {
        changeSoundboard(id, access, connection -> soundExecute(connection, "DELETE FROM soundboard WHERE id=?", id));
    }

    public String replaceSoundboardThumbnail(String id, SoundboardAccess access, Function<String, String> upload) {
        return writeSound(connection -> {
            lockSoundboard(connection, id, access);
            String key = upload.apply(id);
            soundExecute(connection, "UPDATE soundboard SET thumbnail=? WHERE id=?", key, id);

            return key;
        });
    }

    private String insertSoundboard(Edit edit, SoundboardAccess access, Function<String, String> uploadThumbnail) {
        if (edit.soundIds() == null || edit.soundIds().isEmpty() || edit.soundIds().size() > MAX_SOUNDBOARD_SOUNDS)
            throw Exception.invalidRequest("Soundboard requires 1 to " + MAX_SOUNDBOARD_SOUNDS + " sounds");

        return writeSound(connection -> {
            if (access.guildId() != null)
                lockSoundboardGuild(connection, access.guildId());

            requireUniqueSoundboardName(connection, edit.name(), access.guildId(), access.userId(), null);
            boolean isPublic = Boolean.TRUE.equals(edit.isPublic());
            requireSoundboardSounds(connection, edit.soundIds(), access.guildId(), access.userId(), isPublic);

            String id = insertSoundboardRow(connection, edit, access, isPublic);
            replaceSoundboardSounds(connection, id, edit.soundIds());
            if (uploadThumbnail != null)
                soundExecute(connection, "UPDATE soundboard SET thumbnail=? WHERE id=?", uploadThumbnail.apply(id), id);

            return id;
        });
    }

    public QueryRecord getTag(String id) {
        List<QueryRecord> rows = readSoundRows("SELECT id, name FROM tag WHERE id = ?", id);

        return rows.isEmpty() ? new QueryRecord() : rows.getFirst();
    }

    public record SoundPlay(String id, String soundId, String userId, String guildId, String channelId, Instant time, int source) {
        public SoundPlay(String id, String soundId, String userId, String guildId, Instant time, int source) {
            this(id, soundId, userId, guildId, null, time, source);
        }
    }

    public record SoundSelection(String userId, Set<String> guilds, String guildId, boolean mine,
            String q, String tag, String sort, String order, int limit) {
    }

    public List<String> selectSounds(SoundSelection selection) {
        List<Object> args = new ArrayList<>();
        String where;

        if (selection.guildId() != null) {
            where = "s.guild_id = ?";
            args.add(selection.guildId());
        }
        else if (selection.mine()) {
            where = "s.user_id = ?";
            args.add(selection.userId());
        }
        else {
            where = soundVisibility(selection.userId(), selection.guilds(), args);
        }

        if (!selection.q().isEmpty())
            where += " AND " + soundText(selection.q(), args);

        if (!selection.tag().isEmpty()) {
            where += " AND EXISTS (SELECT 1 FROM tag_sounds ts JOIN tag t ON t.id = ts.tag_id WHERE ts.sound_id = s.id AND LOWER(t.name) = ?)";
            args.add(selection.tag());
        }

        String sort = switch (selection.sort()) {
            case "likes" -> "likes";
            case "dislikes" -> "dislikes";
            default -> "plays";
        };

        String order = selection.order().equals("asc") ? "ASC" : "DESC";
        String sql = "SELECT s.id FROM sound s WHERE " + where + " ORDER BY s." + sort + " " + order + ", s.id ASC";

        if (selection.limit() > 0) {
            sql += " LIMIT ?";
            args.add(selection.limit());
        }

        List<String> result = new ArrayList<>();

        for (QueryRecord row : readSoundRows(sql, args.toArray()))
            result.add(row.get("id"));

        return result;
    }

    public List<QueryRecord> readSounds(Collection<String> ids) {
        List<QueryRecord> result = new ArrayList<>();

        soundBatches(ids, batch -> result.addAll(readSoundRows(
            "SELECT * FROM sound WHERE id IN (" + soundMarks(batch.size()) + ")", batch.toArray())));

        return result;
    }

    public List<QueryRecord> readSoundTags(Collection<String> ids) {
        List<QueryRecord> result = new ArrayList<>();

        soundBatches(ids, batch -> result.addAll(readSoundRows(
            "SELECT DISTINCT ts.sound_id, t.id AS tag_id, t.name FROM tag_sounds ts JOIN tag t ON t.id = ts.tag_id WHERE ts.sound_id IN ("
                + soundMarks(batch.size()) + ") ORDER BY t.name, t.id", batch.toArray())));

        return result;
    }

    public List<QueryRecord> searchSoundTags(String q, String userId, Set<String> guilds) {
        List<Object> args = new ArrayList<>();
        args.add(escapeSoundQuery(q) + "%");
        String visible = soundVisibility(userId, guilds, args);

        return readSoundRows("SELECT DISTINCT t.id, t.name FROM tag t JOIN tag_sounds ts ON ts.tag_id=t.id JOIN sound s ON s.id=ts.sound_id WHERE LOWER(t.name) LIKE ? ESCAPE '!' AND " + visible + " ORDER BY t.name, t.id LIMIT 100", args.toArray());
    }

    public List<QueryRecord> readSoundEnrichment(Collection<String> ids, String userId) {
        List<QueryRecord> result = new ArrayList<>();

        soundBatches(ids, batch -> {
            List<Object> args = new ArrayList<>();
            args.add(userId);
            args.add(userId);
            args.addAll(batch);

            result.addAll(readSoundRows("SELECT s.id, (SELECT COUNT(DISTINCT h.user_id) FROM sound_play h WHERE h.sound_id=s.id) AS listeners, "
            + "(SELECT COUNT(*) FROM sound_play h WHERE h.sound_id=s.id AND h.user_id=?) AS my_plays, "
            + "(SELECT value FROM sound_vote i WHERE i.sound_id=s.id AND i.user_id=?) AS vote, "
            + "(SELECT COUNT(DISTINCT bs.id) FROM soundboard_sounds bs WHERE bs.sound_id=s.id) AS boards "
            + "FROM sound s WHERE s.id IN (" + soundMarks(batch.size()) + ")", args.toArray()));
        });

        return result;
    }

    public <T> T read(Supplier<T> work) {
        if (soundReadSession.get() != null)
            return work.get();

        try (SoundSession session = connectSound()) {
            session.connection().setAutoCommit(false);
            session.connection().setReadOnly(true);
            session.connection().setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            soundReadSession.set(session);

            try {
                return work.get();
            } finally {
                soundReadSession.remove();
                session.connection().rollback();
            }
        } catch (SQLException exception) {
            throw soundUnavailable(exception);
        }
    }

    public void forEachSoundPlay(Collection<String> ids, String guildId, Instant from, Instant to,
            Consumer<SoundPlay> consumer) {
        if (ids.isEmpty())
            return;

        read(() -> {
            Connection connection = soundReadSession.get().connection();
            Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
            long started = System.nanoTime();
            long rowsRead = 0;

            try {
                for (List<String> batch : soundPartition(ids)) {
                    List<Object> args = new ArrayList<>(batch);
                    String where = "sound_id IN (" + soundMarks(batch.size()) + ") AND time < ?";
                    args.add(Timestamp.from(to));

                    if (from != null) {
                        where += " AND time >= ?";
                        args.add(Timestamp.from(from));
                    }

                    if (guildId != null) {
                        where += " AND guild_id = ?";
                        args.add(guildId);
                    }

                    try (PreparedStatement statement = connection.prepareStatement(
                            "SELECT id, sound_id, user_id, guild_id, channel_id, time, source FROM sound_play WHERE " + where,
                            ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                        statement.setFetchSize(SOUND_HISTORY_FETCH_SIZE);
                        bindSound(statement, args.toArray());

                        try (ResultSet rows = statement.executeQuery()) {
                            while (rows.next()) {
                                consumer.accept(new SoundPlay(rows.getString("id"), rows.getString("sound_id"), rows.getString("user_id"),
                                    rows.getString("guild_id"), rows.getString("channel_id"), rows.getTimestamp("time", utc).toInstant(), rows.getInt("source")));
                                rowsRead++;
                            }
                        }
                    }
                }

                return null;
            } catch (SQLException exception) {
                throw soundUnavailable(exception);
            } finally {
                SOUND_LOG.debug("Sound history: {} rows processed in {} ms", rowsRead, (System.nanoTime() - started) / 1_000_000);
            }
        });
    }

    public QueryRecord readSoundUserPlays(String soundId, String userId) {
        List<QueryRecord> rows = readSoundRows(
            "SELECT COUNT(*) AS times FROM sound_play WHERE sound_id = ? AND user_id = ?", soundId, userId);

        return rows.isEmpty() ? new QueryRecord() : rows.get(0);
    }

    public QueryRecord readSoundInteraction(String soundId, String userId) {
        List<QueryRecord> rows = readSoundRows(
            "SELECT value FROM sound_vote WHERE sound_id = ? AND user_id = ?", soundId, userId);

        return rows.isEmpty() ? new QueryRecord() : rows.get(0);
    }

    public List<Tag> saveSound(Sound edit, String userId, Consumer<Sound> synchronize) {
        List<Tag> saved = new ArrayList<>();

        soundTransaction(connection -> {
            QueryRecord current = lockSound(connection, edit.getId());
            if (!userId.equals(current.get("user_id")))
                throw soundForbidden();

            if (!edit.getName().equals(current.get("name")) && !soundQuery(connection,
                    "SELECT id FROM sound WHERE id <> ? AND name = ? AND (guild_id = ? OR user_id = ?)",
                    edit.getId(), edit.getName(), current.get("guild_id"), userId).isEmpty())
                throw new Exception(Type.INVALID_REQUEST, "duplicate_sound_name", "Sound name is already in use");

            soundExecute(connection, "UPDATE sound SET name = ?, description = ?, public = ? WHERE id = ?",
                edit.getName(), edit.getDescription(), edit.isPublic(), edit.getId());
            soundExecute(connection, "DELETE FROM tag_sounds WHERE sound_id = ?", edit.getId());

            List<String> names = new ArrayList<>();
            for (Tag tag : edit.getTags()) {
                if (!tag.isEmpty())
                    names.add(tag.getName());
            }

            saved.addAll(saveSoundTags(connection, edit.getId(), names));
            current.put("name", edit.getName());
            current.put("description", edit.getDescription());
            current.put("public", edit.isPublic());
            synchronize.accept(new Sound(current, saved));
        });

        return saved;
    }

    public Sound.Vote voteSound(String id, String userId, Set<String> guilds, int value, boolean enabled) {
        Sound.Vote[] saved = new Sound.Vote[1];

        soundTransaction(connection -> {
            QueryRecord sound = lockSound(connection, id);

            if (!isSoundVisible(sound, userId, guilds))
                throw soundMissing();

            saved[0] = setSoundVote(connection, sound, userId, value, enabled);
        });

        return saved[0];
    }

    public QueryRecord deleteSoundData(String id, String userId, Set<String> administrators) {
        QueryRecord[] removed = new QueryRecord[1];

        soundTransaction(connection -> {
            QueryRecord row = lockSound(connection, id);
            if (!userId.equals(row.get("user_id")) && !administrators.contains(row.get("guild_id")))
                throw soundForbidden();
            soundExecute(connection, "DELETE FROM sound WHERE id=?", id);
            removed[0] = row;
        });

        return removed[0];
    }

    public int recordSoundPlay(String id, String userId, String guildId, String channelId, int source, String boardId) {
        return writeSound(connection -> {
            Set<String> guilds = guildId == null ? Set.of() : Set.of(guildId);
            QueryRecord board = lockSoundboardPlayback(connection, boardId, id, userId, guilds);
            QueryRecord sound = lockSound(connection, id);
            if (board != null)
                requireSoundboardSoundVisibility(board, sound, userId, guilds);

            return insertSoundPlay(connection, sound, userId, guildId, channelId, source, null, boardId);
        });
    }

    QueryRecord lockSoundboardPlayback(Connection connection, String boardId, String soundId, String userId,
            Set<String> guilds) throws SQLException {
        if (boardId == null)
            return null;

        QueryRecord board = lockVisibleSoundboard(connection, boardId, userId, guilds);
        if (soundQuery(connection, "SELECT id FROM soundboard_sounds WHERE id=? AND sound_id=?", boardId, soundId).isEmpty())
            throw soundMissing();

        return board;
    }

    static void requireSoundboardSoundVisibility(QueryRecord board, QueryRecord sound, String userId, Set<String> guilds) {
        String guildId = board.get("guild_id");
        Set<String> scope = guildId != null && guilds.contains(guildId) ? Set.of(guildId) : Set.of();
        if (board.getAsBoolean("public") ? !sound.getAsBoolean("public") : !isSoundVisible(sound, userId, scope))
            throw soundMissing();
    }

    int insertSoundPlay(Connection connection, QueryRecord sound, String userId, String guildId,
            String channelId, int source, String playbackId, String boardId) throws SQLException {
        String id = sound.get("id");
        if (playbackId != null && !soundQuery(connection,
                "SELECT id FROM sound_play WHERE sound_id=? AND playback_id=?", id, playbackId).isEmpty())
            return sound.getAsInt("plays");

        soundExecute(connection, "INSERT INTO sound_play(user_id,sound_id,guild_id,channel_id,source,playback_id,soundboard_id) VALUES (?,?,?,?,?,?,?)",
            userId, id, guildId, channelId, source, playbackId, boardId);
        soundExecute(connection, "UPDATE sound SET plays=plays+1 WHERE id=?", id);
        if (boardId != null)
            soundExecute(connection, "UPDATE soundboard SET plays=plays+1 WHERE id=?", boardId);

        return sound.getAsInt("plays") + 1;
    }

    public static boolean isSoundVisible(QueryRecord sound, String userId, Set<String> guilds) {
        String owner = sound.get("user_id");
        String guild = sound.get("guild_id");

        return sound.getAsBoolean("public") || (userId != null && userId.equals(owner))
            || (guild != null && guilds.contains(guild));
    }

    private List<QueryRecord> readSoundRows(String sql, Object... args) {
        SoundSession existing = soundReadSession.get();

        if (existing != null) {
            try {
                return soundQuery(existing.connection(), sql, args);
            } catch (SQLException exception) {
                throw soundUnavailable(exception);
            }
        }

        try (SoundSession session = connectSound()) {
            Connection connection = session.connection();
            return soundQuery(connection, sql, args);
        }
        catch (SQLException exception) {
            throw soundUnavailable(exception);
        }
    }

    private String soundVisibility(String user, Set<String> guilds, List<Object> args) {
        args.add(user);

        String where = "(s.public=1 OR s.user_id=?";

        if (!guilds.isEmpty()) {
            where += " OR s.guild_id IN (" + soundMarks(guilds.size()) + ")";
            args.addAll(guilds);
        }

        return where + ")";
    }

    private record SoundSession(Connection connection, String timeZone) implements AutoCloseable {
        public void close() throws SQLException {
            try {
                if (timeZone != null) {
                    try (PreparedStatement statement = connection.prepareStatement("SET time_zone = ?")) {
                        statement.setString(1, timeZone);
                        statement.execute();
                    }
                }
            } finally {
                connection.close();
            }
        }
    }

    private SoundSession connectSound() throws SQLException {
        Connection connection = getConnection();
        if (connection == null)
            throw new SQLException("No database connection");

        try {
            String product = connection.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT);
            String originalZone = null;

            if (product.contains("mariadb") || product.contains("mysql")) {
                try (Statement statement = connection.createStatement()) {
                    try (ResultSet result = statement.executeQuery("SELECT @@session.time_zone")) {
                        result.next();
                        originalZone = result.getString(1);
                    }
                    statement.execute("SET time_zone = '+00:00'");
                }
            }

            return new SoundSession(connection, originalZone);
        } catch (SQLException | RuntimeException exception) {
            connection.close();

            throw exception;
        }
    }

    private interface SoundWork {
        void run(Connection connection) throws SQLException;
    }

    @FunctionalInterface
    interface SoundWrite<T> {
        T run(Connection connection) throws SQLException;
    }

    private void soundTransaction(SoundWork work) {
        writeSound(connection -> {
            work.run(connection);

            return null;
        });
    }

    <T> T writeSound(SoundWrite<T> work) {
        try (SoundSession session = connectSound()) {
            Connection connection = session.connection();
            connection.setAutoCommit(false);

            try {
                T value = work.run(connection);
                connection.commit();

                return value;
            }
            catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                }

                throw failure;
            }
        }
        catch (SQLException exception) {
            throw soundUnavailable(exception);
        }
    }

    private String insertSoundboardRow(Connection connection, Edit edit, SoundboardAccess access, boolean isPublic) throws SQLException {
        String sql = "INSERT INTO soundboard (name,guild_id,user_id,public,sort_mode) VALUES (?,?,?,?,?)";
        try (PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            SortMode sort = edit.sortMode() == null ? SortMode.NAME_ASC : edit.sortMode();
            bindSound(statement, new Object[] {edit.name(), access.guildId(), access.userId(), isPublic, sort.name()});
            if (statement.executeUpdate() != 1)
                throw new SQLException("Soundboard insert did not create one row");

            try (ResultSet keys = statement.getGeneratedKeys()) {
                if (!keys.next())
                    throw new SQLException("Soundboard insert did not return an ID");

                return keys.getString(1);
            }
        } catch (SQLException failure) {
            if (failure.getErrorCode() == 1062)
                throw duplicateSoundboard();

            throw failure;
        }
    }

    private List<String> boardSoundIds(Connection connection, String id) throws SQLException {
        return soundIds(soundQuery(connection,
            "SELECT sound_id AS id FROM soundboard_sounds WHERE id=? ORDER BY position,sound_id", id));
    }

    private void replaceSoundboardSounds(Connection connection, String id, List<String> ids) throws SQLException {
        soundExecute(connection, "DELETE FROM soundboard_sounds WHERE id=?", id);
        if (ids.isEmpty())
            return;

        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO soundboard_sounds (id,sound_id,position) VALUES (?,?,?)")) {
            int position = 1;
            for (String soundId : ids) {
                bindSound(statement, new Object[] {id, soundId, position++});
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private void changeSoundboard(String id, SoundboardAccess access, SoundWork change) {
        soundTransaction(connection -> {
            lockSoundboard(connection, id, access);
            change.run(connection);
        });
    }

    private QueryRecord lockSoundboard(Connection connection, String id, SoundboardAccess access) throws SQLException {
        QueryRecord row = soundboardForUpdate(connection, id);
        if (!Objects.equals(access.guildId(), row.get("guild_id")))
            throw soundboardMissing();
        if (!access.administrator() && !access.userId().equals(row.get("user_id")))
            throw new Exception(Type.FORBIDDEN, "soundboard_forbidden", "Only the uploader or a guild administrator may edit this soundboard");

        return row;
    }

    QueryRecord lockVisibleSoundboard(Connection connection, String id, String viewer, Set<String> guilds) throws SQLException {
        QueryRecord row = soundboardForUpdate(connection, id);
        requireSoundboardVisibility(row, viewer, guilds);

        return row;
    }

    private QueryRecord soundboardForUpdate(Connection connection, String id) throws SQLException {
        List<QueryRecord> rows = soundQuery(connection, "SELECT * FROM soundboard WHERE id=? FOR UPDATE", id);
        if (rows.isEmpty())
            throw soundboardMissing();

        return rows.getFirst();
    }

    public static void requireSoundboardVisibility(QueryRecord row, String viewer, Set<String> guilds) {
        if (!isSoundVisible(row, viewer, guilds))
            throw soundboardMissing();
    }

    private void lockSoundboardGuild(Connection connection, String guildId) throws SQLException {
        if (soundQuery(connection, "SELECT guild_id FROM " + BotDB.get().guildTable() + " WHERE guild_id = ? FOR UPDATE", guildId).isEmpty())
            throw new Exception(Type.NOT_FOUND, "guild_not_found", "Guild is not stored");
    }

    private void requireUniqueSoundboardName(Connection connection, String name, String guildId, String owner, String exceptId) throws SQLException {
        String scope = guildId == null ? "guild_id IS NULL AND user_id=?" : "guild_id=?";
        List<QueryRecord> rows = soundQuery(connection, "SELECT id FROM soundboard WHERE " + scope + " AND name=?",
            guildId == null ? owner : guildId, name);

        for (QueryRecord row : rows) {
            if (!row.get("id").equals(exceptId))
                throw duplicateSoundboard();
        }
    }

    private void requireSoundboardSounds(Connection connection, List<String> ids, String guildId, String owner,
            boolean isPublic) throws SQLException {
        if (ids.size() > MAX_SOUNDBOARD_SOUNDS || new LinkedHashSet<>(ids).size() != ids.size())
            throw Exception.invalidRequest("Invalid soundboard sound list");

        if (ids.isEmpty())
            return;

        List<QueryRecord> rows = soundQuery(connection,
            "SELECT id,guild_id,user_id,public FROM sound WHERE id IN (" + soundMarks(ids.size()) + ") ORDER BY id FOR UPDATE",
            ids.toArray());
        if (rows.size() != ids.size())
            throw soundMissing();

        for (QueryRecord sound : rows) {
            if (sound.getAsBoolean("public"))
                continue;
            if (guildId == null ? !owner.equals(sound.get("user_id")) : !guildId.equals(sound.get("guild_id")))
                throw soundMissing();
            if (isPublic)
                throw new Exception(Type.CONFLICT, "private_sound_in_public_board", "A public soundboard requires public sounds");
        }
    }

    private static Exception duplicateSoundboard() {
        return new Exception(Type.CONFLICT, "duplicate_soundboard_name", "Soundboard name is already in use");
    }

    private static Exception soundboardMissing() {
        return new Exception(Type.NOT_FOUND, "soundboard_not_found", "Soundboard not found");
    }


    private List<String> soundIds(List<QueryRecord> rows) {
        List<String> ids = new ArrayList<>(rows.size());
        for (QueryRecord row : rows)
            ids.add(row.get("id"));

        return ids;
    }

    private List<Tag> saveSoundTags(Connection connection, String soundId, List<String> names) throws SQLException {
        List<Tag> saved = new ArrayList<>();
        Set<Integer> ids = new LinkedHashSet<>();
        for (String name : new LinkedHashSet<>(names)) {
            List<QueryRecord> existing = soundQuery(connection,
                "SELECT id, name FROM tag WHERE name = ? ORDER BY id LIMIT 1", name);
            int tagId = existing.isEmpty()
                ? insertTag(connection, name)
                : existing.get(0).getAsInt("id");
            if (!ids.add(tagId))
                continue;

            soundExecute(connection, "INSERT INTO tag_sounds(sound_id, tag_id) VALUES (?, ?)", soundId, tagId);
            saved.add(new Tag(tagId, existing.isEmpty() ? name : existing.getFirst().get("name")));
        }

        return saved;
    }

    private int insertTag(Connection connection, String name) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("INSERT INTO tag(name) VALUES (?)", Statement.RETURN_GENERATED_KEYS)) {
            statement.setString(1, name);
            statement.executeUpdate();

            try (ResultSet keys = statement.getGeneratedKeys()) {
                if (!keys.next())
                    throw new SQLException("Missing generated tag ID");

                return keys.getInt(1);
            }
        }
    }

    QueryRecord lockSound(Connection connection, String id) throws SQLException {
        List<QueryRecord> rows = soundQuery(connection, "SELECT * FROM sound WHERE id=? FOR UPDATE", id);
        if (rows.isEmpty())
            throw soundMissing();

        return rows.get(0);
    }

    List<QueryRecord> soundQuery(Connection connection, String sql, Object... args) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bindSound(statement, args);

            try (ResultSet result = statement.executeQuery()) {
                List<QueryRecord> rows = new ArrayList<>();

                while (result.next()) {
                    QueryRecord row = new QueryRecord();
                    for (int i = 1; i <= result.getMetaData().getColumnCount(); i++)
                        row.put(result.getMetaData().getColumnLabel(i).toLowerCase(Locale.ROOT),
                            result.getMetaData().getColumnType(i) == Types.TIMESTAMP
                                ? result.getTimestamp(i, Calendar.getInstance(TimeZone.getTimeZone("UTC"))) : result.getObject(i));

                    rows.add(row);
                }

                return rows;
            }
        }
    }

    void soundExecute(Connection connection, String sql, Object... args) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bindSound(statement, args);
            statement.executeUpdate();
        }
    }

    void bindSound(PreparedStatement statement, Object[] args) throws SQLException {
        Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));

        for (int i = 0; i < args.length; i++) {
            if (args[i] instanceof Timestamp timestamp)
                statement.setTimestamp(i + 1, timestamp, utc);
            else
                statement.setObject(i + 1, args[i]);
        }
    }

    private List<List<String>> soundPartition(Collection<String> ids) {
        List<String> list = new ArrayList<>(new LinkedHashSet<>(ids));
        List<List<String>> soundBatches = new ArrayList<>();

        for (int i = 0; i < list.size(); i += SOUND_BATCH_SIZE)
            soundBatches.add(list.subList(i, Math.min(i + SOUND_BATCH_SIZE, list.size())));

        return soundBatches;
    }

    private void soundBatches(Collection<String> ids, Consumer<List<String>> consumer) {
        for (List<String> batch : soundPartition(ids))
            consumer.accept(batch);
    }

    private String soundMarks(int size) {
        return String.join(",", Collections.nCopies(size, "?"));
    }

    static String escapeSoundQuery(String text) {
        return text.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    private Exception soundUnavailable(java.lang.Exception cause) {
        return new Exception(Type.UNAVAILABLE, "sound_storage_unavailable", "Sound storage is unavailable", cause, null);
    }

    private Exception soundForbidden() {
        return new Exception(Type.FORBIDDEN, "sound_forbidden", "Sound operation is not permitted");
    }

}
