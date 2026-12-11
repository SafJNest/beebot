# BeeBot metrics contract

## Exporter, JVM, pool and deployment identity

Historical fixtures and benchmarks predate the observability perimeter revision.
The verification column distinguishes existing contract coverage from work on this iteration.

Metrics are available from the BeeBot origin on the configured loopback listener. Sample every 10 seconds. Series below use Prometheus names. Timer families export `_count`, `_sum` and `_max`. Their means use rates of counts and sums. A scrape reads process, JVM and in-memory pool state. Prometheus `up` measures
scrape availability. Use Blackbox for HTTP availability and server exporters
for MariaDB, Redis and MongoDB. MariaDB exposes the native Hikari pool metrics.
JDBC spans come from OpenTelemetry Agent. The isolated verification exercised H2. Real MariaDB coverage remains a canary check.

| Series | Type and unit | Labels | Source and meaning | Grafana query | Verification |
| --- | --- | --- | --- | --- | --- |
| `beebot_build_info` | Gauge, 1 | `version`, `commit`, `dirty`, `java_version` | JAR manifest, build-time Git metadata and running JVM. `unknown` when build metadata is absent. | `beebot_build_info` | Exporter and packaged JAR checks |
| `beebot_start_time_seconds` | Gauge, Unix seconds | None | JVM start time from its runtime MXBean. | `time() - beebot_start_time_seconds` | Exporter test |
| `beebot_champion_timeline_workers_configured` | Gauge, workers | None | Effective static runtime setting. Worker occupancy is measured separately later. | `beebot_champion_timeline_workers_configured` | Exporter test with 3 workers |
| `beebot_champion_timeline_parser_info` | Gauge, 1 | `strategy` | Configured parsing branch, `streaming` or `json_object`. | `beebot_champion_timeline_parser_info` | Exporter test with object parser |
| `beebot_champion_batch_size_configured` | Gauge, items | `kind` | Configured filter batch and current match, event and delta limits used in code. | `beebot_champion_batch_size_configured` | Exporter test with all four kinds |
| `jvm_memory_{used,committed,max}_bytes`, `jvm_buffer_{count_buffers,memory_used_bytes,total_capacity_bytes}` when emitted by the installed JDK binder | Gauge, bytes or buffers | `area`, `id` or `id` only | Micrometer JVM memory binder. Memory pools and direct buffers. | `sum by (area) (jvm_memory_used_bytes)` | Scrape and JDK pool labels |
| `jvm_gc_pause_seconds`, `jvm_gc_concurrent_phase_time_seconds` when emitted | Timer, seconds | Bounded JVM `action`, `cause`, `gc` where present | Micrometer GC listener. Pause and concurrent phase timing are separate. | `rate(jvm_gc_pause_seconds_sum[5m])` | Binder lifecycle and scrape |
| `jvm_gc_memory_{allocated,promoted}_bytes_total`, `jvm_gc_{live_data_size,max_data_size}_bytes`, `jvm_gc_cpu_time_ns_total` | Counters bytes/nanoseconds and gauges bytes | None | JDK GC listener allocation, promotion, long-lived heap, and CPU time attributable to GC. Availability depends on GC. | `rate(jvm_gc_memory_allocated_bytes_total[5m])` | Binder lifecycle and scrape |
| `jvm_threads_{live,daemon,peak,states}_threads`, `jvm_threads_started_threads_total` | Gauges and counter, threads | `state` for states | JVM ThreadMXBean via Micrometer. No application or worker IDs. | `jvm_threads_live_threads` | Exporter scrape |
| `jvm_classes_loaded_classes`, `jvm_classes_{loaded_count,unloaded}_classes_total` | Gauge and counter, classes | None | JVM class loader MXBean. | `jvm_classes_loaded_classes` | Exporter scrape |
| `hikaricp_connections`, `hikaricp_connections_{active,idle,pending,max,min}` | Gauge, connections/requesters | `pool` | Hikari tracker, actual open, in use, idle, waiters and configured maximum/minimum. | `hikaricp_connections_active / hikaricp_connections_max` | Saturated Hikari fixture |
| `hikaricp_connections_{acquire,usage,creation}_seconds` | Timer, seconds | `pool` | Hikari acquisition, time borrowed, and connection creation. Usage is not SQL execution time. | `rate(hikaricp_connections_acquire_seconds_sum[5m]) / rate(hikaricp_connections_acquire_seconds_count[5m])` | Saturated Hikari fixture |
| `hikaricp_connections_timeout_total` | Counter, timeouts | `pool` | Failed checkout at the pool timeout. | `increase(hikaricp_connections_timeout_total[5m])` | Saturated Hikari fixture |

