package com.safjnest.graphql.http;

import java.net.http.HttpHeaders;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import no.stelar7.api.r4j.basic.constants.types.ApiKeyType;
import no.stelar7.api.r4j.basic.ratelimiting.BurstRateLimiter;
import no.stelar7.api.r4j.basic.ratelimiting.RateLimit;
import no.stelar7.api.r4j.basic.ratelimiting.RateLimiter;

final class GraphRateLimit {

    private static final String LIMIT = "X-App-Rate-Limit";
    private static final String COUNT = "X-App-Rate-Limit-Count";
    private static final Pattern VALUE = Pattern.compile("([1-9]\\d{0,8}|0):([1-9]\\d{0,5})");

    private enum Scope { GRAPH }

    private record Window(int calls, int seconds) {}

    private volatile RateLimiter limiter = new BurstRateLimiter(List.of());

    void acquire() {
        Instant validUntil;
        do {
            validUntil = limiter.acquire(ApiKeyType.NONE, Scope.GRAPH);
        } while (Instant.now().isAfter(validUntil));
    }

    synchronized void update(HttpHeaders headers) {
        Window limit = read(headers, LIMIT);
        if (limit == null || limit.calls() == 0)
            return;

        RateLimiter current = new BurstRateLimiter(List.of(new RateLimit(limit.calls(), limit.seconds(), TimeUnit.SECONDS)));
        if (!current.equals(limiter)) {
            current.mergeFrom(limiter);
            limiter = current;
        }

        Window used = read(headers, COUNT);
        if (used != null)
            limiter.updatePermitsTakenPerX(Map.of(used.seconds(), used.calls()), ApiKeyType.NONE, Scope.GRAPH);
    }

    synchronized void stop(long seconds) {
        limiter.updateSleep(Instant.now(), Long.toString(seconds), Scope.GRAPH);
    }

    private static Window read(HttpHeaders headers, String name) {
        Matcher matcher = VALUE.matcher(headers.firstValue(name).orElse(""));
        if (!matcher.matches())
            return null;

        return new Window(Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)));
    }
}
