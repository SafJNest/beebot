package com.safjnest.spring.controller.lol;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

import com.safjnest.config.Settings;
import com.safjnest.lol.model.BraveryBuild;
import com.safjnest.lol.model.ChampionTierList;
import com.safjnest.lol.model.ChampionFacets;
import com.safjnest.lol.model.match.Match;
import com.safjnest.lol.model.match.MatchPage;
import com.safjnest.lol.model.summoner.SummonerView;

import jakarta.servlet.http.HttpServletRequest;

@RestControllerAdvice(basePackageClasses = LolController.class)
public final class LolApiCache implements ResponseBodyAdvice<Object> {

    static final String CDN_CACHE_CONTROL = "Cloudflare-CDN-Cache-Control";
    private static final String CACHE_TAG = "Cache-Tag";
    private static final int WEEK_SECONDS = 7 * 24 * 60 * 60;
    private static final Pattern TAG_COMPONENT = Pattern.compile("[A-Za-z0-9._-]{1,128}");

    public enum Resource {
        MATCH(WEEK_SECONDS, "match"),
        MATCH_LIST(30 * 60, "match-list"),
        PROFILE(6 * 60 * 60, "profile"),
        PROFILE_STATS(WEEK_SECONDS, "profile-stats"),
        PROFILE_RECORDS(WEEK_SECONDS, "profile-records"),
        TIER_LIST(WEEK_SECONDS, "tier-list"),
        CHAMPION(WEEK_SECONDS, "champion"),
        CHAMPION_FACETS(WEEK_SECONDS, "champion-facets"),
        RECORDS(WEEK_SECONDS, "records"),
        LEADERBOARD(12 * 60 * 60, "leaderboard"),
        RANK_AGGREGATES(WEEK_SECONDS, "rank-aggregates"),
        BRAVERY(WEEK_SECONDS, "bravery");

        private final int seconds;
        private final String tag;

        Resource(int seconds, String tag) {
            this.seconds = seconds;
            this.tag = tag;
        }
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface Cached {
        Resource value();
    }

    private final boolean enabled;

    public LolApiCache(Settings.Api api) {
        this.enabled = api.lolCloudflareCache();
    }

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        return enabled && returnType.hasMethodAnnotation(Cached.class);
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType contentType,
            Class<? extends HttpMessageConverter<?>> converterType, ServerHttpRequest request, ServerHttpResponse response) {
        if (body == null || request.getMethod() != HttpMethod.GET
                || !(request instanceof ServletServerHttpRequest servletRequest)
                || !(response instanceof ServletServerHttpResponse servletResponse)
                || servletResponse.getServletResponse().getStatus() != HttpStatus.OK.value()
                || response.getHeaders().containsHeader(CDN_CACHE_CONTROL))
            return body;

        Resource resource = returnType.getMethodAnnotation(Cached.class).value();
        HttpServletRequest http = servletRequest.getServletRequest();
        if (resource == Resource.LEADERBOARD && http.getParameter("summoner") != null)
            return body;
        if (resource == Resource.BRAVERY && http.getParameter("seed") == null)
            return body;
        if (resource == Resource.MATCH_LIST && (!(body instanceof MatchPage page)
                || page.limit() != LolController.DEFAULT_MATCH_PAGE_SIZE || page.offset() != 0))
            return body;

        String tags = tags(resource, body, http);
        if (tags != null) {
            response.getHeaders().add(HttpHeaders.VARY, HttpHeaders.AUTHORIZATION);
            response.getHeaders().set(CDN_CACHE_CONTROL, "s-maxage=" + resource.seconds);
            response.getHeaders().set(CACHE_TAG, tags);
        }
        return body;
    }

    private static String tags(Resource resource, Object body, HttpServletRequest request) {
        return switch (resource) {
            case MATCH -> body instanceof Match match && validComponent(match.gameId) ? resource.tag + "-" + match.gameId : null;
            case PROFILE -> body instanceof SummonerView view && view.summoner() != null && view.summoner().region() != null
                ? playerTag(resource, view.summoner().region().name(), view.summoner().puuid()) : null;
            case MATCH_LIST, PROFILE_STATS, PROFILE_RECORDS -> {
                Object value = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
                yield value instanceof Map<?, ?> variables && variables.get("shard") instanceof String shard
                    && variables.get("puuid") instanceof String puuid ? playerTag(resource, shard.trim(), puuid.trim()) : null;
            }
            case TIER_LIST -> {
                if (body instanceof ChampionTierList.Bulk bulk)
                    yield patchTags(resource, bulk.patches().stream().map(ChampionTierList.Patch::patch));
                String patch = body instanceof ChampionTierList tierList && tierList.metadata() != null
                    && tierList.metadata().filter() != null ? tierList.metadata().filter().patch() : null;
                yield validComponent(patch) ? resource.tag + "," + resource.tag + "-" + patch : resource.tag;
            }
            case CHAMPION_FACETS -> body instanceof ChampionFacets facets
                ? patchTags(resource, facets.patches().stream().map(ChampionFacets.Patch::patch)) : null;
            case BRAVERY -> body instanceof BraveryBuild build && validComponent(build.patch())
                ? resource.tag + "," + resource.tag + "-" + build.patch() : resource.tag;
            default -> resource.tag;
        };
    }

    private static String patchTags(Resource resource, Stream<String> patches) {
        return Stream.concat(Stream.of(resource.tag), patches.filter(LolApiCache::validComponent)
            .map(patch -> resource.tag + "-" + patch)).distinct().collect(Collectors.joining(","));
    }

    private static String playerTag(Resource resource, String shard, String puuid) {
        return validComponent(shard) && validComponent(puuid)
            ? resource.tag + "-" + shard.toUpperCase(Locale.ROOT) + "-" + puuid : null;
    }

    private static boolean validComponent(String value) {
        return value != null && TAG_COMPONENT.matcher(value).matches();
    }
}
