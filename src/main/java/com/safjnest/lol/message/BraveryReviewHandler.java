package com.safjnest.lol.message;

import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.safjnest.bot.Bot;
import com.safjnest.exception.Exception;
import com.safjnest.lol.model.TrollSubmission;
import com.safjnest.lol.model.TrollSubmission.Status;
import com.safjnest.lol.service.BraveryTrollService;
import com.safjnest.utils.PermissionHandler;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.modals.ModalMapping;

public class BraveryReviewHandler extends ListenerAdapter implements BraveryTrollService.Notifier {

    private static final Logger LOG = LoggerFactory.getLogger(BraveryReviewHandler.class);

    private final BraveryTrollService service;

    public BraveryReviewHandler() {
        this.service = new BraveryTrollService();
    }

    @Override
    public void onButtonInteraction(ButtonInteractionEvent event) {
        String componentId = event.getComponentId();
        if (!componentId.startsWith(BraveryReviewMessage.PREFIX))
            return;

        if (!PermissionHandler.isUntouchable(event.getUser().getId())) {
            event.reply("You can't moderate troll builds.").setEphemeral(true).queue();
            return;
        }

        String reviewId = BraveryReviewMessage.reviewId(componentId);
        if (componentId.startsWith(BraveryReviewMessage.REJECT)) {
            event.replyModal(BraveryReviewMessage.rejectModal(reviewId)).queue();
            return;
        }

        event.deferEdit().queue();
        decide(event.getHook(), reviewId, Status.ACCEPTED, null, event.getUser().getId());
    }

    @Override
    public void onModalInteraction(ModalInteractionEvent event) {
        if (!event.getModalId().startsWith(BraveryReviewMessage.REJECT))
            return;

        if (!PermissionHandler.isUntouchable(event.getUser().getId())) {
            event.reply("You can't moderate troll builds.").setEphemeral(true).queue();
            return;
        }

        ModalMapping reason = event.getValue(BraveryReviewMessage.REASON);
        event.deferEdit().queue();
        decide(event.getHook(), BraveryReviewMessage.reviewId(event.getModalId()), Status.REJECTED,
            reason == null ? null : reason.getAsString(), event.getUser().getId());
    }

    @Override
    public CompletableFuture<String> submitted(TrollSubmission submission, boolean replay) {
        TextChannel channel = channel();
        if (channel == null)
            return CompletableFuture.completedFuture(null);

        CompletableFuture<String> existing = replay ? channel.getHistory().retrievePast(100).submit()
            .thenApply(messages -> {
                String footer = "Review " + submission.reviewId() + " ·";
                for (net.dv8tion.jda.api.entities.Message message : messages)
                    if (message.getAuthor().getId().equals(channel.getJDA().getSelfUser().getId())
                            && message.getEmbeds().stream().anyMatch(embed -> embed.getFooter() != null
                                && embed.getFooter().getText() != null && embed.getFooter().getText().startsWith(footer)))
                        return message.getId();
                return null;
            }).exceptionally(ignored -> null) : CompletableFuture.completedFuture(null);
        return existing.thenCompose(id -> id != null ? CompletableFuture.completedFuture(id)
            : channel.sendMessageEmbeds(BraveryReviewMessage.embed(submission))
                .setComponents(BraveryReviewMessage.components(submission))
                .setNonce(reviewNonce(submission.reviewId())).submit().thenApply(message -> message.getId()));
    }

    private static String reviewNonce(String reviewId) {
        UUID id = UUID.fromString(reviewId);
        byte[] bytes = ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    @Override
    public void decided(TrollSubmission submission) {
        TextChannel channel = channel();
        if (channel == null || submission.discordMessageId() == null)
            return;

        channel.editMessageEmbedsById(submission.discordMessageId(), BraveryReviewMessage.embed(submission))
            .setComponents(BraveryReviewMessage.components(submission))
            .queue(null,
                failure -> LOG.warn("[Bravery] troll review edit reviewId=" + submission.reviewId() + " reason=" + failure.getMessage()));
    }

    // ============================================================================

    private void decide(InteractionHook hook, String reviewId, Status status, String reason, String moderatorId) {
        try {
            service.decide(reviewId, status, reason, moderatorId);
        } catch (Exception failure) {
            hook.sendMessage(failure.getMessage()).setEphemeral(true).queue();
        } catch (RuntimeException failure) {
            LOG.warn("[Bravery] troll decide reviewId=" + reviewId + " reason=" + failure.getMessage());
            hook.sendMessage("The decision could not be saved, retry.").setEphemeral(true).queue();
        }
    }

    private static TextChannel channel() {
        JDA jda = Bot.getJDA();
        String channelId = Bot.getSettings() == null ? null : Bot.getSettings().getBraveryReviewChannelId();
        if (jda == null || channelId == null || channelId.isBlank()) {
            LOG.warn("[Bravery] troll review channel is not configured");
            return null;
        }

        TextChannel channel = jda.getTextChannelById(channelId);
        if (channel == null)
            LOG.warn("[Bravery] troll review channel not found id=" + channelId);
        return channel;
    }
}