### Grafana deployment annotations

Use the following Prometheus annotation query with a 1-minute evaluation step. The annotation text can show `commit`, `dirty`, `version` and `java_version`. This indicates observed process restarts. On first adoption there may be no earlier start sample. Compare the commit label to tell a new build from a restart of the same build.

```promql
beebot_build_info
  and on (job, instance)
  (changes(beebot_start_time_seconds[1m]) > 0)
```

For worker or parser performance comparisons, use the configurations above as separate panels, aligned by time with the annotations. A working tree build reports `dirty="true"` when Git detects uncommitted changes. Git and Java version labels are confined to the build-info series. No scrape probes or retries are made from BeeBot to Prometheus or Grafana. Use these queries in the versioned origin dashboard and canary.

### Historical local cost check before simplification

BeeBot 10.0 packaged JAR, Java 26.0.2 on macOS, Hikari backed by one in-memory H2 connection. Three alternating exporter-off/on runs with 300,000 warmed-up checkouts each. Each on run also measured 100 sequential local scrapes after warming up the HTTP path.

| Signal | Observed |
| --- | --- |
| Heap after requested GC | Median 15.11 MB off, 16.81 MB on, approximately +1.71 MB |
| Process CPU for checkout loop | Median 50.80 ms off, 104.37 ms on, approximately +0.18 µs per checkout |
| Scrape duration | p95 4.71–10.56 ms across the three runs |
| Scrape payload | Approximately 14.6 kB and 134 samples with the test pool |

The checkout loop isolates the exporter and Hikari hooks. It does not model real MariaDB RTT, full BeeBot traffic, SQL payloads or production CPU/GC behavior. The CPU delta is a baseline to compare against on the canary, not a live budget verdict.

## HTTP and MCP

BeeBot origin only. Each family below is produced at request completion except occupancy gauges. MVC routes are the templates selected by Spring. MCP has the fixed route `/mcp`. An early rejection, a preflight resolved before MVC, or a request without a handler is `unmatched`. Methods use a fixed HTTP set plus `OTHER`, and status is the final numeric status observed by Tomcat. There are no raw URLs, IDs, origin headers, credentials, exception messages or request/response bodies in labels.

