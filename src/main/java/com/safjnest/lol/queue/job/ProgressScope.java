package com.safjnest.lol.queue.job;

public record ProgressScope(String queue, String region, String tier, Long group, Long batch) {
    public static final ProgressScope GLOBAL = new ProgressScope(null, null, null, null, null);

    public ProgressScope {
        validate(queue);
        validate(region);
        validate(tier);
        if ((group != null && group < 0) || (batch != null && batch < 0))
            throw new IllegalArgumentException("Invalid progress ordinal");
    }

    public boolean detail() {
        return group != null || batch != null;
    }

    private static void validate(String value) {
        if (value != null && !value.matches("[A-Z0-9_]{1,48}"))
            throw new IllegalArgumentException("Invalid progress dimension");
    }
}
