package com.safjnest.spring.mcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.HandlerMapping;

import com.safjnest.observability.metrics.HttpObservationFilter;
import com.safjnest.observability.metrics.RequestObservation;
import com.safjnest.observability.metrics.RequestObservation.McpOutcome;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequestEvent;

public class HttpCatalogCardinalityTest {

    private record Route(String method, String path) {}

    @Test
    public void replaysEveryProductionMappingAndToolWithBoundedSeries() throws Exception {
        Set<Route> routes = controllerRoutes();
        List<Map<String, Object>> tools = new IodidMcpTools().definitions();
        assertTrue("Unexpectedly small MVC catalog", routes.size() >= 70);
        assertTrue("Unexpectedly small MCP catalog", tools.size() >= 15);

        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try {
            HttpObservationFilter filter = new HttpObservationFilter(registry);
            for (Route route : routes) {
                for (int status : List.of(200, 500))
                    observe(filter, route.method(), route.path(), (request, response) ->
                        ((MockHttpServletResponse) response).setStatus(status));
            }
            for (Map<String, Object> tool : tools) {
                String name = (String) tool.get("name");
                for (McpOutcome outcome : List.of(McpOutcome.READY, McpOutcome.TOOL_ERROR)) {
                    observe(filter, "POST", "/mcp", (request, response) -> {
                        RequestObservation observation = RequestObservation.get(request);
                        observation.mcp("tools/call", "2025-11-25");
                        observation.mcpTool(name, 100_000_000L, null, outcome);
                    });
                }
            }

            Set<String> paths = routes.stream().map(Route::path).collect(Collectors.toSet());
            paths.add("/mcp");
            assertEquals(paths.size(), registry.find("beebot.http.request.duration").timers().size());
            assertEquals(tools.size(), registry.find("beebot.mcp.tool.duration").timers().size());
            assertTrue(registry.getMeters().stream().collect(Collectors.groupingBy(
                meter -> meter.getId().getName(), Collectors.counting())).values().stream().allMatch(count -> count <= 250));

            String scrape = registry.scrape();
            long count = scrape.lines().filter(line -> !line.isBlank() && !line.startsWith("#")).count();
            assertTrue("Series budget exceeded: " + count, count <= 5_000);
            assertFalse(scrape.contains("private-fixture-value"));
            assertEquals(paths.size(), scrape.lines().filter(line ->
                line.startsWith("beebot_http_request_duration_seconds_bucket{") && line.contains("le=\"+Inf\"")).count());

            String fixture = System.getProperty("beebot.ops.fixtureDir");
            if (fixture != null) {
                Path directory = Path.of(fixture);
                Files.writeString(directory.resolve("http-catalog.prom"), scrape);
                Files.writeString(directory.resolve("http-catalog-counts.txt"),
                    "mappings=%d routesWithMcp=%d tools=%d series=%d biggestFamily=%d%n".formatted(
                        routes.size(), paths.size(), tools.size(), count,
                        registry.getMeters().stream().collect(Collectors.groupingBy(
                            meter -> meter.getId().getName(), Collectors.counting())).values().stream()
                            .mapToLong(Long::longValue).max().orElse(0)));
            }
        } finally {
            registry.close();
        }
    }

    private static void observe(HttpObservationFilter filter, String method, String path, FilterChain chain)
            throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, "/private-fixture-value");
        request.setDispatcherType(DispatcherType.REQUEST);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (incoming, outgoing) -> {
            incoming.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, path);
            chain.doFilter(incoming, outgoing);
        });
        filter.requestDestroyed(new ServletRequestEvent(request.getServletContext(), request));
    }

    private static Set<Route> controllerRoutes() throws Exception {
        Path sourceRoot = Path.of("src/main/java");
        List<Path> sources;
        try (Stream<Path> files = Files.walk(sourceRoot.resolve("com/safjnest/spring/controller"))) {
            sources = files.filter(path -> path.toString().endsWith(".java")).toList();
        }

        Set<Route> routes = new HashSet<>();
        for (Path source : sources) {
            String name = sourceRoot.relativize(source).toString().replace('/', '.').replaceAll("\\.java$", "");
            Class<?> type = Class.forName(name, false, HttpCatalogCardinalityTest.class.getClassLoader());
            RequestMapping root = AnnotatedElementUtils.findMergedAnnotation(type, RequestMapping.class);
            if (root == null)
                continue;

            for (java.lang.reflect.Method method : type.getDeclaredMethods()) {
                RequestMapping endpoint = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                if (endpoint == null)
                    continue;

                for (String base : paths(root)) {
                    for (String path : paths(endpoint)) {
                        for (RequestMethod verb : endpoint.method())
                            routes.add(new Route(verb.name(), base + path));
                    }
                }
            }
        }
        return routes;
    }

    private static List<String> paths(RequestMapping mapping) {
        List<String> paths = new ArrayList<>();
        for (String path : mapping.path())
            paths.add(path.isEmpty() || path.startsWith("/") ? path : "/" + path);

        return paths.isEmpty() ? List.of("") : paths;
    }
}
