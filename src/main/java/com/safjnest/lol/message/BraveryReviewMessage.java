package com.safjnest.lol.message;

import java.awt.Color;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import com.safjnest.bot.Bot;
import com.safjnest.bot.model.customemoji.CustomEmojiHandler;
import com.safjnest.lol.model.TrollBuild;
import com.safjnest.lol.model.TrollSubmission;
import com.safjnest.lol.model.TrollSubmission.Status;
import com.safjnest.lol.utils.ChampionUtils;

import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.label.Label;
import net.dv8tion.jda.api.components.textinput.TextInput;
import net.dv8tion.jda.api.components.textinput.TextInputStyle;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.modals.Modal;
import net.dv8tion.jda.api.utils.MarkdownSanitizer;
import no.stelar7.api.r4j.pojo.lol.staticdata.champion.StaticChampion;

public final class BraveryReviewMessage {

    public static final String PREFIX = "bravery-";
    public static final String APPROVE = PREFIX + "approve-";
    public static final String REJECT = PREFIX + "reject-";
    public static final String REASON = "reason";

    private static final Color ACCEPTED = new Color(0x2ECC71);
    private static final Color REJECTED = new Color(0xE74C3C);
    private static final int FIELD_LIMIT = MessageEmbed.VALUE_MAX_LENGTH;
    private static final int REASON_LIMIT = 300;

    private BraveryReviewMessage() {
    }

    public static MessageEmbed embed(TrollSubmission submission) {
        TrollBuild build = submission.build();
        TrollBuild.Troll troll = build.troll();
        StaticChampion champion = ChampionUtils.getChampion(build.championId());
        String championName = champion == null ? String.valueOf(build.championId()) : champion.getName();

        EmbedBuilder eb = new EmbedBuilder();
        eb.setTitle(MarkdownSanitizer.escape(troll.name()));
        eb.setAuthor(championName + " · " + String.join(" / ", build.roles()));
        eb.setThumbnail(ChampionUtils.getChampionProfilePic(build.championId()));
        eb.setDescription(limit(MarkdownSanitizer.escape(troll.strategy())));
        eb.setColor(color(submission));

        eb.addField("Items", emojis(build.items()), true);
        eb.addField("Starter", emojis(build.starter()), true);
        eb.addField("Spells", CustomEmojiHandler.getFormattedEmoji(build.summonerSpells().get(0) + "_") + " "
            + CustomEmojiHandler.getFormattedEmoji(build.summonerSpells().get(1) + "_"), true);
        eb.addField("Skill order", String.join(" > ", build.skillOrder()), true);
        eb.addField("Runes", CustomEmojiHandler.getFormattedEmoji(build.runes().keystone()) + " "
            + emojis(build.runes().primaryRunes()) + "\n" + emojis(build.runes().secondaryRunes()), true);
        if (build.supportItem() != null)
            eb.addField("Support item", emojis(List.of(build.supportItem())), true);
        if (build.jungleItem() != null)
            eb.addField("Jungle item", emojis(List.of(build.jungleItem())), true);
        eb.addField("Author", MarkdownSanitizer.escape(troll.author()), true);
        eb.addField("Contact", maskEmail(submission.email()), true);
        if (build.summoner() != null)
            eb.addField("Summoner", "`" + build.summoner().puuid() + "` " + build.summoner().region(), false);
        eb.addField("Description", limit(MarkdownSanitizer.escape(troll.description())), false);
        if (submission.decidedAt() != null)
            eb.addField("Decision", decision(submission), false);

        eb.setFooter("Review " + submission.reviewId() + " · patch " + build.patch());
        eb.setTimestamp(Instant.ofEpochMilli(submission.submittedAt()));
        return eb.build();
    }

    public static List<ActionRow> components(TrollSubmission submission) {
        if (submission.status() == Status.PENDING)
            return List.of(ActionRow.of(
                Button.success(APPROVE + submission.reviewId(), "Approve"),
                Button.danger(REJECT + submission.reviewId(), "Reject")));

        if (submission.status() == Status.ACCEPTED && !submission.published())
            return List.of(ActionRow.of(Button.success(APPROVE + submission.reviewId(), "Retry publish")));

        return List.of();
    }

    public static Modal rejectModal(String reviewId) {
        TextInput reason = TextInput.create(REASON, TextInputStyle.PARAGRAPH)
            .setPlaceholder("Why is this build rejected? (not required)")
            .setRequired(false)
            .setMaxLength(REASON_LIMIT)
            .build();

        return Modal.create(REJECT + reviewId, "Reject troll build")
            .addComponents(Label.of("Reason", reason))
            .build();
    }

    public static String reviewId(String componentId) {
        if (componentId.startsWith(APPROVE))
            return componentId.substring(APPROVE.length());
        if (componentId.startsWith(REJECT))
            return componentId.substring(REJECT.length());
        return null;
    }

    // ============================================================================

    private static Color color(TrollSubmission submission) {
        return switch (submission.status()) {
            case PENDING -> Bot.getColor();
            case ACCEPTED -> ACCEPTED;
            case REJECTED -> REJECTED;
        };
    }

    private static String decision(TrollSubmission submission) {
        long seconds = submission.decidedAt() / 1000;
        String text = (submission.status() == Status.ACCEPTED ? "Accepted" : "Rejected") + " by <@" + submission.decidedBy()
            + "> · <t:" + seconds + ":R>";

        if (submission.status() == Status.REJECTED && submission.rejectionReason() != null)
            text += "\nReason: " + MarkdownSanitizer.escape(submission.rejectionReason());
        if (submission.status() == Status.ACCEPTED && !submission.published())
            text += "\nPublish failed, retry.";
        return limit(text);
    }

    private static String emojis(List<Integer> ids) {
        List<String> values = new ArrayList<>();
        for (Integer id : ids)
            values.add(CustomEmojiHandler.getFormattedEmoji(String.valueOf(id)));
        return String.join(" ", values);
    }

    private static String maskEmail(String email) {
        int at = email == null ? -1 : email.indexOf('@');
        if (at <= 0)
            return "-";
        return email.charAt(0) + "***" + email.substring(at);
    }

    private static String limit(String value) {
        return value.length() <= FIELD_LIMIT ? value : value.substring(0, FIELD_LIMIT - 1) + "…";
    }
}
