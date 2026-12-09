package com.safjnest.lol.model;

import java.util.List;

import com.safjnest.lol.champion.RuneSignature;

public record TrollSubmission(
    String reviewId,
    Status status,
    long submittedAt,
    Long decidedAt,
    String decidedBy,
    String rejectionReason,
    String email,
    String fingerprint,
    TrollBuild build,
    Long publishedAt,
    String discordMessageId
) {

    public enum Status { PENDING, ACCEPTED, REJECTED }

    public record Request(
        int engineVersion,
        ChaosLevel chaos,
        int championId,
        List<String> roles,
        List<Integer> summonerSpells,
        List<Integer> starter,
        List<Integer> items,
        Integer supportItem,
        Integer jungleItem,
        RuneSignature runes,
        List<String> skillOrder,
        TrollBuild.Troll troll,
        Contact contact,
        TrollBuild.Summoner summoner
    ) {}

    public record Contact(String email) {}

    public record View(
        String reviewId,
        Status status,
        long submittedAt,
        Long decidedAt,
        String rejectionReason,
        String buildId,
        boolean published
    ) {}

    public static TrollSubmission pending(String reviewId, String email, String fingerprint, TrollBuild build, long now) {
        return new TrollSubmission(reviewId, Status.PENDING, now, null, null, null, email, fingerprint, build, null, null);
    }

    public boolean published() {
        return publishedAt != null;
    }

    public View view() {
        return new View(reviewId, status, submittedAt, decidedAt, status == Status.REJECTED ? rejectionReason : null,
            published() ? build.id() : null, published());
    }
}
