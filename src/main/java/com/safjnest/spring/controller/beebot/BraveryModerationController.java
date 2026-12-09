package com.safjnest.spring.controller.beebot;

import java.util.Locale;

import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.databind.JsonNode;
import com.safjnest.discord.auth.DiscordAuthService.AuthContext;
import com.safjnest.exception.Exception;
import com.safjnest.exception.Exception.Type;
import com.safjnest.lol.model.TrollBuild;
import com.safjnest.lol.model.TrollSubmission;
import com.safjnest.lol.model.TrollSubmission.Status;
import com.safjnest.lol.service.BraveryTrollService;
import com.safjnest.spring.config.AuthFilter;
import com.safjnest.utils.PermissionHandler;
import com.safjnest.utils.ParseUtils;

import jakarta.servlet.http.HttpServletResponse;

@RestController
@RequestMapping("/api/beebot/bravery/troll-builds")
public class BraveryModerationController {

    private final BraveryTrollService trollService;

    public BraveryModerationController() {
        this.trollService = new BraveryTrollService();
    }

    @ModelAttribute
    public void preventCaching(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
    }

    @PatchMapping("/submissions/{reviewId}")
    public TrollSubmission.View decide(@RequestAttribute(AuthFilter.AUTH_CONTEXT) AuthContext auth,
            @PathVariable("reviewId") String reviewId, @RequestBody(required = false) JsonNode body) {
        String userId = moderator(auth);
        if (body == null || !body.isObject() || !body.path("status").isTextual() || body.size() != (body.has("reason") ? 2 : 1))
            throw Exception.invalidRequest("status is required, with optional reason");

        Status status = ParseUtils.valueOf(body.path("status").asText().strip().toUpperCase(Locale.ROOT), Status.class);
        if (status == null)
            throw new Exception(Type.INVALID_REQUEST, "invalid_status", "status must be ACCEPTED or REJECTED");

        JsonNode reason = body.path("reason");
        if (!reason.isMissingNode() && !reason.isNull() && !reason.isTextual())
            throw Exception.invalidRequest("reason must be a string");

        return trollService.decide(reviewId, status, reason.isTextual() ? reason.asText() : null, userId);
    }

    @PatchMapping("/{buildId}")
    public TrollBuild update(@RequestAttribute(AuthFilter.AUTH_CONTEXT) AuthContext auth,
            @PathVariable("buildId") String buildId, @RequestBody(required = false) JsonNode body) {
        return trollService.update(buildId, body, moderator(auth));
    }

    /* -------------------------------------------------------------------------- */

    private static String moderator(AuthContext auth) {
        if (auth == null || auth.user() == null)
            throw new Exception(Type.UNAUTHENTICATED, "invalid_session", "User session required");
        if (!PermissionHandler.isUntouchable(auth.user().id()))
            throw new Exception(Type.FORBIDDEN, "forbidden", "Only Beebot owners can moderate troll builds");

        return auth.user().id();
    }
}
