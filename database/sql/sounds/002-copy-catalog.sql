-- Run with the source bot database selected and catalog writes paused.
-- Copies the data into an empty sounds catalog and preserves identifiers.
SET @sound_copy_sql_mode = @@SESSION.sql_mode;
SET SESSION sql_mode = CONCAT_WS(',', NULLIF(@@SESSION.sql_mode, ''), 'NO_AUTO_VALUE_ON_ZERO');

DELIMITER //
BEGIN NOT ATOMIC
    DECLARE table_index INT DEFAULT 1;
    DECLARE target_table VARCHAR(64);
    DECLARE next_id BIGINT UNSIGNED;
    DECLARE EXIT HANDLER FOR SQLEXCEPTION
    BEGIN
        ROLLBACK;
        SET SESSION sql_mode = @sound_copy_sql_mode;
        RESIGNAL;
    END;

    IF DATABASE() IS NULL OR DATABASE() = 'sounds' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Select the original sound catalog as the source';
    END IF;

    IF EXISTS (SELECT 1 FROM sounds.sound)
        OR EXISTS (SELECT 1 FROM sounds.soundboard)
        OR EXISTS (SELECT 1 FROM sounds.soundboard_sounds)
        OR EXISTS (SELECT 1 FROM sounds.sound_comment)
        OR EXISTS (SELECT 1 FROM sounds.sound_play)
        OR EXISTS (SELECT 1 FROM sounds.sound_vote)
        OR EXISTS (SELECT 1 FROM sounds.tag)
        OR EXISTS (SELECT 1 FROM sounds.tag_sounds) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'The shared sounds catalog must be empty';
    END IF;

    -- Set the source high-water marks before the transaction because ALTER TABLE commits.
    WHILE table_index <= 7 DO
        SET target_table = ELT(table_index, 'sound', 'soundboard', 'sound_comment', 'sound_play', 'sound_vote', 'tag', 'tag_sounds');
        SELECT MAX(AUTO_INCREMENT) INTO next_id FROM information_schema.TABLES
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = target_table;
        IF next_id IS NOT NULL THEN
            EXECUTE IMMEDIATE CONCAT('ALTER TABLE sounds.`', target_table, '` AUTO_INCREMENT=', next_id);
        END IF;
        SET table_index = table_index + 1;
    END WHILE;

    START TRANSACTION;

    INSERT INTO sounds.sound
        (id, name, description, guild_id, user_id, extension, public, time, plays, likes, dislikes, duration_ms, url, thumbnail, comments)
    SELECT id, name, description, guild_id, user_id, extension, public, time, plays, likes, dislikes, duration_ms, url, thumbnail, comments
    FROM sound;

    INSERT INTO sounds.soundboard
        (id, guild_id, user_id, name, thumbnail_legacy, thumbnail, public, sort_mode, likes, plays, comments)
    SELECT id, guild_id, user_id, name, thumbnail_legacy, thumbnail, public, sort_mode, likes, plays, comments
    FROM soundboard;

    INSERT INTO sounds.soundboard_sounds (id, sound_id, position)
    SELECT id, sound_id, position FROM soundboard_sounds;

    INSERT INTO sounds.sound_comment
        (id, sound_id, soundboard_id, parent_id, user_id, body, created_at, edited_at, deleted_at, pinned, hearted, likes, dislikes, replies)
    SELECT id, sound_id, soundboard_id, parent_id, user_id, body, created_at, edited_at, deleted_at, pinned, hearted, likes, dislikes, replies
    FROM sound_comment;

    INSERT INTO sounds.sound_play (id, sound_id, user_id, guild_id, time, source, channel_id, playback_id, soundboard_id)
    SELECT id, sound_id, user_id, guild_id, time, source, channel_id, playback_id, soundboard_id FROM sound_play;

    INSERT INTO sounds.sound_vote (id, sound_id, comment_id, soundboard_id, user_id, value)
    SELECT id, sound_id, comment_id, soundboard_id, user_id, value FROM sound_vote;

    INSERT INTO sounds.tag (id, name)
    SELECT id, name FROM tag;

    INSERT INTO sounds.tag_sounds (id, sound_id, tag_id)
    SELECT id, sound_id, tag_id FROM tag_sounds;

    COMMIT;
END//
DELIMITER ;
SET SESSION sql_mode = @sound_copy_sql_mode;
