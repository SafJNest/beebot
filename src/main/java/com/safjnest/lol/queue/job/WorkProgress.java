package com.safjnest.lol.queue.job;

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
        Double rate = perSecond();
        if (finished || total == null || rate == null || current >= total)
            return null;

        return (long) Math.ceil((total - current) / rate);
    }
}
