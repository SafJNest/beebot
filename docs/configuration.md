# Beebot operations

`Settings` is the shared entry point for the bot, HTTP server, databases and
integrations. It loads one YAML configuration at startup with Jackson. The file
contains `runtime`, `api`, `bot` and `services`. Each integration keeps its
settings type under `com.safjnest.config`.

## Metrics listener

Set a free port in `beebot.yml` to enable the BeeBot exporter. The listener binds to `127.0.0.1` and is separate from the public API.

```yaml
runtime:
  observability:
    metricsPort: 9464
```

Run `curl --fail http://127.0.0.1:9464/metrics` from the BeeBot host. For a Prometheus process in the same network namespace, add this scrape job.

```yaml
scrape_configs:
  - job_name: beebot
    scrape_interval: 10s
    scrape_timeout: 2s
    metrics_path: /metrics
    static_configs:
      - targets: ["127.0.0.1:9464"]
```

To roll back exposure, set `metricsPort: 0` or remove the block, then restart BeeBot and remove the scrape target. A bind error logs a startup warning and BeeBot continues without the exporter. Deploy metadata is read from the build artifact. See the [metrics contract](../ops/observability/metrics.md) for series, coverage and annotation queries.

### Scheduler operations

Set a dedicated operator credential on the existing loopback listener.

```yaml
runtime:
  observability:
    metricsPort: 9464
    opsBearerToken: "credential:beebot-ops-token"
```

All `/ops/` requests require `Authorization: Bearer <operator token>`. The token
is distinct from the LoL API token. With the operator credential absent, these
routes deny access and the Prometheus scrape remains available on loopback.
Remove the operator credential and restart BeeBot to disable access. Keep the
listener within the existing private management path.

| Route | Response |
| --- | --- |
| `GET /ops/summary` | Process instance ID, job and worker counts, queue depths and up to eight started jobs, with root jobs first. |
| `GET /ops/jobs` | Up to 40 active entries, including deduplicated submissions with their source PID when present. |
| `GET /ops/jobs/{pid}?instanceId={instanceId}` | Job name, phase and up to 48 progress rows. Patch and scope are available when the domain supplies them. A missing or mismatched instance ID returns 404. |
| `GET /ops/scheduler` | Worker capacity, occupancy and queue depth by priority. Each registered scheduler returns up to 64 queues. |
| `GET /ops/health` | Returns `{"state":"UNKNOWN"}` while component availability is sourced externally. |
| `GET /ops/freshness` | UNKNOWN until publication observations are wired. |
| `GET /ops/errors` | Up to 40 sanitized terminal job outcomes from bounded in-memory history. |

With the exporter and operator credential enabled, BeeBot retains the most
recent 128 completed execution details in memory. Restarting changes the
instance ID and clears the history. Operations use a separate bounded executor
on the loopback listener. Send requests without a body. The administrative MCP
transport is deferred. The public Iodid MCP is served by BeeGraph.

### Canary verification on the VPS

Use a planned existing-instance replacement to validate in production. Stop the previous BeeBot instance and confirm its process has exited before starting the candidate with the same service configuration. Confirm there is one scheduler and one production worker set. A parallel process is appropriate only in an isolated environment with scheduler and external production writes disabled and separate data and credentials.

On the VPS verify the single loopback target, close/reopen and port rollback, JVM and MariaDB pool signals, HTTP samples and cardinality. Compare windows at equivalent request mix, concurrency and offered load with instrumentation enabled and disabled. Measure BeeBot process CPU independently of the load generator, request latency (P50/P95/P99) and completed throughput. Record heap after GC, scrape duration and size, disk and active series. The local HTTP p95 median increased 63.2% (1.406 ms). The production latency budget remains open until the canary. Check origin headers through the configured edge with authorized read-only requests. Use Prometheus `up` for scrape availability and Blackbox probes for HTTP. No BeeBot scrape initiates a database query or a probe.

The H2 checkout benchmark predates this simplification. Validate native
Hikari metrics with a real MariaDB pool. MariaDB, MongoDB and Redis server
metrics come from their respective exporters. Trace supported JDBC calls through OpenTelemetry
Agent. The local verification uses H2, while MariaDB remains a canary check. For HTTP authentication, use status
401/403. Read network traffic from Apache, Cloudflare and infrastructure exporters.

