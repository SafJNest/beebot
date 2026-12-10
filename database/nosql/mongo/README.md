# MongoDB indexes and analytics storage

## Bravery public IDs

Bravery build URLs use MongoDB ObjectIds. Generated builds keep their
deterministic `patch|engine|chaos|champion|role|seed` value in the unique
`generationKey` field, so repeating the same generation returns the same
public ID.

Before deploying code that uses ObjectId build IDs, stop Beebot, select the
configured Mongo database for that environment, and run the migration. It
converts string IDs in `bravery_build`, updates linked troll submissions, and
creates the unique generation-key index. The script can be rerun safely if
interrupted.

```javascript
load("database/nosql/mongo/bravery-public-ids-v1.mongosh.js")
```

## Index baseline

The [index script](beebot-index-alignment-v1.mongosh.js) declares the 37
secondary indexes from the December 2 export, the partial index for the
profile sitemap and the index for the champion change journal. MongoDB
creates the built-in `_id` indexes. The definitions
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

## Match index

`match_index` stores one search projection per match and player. Its `_id`
remains the SHA-256 of `gameId:puuid`. The facets API reads this index and
continues to return the same response.

For an existing database, stop Beebot and rename `match_facets` to
`match_index` before starting the new code. Run the rename only if the
destination does not exist. This preserves the projection rows and their
indexes. For a fresh database, `!test export-match-search` can rebuild the
projection from MongoDB matches.

## Sitemap indexables

`!test regenerate indexables` sets `indexable: true` on eligible `summoner`
documents and unsets the field when a profile loses eligibility. The sitemap
reads `riotId` and `region` directly from those documents in `region`, `riotId`
order.

Champion stats publish each role's `picks`, `indexable` and `lastUpdate` in
`champion_manifest.statistics.champions.<championId>.lanes`. Older manifests
store the sitemap metadata under `roles`. The champion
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
| `champion_stats` | One document per generation and champion. The manifest contains overall game counts, ban denominator, bans per champion, and per-lane counts and tier ratings. Bulk tier lists and champion facets read the manifest. The detailed tier list reads the generation's champion parts in batch for matchup details. |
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

## Incremental refresh foundation

`analytics_match_changes` records match acquisition and corrections on MongoDB
replica sets and sharded clusters. Match data, timeline writes, the sequence and
the change commit together. Entries route to the champion patch and queue
pairs from both sides of a correction. The supported writers include normal
match ingestion, tracker updates, timeline repair and rank backfills. An
unchanged write leaves the sequence alone. Changes applied outside the app's
match writers require a FULL rebuild of the affected scopes.

The champion refresh captures a fixed upper sequence and the manifest generation
at the start. It reads changes in bounded pages and selects FULL for a missing
checkpoint, missing state, a forced rebuild or a correction in range. The
publication primitive saves the projected output and state parts together with
the checkpoint and compares the generation read at the start. Match and timeline
reads use the same snapshot as the upper sequence. Acquisitions committed while
the refresh runs belong to the next window.

Summoner refresh reads `match.timeStart` after the last game in the saved
analytics. The canonical refresh shares the query and timeline reads across
statistics, activity, matchups and records. Statistics and activity on their
own skip timeline reads. Existing manifests track freshness for unchanged
sections.

When statistics are available, the refresh compares their game count against
matches through the last game already processed. A different count triggers
a FULL scan, including late imports. Use the owner FULL rebuild for corrections
that leave the historical game count unchanged.

Match records resume from the current winners and write only the improved or
new rows in a DELTA. FULL can replace or remove obsolete winners. On a
transaction-capable topology, the indexed rows, record checkpoint and
affected Mongo count caches are updated atomically. Mastery records continue
to use the mastery source.

Champion statistics store UTC day coverage and generations under `matrix.days`
in the global `champion_manifest` for each patch and queue. Each day points to
compressed parts in `champion_stats`, each containing at most 1 MiB of
compressed data. The refresh reads match counts from MongoDB. A late import
rebuilds the affected day and reuses the other daily parts. Apply
`match_queue_patch_time` from the index script for the day-scoped reads.
Region and rank views reference the matrix generation that produced them.
The first refresh of a legacy matrix and corrections reported by the journal
use FULL. If the count of an already covered day decreases, automatic refresh
leaves the published generation available. Use a manual FULL for an intentional
deletion after verifying source coverage.

Standard and Arena builds keep a checkpoint per build filter. The published
variants and the compressed accumulator parts live in `champion_builds`.
Each state part holds at most 1 MiB of compressed data. State includes every
observed core, including rare cores that can qualify after a later delta.
FULL and DELTA use the same build ranking and naming rules.

The nightly job uses the journal to discover new champion/role combinations.
For each it refreshes the global build (`rank=null`, `region=null`) before the
per-region builds (`rank=null`). Rank-specific build publications remain stored
but are not refreshed by this job. It processes builds in batches of at most
12 filters and shares match and timeline reads with stats for the first batch
of each queue where applicable. A delta with no eligible matches advances
build checkpoints without rewriting payloads.

The first FULL establishes the baseline from the existing matches.
Corrections and missing or unreadable state trigger FULL using the affected
patch and queue or build filter. `!test regenerate champions [patch]` forces
FULL for stats and builds on the selected patch. Champion incremental
checkpoints require a transaction-capable topology. Champion refresh uses
FULL on standalone MongoDB.

## Candidates to measure after the FULL cutover

- Measure the global exact Riot ID lookup and the sitemap query on their
  respective indexes. Collect the winning plans and write cost alongside read
  time.
- Compare index usage before dropping legacy secondary indexes on
  `champion_stats` and `match_index`. The current champion reads use the
  manifest and `_id`.
- Compare bytes returned for a tier-list-specific projection against loading
  every detailed champion document. Include matchup counters in the comparison.
- Measure peak heap and repeated input reads across nightly build batches on
  the same patch. Use these measurements to tune the filter batch size.
- Check ordinary record duplicates by `{puuid, filterKey, metric}` and
  separately verify the mastery identity that includes champion ID. The
  supplied four-field unique index allows two ordinary records with different
  champion IDs.
