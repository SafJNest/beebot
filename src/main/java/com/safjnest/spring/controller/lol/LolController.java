package com.safjnest.spring.controller.lol;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.safjnest.lol.model.ApiResult;
import com.safjnest.lol.model.ActivityFilter;
import com.safjnest.lol.model.Filter;
import com.safjnest.lol.model.ResponseMetadata;
import com.safjnest.lol.model.match.LiveGame;
import com.safjnest.lol.model.match.Match;
import com.safjnest.lol.model.match.MatchFacetQuery;
import com.safjnest.lol.model.match.MatchFacets;
import com.safjnest.lol.model.match.MatchHistoryStatus;
import com.safjnest.lol.model.match.MatchPage;
import com.safjnest.lol.model.match.MatchOrder;
import com.safjnest.lol.model.match.RankHistory;
import com.safjnest.lol.model.match.RankHistoryQuery;
import com.safjnest.lol.model.summoner.ProfileRefreshResult;
import com.safjnest.lol.model.summoner.SummonerView;
import com.safjnest.lol.model.statistics.ProfileActivity;
import com.safjnest.lol.model.statistics.ProfileMatchups;
import com.safjnest.lol.service.FacetsService;
import com.safjnest.lol.service.MatchService;
import com.safjnest.lol.service.ProfileRecordService;
import com.safjnest.lol.service.ProfileService;
import com.safjnest.lol.service.SummonerService;
import com.safjnest.spring.controller.lol.LolApiCache.Cached;
import com.safjnest.spring.controller.lol.LolApiCache.Resource;
import com.safjnest.spring.exception.ApiErrors.LolApiError;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;

@RestController
@RequestMapping("/api/lol/{shard}")
public class LolController {

    static final int DEFAULT_MATCH_PAGE_SIZE = MatchService.RECENT_MATCH_COUNT;
    private static final String REFRESH_RETRY_AFTER = "2";

    private final ProfileService profileService;
    private final ProfileRecordService profileRecordService;

    public LolController() {
        this.profileService = new ProfileService();
        this.profileRecordService = new ProfileRecordService();
    }

    @GetMapping("/profile/{puuid}")
    @Cached(Resource.PROFILE)
    public ResponseEntity<?> profile(
            @PathVariable("shard") String shardValue,
            @PathVariable("puuid") String puuid,
            @RequestParam(name = "queue", required = false) String queueValue,
            @RequestParam(name = "patch", required = false) String patchValue,
            @RequestParam(name = "season", required = false) String seasonValue
    ) {
        ApiResult<SummonerView> result = profileService.get(
            LolApiParameters.requiredShard(shardValue),
            LolApiParameters.requiredText(puuid, "puuid"),
            LolApiParameters.profileFilter(queueValue, patchValue, seasonValue)
        );
        return profileResponse(result);
    }