### Legacy status

`GET /api/status` returns `status`, `league`, `dispatchers`, and `jobs`.
Migrate old panels that read `process`, `system`, `redis`, or `mongo` to Grafana.
The Discord tracker status command uses the retained `jobs` field. The cache
and server exporters remain independent of this route.

### OpenTelemetry, access logs and Grafana

Use the verified Java Agent version 2.34.0 and
[`agent.properties`](../ops/observability/otel/agent.properties) as the starting configuration.

```sh
java -javaagent:/path/opentelemetry-javaagent-2.34.0.jar \
  -Dotel.javaagent.configuration-file=/path/agent.properties \
  -jar /path/beebot.jar
```

The example sends OTLP traces via HTTP/protobuf to a private receiver on
`127.0.0.1:4318`. Use a collector to sanitize telemetry before storing it in
Tempo. Review samples from all enabled integrations, including exceptions.
At minimum keep only approved span attributes such as `http.route`,
`http.request.method`, `http.response.status_code`, `db.system`,
`db.operation`, and controlled database/collection names. Drop URL paths,
queries, statements, headers and exception messages from exported records.
Review span names and resource/event attributes too. Keep this receiver
private and verify these rules before directing real traffic through it.

The effective logging config is `rsc/logback.xml`. Access rows are written to
`beebot-http.log` in the process working directory, with five 10 MB archives
and a 1,024-event nonblocking queue. Count dropped rows during the canary by
comparing output with completed origin requests. Logback can discard records
under pressure. The log works without an exporter or agent. Trace IDs appear
when OpenTelemetry provides one, including IDs for traces excluded by sampling.
`firstJobPid` identifies the first Registry submission observed during the
request. Some 202 endpoints launch multiple steps or use other executors.
Use the process instance ID with job PIDs on the private operational endpoints.

Import the [origin](../ops/observability/grafana/beebot-origin.json),
[API](../ops/observability/grafana/beebot-api.json) and
[Discord](../ops/observability/grafana/beebot-discord.json) dashboards
using the existing Prometheus and Loki datasources. Their UIDs match the active
BeeBot dashboards (`beebot-origin`, `api` and `discord`). The request panels cover
BeeBot origin. Cloudflare cache hits belong to the edge dashboard.

#### Alloy log and trace contract

Apply filtering to the BeeBot OTLP receiver path before setting
`OTEL_LOGS_EXPORTER=otlp` in the BeeBot service. The included Java agent
configuration enables capturing SLF4J key/value pairs. OTLP logs stay off by
default until the receiver allowlist is ready. Feed the allowlisted stream to
the existing native Loki OTLP output. Keep any unrelated log pipelines
separate. Merge these statements into the existing Alloy processors and
retain their configured outputs.

```alloy
// Add to the BeeBot otelcol.processor.filter.
log_conditions {
  conditions = [
    `log.attributes["event"] == nil`,
    `log.attributes["event"] != nil and not IsMatch(log.attributes["event"], "^(http[.]request[.]completed|discord[.]command[.]completed|job[.](started|finished))$")`,
  ]
}
```

```alloy
// Add to the BeeBot otelcol.processor.transform.
log_statements {
  context = "resource"
  statements = [
    `keep_keys(attributes, ["service.name", "service.version", "deployment.environment.name"])`,
  ]
}
log_statements {
  context = "log"
  statements = [
    `keep_keys(attributes, ["event", "method", "route", "status", "outcome", "durationMs", "traceId", "firstJobPid", "tool", "command", "kind", "duration_ms", "user_id", "guild_id", "error_type", "job_name", "scheduler", "job_pid", "parent_pid", "instance_id", "state", "wait_reason", "job_description", "queue_ms", "region", "patch", "queue", "tier", "champion_id"])`,
  ]
}
```