| Series | Type and unit | Labels | Source and meaning | Grafana query | Verification |
| --- | --- | --- | --- | --- | --- |
| `beebot_http_requests_total` | Counter, requests | `route,method,status` | One Tomcat request destruction after synchronous processing or the last async cycle. Includes early rejection and preflight. | `sum(rate(beebot_http_requests_total[5m]))` for req/s, multiply by 60 for req/min | Auth, CORS, 404, 500, MCP, repeated async |
| `beebot_http_requests_in_flight` | Gauge, requests | None | Increment before auth/CORS, decrement at final completion. Includes requests that have suspended for async. | `sum(beebot_http_requests_in_flight)` | One suspended async request, four occupied MCP calls, zero after completion |
| `beebot_http_request_duration_seconds` | Classic histogram, seconds | `route`, plus `le` for buckets | Monotonic time from ingress filter to Tomcat request destruction. Includes async wait. Fixed buckets below. | `histogram_quantile(0.95, sum by (route,le) (rate(beebot_http_request_duration_seconds_bucket[5m])))` | Template route and bucket scrape |
| `beebot_http_outcomes_total` | Counter, requests | `route,outcome` | Explicit API result where classified, MCP result, otherwise final HTTP semantics. Values `ready,partial,pending,not_found,error,redirect`. | `sum by (route,outcome) (rate(beebot_http_outcomes_total[5m]))` | Partial on 200, HTTP status, MCP tool and protocol errors |
| `beebot_http_terminations_total` | Counter, events | `reason` | First abnormal termination observed. Values `timeout,client_abort,io_error,error`. Client abort requires a Tomcat client-abort exception. | `sum by (reason) (increase(beebot_http_terminations_total[5m]))` | Async timeout and unhandled server exception |
| `beebot_http_connections` | Gauge, connections | None | Active connector sockets from Tomcat protocol handler. Includes keep-alive sockets. | `sum(beebot_http_connections)` | Embedded Tomcat connector check |
| `beebot_mcp_requests_total` | Counter, MCP requests | `method,version,outcome` | RPC or transport outcome independent of HTTP status. Method from fixed RPC set or `preflight,other`. Protocol versions from catalog or `unspecified,unsupported`. Outcomes `ready,partial,pending,rpc_error,tool_error,timeout,busy,rate_limited,rejected`. | `sum by (outcome) (rate(beebot_mcp_requests_total[5m]))` | 200 RPC failure, supported/unsupported protocol, 429 |
| `beebot_mcp_tool_calls_total` | Counter, tool attempts | `tool,outcome` | Named catalog tool that reaches call handling, including invalid tool arguments caught in call handling, deadline and busy rejection. Unknown names are only counted at the RPC level. | `sum by (tool,outcome) (rate(beebot_mcp_tool_calls_total[5m]))` | Ready, tool error, partial, busy, timeout |
| `beebot_mcp_tool_duration_seconds` | Classic histogram, seconds | `tool`, plus `le` for buckets | From tool call entry to the measured result, including argument validation and serialization of structured data. Outer HTTP timings include transport and envelope. | `histogram_quantile(0.99, sum by (tool,le) (rate(beebot_mcp_tool_duration_seconds_bucket[5m])))` | Tool timer recorded exactly once |
| `beebot_mcp_workers_active`, `beebot_mcp_workers_capacity` | Gauges, workers | None | Active executor threads and configured limit. No waiting queue. A handler can still occupy a worker after its caller's deadline if it ignores cancellation. | `beebot_mcp_workers_active / beebot_mcp_workers_capacity` | Four held workers and a fifth rejected request |
| `beebot_mcp_worker_events_total` | Counter, events | `event` | `deadline,rejected,interrupted`. Deadline counts even when a partial result is sent. | `sum by (event) (increase(beebot_mcp_worker_events_total[5m]))` | Two deadline events with different tool outcomes, and a saturation rejection |

Histogram bucket upper bounds in seconds are **0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2, 5, 8, 15, 30 and +Inf**. Calculate p50, p95 and p99 with the same expression using `0.50`, `0.95` and `0.99`. Histograms use one route or one tool label. HTTP status, HTTP method, protocol version and functional outcome are counted in separate metric families.

Use HTTP 401/403 in `beebot_http_requests_total` for authentication failures.
Origin and edge traffic bytes come from Apache, Cloudflare and infrastructure.
The request attribute containing `RequestObservation` survives redispatch. Its once-only completion emits a structured access record. Trace ID, tool and first associated job PID are optional log fields. The internal request ID is lazy and stays outside the access log and wire response.

### Historical local HTTP/MCP replay before simplification

Embedded Tomcat on macOS and Java 26.0.2. Three alternating off/on JVM pairs, 250 warm-up requests and 1,000 sequential timed GETs per run, without business work. The probe varied the path IDs under a single route template. It then sent two MCP requests, one successful known tool and one RPC error. With monitoring enabled the fixture yielded **190 exposed samples** with **69 HTTP/MCP samples/series** and about **19.1 kB** per scrape. Production counts depend on the routes, tools, statuses and other outcomes that occur.

| Signal | Filter off, median of runs | Filter on, median of runs |
| --- | --- | --- |
| Client p50 | 0.731 ms | 0.841 ms |
| Client p95 | 2.226 ms | 3.632 ms |
| Combined client and server CPU per 1,000 requests | 1,923.3 ms | 2,250.0 ms |