    @PostMapping("/profile/{puuid}/refresh")
    public ResponseEntity<?> refreshProfile(
            @PathVariable("shard") String shardValue,
            @PathVariable("puuid") String puuid
    ) {
        LeagueShard shard = LolApiParameters.requiredShard(shardValue);
        String profilePuuid = LolApiParameters.requiredText(puuid, "puuid");
        if (SummonerService.find(profilePuuid, shard) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Profile not found");
        }

        CompletableFuture<ProfileRefreshResult> refresh = SummonerService.refreshProfileResultAsync(profilePuuid, shard);
        if (!refresh.isDone()) {
            return ResponseEntity.accepted().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.RETRY_AFTER, REFRESH_RETRY_AFTER)
                .body(new LolApiError(HttpStatus.ACCEPTED.value(), "profile_refresh_pending",
                    "Profile refresh is in progress", ResponseMetadata.pending(null, null)));
        }

        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(refresh.join());
        } catch (CompletionException failure) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Profile refresh did not complete", failure);
        }
    }

    @PostMapping("/profile/{puuid}/history")
    public ResponseEntity<MatchHistoryStatus> refreshHistory(
            @PathVariable("shard") String shardValue,
            @PathVariable("puuid") String puuid
    ) {
        LeagueShard shard = LolApiParameters.requiredShard(shardValue);
        String profilePuuid = LolApiParameters.requiredText(puuid, "puuid");
        if (SummonerService.find(profilePuuid, shard) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Profile not found");
        }
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore())
            .header(HttpHeaders.RETRY_AFTER, REFRESH_RETRY_AFTER)
            .body(MatchService.queueMatchHistory(profilePuuid, shard));
    }

    @GetMapping("/profile/{puuid}/history")
    public ResponseEntity<MatchHistoryStatus> historyStatus(
            @PathVariable("shard") String shardValue,
            @PathVariable("puuid") String puuid
    ) {
        LeagueShard shard = LolApiParameters.requiredShard(shardValue);
        String profilePuuid = LolApiParameters.requiredText(puuid, "puuid");
        MatchHistoryStatus status = MatchService.historyStatus(profilePuuid, shard);
        if (status == null)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Match history import not found");
        if (status.state() == MatchHistoryStatus.State.DISCOVERING)
            return ResponseEntity.accepted().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.RETRY_AFTER, REFRESH_RETRY_AFTER).body(status);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(status);
    }

    @GetMapping("/profile/{puuid}/matches")
    @Cached(Resource.MATCH_LIST)
    public CompletableFuture<MatchPage> matches(
            @PathVariable("shard") String shardValue,
            @PathVariable("puuid") String puuid,
            @RequestParam(name = "queue", required = false) String queueValue,
            @RequestParam(name = "limit", defaultValue = "" + DEFAULT_MATCH_PAGE_SIZE) int limit,
            @RequestParam(name = "offset", defaultValue = "0") int offset,
            @RequestParam(name = "timeStart", defaultValue = "0") long timeStart,
            @RequestParam(name = "timeEnd", defaultValue = "0") long timeEnd,
            @RequestParam(name = "season", required = false) String seasonValue,
            @RequestParam(name = "sort", required = false) String sortValue,
            @RequestParam(name = "champion", required = false) String championValue,
            @RequestParam(name = "lane", required = false) String laneValue,
            @RequestParam(name = "patch", required = false) String patchValue,
            @RequestParam Map<String, String> queryParameters
    ) {
        LolApiParameters.validateQueryParameters(queryParameters,
            Set.of("queue", "limit", "offset", "timeStart", "timeEnd", "season", "sort", "champion", "lane", "patch"));
        LeagueShard shard = LolApiParameters.requiredShard(shardValue);
        String profilePuuid = LolApiParameters.requiredText(puuid, "puuid");
        int pageLimit = LolApiParameters.matchLimit(limit);
        int pageOffset = LolApiParameters.matchOffset(offset);
        MatchOrder order = LolApiParameters.matchOrder(sortValue);
        GameQueueType queue = LolApiParameters.optionalQueue(queueValue);
        boolean timeBoundsProvided = queryParameters.containsKey("timeStart") || queryParameters.containsKey("timeEnd");
        Filter filter = LolApiParameters.matchesFilter(
            timeStart,
            timeEnd,
            seasonValue,
            timeBoundsProvided,
            queue,
            LolApiParameters.optionalChampion(championValue)
        ).setLane(LolApiParameters.matchLane(laneValue, queue))
            .setPatch(LolApiParameters.patch(patchValue))
            .setRegion(shard);
        MatchFacetQuery facetQuery = LolApiParameters.matchFacetQuery(
            shard,
            queueValue == null ? List.of() : List.of(queueValue),
            championValue == null ? List.of() : List.of(championValue),
            laneValue == null ? List.of() : List.of(laneValue),
            patchValue == null ? List.of() : List.of(patchValue),
            seasonValue,
            timeStart,
            timeEnd,
            timeBoundsProvided
        );
        return MatchService.getPage(profilePuuid, filter, pageOffset, pageLimit, order, facetQuery);
    }

    @GetMapping("/profile/{puuid}/facets")
    public MatchFacets facets(
            @PathVariable("shard") String shardValue,
            @PathVariable("puuid") String puuid,
            @RequestParam(name = "queue", required = false) List<String> queueValues,
            @RequestParam(name = "champion", required = false) List<String> championValues,
            @RequestParam(name = "lane", required = false) List<String> laneValues,
            @RequestParam(name = "patch", required = false) List<String> patchValues,
            @RequestParam(name = "season", required = false) String seasonValue,
            @RequestParam(name = "timeStart", defaultValue = "0") long timeStart,
            @RequestParam(name = "timeEnd", defaultValue = "0") long timeEnd,
            @RequestParam Map<String, String> queryParameters
    ) {
        LolApiParameters.validateQueryParameters(queryParameters,
            Set.of("queue", "champion", "lane", "patch", "season", "timeStart", "timeEnd"));
        LeagueShard shard = LolApiParameters.requiredShard(shardValue);
        MatchFacetQuery query = LolApiParameters.matchFacetQuery(
            shard,
            queueValues,
            championValues,
            laneValues,
            patchValues,
            seasonValue,
            timeStart,
            timeEnd,
            queryParameters.containsKey("timeStart") || queryParameters.containsKey("timeEnd")
        );
        MatchFacets facets = FacetsService.get(LolApiParameters.requiredText(puuid, "puuid"), query);
        return facets.withMetadata(new ResponseMetadata(
            new ResponseMetadata.Pagination(null, null, null, null, facets.total(), null, null),
            null, false, null
        ));
    }

    @GetMapping("/profile/{puuid}/rank-history")
    @Cached(Resource.PROFILE_STATS)
    public RankHistory rankHistory(
            @PathVariable("shard") String shardValue,
            @PathVariable("puuid") String puuid,
            @RequestParam(name = "queue", required = false) String queueValue,
            @RequestParam(name = "view", required = false) String viewValue,
            @RequestParam(name = "season", required = false) Integer seasonValue,
            @RequestParam(name = "patch", required = false) String patchValue,
            @RequestParam(name = "timeStart", defaultValue = "0") long timeStart,
            @RequestParam(name = "timeEnd", defaultValue = "0") long timeEnd,
            @RequestParam(name = "sort", required = false) String sortValue
    ) {
        LeagueShard shard = LolApiParameters.requiredShard(shardValue);
        String profilePuuid = LolApiParameters.requiredText(puuid, "puuid");
        RankHistoryQuery query = LolApiParameters.rankHistoryQuery(
            queueValue,
            viewValue,
            seasonValue,
            patchValue,
            timeStart,
            timeEnd,
            sortValue
        );
        return MatchService.getRankHistory(profilePuuid, shard, query);
    }

    @GetMapping("/profile/{puuid}/activity")
    @Cached(Resource.PROFILE_STATS)
    public ResponseEntity<?> activity(
            @PathVariable("shard") String shardValue,
            @PathVariable("puuid") String puuid,
            @RequestParam(name = "start", defaultValue = "0") long start,
            @RequestParam(name = "end", defaultValue = "0") long end,
            @RequestParam(name = "queue", required = false) String queueValue,
            @RequestParam(name = "champion", defaultValue = "0") int champion
    ) {
        Filter filter = LolApiParameters.activityFilter(
            start,
            end,
            LolApiParameters.activityQueue(queueValue),
            champion
        );
        ApiResult<ProfileActivity> result = profileService.getActivity(
            LolApiParameters.requiredShard(shardValue),
            LolApiParameters.requiredText(puuid, "puuid"),
            filter
        );
        return LolApiResponses.from(
            result,
            "profile_activity_pending",
            "Profile activity is being prepared",
            "Profile not found"
        );
    }

    @GetMapping("/profile/{puuid}/matchups")
    @Cached(Resource.PROFILE_STATS)
    public ResponseEntity<?> matchups(
            @PathVariable("shard") String shardValue,
            @PathVariable("puuid") String puuid,
            @RequestParam(name = "start", defaultValue = "0") long start,
            @RequestParam(name = "end", defaultValue = "0") long end,
            @RequestParam(name = "queue", required = false) String queueValue,
            @RequestParam(name = "patch", required = false) String patchValue,
            @RequestParam(name = "role", required = false) String roleValue,
            @RequestParam(name = "minGames", defaultValue = "5") int minGames
    ) {
        ActivityFilter filter = LolApiParameters.matchupsFilter(start, end, queueValue, patchValue, roleValue, minGames);
        ApiResult<ProfileMatchups> result = profileService.getMatchups(
            LolApiParameters.requiredShard(shardValue),
            LolApiParameters.requiredText(puuid, "puuid"),
            filter
        );
        return LolApiResponses.from(
            result,
            "profile_matchups_pending",
            "Profile matchups are being prepared",
            "Profile not found"
        );
    }

    @GetMapping("/profile/{puuid}/records")
    @Cached(Resource.PROFILE_RECORDS)
    public ResponseEntity<?> records(
            @PathVariable("shard") String shardValue,
            @PathVariable("puuid") String puuid
    ) {
        return LolApiResponses.from(
            profileRecordService.get(
                LolApiParameters.requiredText(puuid, "puuid"),
                LolApiParameters.requiredShard(shardValue),
                Filter.canonical()
            ),
            "profile_records_pending",
            "Profile records are being prepared",
            "Profile not found"
        );
    }

    @GetMapping("/profile-by-name/{gameName}/{tagLine}")
    @Cached(Resource.PROFILE)
    public ResponseEntity<?> profileByName(
            @PathVariable("shard") String shardValue,
            @PathVariable("gameName") String gameName,
            @PathVariable("tagLine") String tagLine,
            @RequestParam(name = "queue", required = false) String queueValue,
            @RequestParam(name = "patch", required = false) String patchValue,
            @RequestParam(name = "season", required = false) String seasonValue
    ) {
        ApiResult<SummonerView> result = profileService.get(
            LolApiParameters.requiredShard(shardValue),
            LolApiParameters.requiredText(gameName, "game name"),
            LolApiParameters.requiredText(tagLine, "tag line"),
            LolApiParameters.profileFilter(queueValue, patchValue, seasonValue)
        );
        return profileResponse(result);
    }

    @GetMapping("/livegame/{puuid}")
    public LiveGame liveGame(
            @PathVariable("shard") String shardValue,
            @PathVariable("puuid") String puuid
    ) {
        LiveGame game = SummonerService.getLiveGame(
            LolApiParameters.requiredText(puuid, "puuid"),
            LolApiParameters.requiredShard(shardValue)
        );
        if (game == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Summoner not found");
        return game;
    }

    @GetMapping("/livegame-by-name/{gameName}/{tagLine}")
    public LiveGame liveGameByName(
            @PathVariable("shard") String shardValue,
            @PathVariable("gameName") String gameName,
            @PathVariable("tagLine") String tagLine
    ) {
        LiveGame game = SummonerService.getLiveGame(
            LolApiParameters.requiredText(gameName, "game name"),
            LolApiParameters.requiredText(tagLine, "tag line"),
            LolApiParameters.requiredShard(shardValue)
        );
        if (game == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Summoner not found");
        return game;
    }

    @GetMapping("/match/{gameId}")
    @Cached(Resource.MATCH)
    public ResponseEntity<?> match(
            @PathVariable("shard") String shardValue,
            @PathVariable("gameId") String gameId
    ) {
        ApiResult<Match> result = MatchService.getDetail(
            LolApiParameters.requiredText(gameId, "match id"),
            LolApiParameters.requiredShard(shardValue)
        );
        if (result.status() == ApiResult.Status.READY && result.payload() != null) {
            Match match = result.payload().withMetadata(ResponseMetadata.ready(result.payload().lastUpdate, null));
            result = ApiResult.ready(match, match.metadata);
        } else if (result.status() == ApiResult.Status.PENDING) {
            result = ApiResult.pending(new ResponseMetadata(null, null, true, null));
        }
        return LolApiResponses.from(
            result,
            "match_pending",
            "Match analysis is pending",
            "Match not found"
        );
    }

    private static ResponseEntity<?> profileResponse(ApiResult<SummonerView> result) {
        ResponseEntity<?> response = LolApiResponses.from(
            result, "profile_pending", "Profile initialization is pending", "Profile not found");
        return result.metadata() != null && Boolean.TRUE.equals(result.metadata().refresh())
            ? ResponseEntity.status(response.getStatusCode()).headers(response.getHeaders())
                .header("X-Profile-Refresh", "true").body(response.getBody())
            : response;
    }
}
