package com.safjnest.spring.controller.lol;

import java.util.Locale;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.safjnest.lol.model.BraveryBuild;
import com.safjnest.lol.model.ChaosLevel;
import com.safjnest.lol.service.BraveryService;
import com.safjnest.spring.controller.lol.LolApiCache.Cached;
import com.safjnest.spring.controller.lol.LolApiCache.Resource;
import com.safjnest.utils.ParseUtils;

import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;

@RestController
@RequestMapping("/api/lol")
public class BraveryController {

    private static final String SUPPORT = "SUPPORT";

    private final BraveryService braveryService;

    public BraveryController() {
        this.braveryService = new BraveryService();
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

    // ============================================================================

    private static LaneType role(String value) {
        if (value != null && value.trim().equalsIgnoreCase(SUPPORT))
            return LaneType.UTILITY;
        return LolApiParameters.role(value);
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