The p95 ranges overlap, at 2.003–7.218 ms off and 1.900–3.680 ms on. This compares lightweight local fixtures. It does not isolate production marginal CPU or validate the VPS latency budget.

```prometheus
beebot_http_requests_total{method="GET",route="/probe/{id}",status="204"} 1250.0
beebot_http_requests_total{method="POST",route="/mcp",status="200"} 2.0
beebot_mcp_requests_total{method="tools/call",outcome="ready",version="2025-11-25"} 1.0
beebot_mcp_requests_total{method="tools/call",outcome="rpc_error",version="2025-11-25"} 1.0
beebot_mcp_workers_capacity 4.0
```

### Historical HTTP and MCP catalog coverage

The synthetic catalog replay covered 105 MVC method and path mappings over 88
normalized MVC paths, plus `/mcp`, and all 28 registered MCP tools. It recorded
HTTP 200 and 500 for each MVC mapping and one ready and one tool-error result per
tool. It exercises the instrumentation, leaving real application handlers, data
stores and external services untouched. The result was **2,443 exposed series**
and **211 combinations in the largest family before buckets**. This passes the
local fixture budgets. Production traffic may introduce additional combinations
of methods, status codes, MCP versions and outcomes.

Promtool 3.5.0 evaluated `histogram_quantile` with `sum by (route,le)` or
`sum by (tool,le)` over counter rates for P50, P95 and P99. Each expression returned
a positive value for all 89 routes or all 28 tools. A fixed two-instance fixture
also verified the aggregate values 0.1, 0.46 and 0.492 seconds. Production
overhead remains unverified. The local HTTP P95 median grew 63.2% (+1.406 ms).
The workload includes both client and server CPU. The canary measures the BeeBot
process separately at equivalent load and checks latency and throughput.

## Scheduler and shared job progress

The scheduler labels are `compute`, `riot`, `sync` and `other`. Job
families use `job_name`, the allowed operation prefix from the existing key.
For Riot jobs the prefix follows the known shard. Unknown prefixes map to
`other`. The catalog has 33 scheduler/name combinations including fallback.
The active gauge has 132 series for four states. Final lifecycle and domain
outcome counters can add up to 264 series. The duration timer can add up to
99 samples for count, sum and max. Live gauges return to zero when the last
matching job stops. Worker gauges keep scheduler-only labels. PIDs, instance IDs, route identifiers, item identities and
progress keys stay out of labels. Each scrape collects the in-memory Registry
once and reads each worker's queue depths together. The gauges reuse those
immutable samples for that scrape. The Registry and workers are sampled in
sequence, so transitions between the two samples can still occur.

