package com.safjnest.lol.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.MongoException;
import org.bson.types.ObjectId;
import com.safjnest.database.nosql.MongoDB;
import com.safjnest.exception.Exception;
import com.safjnest.exception.Exception.Type;
import com.safjnest.lol.model.TrollBuild;
import com.safjnest.lol.model.TrollBuildPage;
import com.safjnest.lol.model.TrollSubmission;
import com.safjnest.lol.model.TrollSubmission.Status;
import com.safjnest.lol.utils.PatchUtils;

public final class BraveryTrollService {

    public static final int MAX_PENDING = 100;
    public static final int MAX_PENDING_PER_EMAIL = 3;

    private static final Logger LOG = LoggerFactory.getLogger(BraveryTrollService.class);
    private static final String REVIEWER_PREFIX = "discord:";
    private static final Set<String> STATUSES = Set.of("DRAFT", "PENDING_REVIEW", "APPROVED", "REJECTED", "ARCHIVED");
    private static final Set<String> EDITABLE = Set.of("status", "roles", "summonerSpells", "starter", "items",
        "supportItem", "jungleItem", "runes", "skillOrder", "evolutionOrder", "roleOverrides", "troll", "summoner");
    private static final ObjectMapper MAPPER = JsonMapper.builder()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        .build();

    private static volatile Notifier notifier = Notifier.NONE;

    public interface Notifier {

        Notifier NONE = new Notifier() {
            @Override
            public CompletableFuture<String> submitted(TrollSubmission submission, boolean replay) {
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public void decided(TrollSubmission submission) {
            }
        };

        CompletableFuture<String> submitted(TrollSubmission submission, boolean replay);

        void decided(TrollSubmission submission);
    }

    public static void notifier(Notifier value) {
        notifier = value == null ? Notifier.NONE : value;
    }

    public TrollSubmission.View submit(TrollSubmission.Request request) {
        TrollSubmission submission = createSubmission(request, UUID.randomUUID().toString());
        notifyReview(submission, false).exceptionally(failure -> {
            LOG.warn("[Bravery] troll notify reviewId={} ({})", submission.reviewId(), failure.getClass().getSimpleName());
            return null;
        });
        return submission.view();
    }

    public CompletableFuture<TrollSubmission.View> submitFromRedis(TrollSubmission.Request request, String reviewId) {
        TrollSubmission existing = MongoDB.findTrollSubmission(reviewId);
        TrollSubmission submission = existing == null ? createSubmission(request, reviewId) : existing;
        return notifyReview(submission, existing != null).thenApply(ignored -> submission.view());
    }

    private TrollSubmission createSubmission(TrollSubmission.Request request, String reviewId) {
        long now = System.currentTimeMillis();
        String patch = PatchUtils.getPatch();
        String email = BraveryTrollValidator.email(request == null ? null : request.contact());
        TrollBuild draft = BraveryTrollValidator.build(request, patch, catalog(patch), now);
        String fingerprint = BraveryTrollValidator.fingerprint(draft);

        if (MongoDB.countPendingTrollSubmissions(null) >= MAX_PENDING
                || MongoDB.countPendingTrollSubmissions(email) >= MAX_PENDING_PER_EMAIL)
            throw new Exception(Type.RATE_LIMITED, "bravery_submission_limit", "Too many troll builds are waiting for review");
        if (MongoDB.trollFingerprintTaken(fingerprint))
            throw new Exception(Type.CONFLICT, "bravery_submission_duplicate", "This troll build was already submitted");

        TrollBuild build = draft.withReview(new ObjectId().toHexString(), null, draft.patch(), reviewId, null, now);
        TrollSubmission submission = TrollSubmission.pending(reviewId, email, fingerprint, build, now);
        MongoDB.insertTrollSubmission(submission);

        return submission;
    }

