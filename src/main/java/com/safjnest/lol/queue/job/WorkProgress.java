package com.safjnest.lol.queue.job;

import java.util.Objects;

public record WorkProgress(long current, Long total, long physical, long baseline,
        long startedAt, long updatedAt, boolean finished, WorkPhase phase) {

    public WorkProgress(long current, Long total) {
        this(current, total, 0, current, 0, 0, false, null);
    }

    public Double percent() {
        return total == null || total <= 0 ? null : Math.min(100.0, current * 100.0 / total);
    }

    public Double perSecond() {
        return updatedAt <= startedAt || current <= baseline ? null
            : (current - baseline) * 1000.0 / (updatedAt - startedAt);
    }

    public Long etaSeconds() {
        return etaSeconds(perSecond());
    }

    public Long etaSeconds(Double rate) {
        if (finished || total == null || rate == null || rate <= 0 || current >= total)
            return null;

        return (long) Math.ceil((total - current) / rate);
    }

    WorkProgress update(long next, Long newTotal, WorkPhase newPhase, long now) {
        long logical = Math.max(current, next);
        WorkPhase effectivePhase = newPhase == null ? phase : newPhase;
        if (logical == current && Objects.equals(total, newTotal) && effectivePhase == phase)
            return this;

        return new WorkProgress(logical, newTotal, physical, baseline, startedAt,
            logical > current ? now : updatedAt, finished, effectivePhase);
    }

    WorkProgress addPhysical(long amount) {
        long count = physical + Math.min(amount, Long.MAX_VALUE - physical);
        return count == physical ? this
            : new WorkProgress(current, total, count, baseline, startedAt, updatedAt, finished, phase);
    }

    WorkProgress complete() {
        return new WorkProgress(current, total, physical, baseline, startedAt, updatedAt, true, WorkPhase.COMPLETE);
    }
}
