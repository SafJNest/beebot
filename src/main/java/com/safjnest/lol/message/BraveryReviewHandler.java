package com.safjnest.lol.message;

import java.util.function.Consumer;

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
    public void submitted(TrollSubmission submission, Consumer<String> messageId) {
        TextChannel channel = channel();
        if (channel == null)
            return;

        channel.sendMessageEmbeds(BraveryReviewMessage.embed(submission))
            .setComponents(BraveryReviewMessage.components(submission))
            .queue(message -> messageId.accept(message.getId()),
                failure -> LOG.warn("[Bravery] troll review send reviewId=" + submission.reviewId() + " reason=" + failure.getMessage()));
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
