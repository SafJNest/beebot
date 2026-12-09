package com.safjnest.spring.controller.lol;

import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.safjnest.exception.Exception;
import com.safjnest.lol.model.BraveryBuild;
import com.safjnest.lol.model.ChaosLevel;
import com.safjnest.lol.model.TrollBuildPage;
import com.safjnest.lol.model.TrollSubmission;
import com.safjnest.lol.service.BraveryService;
import com.safjnest.lol.service.BraveryTrollService;
import com.safjnest.lol.utils.ChampionUtils;
import com.safjnest.spring.controller.lol.LolApiCache.Cached;
import com.safjnest.spring.controller.lol.LolApiCache.Resource;
import com.safjnest.utils.ParseUtils;

import jakarta.servlet.http.HttpServletRequest;
import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;

@RestController
@RequestMapping("/api/lol")
public class BraveryController {

    private static final String SUPPORT = "SUPPORT";
    private static final String SUBMISSIONS = "/bravery/troll-builds/submissions";
    private static final long MAX_SUBMISSION_BYTES = 16_384;
    private static final int DEFAULT_TROLL_PAGE_SIZE = 20;

    private final BraveryService braveryService;
    private final BraveryTrollService trollService;

    public BraveryController() {
        this.braveryService = new BraveryService();
        this.trollService = new BraveryTrollService();
    }

    @GetMapping("/bravery")
    @Cached(Resource.BRAVERY)
    public ResponseEntity<?> bravery(
            @RequestParam(value = "champion", required = false) String championValue,
            @RequestParam(value = "role", required = false) String roleValue,
            @RequestParam(value = "chaos", required = false) String chaosValue,
            @RequestParam(value = "seed", required = false) String seedValue,
            @RequestParam(value = "patch", required = false) String patchValue
    ) {
        int championId = LolApiParameters.optionalChampion(championValue);
        Integer champion = championId == 0 ? null : championId;
        LaneType role = role(roleValue);
        ChaosLevel chaos = chaos(chaosValue);
        Long seed = seed(seedValue);
        String patch = LolApiParameters.patch(patchValue);
        if (patch != null && !patch.matches("(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)"))
            throw LolApiParameters.invalid("patch", "use major.minor without leading zeroes");

        BraveryBuild build = braveryService.generate(new BraveryService.Options(champion, role, chaos, seed, patch));
        return ResponseEntity.ok(build);
    }

    @GetMapping("/bravery/{buildId}")
    public Object braveryBuild(@PathVariable("buildId") String buildId) {
        return braveryService.findById(buildId);
    }

    @GetMapping("/bravery/troll-builds")
    public TrollBuildPage trollBuilds(
            @RequestParam(value = "role", required = false) String roleValue,
            @RequestParam(value = "champion", required = false) String championValue,
            @RequestParam(value = "puuid", required = false) String puuidValue,
            @RequestParam(value = "region", required = false) String regionValue,
            @RequestParam(value = "page", defaultValue = "1") String pageValue,
            @RequestParam(value = "limit", defaultValue = "" + DEFAULT_TROLL_PAGE_SIZE) int limit,
            @RequestParam Map<String, String> queryParameters
    ) {
        LolApiParameters.validateQueryParameters(queryParameters, Set.of("role", "champion", "puuid", "region", "page", "limit"));
        Integer championId = championId(championValue);
        String puuid = puuidValue == null || puuidValue.isBlank() ? null : puuidValue.trim();
        LeagueShard region = LolApiParameters.region(regionValue);
        if ((puuid == null) != (region == null))
            throw LolApiParameters.invalid("puuid", "puuid and region must be used together");

        return trollService.builds(new TrollBuildPage.Query(role(roleValue), championId, puuid, region,
            LolApiParameters.page(pageValue), LolApiParameters.limit(limit)));
    }

    @PostMapping(value = SUBMISSIONS, consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<TrollSubmission.View> submitTrollBuild(HttpServletRequest request,
            @RequestBody(required = false) TrollSubmission.Request body) {
        if (request.getContentLengthLong() > MAX_SUBMISSION_BYTES)
            throw Exception.invalidRequest("Troll build submission is larger than " + MAX_SUBMISSION_BYTES + " bytes");

        TrollSubmission.View view = trollService.submit(body);
        return ResponseEntity.created(URI.create("/api/lol" + SUBMISSIONS + "/" + view.reviewId())).body(view);
    }

    @GetMapping(SUBMISSIONS + "/{reviewId}")
    public TrollSubmission.View trollSubmission(@PathVariable("reviewId") String reviewId) {
        return trollService.status(reviewId);
    }

    // ============================================================================

    private static LaneType role(String value) {
        if (value != null && value.trim().equalsIgnoreCase(SUPPORT))
            return LaneType.UTILITY;
        return LolApiParameters.role(value);
    }

    private static Integer championId(String value) {
        if (value == null || value.isBlank())
            return null;

        Integer championId = ParseUtils.parseIntExactOrNull(value.trim());
        if (championId == null || ChampionUtils.getChampion(championId) == null)
            throw LolApiParameters.invalid("champion", "must be a known champion ID");
        return championId;
    }

    private static ChaosLevel chaos(String value) {
        if (value == null || value.isBlank())
            return ChaosLevel.STANDARD;

        ChaosLevel chaos = ParseUtils.valueOf(value.trim().toUpperCase(Locale.ROOT), ChaosLevel.class);
        if (chaos == null)
            throw LolApiParameters.invalid("chaos", "must be one of: STANDARD, SPICY, EXTREME, UNHINGED, TROLL");
        return chaos;
    }

    private static Long seed(String value) {
        if (value == null || value.isBlank())
            return null;

        try {
            long seed = Long.parseLong(value.trim());
            if (seed >= 0 && seed <= BraveryService.MAX_SEED)
                return seed;
        } catch (NumberFormatException ignored) {
        }
        throw LolApiParameters.invalid("seed", "must be an integer between 0 and " + BraveryService.MAX_SEED);
    }
}
