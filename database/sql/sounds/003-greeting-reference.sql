-- Run with an individual bot database selected after sound IDs are in sounds.
CREATE TABLE IF NOT EXISTS greeting (
    user_id VARCHAR(19) NOT NULL,
    guild_id VARCHAR(19) NOT NULL,
    sound_id INT UNSIGNED NOT NULL,
    PRIMARY KEY (user_id, guild_id),
    KEY greeting_sound (sound_id)
) ENGINE=InnoDB;

ALTER TABLE greeting
    DROP FOREIGN KEY IF EXISTS greeting_relation_2,
    DROP FOREIGN KEY IF EXISTS greeting_shared_sound,
    MODIFY sound_id INT UNSIGNED NOT NULL,
    ADD CONSTRAINT greeting_shared_sound FOREIGN KEY (sound_id)
        REFERENCES sounds.sound (id) ON DELETE CASCADE ON UPDATE CASCADE;
