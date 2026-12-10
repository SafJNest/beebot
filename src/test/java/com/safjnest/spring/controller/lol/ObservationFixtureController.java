package com.safjnest.spring.controller.lol;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import com.safjnest.lol.model.ApiResult;
import com.safjnest.observability.metrics.RequestObservation;
import com.safjnest.observability.metrics.RequestObservation.SessionEvent;
import com.safjnest.spring.controller.lol.LolApiCache.Cached;
import com.safjnest.spring.controller.lol.LolApiCache.Resource;

@RestController
public final class ObservationFixtureController {

    @GetMapping("/api/lol/fixture/{id}")
    @Cached(Resource.TIER_LIST)
    public ResponseEntity<?> get(@PathVariable("id") String id) {
        ApiResult<String> result = "partial".equals(id) ? ApiResult.partial("fixture") : ApiResult.ready("fixture");
        return LolApiResponses.from(result, "pending", "Pending", "Not found");
    }

    @PostMapping("/fixture/session")
    public ResponseEntity<Void> session() {
        RequestObservation.recordSession(SessionEvent.CREATED);
        return ResponseEntity.noContent().build();
    }
}