| Series | Type and unit | Labels | Source and semantics | PromQL example | Verification |
| --- | --- | --- | --- | --- | --- |
| `beebot_jobs_active` | Gauge, jobs | `scheduler,job_name,state` | Physical jobs from Registry. State `queued`, `running`, `waiting`. `suspected_stall` is a subset of running jobs without progress or a wait transition for at least 60 seconds. Declared dependency/rate-limit/backoff and Registry child or callback waits count as waiting. | `sum by (scheduler,job_name,state) (beebot_jobs_active) > 0` | Concurrent deduplication, parent/child, known wait, stall, zero after completion |
| `beebot_workers_capacity` | Gauge, workers | `scheduler` | Registered workers that can accept work. | `sum(beebot_workers_capacity)` | Parent/child fixture and administrative readout |
| `beebot_workers_active` | Gauge, workers | `scheduler` | Workers holding a job body. A job that has released its worker while waiting on children or retained callbacks contributes zero. | `beebot_workers_active / (beebot_workers_capacity > 0)` | Parent waiting with only the child worker occupied |
| `beebot_queue_pending` | Gauge, jobs | `scheduler,priority` | Entries physically present in the worker queues by effective `immediate`, `normal` or `background` lane. | `sum by (priority) (beebot_queue_pending)` | Queued child, cancellation and drained queue |
| `beebot_job_queue_wait_seconds` | Classic histogram, seconds | `scheduler,priority` | From first submission to first worker start, one observation per execution. Buckets 0.01, 0.1, 1, 10, 60 and +Inf. Follower and cancellation before start emit no observation. | `histogram_quantile(0.95,sum by (scheduler,le)(rate(beebot_job_queue_wait_seconds_bucket[5m])))` | Ops fixture and concurrent submissions |
| `beebot_jobs_completed_total` | Counter, jobs | `scheduler,job_name,state` | One real execution reaching `completed`, `completed_with_errors`, `failed` or `cancelled`. | `sum by (job_name,state) (increase(beebot_jobs_completed_total[5m]))` | Shared source completes once, failure and cancellation |
| `beebot_jobs_outcomes_total` | Counter, jobs | `scheduler,job_name,outcome` | Separate terminal domain result `succeeded`, `partial`, `failed` or `cancelled`, from explicit reporting, legacy item results and child outcomes. | `sum by (job_name,outcome) (rate(beebot_jobs_outcomes_total[5m]))` | Terminal lifecycle completed with partial functional outcome |
| `beebot_job_duration_seconds` | Timer, seconds | `scheduler,job_name` | From first worker start to terminal state. Includes waits for children/callbacks. Excludes queue time, followers and cancellations before start. | `sum by (scheduler,job_name) (rate(beebot_job_duration_seconds_sum[5m])) / (sum by (scheduler,job_name) (rate(beebot_job_duration_seconds_count[5m])) > 0)` | Local Registry lifecycle probe |
| `beebot_jobs_deduplicated_total` | Counter, submissions | `scheduler` | Submissions attached to an existing execution. | `sum(rate(beebot_jobs_deduplicated_total[5m]))` | Twelve concurrent submissions share one PID and produce eleven deduplications |
| `beebot_jobs_retries_total` | Counter, retry attempts | `scheduler` | Explicit calls to the shared `Job.retry()` hook. Existing domain algorithms are instrumented in their own tasks. | `sum by (scheduler) (increase(beebot_jobs_retries_total[5m]))` | Retry hook and monotone scoped progress |

The job keeps active progress and completed aggregates until it finishes. It
retains up to 16 completed group or batch details, evicting batches first.
The Champion input slot holds only the latest batch and assigns fresh ordinals.
`progressDetailsEvicted` signals retention eviction. Other evicted details keep
their identities so a retry cannot reopen committed scopes.
`progressTruncated` signals the separate 48-row response limit. Global
aggregates and live scopes come first. A key combines queue, region, tier, group,
batch and unit. Job lifecycle events continue when event metrics fail to record.
Callers advance logical work separately from physical work. They close a scope
once its logical work is committed. A total can be null. ETA needs a positive
observed rate and a running, non-waiting scope. The 60-second threshold is a
suspicion signal. An internal library wait is invisible unless its owner
reports it. Domain work units are described below.

### Historical local scheduler scrape

The loopback fixture exposed 166 series while its example job was running,
including 45 Task 3 series. After completion the fixture exposed 168 series,
including 47 Task 3 series. The running gauge returned to zero. The two added
series are the execution-completion and functional-outcome counters. Production
totals vary with the scheduler categories, priorities and outcomes observed.

## Cache decisions

The family is the lowercase name of an explicitly supplied `RedisKey`. Legacy
string callers use `other`. Keys, member values and payloads stay out of labels.
Redis exporter provides server command and network statistics. OpenTelemetry
records supported Jedis commands. Application lookup outcomes are recorded at
the point where they can be classified. JSON decode errors leave the Redis
cooldown unchanged.

