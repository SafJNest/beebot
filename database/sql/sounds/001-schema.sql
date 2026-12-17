-- Bootstrap the shared sound catalog from the supplied sounds.sql schema.
CREATE DATABASE IF NOT EXISTS `sounds` CHARACTER SET utf8mb4;
USE `sounds`;

CREATE TABLE `sound` (
  `id` int(10) UNSIGNED NOT NULL,
  `name` varchar(255) NOT NULL,
  `description` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_uca1400_ai_ci DEFAULT NULL,
  `guild_id` varchar(19) NOT NULL,
  `user_id` varchar(19) NOT NULL,
  `extension` varchar(4) NOT NULL,
  `public` tinyint(1) DEFAULT 0,
  `time` timestamp NULL DEFAULT NULL,
  `plays` int(11) NOT NULL DEFAULT 0,
  `likes` int(11) NOT NULL DEFAULT 0,
  `dislikes` int(11) NOT NULL DEFAULT 0,
  `duration_ms` bigint(20) DEFAULT NULL,
  `url` varchar(255) DEFAULT NULL,
  `thumbnail` varchar(255) DEFAULT NULL,
  `comments` int(10) UNSIGNED NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=latin1 COLLATE=latin1_swedish_ci;

CREATE TABLE `soundboard` (
  `id` smallint(6) NOT NULL,
  `guild_id` varchar(19) DEFAULT NULL,
  `user_id` varchar(19) NOT NULL,
  `name` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL,
  `thumbnail_legacy` mediumblob DEFAULT NULL,
  `thumbnail` varchar(255) DEFAULT NULL,
  `public` tinyint(1) NOT NULL DEFAULT 0,
  `sort_mode` varchar(12) NOT NULL DEFAULT 'NAME_ASC',
  `likes` bigint(20) UNSIGNED NOT NULL DEFAULT 0,
  `plays` bigint(20) UNSIGNED NOT NULL DEFAULT 0,
  `comments` bigint(20) UNSIGNED NOT NULL DEFAULT 0,
  `personal_name` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci GENERATED ALWAYS AS (if(`guild_id` is null,`name`,NULL)) STORED
) ENGINE=InnoDB DEFAULT CHARSET=latin1 COLLATE=latin1_swedish_ci;

CREATE TABLE `soundboard_sounds` (
  `id` smallint(6) NOT NULL,
  `sound_id` int(10) UNSIGNED NOT NULL,
  `position` smallint(5) UNSIGNED NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE `sound_comment` (
  `id` bigint(20) NOT NULL,
  `sound_id` int(10) UNSIGNED DEFAULT NULL,
  `soundboard_id` smallint(6) DEFAULT NULL,
  `parent_id` bigint(20) DEFAULT NULL,
  `user_id` varchar(19) NOT NULL,
  `body` varchar(2000) DEFAULT NULL,
  `created_at` timestamp(6) NOT NULL DEFAULT current_timestamp(6),
  `edited_at` timestamp(6) NULL DEFAULT NULL,
  `deleted_at` timestamp(6) NULL DEFAULT NULL,
  `pinned` tinyint(1) NOT NULL DEFAULT 0,
  `hearted` tinyint(1) NOT NULL DEFAULT 0,
  `likes` int(10) UNSIGNED NOT NULL DEFAULT 0,
  `dislikes` int(10) UNSIGNED NOT NULL DEFAULT 0,
  `replies` int(10) UNSIGNED NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE `sound_play` (
  `id` int(11) NOT NULL,
  `sound_id` int(10) UNSIGNED NOT NULL,
  `user_id` varchar(19) DEFAULT NULL,
  `guild_id` varchar(19) DEFAULT NULL,
  `time` timestamp NOT NULL DEFAULT current_timestamp(),
  `source` tinyint(4) NOT NULL DEFAULT 0,
  `channel_id` varchar(19) DEFAULT NULL,
  `playback_id` char(36) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL,
  `soundboard_id` smallint(6) DEFAULT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE `sound_vote` (
  `id` bigint(20) NOT NULL,
  `sound_id` int(10) UNSIGNED DEFAULT NULL,
  `comment_id` bigint(20) DEFAULT NULL,
  `soundboard_id` smallint(6) DEFAULT NULL,
  `user_id` varchar(19) NOT NULL,
  `value` tinyint(4) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE `tag` (
  `id` int(10) UNSIGNED NOT NULL,
  `name` varchar(255) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=latin1 COLLATE=latin1_swedish_ci;

CREATE TABLE `tag_sounds` (
  `id` int(10) UNSIGNED NOT NULL,
  `sound_id` int(10) UNSIGNED NOT NULL,
  `tag_id` int(10) UNSIGNED NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=latin1 COLLATE=latin1_swedish_ci;

ALTER TABLE `sound`
  ADD PRIMARY KEY (`id`),
  ADD KEY `sound_guild_relation` (`guild_id`),
  ADD KEY `time` (`time`),
  ADD KEY `idx_author` (`user_id`) USING BTREE,
  ADD KEY `idx_name` (`name`) USING BTREE,
  ADD KEY `sound_public_plays` (`public`,`plays`,`id`),
  ADD KEY `sound_public_time` (`public`,`time`,`id`),
  ADD KEY `sound_author_public` (`user_id`,`public`,`id`);

ALTER TABLE `sound` ADD FULLTEXT KEY `idx_sound_name` (`name`);

ALTER TABLE `soundboard`
  ADD PRIMARY KEY (`id`),
  ADD UNIQUE KEY `soundboard_personal_name` (`user_id`,`personal_name`),
  ADD KEY `soundboard_guild_relation` (`guild_id`),
  ADD KEY `soundboard_public_id` (`public`,`id`),
  ADD UNIQUE KEY `soundboard_guild_name` (`guild_id`,`name`);

ALTER TABLE `soundboard_sounds`
  ADD PRIMARY KEY (`id`,`sound_id`),
  ADD UNIQUE KEY `soundboard_position` (`id`,`position`),
  ADD KEY `soundboard_list_relation_2` (`sound_id`);

ALTER TABLE `sound_comment`
  ADD PRIMARY KEY (`id`),
  ADD KEY `sound_comment_date` (`sound_id`,`parent_id`,`created_at`,`id`),
  ADD KEY `sound_comment_likes` (`sound_id`,`parent_id`,`likes`,`created_at`,`id`),
  ADD KEY `sound_comment_dislikes` (`sound_id`,`parent_id`,`dislikes`,`created_at`,`id`),
  ADD KEY `sound_comment_pin` (`sound_id`,`pinned`),
  ADD KEY `soundboard_comment_date` (`soundboard_id`,`parent_id`,`created_at`,`id`),
  ADD KEY `soundboard_comment_likes` (`soundboard_id`,`parent_id`,`likes`,`created_at`,`id`),
  ADD KEY `soundboard_comment_dislikes` (`soundboard_id`,`parent_id`,`dislikes`,`created_at`,`id`),
  ADD KEY `soundboard_comment_pin` (`soundboard_id`,`pinned`);

ALTER TABLE `sound_play`
  ADD PRIMARY KEY (`id`),
  ADD UNIQUE KEY `sound_play_retry` (`sound_id`,`playback_id`),
  ADD KEY `sound_id` (`sound_id`),
  ADD KEY `user_id` (`user_id`),
  ADD KEY `time_idx` (`time`),
  ADD KEY `source_idx` (`source`),
  ADD KEY `guild_id` (`guild_id`),
  ADD KEY `sound_play_recent` (`time`,`sound_id`),
  ADD KEY `sound_history_sound_time` (`sound_id`,`time`),
  ADD KEY `sound_history_guild_time_sound` (`guild_id`,`time`,`sound_id`),
  ADD KEY `sound_history_user_sound_time` (`user_id`,`sound_id`,`time`),
  ADD KEY `soundboard_play_time` (`soundboard_id`,`time`,`id`);

ALTER TABLE `sound_vote`
  ADD PRIMARY KEY (`id`),
  ADD UNIQUE KEY `sound_vote_user` (`sound_id`,`user_id`),
  ADD UNIQUE KEY `comment_vote_user` (`comment_id`,`user_id`),
  ADD UNIQUE KEY `soundboard_vote_user` (`soundboard_id`,`user_id`);

ALTER TABLE `tag`
  ADD PRIMARY KEY (`id`),
  ADD KEY `idx_name` (`name`);

ALTER TABLE `tag` ADD FULLTEXT KEY `fulltextmae` (`name`);

ALTER TABLE `tag_sounds`
  ADD PRIMARY KEY (`id`),
  ADD KEY `tag_sounds_relation_2` (`tag_id`),
  ADD KEY `idx_tag_sounds_sound_id_tag_id` (`sound_id`,`tag_id`);

ALTER TABLE `sound`
  MODIFY `id` int(10) UNSIGNED NOT NULL AUTO_INCREMENT;

ALTER TABLE `soundboard`
  MODIFY `id` smallint(6) NOT NULL AUTO_INCREMENT;

ALTER TABLE `sound_comment`
  MODIFY `id` bigint(20) NOT NULL AUTO_INCREMENT;

ALTER TABLE `sound_play`
  MODIFY `id` int(11) NOT NULL AUTO_INCREMENT;

ALTER TABLE `sound_vote`
  MODIFY `id` bigint(20) NOT NULL AUTO_INCREMENT;

ALTER TABLE `tag`
  MODIFY `id` int(10) UNSIGNED NOT NULL AUTO_INCREMENT;

ALTER TABLE `tag_sounds`
  MODIFY `id` int(10) UNSIGNED NOT NULL AUTO_INCREMENT;

ALTER TABLE `soundboard_sounds`
  ADD CONSTRAINT `soundboard_sounds_relation_1` FOREIGN KEY (`id`) REFERENCES `soundboard` (`id`) ON DELETE CASCADE ON UPDATE CASCADE,
  ADD CONSTRAINT `soundboard_sounds_relation_2` FOREIGN KEY (`sound_id`) REFERENCES `sound` (`id`) ON DELETE CASCADE ON UPDATE CASCADE;

ALTER TABLE `sound_comment`
  ADD CONSTRAINT `sound_comment_sound_fk` FOREIGN KEY (`sound_id`) REFERENCES `sound` (`id`) ON DELETE CASCADE,
  ADD CONSTRAINT `sound_comment_soundboard_fk` FOREIGN KEY (`soundboard_id`) REFERENCES `soundboard` (`id`) ON DELETE CASCADE;

ALTER TABLE `sound_play`
  ADD CONSTRAINT `sound_play_soundboard_fk` FOREIGN KEY (`soundboard_id`) REFERENCES `soundboard` (`id`) ON DELETE SET NULL,
  ADD CONSTRAINT `sound_reproductions_relation_1` FOREIGN KEY (`sound_id`) REFERENCES `sound` (`id`) ON DELETE CASCADE ON UPDATE CASCADE;

ALTER TABLE `sound_vote`
  ADD CONSTRAINT `sound_vote_comment_fk` FOREIGN KEY (`comment_id`) REFERENCES `sound_comment` (`id`) ON DELETE CASCADE,
  ADD CONSTRAINT `sound_vote_sound_fk` FOREIGN KEY (`sound_id`) REFERENCES `sound` (`id`) ON DELETE CASCADE,
  ADD CONSTRAINT `sound_vote_soundboard_fk` FOREIGN KEY (`soundboard_id`) REFERENCES `soundboard` (`id`) ON DELETE CASCADE;

ALTER TABLE `tag_sounds`
  ADD CONSTRAINT `tag_sounds_relation_2` FOREIGN KEY (`tag_id`) REFERENCES `tag` (`id`) ON DELETE CASCADE ON UPDATE CASCADE,
  ADD CONSTRAINT `tag_sounds_relation_3` FOREIGN KEY (`sound_id`) REFERENCES `sound` (`id`) ON DELETE CASCADE ON UPDATE CASCADE;
