# MongoDB indexes and analytics storage

## Index baseline

The [index script](beebot-index-alignment-v1.mongosh.js) declares the 37
secondary indexes from the December 2 export and the partial index for the
profile sitemap. MongoDB creates the built-in `_id` indexes. The definitions
from the export keep the original key order, names, unique constraints and
partial predicates.

From a mongosh session opened in the repository root, select the database
configured as `league_test_collection`. Example for the test database:

```javascript
use beebot_test_test
load("database/nosql/mongo/beebot-index-alignment-v1.mongosh.js")
```

Run it after Beebot initializes the collections. The script applies the
definitions to existing collections. The three legacy profile collections
remain in the baseline inventory for reference. Once they are absent, the
index script skips them. The application initializes its collections at
startup and secondary indexes are managed by the operator.

## Sitemap indexables

`!test regenerate indexables` sets `indexable: true` on eligible `summoner`
documents and unsets the field when a profile loses eligibility. The sitemap
reads `riotId` and `region` directly from those documents in `region`, `riotId`
order.

Champion stats publish each role's `games`, `indexable` and `lastUpdate` in
`champion_manifest.statistics.champions.<championId>.roles`. The champion
sitemap and default-role lookup read the current patch's global Ranked Solo/Duo
manifest across all ranks and regions. A role is indexable if it represents
at least 10% of that champion's games in playable roles.

The nightly champion refresh publishes these fields with the stats. Use
`!test regenerate champions [patch]` to publish them on demand. The old
`profiles_indexable` and `champions_indexable` collections can be removed
manually after the new data is available.

## FULL analytics storage

| Collection | Documents and access |
| --- | --- |
| `champion_manifest` | One document per stats scope, using `ChampionStatsScope.toKey()` as `_id`. Statistics and each build filter publish independent generation metadata. An empty computation publishes a valid section. |
| `champion_stats` | One document per generation and champion. The manifest contains the overall game counts, ban denominator, bans per champion and available lanes. A detail read fetches one champion, and a tier list fetches the published generation in batch. |
| `champion_builds` | One document per published variant. Arena uses a header document and separate core documents. The manifest preserves variant order, the default build and the adjusted-win-rate selection. |
| `profile_manifest` | One document per PUUID and full summoner filter key. Statistics, activity and matchups publish independently with the effective source region. The records section tracks completed and empty builds. |
| `profile_analytics` | One document per published generation and type. PUUID, filter key and the type name are stored alongside the payload. Reads validate the source region and use `_id` for the manifest and payload. Leaderboard and MCP can load the statistics in batches. |
| `profile_records` | Existing record rows serve both the profile and the global rankings. Mastery records continue to come from the mastery refresh. |

The full refresh uses the existing engines. A full profile refresh reads
matches and events once for statistics, activity, matchups and records.
Component refreshes remain available. The archive and source match
collections are independent of this layout.

Writers check BSON size per document, write the payloads and publish the
manifest section with a generation check. Readers use the active generation.
The immediately previous generation remains readable while in-flight requests
finish. On each successful publication the writer attempts to retire the
generation before it. If a reader encounters a missing referenced payload,
that generation is marked unavailable and the existing refresh paths can
rebuild it. A failed operation with uncertain publication may leave
unreferenced payloads for later maintenance.

## Candidates to measure after the FULL cutover

- Measure the global exact Riot ID lookup and the sitemap query on their
  respective indexes. Collect the winning plans and write cost alongside read
  time.
- Compare index usage before dropping legacy secondary indexes on
  `champion_stats` and `match_facets`. The current champion reads use the
  manifest and `_id`.
- Compare bytes returned for a tier-list-specific projection against loading
  every detailed champion document. Include matchup counters in the comparison.
- Measure whether the nightly champion job can feed additional build filters
  from its existing coalesced match/event scan without increasing peak heap.
- Check ordinary record duplicates by `{puuid, filterKey, metric}` and
  separately verify the mastery identity that includes champion ID. The
  supplied four-field unique index allows two ordinary records with different
  champion IDs.
- The progressive engine requires an acquisition checkpoint and restorable
  build accumulators. The FULL layout stores the existing public build
  variants and leaves the application API independent of future raw state.