| Series | Type and unit | Labels | Source and semantics | PromQL example | Verification |
| --- | --- | --- | --- | --- | --- |
| `beebot_cache_lookups_total` | Counter, entries | `family,outcome` | One final decision per GET or MGET entry. An unavailable MGET counts each requested entry as unavailable. HIT and STALE are mutually exclusive. | `sum by (family,outcome) (rate(beebot_cache_lookups_total[5m]))` | Corrupt JSON, MGET, validation, negative marker, bypass and unavailable pool |
| `beebot_cache_mongo_fallbacks_total` | Counter, fallback reads | `family` | Counts existing MongoDB reads selected by cache fallback in profile statistics/matchups/activity, single champion tier list, match detail and summoner facets. A batched fallback counts once. | `sum by (family) (rate(beebot_cache_mongo_fallbacks_total[5m]))` | Call-site review |

An application cache hit rate can use
`sum by (family) (rate(beebot_cache_lookups_total{outcome=~"hit|negative_hit"}[5m]))`
divided by `sum by (family) (rate(beebot_cache_lookups_total{outcome=~"hit|negative_hit|miss|stale|invalid"}[5m]))`.
Graph unavailable, error and bypass independently. Redis command counts are
operational data, separate from the cache decision denominator.

### Cache paths covered

- Profile statistics validate the existing leaf and spell-breakdown shape for both single reads and MGET. The profile overview reports a lookup for its cached payload, while rank, mastery and freshness work still follow their existing paths.
- Champion pages validate the cached version against the manifest and classify absent publication as bypass. The single tier-list Redis lookup keeps its current refresh behavior. Bulk tier list and champion facets read their existing manifests directly.
- Match detail, timeline, match list, rank history and summoner facets use separate logical families. Duplicate lookups already present in the match-list call graph remain observable.
- Leaderboard cache decisions are identified by their logical lookup family. Data Dragon labels identify versions, catalogues and runes. Local in-process cache hits stay outside these counters.
- Summoner negatives are marked on lookup of the two historical not-found markers.

The 60-second default override first appears in `e9bf1585`. Its commit message
does not explain the reason. Declared exceptions, persistent zero and explicit
overrides are preserved. Custom Redis command, pool, failure, invalidated-key, payload-byte,
codec-duration, TTL-distribution and cooldown-skip series were retired.
The client retains the existing TTL reads and writes.

## Discord, Twitch and audio

| Series | Type and unit | Labels | Source and meaning | PromQL example | Verification |
| --- | --- | --- | --- | --- | --- |
| `beebot_discord_guilds`, `beebot_discord_users_cached` | Gauges, objects | None | JDA's local caches. | `beebot_discord_guilds` | Build and JDA API review. Live JDA canary pending. |
| `beebot_discord_connected` | Gauge, 0/1 | None | JDA native status is `CONNECTED`. | `beebot_discord_connected` | Observe JDA disconnect and reconnect in canary. |
| `beebot_discord_gateway_ping_seconds` | Time gauge, seconds | None | Last native JDA gateway ping. Negative native ping is unavailable. | `1000 * beebot_discord_gateway_ping_seconds` | Compare native ping during canary. |
| `beebot_discord_voice_connections` | Gauge, connections | None | Cached JDA audio managers whose native connections are active. | `beebot_discord_voice_connections` | Compare join/leave and active managers in canary. |
| `beebot_discord_command_duration_seconds` | Timer, seconds | `command,kind,outcome` | From Chewtils dispatch to callback. Bounded names from registered commands. `kind=prefix,slash` and `outcome=completed,rejected,error`. Completion is the handler's return, independent of downstream asynchronous sends. | `sum by (command,outcome) (rate(beebot_discord_command_duration_seconds_count[5m]))` | Chewtils 2.1 source and compilation. Live callbacks pending. |
| `beebot_twitch_connected` | Gauge, 0/1 | None | Native state of the most recently observed socket of the single-shard conduit configuration. Unknown before its first event. | `beebot_twitch_connected` | Compare connection transitions in canary. |
| `beebot_twitch_events_total` | Counter, events | `type` | Incoming EventSub callback for `stream_online`. | `sum by (type) (rate(beebot_twitch_events_total[5m]))` | Callback wiring review, live EventSub pending. |
| `beebot_twitch_notifications_total` | Counter, attempts | `target,outcome` | Discord delivery success/error per DM or channel attempt, including DM opening failure. Labels are `private,channel` and `sent,error`. | `sum by (target,outcome) (rate(beebot_twitch_notifications_total[5m]))` | Callback wiring review, live delivery pending. |
| `beebot_audio_players_active` | Gauge, players | None | Music players with a track and currently registered sound players. | `beebot_audio_players_active` | Inspect audio state in canary across start/stop/overlap. |
| `beebot_audio_playbacks_total` | Counter, started playbacks | `kind` | Lavaplayer `onTrackStart`, `music` or `sound`. | `sum by (kind) (increase(beebot_audio_playbacks_total[1h]))` | Callback wiring review, playback canary pending. |
| `beebot_audio_playback_errors_total` | Counter, callbacks | `kind,reason` | Playback exception and observable music stalls. A stall and a subsequent exception are separate callbacks. | `sum by (kind,reason) (increase(beebot_audio_playback_errors_total[1h]))` | Callback wiring review, playback canary pending. |
| `beebot_audio_transfer_duration_seconds` | Timer, seconds | `operation,outcome` | R2 upload of sound audio and cache-miss download through local publication. Excludes image uploads and local cache hits. | `sum by (operation,outcome) (rate(beebot_audio_transfer_duration_seconds_count[5m]))` | Build and boundary review, R2 canary pending. |

