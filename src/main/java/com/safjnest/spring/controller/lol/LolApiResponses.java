package com.safjnest.spring.controller.lol;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import com.safjnest.lol.model.ApiResult;
import com.safjnest.observability.metrics.RequestObservation;
import com.safjnest.observability.metrics.RequestObservation.Outcome;
import com.safjnest.spring.exception.ApiErrors.LolApiError;

public final class LolApiResponses {

    private LolApiResponses() {}

    public static <T> ResponseEntity<?> from(
            ApiResult<T> result,
            String pendingCode,
            String pendingMessage,
            String notFoundMessage
    ) {
        RequestObservation.recordOutcome(switch (result.status()) {
            case READY -> Outcome.READY;
            case PARTIAL -> Outcome.PARTIAL;
            case PENDING -> Outcome.PENDING;
            case NOT_FOUND -> Outcome.NOT_FOUND;
        });
        return switch (result.status()) {
            case READY, PARTIAL -> {
                ResponseEntity.BodyBuilder response = ResponseEntity.ok();
                if (result.status() == ApiResult.Status.PARTIAL
                        || (result.metadata() != null && Boolean.TRUE.equals(result.metadata().refresh())))
                    response.header(LolApiCache.CDN_CACHE_CONTROL, "no-store");
                yield response.body(result.payload());
            }
            case PENDING -> {
                ResponseEntity.BodyBuilder response = ResponseEntity.status(HttpStatus.ACCEPTED);
                if (result.metadata() != null && result.metadata().jobIds() != null)
                    response.cacheControl(CacheControl.noStore());
                yield response.body(new LolApiError(HttpStatus.ACCEPTED.value(), pendingCode, pendingMessage, result.metadata()));
            }
            case NOT_FOUND -> throw new ResponseStatusException(HttpStatus.NOT_FOUND, notFoundMessage);
        };
    }
}