Keep `service_name=beebot` as a Loki index label. The resource allowlist above
also removes `service.instance.id` and the previously exported OS, Java
process arguments and executable paths. The lifecycle `instance_id` is log
metadata, separate from the resource attribute. Preserve the native OTLP trace
context. For Grafana's Loki datasource, configure a derived field of type
**Label** matching `^trace_id$` with an internal link to the Tempo datasource.
In Tempo Trace to logs, select Loki, map `service.name` to `service_name`
and enable filtering by Trace ID, or use a custom LogQL query filtering
the `traceId` metadata. A log from an unsampled request can have a Trace ID
without a persisted Tempo record. Operators may query under the existing
Grafana access controls. [Grafana configuration reference](https://grafana.com/docs/grafana/latest/datasources/tempo/configure-tempo-data-source/configure-trace-to-logs/)

The current span allowlist should retain its existing HTTP and DB fields.
Append exactly the BeeBot fields below to its existing span attribute
`keep_keys`. The app uses stable span names and keeps PUUID, match and
Discord user/guild IDs in Loki metadata rather than span attributes.

```text
job.name, job.scheduler, job.pid, job.instance_id, job.parent_pid,
job.state, job.outcome, job.wait_reason, job.patch, job.region, job.queue, job.tier,
job.champion_id, discord.command, discord.kind, discord.outcome, error.type
```

Keep span kind and parent links for Service Graph processing. Agent
configuration disables tracing on the JDK loopback management listener,
including `/metrics` and `/ops`. Tomcat HTTP and database tracing remain
enabled. If the measured volume still warrants filtering, add only healthy
protocol housekeeping after checking the exact names observed in Tempo.
Merge this optional rule into the BeeBot trace filter, after the Service
Graph input if that processor runs in Alloy.

```alloy
trace_conditions {
  conditions = [
    `span.status.code != STATUS_CODE_ERROR and ((span.attributes["db.system"] == "redis" and span.name == "PING") or (span.attributes["db.system"] == "mongodb" and IsMatch(span.name, "^(hello|isMaster|endSessions)( |$)")))`,
  ]
}
```

Before reloading Alloy, validate the merged config with `alloy validate`.
After BeeBot restarts, select a sampled HTTP or Discord event and follow
its Trace ID both ways. Compare operations and dependency edges before
and after any filtering. Watch the Loki event counts and log exporter
backpressure separately from Tempo sampling.

Example Grafana MCP queries for individual executions.

```logql
{service_name="beebot"} | event="discord.command.completed" | kind="slash"
{service_name="beebot"} | event="http.request.completed" | status >= 500
{service_name="beebot"} | event="job.finished" | job_name="champion-build"
{service_name="beebot"} | event="job.finished" | job_pid="1234" | instance_id="INSTANCE_ID"
```

## Choose the instance configuration

Copy [the example YAML](../beebot.example.yml) to `beebot.yml` in the project
root for local development. Git ignores `beebot.yml`. On the VPS, set
`BEEBOT_CONFIG` in each service to its own file, such as
`/etc/beebot/canary.yml` or `/etc/beebot/production.yml`. An explicit path takes
precedence over the local file. Relative paths start from the working directory.

List the bot profiles under `bot` and set `runtime.bot` to the profile to use,
such as `beebot` or `canary`. The loader reads the settings and credentials of
the selected bot. Restart Beebot after changing the profile. `runtime.testing`
controls test behavior independently of the bot profile.

For existing deployments, when both `BEEBOT_CONFIG` and `beebot.yml` are absent,
Beebot loads `config.properties`, `rsc/settings.json` and optional
`spring.properties`. Blank legacy OAuth and CDN properties still use their
existing environment variable names.

To migrate an instance, copy `testing` and `host` from `config.properties`
under `runtime`. Copy the profiles from `rsc/settings.json` → `bots` under
`bot` and set `runtime.bot` to the corresponding profile. Copy the settings
for current integrations under `services`. Set
`api.port` from `server.port` and `api.cdnUrl` from `CDN_URL` when used. Move the
effective Discord client ID, secret, encryption key and redirect URLs into
`api.discord`. Stop and start the service to apply the selected file.

Each file sets the MariaDB host and credentials in `services.database`.
`runtime.bot` selects both the bot profile and the exact MariaDB catalog used
by BotDB, including in test mode. `runtime.testing` controls the application's
test behavior. `api.port` configures the embedded Tomcat server
and defaults to `8080`. HTTP requests and responses keep the existing JSON
contract.

## League of Legends API authentication

Set `api.lolBearerToken` in the active YAML and restart Beebot. Clients send
`Authorization: Bearer <token>` on all `/api/lol` requests. Missing or invalid
tokens return `401 Unauthorized` with `WWW-Authenticate: Bearer`. The API
rejects every token when the setting is missing, blank or still set to
`replace-with-lol-bearer-token`. Browser CORS preflight requests are handled
before authentication and return only CORS metadata.

## Supply secrets as files

A YAML value such as `"credential:discord-bot-token"` reads the text file
`discord-bot-token` from `CREDENTIALS_DIRECTORY`. With systemd, supply each file
with `LoadCredential=` or `LoadCredentialEncrypted=` in the service unit.
For local development or another service manager, set
`BEEBOT_CREDENTIALS_DIRECTORY` to a directory readable by the service user.
On systemd, `CREDENTIALS_DIRECTORY` takes precedence. Keep credential files
outside the checkout and use separate service users or credentials per instance
where the environments are isolated.

The loader trims a final line ending. A missing or empty file reports its
credential name. Restart the process after replacing a credential or changing
the configuration. The application keeps the resolved configuration for the
life of the process. Existing files can use `credential:` references as well.

## League Redis bridge

See the [Redis event contract](redis-events.md) for request triggers, payloads,
responses and job states.

Set the same `REDIS_URL` on BeeBot and BeeGraph within each deployment. BeeBot
defaults to local Redis. Run canary on a separate Redis instance, which may be on
a different port of the same host. Pub/Sub channels share an instance across its
logical databases. Cache keys and channels use `iodid:…`; Riot client caches use
`r4j:…`. One BeeBot command worker holds the lease on that Redis instance.

Enable persistence and use an eviction policy that preserves pending command
and job keys. Start with a clean cache when changing key names. MongoDB aggregate
IDs keep their existing format. On BeeGraph set `LOL_COMMAND_TOKEN` for trusted
mutation, job status and training export callers. Keep the REST routes available
while the frontend, canary data and Redis reconnect paths are being verified.

## YouTube providers

`services.lavalink` selects how YouTube metadata and audio are resolved. Old
files without these keys keep `NATIVE`, with yt-dlp off.

| Key | Default | Meaning |
| --- | --- | --- |
| `youtubeProvider` | `NATIVE` | First provider. `NATIVE` is youtube-source, `YTDLP` is yt-dlp through LavaSrc. |
| `youtubeFallbackEnabled` | `true` | Try the other provider once. It needs `ytdlpEnabled: true`. |
| `ytdlpEnabled` | `false` | Allow yt-dlp processes. Required when `youtubeProvider` is `YTDLP`. |
| `ytdlpPath` | `yt-dlp` | Executable, by name on `PATH` or absolute path. |
| `ytdlpNodePath` | empty | Node 22 or newer for [EJS](https://github.com/yt-dlp/yt-dlp/wiki/EJS). Empty uses the yt-dlp default, Deno on `PATH`. |
| `ytdlpProxyPort` | `0` | HTTP CONNECT proxy on `127.0.0.1`. `0` connects directly. |

The order applies to searches, links, playlists, saved tracks and Spotify
mirrors. During playback the second provider is tried only before the first
audio frame. Install yt-dlp with its EJS scripts, which the official
executables include.

The proxy covers the yt-dlp process and the Java client that downloads the
audio it resolves. Discord, Riot, databases, the Spotify API and `NATIVE` keep
their own network path. When the proxy is down yt-dlp fails without a direct
retry. If the fallback is enabled, `NATIVE` then contacts YouTube directly and
the switch is logged. Set `youtubeFallbackEnabled: false` to prevent that.

BeeBot runs up to three yt-dlp processes, each limited to 30 seconds and 8 MiB
of output. Playlists load up to 100 tracks and mixes up to 25.

`rotorEnabled` and `potokenEnabled` affect `NATIVE` only. The rotator needs an
`ipv6block` CIDR of /64 or larger. PO tokens need `potoken` and `visitordata`
under `tokens` for `runtime.host`.

After a deploy, play one search, one link and one playlist, then check the log:

- `YouTube providers=[YTDLP, NATIVE] yt-dlp proxy=true` after the first audio command.
- `YouTube metadata resolved provider=YTDLP` and `YouTube playback started provider=YTDLP`.
- `YouTube playback provider=YTDLP cause=… fallback=…` on failures. Causes include
  `PROXY`, `RATE_LIMITED`, `TIMEOUT`, `BUSY`, `NOT_STARTED` and `empty`.

To roll back, set `ytdlpProxyPort: 0` for a direct connection, or
`youtubeProvider: NATIVE` and `ytdlpEnabled: false` to turn yt-dlp off. Restart
BeeBot after each change.

## Discord OAuth and R2

Set `api.discord.clientId`, `clientSecret`, `encryptionKey` and
`allowedRedirectUris` when enabling OAuth. Omit the `discord` section on an
instance without Discord OAuth. The encryption key is the Base64 encoding of
32 bytes. When moving an existing installation to the new format, preserve
the exact key bytes so active sessions remain readable. Instances serving the
same sessions share the auth database and key. Rotating the key requires users
to log in again.

Set `services.r2.enabled` and `cdnUrl` to enable CDN reads. Add `soundBucket`,
`accountId`, `accessKeyId` and `secretAccessKey` for uploads. `api.cdnUrl` is
the optional fallback for instances without R2. See [R2 credentials](https://developers.cloudflare.com/r2/api/tokens/).

## Database and deployment

- Under `services.mongo`, set `uri`, `league_collection` and
  `league_test_collection`. These names identify MongoDB databases.
  `runtime.testing: true` selects `league_test_collection`. Production uses
  `league_collection`. Move any existing scalar Mongo URI into `uri` and set
  both database names before using League features.
- For dashboard authentication, review the SQL files under [database/sql/auth/](../database/sql/auth/).
  A fresh installation starts with `001-dashboard-auth.sql`. For an existing
  auth catalog, check for the OAuth transaction table and typed API-key columns
  before applying the corresponding migrations. The MariaDB account needs
  access to the dedicated `auth` database. Redirect URLs are copied into new
  application keys at creation. Review existing keys when changing callbacks.
- For sound upgrades, compare the target MariaDB schema with the migration
  files under [database/sql/berbit/sound/](../database/sql/berbit/sound/). Older catalogs
  can use different ID types and column names. Review preconditions before
  running scripts on the selected catalog.
- For MongoDB, select the intended database before running owner-only
  maintenance or index commands. The application does not manage secondary
  indexes. Compare `explain("executionStats")` using representative queries
  and verify plans before retiring existing indexes. For current rebuild
  commands, inspect `MongoMigration` and the bot's test command.
- The owner commands `!test fix-timeline <puuid>` and
  `!test fix-timeline-patch <patch> [evolve]` rebuild match events and stored
  skill orders. The `evolve` scope selects matches with Kai'Sa, Kha'Zix or Viktor.
- MongoDB maintenance and index operations are not run automatically by the
  application. Check the current MongoDB code and deployment before applying
  operator commands.
- R2 object keys are described in [database/r2/README.md](../database/r2/README.md).
- Bravery troll builds live in Mongo `bravery_build` with `kind: "TROLL"`,
  beside the generated builds. `!test migrate bravery-troll [force]` copies the
  catalog from R2 `bravery/<patch>/<championId>/*.json` once. It keeps the newest
  patch of each build id and skips ids already in Mongo unless `force` is given.
  Community submissions wait in `bravery_troll_submission`. Apply
  [bravery-troll-v1.mongosh.js](../database/nosql/mongo/bravery-troll-v1.mongosh.js)
  on the selected database. Set `braveryReviewChannelId` in the bot profile to
  the private channel that receives the review embeds.

## Champion refresh diagnostics

The nightly champion refresh schedules itself at a local time independently
of LP tracking. Set `runtime.championRefresh.time` and
`runtime.championRefresh.zone` to choose the time and IANA zone. Set
`runtime.championRefresh.enabled` to override the default. Without this block
the job runs at 23:00 in the JVM time zone outside test mode. The example
uses `Europe/Rome`. Each execution schedules the next local occurrence.

The nightly job processes the current patch. For each queue it refreshes the
global scope first (`rank=null`, `region=null`), then one scope per active
region (`rank=null`). It does this for both builds and statistics; it does not
refresh rank-specific scopes. The statistics refresh also invalidates the
matching tier-list caches. The first run builds a FULL baseline. Later runs use
the match journal and stored checkpoints on a transaction-capable MongoDB.
Standalone MongoDB uses FULL.

### Owner rebuilds

```text
!test regenerate champions 16.22
!test regenerate champion 16.22 stats --queue TEAM_BUILDER_RANKED_SOLO
!test regenerate champion 16.22 builds --queue TEAM_BUILDER_RANKED_SOLO --champion 145 --lane BOT --region EUW1 --rank EMERALD
!test regenerate profile <puuid> activity
```

Champion rebuilds accept `stats`, `builds` or `all`. Omit the patch to use the
current patch and omit the mode to use `all`. The unfiltered
`!test regenerate champions [patch]` command runs the same FULL global and
per-region, rank-free scopes as the nightly job. Scoped commands retain their
existing behavior: statistics rebuild the full rank matrix for the selected
queue, while region, rank, champion and lane can narrow a build rebuild.
Match history used in a rebuild must be present in MongoDB. A patch or an
explicit queue with no source matches is marked `MISSING`.

A profile rebuild takes a stored PUUID and optionally `statistics`,
`activity`, `matchups`, `records` or `all`. It reads the canonical filter
for the summoner's stored shard. Profile records from the mastery source
use `!test regenerate mastery-records`.

The commands return a PID. Use `/api/status` to see the phase and the outcome
of each item. Champion rebuilds use the same worker as the nightly job.
Identical pending FULL requests share a PID. A FULL has its own queue entry
when a scheduled DELTA is already pending.

### Tier lists and champion facets

Recalculate tier scores from the published champion aggregates after upgrading
older manifests or changing the tier formula:

```text
!test regenerate champion tiers --all-patches
!test regenerate champion 16.23 tiers
```

The job reports updated, skipped and failed scopes. It preserves the statistics
generation and timestamp, and skips a manifest if a newer generation wins the
update. The job updates tier metadata in MongoDB and clears the affected Redis
entries. If an immediate Cloudflare refresh is needed, purge `tier-list-16.23`
for the affected patch and `champion-facets` for the historical facet catalog.
Bulk tier lists carry tags for each requested patch.

`GET /api/lol/champions/tier-list?patches=16.21,16.22,16.23,16.24` returns the
tier list by patch, with disjunctive facets and compact champion rows. `queue`,
`rank` and `region` apply to all patches. `lane` and `champion` are optional
selections. The existing `patch` request returns the full tier list. Pass
`includeFacets=true` to append facets to that response.

`GET /api/lol/champions/facets?patches=16.23,16.24&patch=16.24` returns
coverage grouped by patch, queue and lane, plus disjunctive options. Omit
`patches` to search all published patches in the requested scope. The grouped
coverage applies every selection and drops empty groups. Each facet ignores
its own selection among `patch`, `queue`, `lane` and `champion`. `rank` and `region` restrict
the underlying statistics scope. Option totals count patch/queue/lane/champion
combinations. ARAM and Arena use `ALL` in the coverage map. Both endpoints
accept up to four comma-separated patches and use the standard LoL Bearer.

### Validate a deployment

- Apply the champion journal index with the separate index alignment script on the
  selected database. It can create the index before the first journal
  write.
- Run a FULL for a patch with known coverage on staging. Record elapsed time,
  heap used, match and timeline reads, and the size of the published documents.
  Compare the champion page, tier list and profile with their existing output.
- Run a DELTA over the same source, first without new matches and then after
  a controlled acquisition. Compare the resulting analytics against a FULL
  over the same final match set.
- For a missing payload, follow the returned PID through a rebuild and verify
  the endpoint becomes ready. Inspect `ChampionJob` and `ChampionInput` logs
  for mode, phase and input counts.

### API behavior

The champion API and Discord `/champion` default to Ranked Solo/Duo on the
current patch, across all ranks and regions. `rank` and `region` are `null` in
the resolved filter for those defaults. In queues with positions, an omitted
role uses the champion's most played role from the current patch's global
Ranked Solo/Duo stats manifest, when available. This role is part of the build
key. The statistics scope is shared across roles. ARAM and Arena have no role
filter.
Discord exposes `champion`, optional `role` and optional `queue`. The queue
choices are Ranked Solo/Duo, Ranked Flex, Draft Pick, ARAM and Arena.
Recommendations exclude regular Boots and Slightly Magical Footwear. Discord
shows up to three starters, three completed boots and four alternatives for
each displayed slot after the core.

For `GET /api/lol/champion/{champion}`, `202` includes `metadata.filter`,
`metadata.missing` (`stats`, `build`, or both) and `metadata.jobIds`. Follow those
PIDs on `/api/status` and in the `ChampionJob` and `ChampionInput` logs. Invalid
stored data returns `502`. A failed lookup or recent job failure returns `503`.

Standard queues return `builds` at the top level with `defaultBuildId` and
`bestAdjustedWinrateBuildId` when available. Each ID matches the ID of the single
core in its build at `coreBuilds[0].id`. A completed snapshot with no eligible
variants returns `200` with `builds: []`. Arena returns its dedicated `build` field.

Labels are added to the finished snapshot during normal build refreshes.
Standard queues, including ARAM, expose a short `name` such as `On-Hit` only
when item styles distinguish the returned builds. Naming can consult the
third item when enough games reach it. If there is no clear item style,
distinct dominant keystones can name the variants and are exposed as
`nameKeystoneId`.

`MOST_POPULAR` marks the global default and, when names distinguish categories,
the most played build in each category. `BEST_ADJUSTED_WINRATE` follows
`bestAdjustedWinrateBuildId`. A homogeneous set can be displayed using its
badges alone. The list order, core IDs, selection IDs, and build statistics are
fixed before labeling.

For standard builds, `runes[].configuration.statShards` lists the shards in
Offense, Flex, Defense order. Regenerate existing build snapshots to update
their shard order.

Each standard build returns at most one entry in `skillOrders`. Each match votes
for every observed prefix. The recommendation follows the most popular
continuation at each step and ends when the chosen branch has no observed
continuation. A skill event without a type counts as `NORMAL`. The participant's
stored skill order contributes votes without timestamps when the timeline has
no normal upgrades.

With `timingMethod: PREFIX_AVERAGE_INTERVALS`, `averageUpgradeTimeSeconds` is
the estimated elapsed time obtained by adding the mean interval between
consecutive points. For the first point, the interval starts at match start.
Each interval uses matches that follow the recommended prefix through that
point. `timedMatches` counts those matches. `skill` is the one-based position
in `order` and `abilitySlot` identifies the ability. `level` gives the most
commonly observed champion level at the event among matches with that prefix.
Multiple points can share the same champion level. The API omits `level` when
the level-up events do not establish it. Older snapshots without `timingMethod`
contain absolute sample averages.

`skillEvolutions` uses the same fields and absolute averages over the longest
timed prefix of the most played evolution sequence. For stored snapshots in the
previous format, the API reads `level` as `skill` and `championLevel` as `level`.
Regenerate those snapshots to populate evolution levels from timelines. `spell1`
and `spell2` appear under `summonerSpells`.

### Arena builds

Arena returns `build.items` and `build.boots` for all picks of the champion in
the selected scope. `coreBuilds[].items` identifies the core as boots followed
by the first prismatic from the timeline or, as a fallback, from the final
inventory. `coreBuilds[].name` uses the prismatic name and includes boots to
distinguish duplicate names. If a catalog name is missing, its item ID is shown.
The most played core carries the `MOST_POPULAR` badge. Each core exposes
`boots`, `itemOptions`, `prismatics`, `augments`,
`builds`, and `slots` for its own sample. `slots[0]` describes the first
observed legendary acquisition. Inventory-only combinations appear in
`builds` with `inventoryFallback: true`. Their item IDs are sorted and do
not contribute to slot or timing statistics.

Each item ID counts once per champion pick in the global or core item options.
Global option and core pick rates divide by all Arena picks of the champion in
the selected scope. Inside a core, the pick rates for options, combinations,
augments, and slots divide by all picks of that core. Win rates divide by the
row's matches and use the participant outcome shared with champion statistics.
Average placement and first-place rate use that row's known placements and are
`null` when none are available. Timings use observed events. Core completion
requires timestamps for both boots and the first prismatic.

`skillOrders` and `skillEvolutions` are available globally and inside each
core when there are observations. As in the standard build, `skill` is the
position in the sequence and `level` is the observed champion level.
`stats.synergies` reports exact ally compositions. `stats.allySynergies`
counts each distinct allied champion once per pick from those same compositions.
Ally pick rates divide by `stats.overview.picks`.

- `coverage.matches` counts distinct match IDs with a pick of the champion.
  `build.games` counts the picks themselves, including repeated picks of that
  champion in one match.
- `coreGames` and `missingCoreGames` partition those picks by whether both core
  items could be identified.
- `firstPrismaticFallbackGames` counts all picks that needed the inventory to
  identify a first prismatic, including picks without boots.
- `buildTimelineGames` counts picks with at least one attributable item event.
  `orderedItemGames` requires at least one observed legendary acquisition.
- `coreGamesWithOrderedItems`, `coreGamesWithInventoryOnlyItems`, and
  `coreGamesWithoutItems` partition `coreGames`. The first two groups contribute
  one combination per pick. A pick in the third group had no recognized
  legendary acquisition or final inventory item.

Older Arena snapshots are recomputed on demand through the existing build job.

The champion reader holds up to 10,000 match IDs per group and requests event
cursor batches of up to 5,000 documents. Build delta and discovery pages contain
up to 1,000 match changes. Its logs report Mongo cursor time, event validation
and parse time, input consumption time and timeline coverage.

Under `runtime.championRefresh`, `filterBatchSize` defaults to 24 and accepts
1–48. `timelineStreaming` defaults to true and decodes the JSON sections used
by the current build or statistics pass. `timelineWorkers` defaults to 2 and
accepts 1–4. The value 1 prepares timelines on the champion worker itself.
Parallel preparation keeps at most eight timelines pending. The champion
worker reads MongoDB and consumes the prepared results in cursor order.

To compare rebuilds, use the same test snapshot and patch for each FULL run
and change one setting at a time. Start with 12, 24 and 48 filters with one
worker and streaming disabled. Then compare streaming on and off at the
chosen batch size, followed by one versus two workers. Compare parsed events,
job duration, peak heap and API latency. With parallel preparation, parsing
and validation timers sum the work across workers. Use `batchWallMs` or
`totalWallMs` for elapsed scan time. `preparationWaitMs` measures time the
champion worker spent waiting for prepared results.

## Cloudflare and media

- Use the same R2 bucket and CDN base URL for sound audio and covers. The
  standard key is `sounds/<id>/<id>.<ext>`, with covers under the same ID
  prefix. Soundboard covers use `soundboard/thumbnail/<id>/`. Stored keys
  are relative to the CDN. Check live object prefixes before changing
  `soundPrefix` or `cdnUrl`. Catalog visibility is enforced by the API.
  Anyone with a direct public CDN link can open the object.
- The bot retains complete local audio copies. Removing a catalog entry keeps
  its storage objects. Review retention before configuring lifecycle rules or
  a local cleanup job.
- LoL API responses use `Cache-Control: no-store` for browsers. By default
  edge caching is disabled at the origin. Bypass `/api/lol` at Cloudflare
  while the Bearer token is validated only by Spring.
- Once the edge validates access before its cache lookup, set
  `api.lolCloudflareCache: true` and make the API GETs eligible for cache
  using the origin headers for Edge TTL and Browser TTL. Remove forced
  status-code TTLs for these paths and purge old objects. Confirm that an
  unauthorized request receives `401` even after an authorized cache HIT.
  Beebot sends `Cloudflare-CDN-Cache-Control` and `Cache-Tag` on complete,
  eligible GET responses. The refresh POST remains `no-store`.
  Match history is eligible for the first page with `limit=20` and
  `offset=0`, including when the client omits those defaults. Keep
  result-changing query parameters in the cache key.

## Local graph setup

Read [AGENTS.md](../AGENTS.md#find-the-code) for tool selection. If the owner
authorizes Graphify setup, install it with SQL support. The existing local
setup used Python 3.12 and these commands:

```sh
uv tool install 'graphifyy[sql]==0.9.114'
graphify extract . --code-only
graphify cluster-only . --no-label
```

The generated map and report live in the ignored `graphify-out/` directory.
Use `graphify update .` after source changes. If it refuses to replace a
larger obsolete graph after removals, use `graphify update . --force`.
