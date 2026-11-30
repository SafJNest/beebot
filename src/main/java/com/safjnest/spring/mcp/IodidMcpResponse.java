package com.safjnest.spring.mcp;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.server.ResponseStatusException;

import com.safjnest.lol.model.Filter;
import com.safjnest.lol.model.summoner.Summoner;
import com.safjnest.spring.mcp.IodidMcpTool.Arguments;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.pojo.lol.staticdata.champion.StaticChampion;

final class IodidMcpResponse {

    static final ScopedValue<AtomicReference<Map<String, Object>>> PROGRESS = ScopedValue.newInstance();
    static final String SITE = "https://iodid.xyz";
    private static final Logger log = LoggerFactory.getLogger(IodidMcpResponse.class);

    static final class Missing extends RuntimeException {
        final String code;

        Missing(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    static final class Sections {
        private final Map<String, Object> values = new LinkedHashMap<>();
        private final Map<String, Object> issues = new LinkedHashMap<>();

        private final boolean reportProgress;

        Sections() {
            this(true);
        }

        Sections(boolean reportProgress) {
            this.reportProgress = reportProgress;
        }

        Map<String, Object> read(String name, Supplier<Map<String, Object>> source) {
            if (Thread.currentThread().isInterrupted())
                throw new Missing("timeout", "Tool deadline exceeded");
            try {
                Map<String, Object> data = source.get();
                Object status = data.get("status");
                if ("partial".equals(status) || "unavailable".equals(status))
                    issues.put(name, fields("code", data.get("code"), "message", data.get("message")));
                if (!"unavailable".equals(status))
                    values.put(name, data);
                return data;
            } catch (Missing missing) {
                issue(name, missing.code, missing.getMessage());
            } catch (RuntimeException failure) {
                failed(name, failure);
            } finally {
                if (reportProgress && PROGRESS.isBound() && !values.isEmpty()) {
                    Map<String, Object> pending = new LinkedHashMap<>(issues);
                    pending.put("deadline", fields("code", "timeout", "message", "Tool deadline exceeded before all sections completed"));
                    PROGRESS.get().set(fields("status", "partial", "sections", new LinkedHashMap<>(values), "issues", pending));
                }
            }
            return Map.of();
        }

        void issue(String name, String code, String message) {
            issues.put(name, fields("code", code, "message", message));
        }

        void failed(String name, RuntimeException failure) {
            log.warn("Iodid MCP section failed type={}", failure.getClass().getSimpleName());
            issue(name, "source_error", "Data source could not be read");
        }

        Map<String, Object> result(Object... context) {
            Map<String, Object> response = fields(context);
            response.put("status", issues.isEmpty() ? "ready" : values.isEmpty() ? "unavailable" : "partial");
            if (!values.isEmpty())
                response.put("sections", values);
            if (!issues.isEmpty())
                response.put("issues", issues);
            return response;
        }
    }

    private IodidMcpResponse() {}

    static CallToolResult toolResult(CallToolRequest request, Function<Arguments, Map<String, Object>> action) {
        return toolResult(() -> action.apply(new Arguments(request.arguments())));
    }

    static CallToolResult toolResult(Supplier<Map<String, Object>> action) {
        Map<String, Object> data;
        try {
            data = action.get();
        } catch (RuntimeException failure) {
            data = toolFailure(failure);
        }
        return new CallToolResult(List.of(), "unavailable".equals(data.get("status")), data, null);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> toolData(CallToolResult result) {
        if (result.structuredContent() instanceof Map<?, ?> data)
            return (Map<String, Object>) data;
        return problem("source_error", "Tool did not return structured data");
    }

    static Map<String, Object> toolFailure(Throwable failure) {
        if (failure instanceof Missing missing)
            return problem(missing.code, missing.getMessage());
        if (failure instanceof IodidMcpTool.InvalidArgument invalid)
            return problem("invalid_arguments", invalid.getMessage());
        if (failure instanceof ResponseStatusException invalid && invalid.getStatusCode().is4xxClientError())
            return problem("invalid_arguments", invalid.getReason());
        log.warn("Iodid MCP tool failed type={}", failure.getClass().getSimpleName());
        return problem("source_error", "Data source could not be read");
    }

    static Map<String, Object> problem(String code, String message) {
        return fields("status", "unavailable", "code", code, "message", message);
    }

    static Map<String, Object> fields(Object... pairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2)
            if (pairs[index + 1] != null)
                result.put((String) pairs[index], pairs[index + 1]);
        return result;
    }

    static Map<String, Object> scope(Filter filter) {
        return fields("patch", filter.patch(), "queue", filter.queue(), "rank", filter.rank(),
            "region", filter.region(), "role", filter.lane(), "championId", positive(filter.champion()),
            "timeStart", positive(filter.timeStart()), "timeEnd", positive(filter.timeEnd()));
    }

    static <T> T available(T value, String code, String message) {
        if (value == null)
            throw new Missing(code, message);
        return value;
    }

    static Long positive(long timestamp) {
        return timestamp > 0 ? timestamp : null;
    }

    static Double delta(Double base, Double value, double multiplier) {
        return base == null || value == null ? null : Math.round((value - base) * multiplier * 10_000d) / 10_000d;
    }

    static Double numeric(Map<String, Object> row, String key) {
        return row.get(key) instanceof Number number ? number.doubleValue() : null;
    }

    static Map<String, Object> differences(Map<String, Object> baseline, Map<String, Object> value, List<String> rates,
            List<String> counts) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String key : rates) {
            Double change = delta(numeric(baseline, key), numeric(value, key), 100);
            if (change != null)
                result.put(key + "Pp", change);
        }
        for (String key : counts) {
            Double change = delta(numeric(baseline, key), numeric(value, key), 1);
            if (change != null)
                result.put(key, change);
        }
        return result;
    }

    static String championUrl(StaticChampion champion) {
        return SITE + "/champions/" + slug(champion.getName());
    }

    static String playerUrl(Summoner summoner) {
        String identity = summoner.riotId();
        int separator = identity == null ? -1 : identity.lastIndexOf('#');
        if (summoner.region() == null || separator < 1 || separator == identity.length() - 1)
            return null;
        return SITE + "/" + regionPath(summoner.region()) + "/summoners/" + encode(identity.substring(0, separator))
            + "-" + encode(identity.substring(separator + 1));
    }

    static String matchUrl(String matchId) {
        int separator = matchId.indexOf('_');
        return SITE + "/" + matchId.substring(0, separator).toLowerCase(Locale.ROOT) + "/match/" + matchId.substring(separator + 1);
    }

    static String slug(String text) {
        return Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFKD).replaceAll("[^a-z0-9]", "");
    }

    private static String regionPath(LeagueShard region) {
        return region.name().toLowerCase(Locale.ROOT);
    }

    private static String encode(String part) {
        return URLEncoder.encode(Objects.requireNonNull(part), StandardCharsets.UTF_8).replace("+", "%20").replace("-", "%2D");
    }
}