Job detail exposes the new work units as bounded operational JSON rows. Champion
separates planned queues, groups of build filters in batches, games handled in
the latest input batch, match reads and timeline preparations, including work visible before
a failed input batch ends. The queue and global counts can include repeated scans.
Tracking counts concluded summoner attempts out of the selected population,
globally and per region. A cancelled queued attempt does not advance progress.
Rank increments the root regional count only for successful regions.
Rank uses the selected high-elo list length, and keeps paginated totals unknown.
For paginated rank, `work.current` for `PAGES` is the latest persisted page
number and the job scope's `batch` is the current page. Persisted page counts
and attempts are separate. No per-job progress IDs are Prometheus labels.

### Jobs, Discord and request logs

`job.started` and `job.finished` are emitted for Compute jobs and root jobs
apart from Riot and match fetch. Fast successful Riot jobs and remaining
children emit only their lifecycle metrics. Slow runs (at least five seconds),
partial outcomes, failures and cancellations produce terminal logs. Log fields
include the actual operation name, scheduler, process instance and parent/PID,
elapsed and queue time, error class, and the domain scope when available.
The structured `job_description` reuses the established description to
populate PUUID or match ID. Account-name lookups and unknown job families
exclude the description. Active wait reasons and suspected stalls remain
available through `/ops`. The scrape does no logging or database work.

Job spans share the same selection as start logs, so high-frequency Riot jobs
keep their existing transport spans under the propagated context. The
agent's parent-based sampling remains unchanged. Discord creates an internal
command span at dispatch. The first Registry PID seen before a command or HTTP
request completes is available as `firstJobPid`. A deduplicated job can have a
different trace from the later caller. The dispatch trace ends when the
command handler returns; asynchronous delivery is outside that measurement.

Discord registers Timer series at zero before attaching the dispatcher.
There are three bounded outcome combinations per executable prefix/slash
path. Registered aliases resolve to the command's canonical name. The slash
catalog uses executable leaf paths with their subcommand groups. A first
scrape still needs to happen before the first invocation to provide a zero
sample. Cumulative `_count` provides calls since BeeBot startup. For sparse
activity use the cumulative view or a suitable range with `increase`; per-minute
charts use `60 * rate`. HTTP routes and terminal job outcomes remain lazy to
avoid allocating every possible route, status, outcome and histogram bucket
up front. The first scrape of those series may still start above zero.

Structured Loki records use `event=http.request.completed`,
`event=discord.command.completed` and `event=job.started|job.finished`.
`traceId`, job reference, Discord user/guild IDs and job descriptions remain
structured metadata. Queries select the indexed `service_name=beebot` and
filter individual events by metadata. Metrics and logs are independent of
trace sampling. An unsampled trace can therefore have log records without
a corresponding trace in Tempo.
