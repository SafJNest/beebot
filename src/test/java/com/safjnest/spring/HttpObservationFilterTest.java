package com.safjnest.spring;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import com.safjnest.config.Settings;
import com.safjnest.observability.metrics.RequestObservation;
import com.safjnest.spring.config.AuthFilter;
import com.safjnest.spring.config.LolBearerAuthFilter;
import com.safjnest.spring.controller.lol.LolApiCache;
import com.safjnest.spring.controller.lol.ObservationFixtureController;

import io.micrometer.core.instrument.Counter;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

public class HttpObservationFilterTest {

    @Configuration
    @EnableWebMvc
    public static class Mvc {
        @Bean
        ObservationFixtureController fixture() {
            return new ObservationFixtureController();
        }

        @Bean
        LolApiCache cache() {
            return new LolApiCache(new Settings.Api(0, null, null, "local-test", null, true));
        }
    }

    @Test
    public void preservesAuthCorsAndCacheAndNormalizesSpringRoutes() throws Exception {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try (ObservationTestServer server = new ObservationTestServer(registry);
                HttpClient client = HttpClient.newHttpClient()) {
            SpringServer.registerFilter(server.context(), "beebotAuth", "/*", new AuthFilter((key, bearer, policy) -> {
                throw new com.safjnest.exception.Exception(com.safjnest.exception.Exception.Type.UNAUTHENTICATED,
                    "invalid_session", "Test session invalid");
            }));
            SpringServer.registerFilter(server.context(), "cors", "/api/lol/*", SpringServer.lolCors());
            SpringServer.registerFilter(server.context(), "auth", "/api/lol/*", new LolBearerAuthFilter("local-test"));
            AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext();
            context.register(Mvc.class);
            server.addServlet("mvc", "/", new DispatcherServlet(context));
            server.start();

            HttpResponse<String> denied = send(client, request(server, "/api/lol/fixture/private-value").GET());
            assertEquals(401, denied.statusCode());
            assertEquals("Bearer", denied.headers().firstValue("WWW-Authenticate").orElseThrow());
            assertEquals("no-store", denied.headers().firstValue("Cache-Control").orElseThrow());
            HttpResponse<String> preflight = send(client, request(server, "/api/lol/fixture/preflight-value")
                .header("Origin", "https://iodid.xyz").header("Access-Control-Request-Method", "GET")
                .header("Access-Control-Request-Headers", "authorization").method("OPTIONS", HttpRequest.BodyPublishers.noBody()));
            assertEquals(200, preflight.statusCode());
            assertEquals("*", preflight.headers().firstValue("Access-Control-Allow-Origin").orElseThrow());

            HttpResponse<String> ready = send(client, request(server, "/api/lol/fixture/ready-value")
                .header("Authorization", "Bearer local-test").GET());
            assertEquals(200, ready.statusCode());
            assertEquals("fixture", ready.body());
            assertEquals("s-maxage=604800", ready.headers().firstValue("Cloudflare-CDN-Cache-Control").orElseThrow());
            assertTrue(ready.headers().allValues("Vary").contains("Authorization"));

            HttpResponse<String> partial = send(client, request(server, "/api/lol/fixture/partial")
                .header("Authorization", "Bearer local-test").GET());
            assertEquals(200, partial.statusCode());
            assertEquals("no-store", partial.headers().firstValue("Cloudflare-CDN-Cache-Control").orElseThrow());

            assertEquals(204, send(client, request(server, "/fixture/session").POST(HttpRequest.BodyPublishers.noBody())).statusCode());
            assertEquals(401, send(client, request(server, "/api/beebot/test").GET()).statusCode());
            assertEquals(404, send(client, request(server, "/unknown-private-value").GET()).statusCode());
            ObservationTestServer.await(() -> count(registry, "beebot.http.requests", "status", "404") == 1);

            assertEquals(2, registry.get("beebot.http.requests")
                .tags("route", "/api/lol/fixture/{id}", "method", "GET", "status", "200").counter().count(), 0.0);
            assertEquals(1, count(registry, "beebot.http.outcomes", "outcome", "partial"), 0.0);
            assertEquals(1, count(registry, "beebot.http.auth.sessions", "event", "created"), 0.0);
            assertEquals(1, registry.get("beebot.http.auth.checks")
                .tags("scheme", "lol", "outcome", "denied").counter().count(), 0.0);
            assertEquals(1, registry.get("beebot.http.auth.checks")
                .tags("scheme", "beebot", "outcome", "invalid_session").counter().count(), 0.0);
            assertEquals(2, registry.get("beebot.http.auth.checks")
                .tags("scheme", "lol", "outcome", "allowed").counter().count(), 0.0);
            assertEquals(0, registry.get("beebot.http.requests.in.flight").gauge().value(), 0.0);
            assertTrue(registry.get("beebot.http.connections").gauge().value() > 0);
            String output = registry.scrape();
            assertTrue(output.lines().anyMatch(line -> line.startsWith("beebot_http_request_duration_seconds_bucket{")
                && line.contains("le=\"0.005\"") && line.contains("route=\"/api/lol/fixture/{id}\"")));
            assertFalse(output.contains("private-value"));
            assertFalse(output.contains("local-test"));
        }
    }

