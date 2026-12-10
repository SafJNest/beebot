package com.safjnest.spring.controller.lol;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.safjnest.lol.model.ApiResult;
import com.safjnest.lol.model.ChampionFacets;
import com.safjnest.lol.model.ChampionTierList;
import com.safjnest.lol.service.ChampionService;
import com.safjnest.lol.utils.GameQueueTypeUtils;
import com.safjnest.lol.utils.LeagueShardUtils;
import com.safjnest.lol.utils.PatchUtils;
import com.safjnest.spring.controller.lol.LolApiCache.Cached;
import com.safjnest.spring.controller.lol.LolApiCache.Resource;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;
import no.stelar7.api.r4j.basic.constants.types.lol.TierType;

@RestController
@RequestMapping("/api/lol")
public class ChampionController {

    private static final int MAX_PATCHES = 4;

    private final ChampionService championService;

    public ChampionController() {
        this.championService = new ChampionService();
    }

    @GetMapping("/champion/indexables")
    public ResponseEntity<?> indexables() {
        return ResponseEntity.ok(championService.getIndexables());
    }

    @GetMapping("/champions/tier-list")
    @Cached(Resource.TIER_LIST)
    public ResponseEntity<?> tierList(
            @RequestParam(value = "patch", required = false) String patchValue,
            @RequestParam(value = "patches", required = false) String patchesValue,
            @RequestParam(value = "rank", required = false) String rankValue,
            @RequestParam(value = "region", required = false) String regionValue,
            @RequestParam(value = "queue", required = false) String queueValue,
            @RequestParam(value = "lane", required = false) String laneValue,
            @RequestParam(value = "champion", required = false) String championValue,
            @RequestParam(value = "includeFacets", defaultValue = "false") boolean includeFacets
    ) {
        String patch = LolApiParameters.patch(patchValue);
        TierType rank = LolApiParameters.rank(rankValue);
        LeagueShard region = LolApiParameters.region(regionValue);
        GameQueueType queue = LolApiParameters.queue(queueValue);
        if (patchesValue != null) {
            if (patch != null)
                throw LolApiParameters.invalid("patches", "cannot be combined with patch");

            ChampionFacets.Query query = new ChampionFacets.Query(patches(patchesValue), null, queue,
                LolApiParameters.role(laneValue), optionalChampion(championValue), rank, region);
            return tierResponse(championService.tierLists(query));
        }

        ApiResult<ChampionTierList> result = championService.getTierList(patch, rank, region, queue);
        if (includeFacets && result.payload() != null) {
            String selectedPatch = patch == null ? PatchUtils.getPatch() : patch;
            if (result.metadata() != null && result.metadata().filter() != null)
                selectedPatch = result.metadata().filter().patch();
            ChampionFacets.Query query = new ChampionFacets.Query(List.of(selectedPatch), selectedPatch, queue,
                LolApiParameters.role(laneValue), optionalChampion(championValue), rank, region);
            ChampionFacets.Facets facets = championService.championFacets(query).payload().facets();
            result = new ApiResult<>(result.status(), result.payload().withFacets(facets), result.metadata());
        }
        return tierResponse(result);
    }

    @GetMapping("/champions/facets")
    @Cached(Resource.CHAMPION_FACETS)
    public ResponseEntity<?> facets(
            @RequestParam(value = "patches", required = false) String patchesValue,
            @RequestParam(value = "patch", required = false) String patchValue,
            @RequestParam(value = "rank", required = false) String rankValue,
            @RequestParam(value = "region", required = false) String regionValue,
            @RequestParam(value = "queue", required = false) String queueValue,
            @RequestParam(value = "lane", required = false) String laneValue,
            @RequestParam(value = "champion", required = false) String championValue
    ) {
        String selectedPatch = LolApiParameters.patch(patchValue);
        List<String> patchList = patchesValue == null ? List.of(selectedPatch == null ? PatchUtils.getPatch() : selectedPatch)
            : patches(patchesValue);
        if (selectedPatch != null && !patchList.contains(selectedPatch))
            throw LolApiParameters.invalid("patch", "must be included in patches");

        ChampionFacets.Query query = new ChampionFacets.Query(patchList, selectedPatch,
            LolApiParameters.optionalQueue(queueValue), LolApiParameters.role(laneValue), optionalChampion(championValue),
            LolApiParameters.rank(rankValue), LolApiParameters.region(regionValue));
        return LolApiResponses.from(championService.championFacets(query), "champion_facets_pending",
            "Champion facets are being prepared", "Champion facets not found");
    }

    @GetMapping("/champion/{champion}")
    @Cached(Resource.CHAMPION)
    public ResponseEntity<?> champion(
            @PathVariable("champion") String championValue,
            @RequestParam(value = "patch", required = false) String patchValue,
            @RequestParam(value = "rank", required = false) String rankValue,
            @RequestParam(value = "region", required = false) String regionValue,
            @RequestParam(value = "queue", required = false) String queueValue,
            @RequestParam(value = "role", required = false) String roleValue,
            @RequestParam(value = "lane", required = false) String laneValue
    ) {
        GameQueueType queue = queueValue == null || queueValue.isBlank() ? null : LolApiParameters.queue(queueValue);
        TierType rank = LolApiParameters.rank(rankValue);
        LeagueShard region = LolApiParameters.region(regionValue);
        LaneType role = LolApiParameters.role(roleValue);
        LaneType lane = LolApiParameters.role(laneValue);
        if (role != null && lane != null && role != lane)
            throw LolApiParameters.invalid("role", "conflicts with lane");
        if (role == null) role = lane;
        LolApiParameters.validateRole(queue, role);
        if (queue != null && !GameQueueTypeUtils.championBuildQueues().contains(queue))
            throw LolApiParameters.invalid("queue", "is not supported for champion builds");
        if (rank == TierType.UNRANKED)
            throw LolApiParameters.invalid("rank", "omit rank for all ranks");
        if (region != null && !LeagueShardUtils.getActives().contains(region))
            throw LolApiParameters.invalid("region", "is not supported for champion statistics");

        String patch = LolApiParameters.patch(patchValue);
        if (patch != null && !patch.matches("(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)"))
            throw LolApiParameters.invalid("patch", "use major.minor without leading zeroes");
        ApiResult<?> result = championService.get(championValue, patch, rank, region, queue, role);
        return LolApiResponses.from(
            result,
            "champion_data_pending",
            "Champion data is being prepared",
            "Champion not found"
        );
    }
    private static ResponseEntity<?> tierResponse(ApiResult<?> result) {
        return LolApiResponses.from(result, "champion_tier_list_pending",
            "Champion tier list is being prepared", "Champion tier list not found");
    }

    private static List<String> patches(String value) {
        String[] parts = value.split(",", MAX_PATCHES + 1);
        if (parts.length > MAX_PATCHES)
            throw LolApiParameters.invalid("patches", "must contain at most " + MAX_PATCHES + " patches");

        Set<String> result = new LinkedHashSet<>();
        for (String part : parts) {
            String patch = LolApiParameters.patch(part);
            if (patch == null)
                throw LolApiParameters.invalid("patches", "must be a comma-separated list of patches");
            result.add(patch);
        }
        return List.copyOf(result);
    }

    private static Integer optionalChampion(String value) {
        int champion = LolApiParameters.optionalChampion(value);
        return champion == 0 ? null : champion;
    }

}
