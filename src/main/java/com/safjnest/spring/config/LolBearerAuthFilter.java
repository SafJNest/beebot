package com.safjnest.spring.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Enumeration;

import org.springframework.http.HttpHeaders;

import com.safjnest.exception.Exception;
import com.safjnest.exception.Exception.Type;
import com.safjnest.observability.metrics.RequestObservation;
import com.safjnest.observability.metrics.RequestObservation.AuthOutcome;
import com.safjnest.observability.metrics.RequestObservation.AuthScheme;
import com.safjnest.spring.exception.ApiErrors;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

public final class LolBearerAuthFilter implements Filter {

    private static final String PLACEHOLDER = "replace-with-lol-bearer-token";
    private static final String BEARER_PREFIX = "Bearer ";

    private final byte[] expectedToken;

    public LolBearerAuthFilter(String token) {
        expectedToken = token == null || token.isBlank() || PLACEHOLDER.equals(token)
            ? null : token.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain) throws IOException, ServletException {
        HttpServletRequest http = (HttpServletRequest) request;
        HttpServletResponse result = (HttpServletResponse) response;
        result.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");

        if (!isAuthorized(http)) {
            RequestObservation.recordAuth(http, AuthScheme.LOL, AuthOutcome.DENIED);
            result.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            ApiErrors.write(http, result, new Exception(Type.UNAUTHENTICATED, "unauthorized", "A valid bearer token is required"));

            return;
        }

        RequestObservation.recordAuth(http, AuthScheme.LOL, AuthOutcome.ALLOWED);
        chain.doFilter(request, response);
    }

    private boolean isAuthorized(HttpServletRequest request) {
        Enumeration<String> headers = request.getHeaders(HttpHeaders.AUTHORIZATION);
        if (expectedToken == null || !headers.hasMoreElements())
            return false;

        String authorization = headers.nextElement();
        if (headers.hasMoreElements() || !authorization.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length()))
            return false;

        String token = authorization.substring(BEARER_PREFIX.length()).stripLeading();

        return MessageDigest.isEqual(expectedToken, token.getBytes(StandardCharsets.UTF_8));
    }
}