    @Test
    public void countsOnceAcrossTwoAsyncCyclesAndKeepsRequestContext() throws Exception {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try (ObservationTestServer server = new ObservationTestServer(registry);
                HttpClient client = HttpClient.newHttpClient()) {
            CountDownLatch release = new CountDownLatch(1);
            AtomicReference<UUID> first = new AtomicReference<>();
            server.addServlet("async", "/async", new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest request, HttpServletResponse response) {
                    RequestObservation observation = RequestObservation.get(request);
                    if (request.getDispatcherType() == DispatcherType.REQUEST) {
                        first.set(observation.requestId());
                        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/async");
                        AsyncContext async = request.startAsync();
                        async.start(() -> {
                            try {
                                if (release.await(3, TimeUnit.SECONDS))
                                    async.dispatch();
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                        });
                    } else {
                        response.setStatus(first.get().equals(observation.requestId()) ? 204 : 500);
                        request.startAsync().complete();
                    }
                }
            });
            server.start();
            CompletableFuture<HttpResponse<String>> response = client.sendAsync(request(server, "/async").GET().build(), HttpResponse.BodyHandlers.ofString());
            ObservationTestServer.await(() -> first.get() != null);
            assertEquals(1, registry.get("beebot.http.requests.in.flight").gauge().value(), 0.0);
            assertEquals(0, count(registry, "beebot.http.requests", "route", "/async"), 0.0);
            release.countDown();

            assertEquals(204, response.get(4, TimeUnit.SECONDS).statusCode());
            ObservationTestServer.await(() -> registry.get("beebot.http.requests.in.flight").gauge().value() == 0);
            assertEquals(1, registry.get("beebot.http.requests")
                .tags("route", "/async", "method", "GET", "status", "204").counter().count(), 0.0);
        }
    }

    @Test
    public void recordsFinalErrorStatusForTimeoutAndUnhandledException() throws Exception {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try (ObservationTestServer server = new ObservationTestServer(registry);
                HttpClient client = HttpClient.newHttpClient()) {
            server.addServlet("timeout", "/timeout", new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest request, HttpServletResponse response) {
                    request.startAsync().setTimeout(50);
                }
            });
            server.addServlet("failure", "/failure", new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest request, HttpServletResponse response) {
                    throw new IllegalStateException("fixture");
                }
            });
            server.start();
            assertEquals(500, send(client, request(server, "/timeout").GET()).statusCode());
            assertEquals(500, send(client, request(server, "/failure").GET()).statusCode());
            ObservationTestServer.await(() -> count(registry, "beebot.http.terminations", "reason", "error") == 1);
            assertEquals(1, count(registry, "beebot.http.terminations", "reason", "timeout"), 0.0);
            assertEquals(2, count(registry, "beebot.http.requests", "status", "500"), 0.0);
        }
    }

    @Test
    public void recordsTimeoutWhenFirstAsyncCycleDispatchesImmediately() throws Exception {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try (ObservationTestServer server = new ObservationTestServer(registry);
                HttpClient client = HttpClient.newHttpClient()) {
            server.addServlet("immediate", "/immediate", new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest request, HttpServletResponse response) {
                    AsyncContext async = request.startAsync();
                    if (request.getDispatcherType() == DispatcherType.REQUEST)
                        async.dispatch();
                    else
                        async.setTimeout(50);
                }
            });
            server.start();
            assertEquals(500, send(client, request(server, "/immediate").GET()).statusCode());
            ObservationTestServer.await(() -> registry.get("beebot.http.requests.in.flight").gauge().value() == 0);
            assertEquals(1, count(registry, "beebot.http.terminations", "reason", "timeout"), 0.0);
            assertEquals(1, count(registry, "beebot.http.requests", "status", "500"), 0.0);
        }
    }

    private static double count(PrometheusMeterRegistry registry, String metric, String key, String value) {
        return registry.find(metric).tag(key, value).counters().stream().mapToDouble(Counter::count).sum();
    }

    private static HttpRequest.Builder request(ObservationTestServer server, String path) {
        return HttpRequest.newBuilder(server.uri(path)).timeout(Duration.ofSeconds(6));
    }

    private static HttpResponse<String> send(HttpClient client, HttpRequest.Builder request)
            throws IOException, InterruptedException {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