    private CompletableFuture<Void> notifyReview(TrollSubmission submission, boolean replay) {
        if (submission.discordMessageId() != null || submission.status() != Status.PENDING)
            return CompletableFuture.completedFuture(null);
        try {
            return notifier.submitted(submission, replay).thenAccept(messageId -> {
                if (messageId != null)
                    MongoDB.attachTrollSubmissionMessage(submission.reviewId(), messageId);
            });
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    public TrollSubmission.View status(String reviewId) {
        return find(reviewId).view();
    }

    public TrollBuildPage builds(TrollBuildPage.Query query) {
        long total = MongoDB.countTrollBuilds(query);
        List<TrollBuild> builds = total == 0 ? List.of() : MongoDB.findTrollBuildPage(query);
        long pages = (total + query.limit() - 1) / query.limit();

        return new TrollBuildPage(query.page(), query.limit(), total, pages, builds);
    }

    public TrollSubmission.View decide(String reviewId, Status target, String reason, String moderatorId) {
        if (target == null || target == Status.PENDING)
            throw new Exception(Type.INVALID_REQUEST, "invalid_status", "status must be ACCEPTED or REJECTED");

        String rejection = target == Status.REJECTED ? BraveryTrollValidator.reason(reason) : null;
        TrollSubmission submission = find(reviewId);

        if (submission.status() == target)
            return target == Status.ACCEPTED && !submission.published() ? publish(submission, moderatorId).view() : submission.view();
        if (submission.status() != Status.PENDING)
            throw decided(submission);

        TrollBuild build = target == Status.ACCEPTED ? current(submission.build()) : submission.build();
        if (build != submission.build())
            MongoDB.updateTrollSubmissionBuild(reviewId, build);

        TrollSubmission updated = MongoDB.decideTrollSubmission(reviewId, target, System.currentTimeMillis(),
            moderatorId, rejection);
        if (updated == null)
            throw decided(find(reviewId));

        if (target == Status.REJECTED) {
            notifyDecided(updated);
            return updated.view();
        }
        return publish(updated, moderatorId).view();
    }

    public TrollBuild update(String buildId, JsonNode changes, String moderatorId) {
        if (changes == null || !changes.isObject() || changes.isEmpty())
            throw Exception.invalidRequest("body must contain at least one field to change");

        List<String> fields = new ArrayList<>();
        changes.fieldNames().forEachRemaining(fields::add);
        for (String field : fields) {
            if (!EDITABLE.contains(field))
                throw Exception.invalidRequest(field + " cannot be changed");
        }

        TrollBuild stored = MongoDB.findTrollBuild(buildId);
        if (stored == null)
            throw new Exception(Type.NOT_FOUND, "bravery_build_not_found", "Troll build not found");

        ObjectNode merged = MAPPER.valueToTree(stored);
        merged.setAll((ObjectNode) changes);
        TrollBuild changed;
        try {
            changed = MAPPER.treeToValue(merged, TrollBuild.class);
        } catch (JsonProcessingException | IllegalArgumentException failure) {
            throw Exception.invalidRequest("body does not match the troll build shape");
        }
        if (changed.status() == null || !STATUSES.contains(changed.status()))
            throw Exception.invalidRequest("status must be one of " + STATUSES);

        String patch = PatchUtils.getPatch();
        TrollBuild valid = BraveryTrollValidator.validate(changed, catalog(patch));
        TrollBuild saved = valid.withReview(stored.id(), valid.status(), patch, stored.reviewId(),
            REVIEWER_PREFIX + moderatorId, System.currentTimeMillis());

        MongoDB.saveTrollBuild(saved);
        BraveryCurated.invalidate(saved.championId());
        return saved;
    }

    // ============================================================================

    private TrollSubmission publish(TrollSubmission submission, String moderatorId) {
        long now = System.currentTimeMillis();
        TrollBuild build = submission.build();
        TrollBuild approved = build.withReview(build.id(), TrollBuild.APPROVED, build.patch(), submission.reviewId(),
            REVIEWER_PREFIX + moderatorId, now);

        try {
            MongoDB.saveTrollBuild(approved);
            MongoDB.markTrollSubmissionPublished(submission.reviewId(), now);
        } catch (MongoException failure) {
            notifyDecided(submission);
            throw new Exception(Type.UNAVAILABLE, "bravery_publish_failed", "The troll build was accepted but not published, retry",
                failure, null);
        }

        BraveryCurated.invalidate(approved.championId());
        TrollSubmission published = new TrollSubmission(submission.reviewId(), submission.status(), submission.submittedAt(),
            submission.decidedAt(), submission.decidedBy(), submission.rejectionReason(), submission.email(),
            submission.fingerprint(), build, now, submission.discordMessageId());
        notifyDecided(published);
        return published;
    }

    private TrollBuild current(TrollBuild build) {
        String patch = PatchUtils.getPatch();
        if (patch == null || patch.equals(build.patch()))
            return build;

        try {
            return BraveryTrollValidator.validate(build, catalog(patch));
        } catch (Exception failure) {
            if (failure.getType() != Type.INVALID_REQUEST)
                throw failure;
            throw new Exception(Type.CONFLICT, "bravery_build_outdated",
                "The troll build is no longer valid on patch " + patch + ": " + failure.getMessage());
        }
    }

    private static TrollSubmission find(String reviewId) {
        TrollSubmission submission = validReviewId(reviewId) ? MongoDB.findTrollSubmission(reviewId) : null;
        if (submission == null)
            throw new Exception(Type.NOT_FOUND, "bravery_submission_not_found", "Troll build submission not found");
        return submission;
    }

    private static void notifyDecided(TrollSubmission submission) {
        try {
            notifier.decided(submission);
        } catch (RuntimeException failure) {
            LOG.warn("[Bravery] troll notify reviewId=" + submission.reviewId() + " reason=" + failure.getMessage());
        }
    }

    private static Exception decided(TrollSubmission submission) {
        return new Exception(Type.CONFLICT, "bravery_submission_decided",
            "Troll build submission is already " + submission.status());
    }

    private static BraveryCatalog catalog(String patch) {
        try {
            return BraveryCatalog.forPatch(patch);
        } catch (RuntimeException failure) {
            throw new Exception(Type.UNAVAILABLE, "bravery_catalog_unavailable",
                "Static data for patch " + patch + " is unavailable", failure, null);
        }
    }

    private static boolean validReviewId(String reviewId) {
        if (reviewId == null)
            return false;

        try {
            return UUID.fromString(reviewId).toString().equals(reviewId);
        } catch (IllegalArgumentException failure) {
            return false;
        }
    }

}
