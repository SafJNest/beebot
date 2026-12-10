# BeeBot Observability Implementation Plan

> **For agentic workers:** Use superpowers:executing-plans for sequential execution. Each task has a verification gate. Each release stays separable for review and rollback. Commit and deployment require explicit authorization.

**Obiettivo** — Capire che cosa sta facendo BeeBot, quanto lavoro resta, dove spende tempo e se Iodid serve dati freschi.

**Architettura** — I moduli applicativi possiedono il proprio stato e i propri esiti. `com.safjnest.observability` integra Micrometer e prevede OpenTelemetry per il tracing. Status operativo, Prometheus e log leggono i dati dagli stessi punti di raccolta. Grafana unisce metriche e trace.

**Stack** — Java 25 come target Maven, Spring MVC, Tomcat embedded, Micrometer Prometheus, OpenTelemetry W3C/OTLP, Prometheus, Grafana e Tempo per il pilot.

**Specifica** — Proposta Champion, tracking e rank nella conversazione. Estensioni [connettori e tracing](https://chatgpt.com/library?file_id=libfile_e2cd885ecc388191a257fab857732ac8&account_id=personal) e [audio, MCP e infrastruttura](https://chatgpt.com/library?file_id=libfile_adb7d1777ecc81918f612eca513ebecd&account_id=personal). Include il requisito P0 successivo su database, cache e lifecycle HTTP. Le decisioni di questo piano risolvono le differenze tra le tre proposte. Baseline BeeBot `main` a `9324bf2b`.

## Contratti comuni

- Exporter `GET /metrics` su listener di management configurabile in `Settings`, bind `127.0.0.1` per installazione sulla stessa VPS. Primo scrape ogni 10 s. Scrape di soli snapshot e contatori residenti in memoria.
- Metriche applicative prefissate `beebot_`, secondi e byte come unità base. Label con domini chiusi per componente, operazione, queue, regione, tier, fase ed esito dove pertinenti. Patch attiva nel pannello freshness. Escludere ID individuali, URL concreti, chiavi dei filtri, dettagli degli errori, payload e segreti dalle serie. In trace e log strutturati ammettere ID tecnici di correlazione e rimuovere payload, token, indirizzi di contatto, PUUID e dettagli personali.
- Disponibilità da Prometheus `up`, Blackbox per HTTP, exporter nativi per i database e stato effettivo già esposto da JDA e Twitch. Il tasso di errori viene dai confini applicativi. `/ops/health` restituisce `UNKNOWN`.
- Il registro dei job possiede lifecycle, esito di esecuzione e deduplica. I servizi possiedono esito funzionale e unità di lavoro. Riutilizzare `progress` del JSON per i client attuali e aggiungere dettaglio a un accesso operativo verificato. Esprimere totale ignoto come `null` nello status e omettere il relativo totale nelle metriche live. Con più job concorrenti esportare aggregati e usare lo status per il dettaglio.
- Polling dei job e stati pubblici mantengono i contratti correnti. Telemetria facoltativa e fail-open rispetto all'applicazione. Un arresto completo della VPS richiede un osservatore esterno per generare una notifica mentre è giù.
- Rollout per fasi. Nessun requisito di eseguire query di conteggio preventive Champion nel primo rilascio o di cambiare pool, batch e parallelismo.

- Ogni task consegna diff revisionabile, test, verifica dei risultati e rollback. Preservare facets, tier list e manifest Champion. Query, TTL, pool, schema, parallelismo e contratti pubblici si cambiano solo se richiesti.
- Prima della review, documentare ogni metrica effettivamente introdotta in `ops/observability/metrics.md`: nome esportato, tipo, unità, label e valori ammessi, punto di raccolta, semantica, PromQL Grafana e test associato. Estendere questo contratto a ogni task che aggiunge metriche.
- BeeBot continua a funzionare quando Prometheus, Grafana o Tempo sono indisponibili. Export asincrono con code limitate, timeout e perdita misurata. La telemetria segue il budget qui sotto.

## Budget iniziale e verifica

| Risorsa | Budget iniziale per istanza BeeBot |
| --- | --- |
| Cardinalità | ≤ 5.000 serie attive, ≤ 250 combinazioni per famiglia prima dei bucket. Misurare `scrape_samples_post_metric_relabeling` e serie attive. |
| Scrape | Ogni 10 s, timeout 2 s, durata p95 ≤ 250 ms, payload ≤ 1 MiB. |
| JVM e CPU | Incremento heap stabile ≤ 64 MiB e CPU ≤ 5 punti percentuali di un core a carico comparabile. Verificare anche la latenza p95 della workload, incremento ≤ 5%. |
| Disco e Request History | ≤ 512 MiB di telemetria locale BeeBot. Log strutturato delle richieste a rotazione, ≤ 128 MiB totali o 7 giorni, al primo limite raggiunto. |
| Trace | Pilot HTTP 5%, 24 h, budget iniziale 256 MiB/giorno esportati. Monitorare span/secondo, byte e spazio di WAL/Tempo. |
| Code e perdita | Request History ≤ 4.096 record, ≤ 4 KiB per record. Batch OTel ≤ 512 span, coda ≤ 2.048 span, timeout export ≤ 5 s. Obiettivo 0 scarti in canary normale e < 0,1% a carico nominale. In outage mantenere il servizio operativo e misurare gli scarti per causa. |

Misurare a parità di JDK, configurazione, durata, traffico e workload, con osservabilità attiva e disattiva. Registrare CPU, heap dopo GC, I/O, p95, serie, scrape, code, scarti e byte. Verificare sink lento/spento e recupero. Le soglie sono obiettivi iniziali da validare sul carico reale, con verifica separata del budget server per Prometheus e Tempo.

## Baseline verificata

Checkout `main` a `9324bf2b`, con una modifica locale a `ChampionService.tierList` che applica il controllo stale temporale soltanto alla patch corrente. Durante la stesura sono comparsi anche cambi locali a facets, tier list e manifest Champion. Preservare questi diff, rileggere il percorso risultante prima dei task 6–7 e verificare separatamente pubblicazione mancante, stale temporale e cache HTTP. CodeGraph è stato interrogato sul checkout locale. Graphify è stato rigenerato dopo aver rilevato la prima modifica a ChampionService. Le relazioni dinamiche, i filtri servlet e gli esiti sono verificati sui sorgenti. `mvn -o -q test` passa con 3 test del parser timeline. Maven usa JDK 26 in questo ambiente e il POM ha target 25.

| Area | Punto di partenza verificato |
| --- | --- |
| HTTP | `App` avvia `SpringServer`, che monta l'autenticazione, MVC e il servlet MCP separato. MCP ha quattro worker e `SynchronousQueue`. |
| Redis | GET tipizzati e MGET decodificano dentro il catch che apre il cooldown di 30 s. `RedisKey.ttlSeconds()` ha un override a 60 s introdotto in `e9bf1585`, senza motivazione nel messaggio del commit. |
| MongoDB | `MongoDB.getClient()` non aggancia `MongoCommandMonitor`. Quest'ultimo conserva oggi il payload della query in memoria e tratta completamenti riusciti e falliti senza un esito distinto. |
| Scheduler | `Router.submitTracked()` restituisce il PID reale anche al follower. `Registry` può chiudere il lifecycle mentre singoli item riportano fallimento. `JobWorker` misura un'occupazione diversa da un parent in attesa dei figli. |
| Champion | `ChampionBuildRefresh` condivide alcune letture tra stats e build, percorre finestre delta e può ripetere scansioni. `MongoDB` registra già le fasi di input e usa un limite di 8 future timeline in volo. |
| Audio e connettori | `AudioForwarder.canProvide()` esegue mixing e Opus. Twitch usa callback di connessione e invii Discord asincroni. Hikari ha capacità 500 e minimo idle 2. |

## Casi da coprire in review

1. Una risposta MCP HTTP 200 può segnalare errore di protocollo o tool. Task 2.
2. Un follower deduplicato conta come richiesta, con una sola esecuzione reale anche dopo il 202. Task 3 e 6.
3. Redis indisponibile, JSON invalido e valore stale hanno esiti distinti. Una lettura invalida non apre il cooldown. Task 4.
4. Un batch ripetuto fa crescere il lavoro fisico, con progresso logico contato una volta. Una pubblicazione parziale conserva la freshness degli scope rimasti indietro. Task 7.
5. Un socket Twitch connesso può restare a lungo senza eventi. Il Task 10 legge lo stato nativo della connessione.

## Sequenza e responsabilità

| Rilascio | Task | Gate |
| --- | --- | --- |
| P0, base | 1–3 | Scrape locale, applicazione avviabile senza exporter, HTTP e scheduler con conteggi riconciliati. |
| P0, percorso richiesta | 4–6 | Cache fredda/calda, errori Redis isolati, query Mongo attribuite e trace del job oltre il 202. |
| P0, Iodid e Grafana | 7–8 | Champion e freshness verificati su una run controllata. Dashboard e alert riproducibili. |
| P1/P2, copertura operativa | 9–12 | Test per modulo e rilascio incrementale a parità di comportamento. |
| Pilot tracing | 13 | Dipende dal task 6. Può partire dopo il P0 mentre si completa la copertura operativa. |

Percorsi Java relativi a `src/main/java/com/safjnest`. Aggiungere i test sotto `src/test/java/com/safjnest` nei package indicati. Ogni task ha un gate autonomo. La pulizia post–Task 4 è limitata a compilazione e review del diff. Tenere configurazioni Grafana, Prometheus e procedure operative sotto `ops/observability/`. Evitare nuovi owner dello stato e centralizzare solo raccolta, export e correlazione.

### 1. Exporter locale, JVM, pool e dati di deploy · P0

**Implementato** — Exporter loopback, binder JVM/Micrometer, identità build e parametri runtime Champion. Hikari espone le metriche native tramite `MicrometerMetricsTrackerFactory`. Il datasource mostra capacità nominale e connessioni realmente aperte. `metricsPort: 0` lascia disabilitato il listener.

**Pulizia post–Task 4** — Eliminati `ComponentHealth`, le serie `beebot_component_*` e i timer manuali `beebot_mariadb_operation_seconds`. MariaDB Server usa il relativo exporter. La copertura OpenTelemetry JDBC va verificata al Task 6. Le misurazioni H2 nel contratto sono precedenti a questa pulizia.

### 2. HTTP, MCP e autenticazione · P0

**Implementato** — Richieste per metodo, route e status, durata con bucket, in-flight, esiti funzionali, timeout ed errori osservabili. Il filtro entra prima di auth/CORS e registra il completamento una sola volta anche in async. Il MCP pubblico mantiene richieste, tool, durata, esiti, rate limit, timeout e occupazione dei worker.

**Pulizia post–Task 4** — Rimossi i contatori auth/sessions e i byte dichiarati da Content-Length. Usare HTTP 401/403 per l'autenticazione e Apache, Cloudflare ed exporter infrastrutturali per il traffico. I replay pubblicati nel contratto precedono la pulizia.

### 3. Scheduler, lifecycle e progresso condiviso · P0

**File** — `lol/queue/job/Job.java`, `lol/queue/Registry.java`, `lol/queue/Router.java`, `lol/queue/worker/JobWorker.java`, `lol/queue/scheduler/AbstractScheduler.java`, `status/StatusService.java`. Creare `lol/queue/job/ProgressUnit.java`, `WorkProgress.java` nello stesso package e `observability/metrics/JobMetrics.java`.

**Interfacce** — `Job.setWorkProgress(ProgressScope scope, ProgressUnit unit, long current, Long total)` aggiorna uno snapshot immutabile per coppia scope/unità. `Job.workProgress()` restituisce `Map<ProgressKey, WorkProgress>`, con `ProgressKey(ProgressScope scope, ProgressUnit unit)`. `WorkProgress(long current, Long total)` usa totale nullable. Lo scope identifica gerarchia globale, queue, gruppo e batch, e conserva regione/tier se pertinenti. Aggiornare in modo atomico per chiave, conservando contemporaneamente gli scope attivi e limitando la memoria dei batch conclusi. Il registro conserva l'ultimo avanzamento utile, esito di esecuzione ed esito del lavoro, anche con figli o callback. Il dettaglio è disponibile sul listener operativo loopback autenticato, `GET /ops/jobs/{pid}`, con query obbligatoria `instanceId` e 404 per PID non disponibile o istanza diversa. Lo status esistente mantiene il proprio contratto.

- [x] In `lol/queue/RegistryObservationTest.java`, fissare due submission sullo stesso lavoro, un solo completamento esecutivo e un incremento deduplica. Fissare anche parent in attesa, totale ignoto, terminale con item fallito e avanzamento utile propagato dal figlio. Aggiornare scope globali, queue, gruppi e batch concorrenti con la stessa unità e verificare che nessun valore venga sovrascritto.
- [x] Integrare snapshot, timer dalla coda al primo avvio, priorità, retry, deduplica, esiti, capacità, depth e worker occupati. Il gauge di occupazione viene da `JobWorker`, con unità e scope tipizzati in memoria. Assegnare la fase corrente con valori fissi, mantenendo batch e filtri fuori dalle label. Esporre game elaborati/totali, percentuale con denominatore noto e positivo, throughput su finestra osservata, trascorso ed ETA solo a ritmo positivo e per il medesimo scope. Includere la fase effettiva per scope.
- [x] Aggiungere `GET /ops/summary` con risposta leggera e `GET /ops/jobs`, `/ops/jobs/{pid}`, `/ops/scheduler`, `/ops/health`, `/ops/freshness`, `/ops/errors`. Accesso amministrativo autenticato di sola lettura, credenziali dedicate, limiti su liste e errori sanitizzati. Il summary contiene l’identità dell’istanza per la consultazione dei dettagli. Verificare 401 senza credenziale, 200 autorizzato e 405 per mutazioni. Per la consultazione da ChatGPT predisporre un MCP amministrativo separato con soli tool di lettura, usando gli stessi handler applicativi e un trasporto privato autenticato. Lasciare intatto il MCP pubblico. Freshness ed errori possono partire come UNKNOWN/vuoti fino ai task 6–7.
- [x] Eseguire `mvn -Dtest=RegistryObservationTest test` e `mvn test`. Verificare che un parent in attesa dei figli non occupi un worker già rilasciato e che gli endpoint pubblici conservino JSON e status.

**Verifica Task 3** — Package Maven riuscito con 28 test. Coperti concorrenza, deduplica, cancellazione, callback fallita, attese legittime, progresso multidimensionale, risultati parziali e azzeramento delle metriche live. API e MCP amministrativi verificati in loopback. Il replay completo del catalogo HTTP/MCP e il controllo promtool sono nel contratto metriche. Canary, MariaDB reale e verifica Cloudflare edge restano aperti.

**Revisione prima del Task 4** — Le API amministrative REST restano disponibili con un executor dedicato. Il trasporto MCP amministrativo è stato rimosso e il protocollo condiviso resta nel MCP pubblico. Lo storico operativo è raccolto solo con exporter e credenziale operativa abilitati.

### 4. Redis e semantica della cache · P0

**Implementato** — `RedisClient` misura comandi e checkout, con famiglie `RedisKey` esplicite. Il client registra miss, errori, indisponibilità e invalidità del payload. I servizi registrano l'esito finale quando conoscono freshness, bypass o marker negativi e misurano il fallback Mongo nei rami esistenti. Il decode è fuori dal cooldown. Pool, fallback dei metodi, query e TTL restano quelli esistenti.

**Pulizia post–Task 4** — Rimossi conteggio dei byte dei payload/member, timer del codec, distribuzione TTL e contatore degli skip durante cooldown. L'indisponibilità dei lookup resta `UNAVAILABLE`. Restano i timer dei comandi e di acquisizione, pool nativo Jedis e numero di chiavi realmente invalidate. Il traffico Redis proviene dal relativo exporter.

**Verifica storica Task 4** — 39 test passati al checkpoint `5084fff6`, inclusi 6 Redis e una prova wire con Redis 7.4.2 locale. La pulizia successiva non ha rieseguito i test. Canary produttivo e attribuzione end-to-end degli owner restano aperti.

### 5. MongoDB, command e pool monitoring · P0

**In attesa della review del diff post–Task 4.** Registrare `CommandListener` e `ConnectionPoolListener` sul MongoClient esistente. Raccogliere comando, collection normalizzata quando osservabile, durata, esito e attesa del pool. Riutilizzare `MongoCommandMonitor` solo se può lasciare fuori i payload BSON. Usare MongoDB exporter per le metriche server e l'agent per gli span driver supportati. Le query esistenti restano il punto di accesso.

### 6. Request lifecycle, correlazione e audit dei percorsi · P0

Riutilizzare `observability/metrics/RequestObservation.java` e il suo completamento servlet. Raccogliere un record compatto per HTTP/MCP con request ID, trace ID quando presente, metodo, route/tool, status, durata, esito e conteggi Redis/Mongo/Riot. Separare le attività del job che proseguono dopo un HTTP 202. Usare l'appender asincrono del logging esistente, con rotazione e limiti di spazio. Correlare la richiesta al job tramite W3C Trace Context e API OpenTelemetry ufficiali. Verificare prima le integrazioni supportate dall'agent, incluse JDBC, driver e client HTTP.

- [ ] Agganciare un contatore Riot minimo nel P0 al client/trasporto effettivamente osservabile. Rilevare tentativi reali se visibili, altrimenti chiamate logiche osservate con semantica esplicita. Un hit cache senza chiamate Riot vale zero. Riutilizzare il punto di raccolta nel task 9 e verificare con trace sampling a zero, evento HTTP 202 e sink saturo. Le attività che proseguono dopo un 202 appartengono al job collegato. Escludere ID e payload dai label e proteggere MDC e context scope dal riuso del worker.
- [ ] Compilare la matrice con test freddo, caldo, stale, negativo e degradato. Segnalare ogni lettura evitabile dimostrata e lasciarne la rimozione a una modifica con test di consistenza dedicato. Rilevare stampede confrontando miss concorrenti, recuperi effettivi e dedupliche.

| Percorso da verificare | Baseline dal sorgente |
| --- | --- |
| `ProfileService`, `GET /api/lol/{shard}/profile/{puuid}` | L'hit overview può riusare l'identità, ma passa a composizione separata di rank, mastery e statistiche. Attribuire anche `findSummonerLastSeen` dove usato come verifica freshness. |
| `ChampionService`, pagina champion e `GET /api/lol/champions/tier-list` | La pagina legge il manifest prima dell'hit e confronta la versione. Per la tier list singola testare hit Redis, patch storica completa, current stale e scope mancante. Nel diff locale attuale, la tier list bulk legge i manifest per scope e va a recuperare la pubblicazione legacy se cambia la formula. Includere il percorso bulk e facets nell'audit se presenti al momento dell'implementazione. Verificare i relativi status e Cache-Control a BeeBot. Un HIT Cloudflare richiede una prova separata sull'edge. |
| `MatchService`, detail, match list e import | Il detail caldo può evitare Mongo. Per la fixture fredda usare detail con eventi, percorso che riempie la cache. Match list e import hanno meccanismi distinti. |
| `LeaderboardService`, pagina, seek e conteggio | La pagina calda riusa il payload e risolve i ranking. Il seek per summoner accede ai dati canonici. Tenere distinte le metriche. |
| `FacetsService`, facets e count | Verificare i due lookup separatamente. La route include dati oltre al singolo hit. |
| `StaticDataService`, versioni e cataloghi | Attribuire i livelli locali e Redis e il fallback Data Dragon. Verificare il ricalcolo dopo invalidazione. |
| `CacheInvalidationService`, invalidazioni | Verificare esito e famiglie colpite, inclusi match history e refresh, senza esporre chiavi. |

- [ ] Eseguire `mvn -Dtest=RequestObservationTest test` e `mvn test`. Replay con cache fredda `MISS → Mongo → SET → risposta`, poi HIT senza recuperi evitabili. Simulare Redis indisponibile e JSON invalido. Controllare compatibilità API, leak di contesto e attributi agent. SvelteKit entra nel task 13.

### 7. Champion Generator e freshness · P0

**File** — `lol/service/ChampionService.java`, `ChampionBuildRefresh.java`, `ChampionAnalyzer.java` nello stesso package, `database/nosql/AnalyticsRefresh.java`, `MongoDB.java` nello stesso package. Creare `observability/metrics/ChampionMetrics.java`.

**Interfacce** — Usare `Job.setWorkProgress` del task 3 con scope e unità. L'owner della pubblicazione aggiorna freshness soltanto per gli scope riusciti. Il loop di batch riusa `ChampionInputTiming` per emettere un aggregato a fine batch.

- [ ] Fissare con test totale ignoto, retry e pubblicazione parziale in `lol/service/ChampionObservationTest.java`. Un job terminale con item falliti rende visibile il fallimento funzionale anche se il lifecycle è concluso.
- [ ] Esportare capacità, occupazione, depth, attesa, priorità, retry, deduplica, esiti, tempi e job senza progresso. Per Champion esporre queue completate, gruppi filtri, filtri build pubblicati, batch, match elaborati, timeline preparate/mancanti/inutilizzabili, worker e future in volo separati. Esporre FULL/DELTA e costo per letture Mongo, byte JSON, UTF-8, checksum, parsing, validazione, release, build/stats consume e attesa del consumer. Somma dei tempi dei worker e durata reale del batch sono serie distinte.
- [ ] Aggiornare freshness dopo pubblicazione riuscita per tipo di dato, queue, patch e scope. Inizializzare dallo stato persistito all'avvio, prima dello scrape. Mostrare percentuali quando il denominatore appartiene allo stesso piano e snapshot. Sperimentare l'eventuale conteggio preventivo separatamente, confrontandone costo e correttezza.
- [ ] Eseguire `mvn -Dtest=ChampionObservationTest test` e `mvn test`, poi verificare una rigenerazione controllata. Confrontare 2/3/4 timeline worker a parità di build, modalità, batch e strategia di parser.

### 8. Overview, Cache Intelligence e alert · P0

**File** — `ops/observability/prometheus/beebot-scrape.yml`, `beebot-rules.yml` e `beebot-rules.test.yml` nello stesso package operativo, `ops/observability/grafana/overview.json`, `cache-intelligence.json`, `jobs.json`, `champion.json` e `http-mcp.json` nella stessa directory. Documentare import e rollback in `docs/configuration.md`.

**Interfacce** — Per ogni pannello dichiarare metrica, unità e label usate. I nomi sotto sono il contratto di esposizione dei task precedenti.

| Serie Prometheus | Semantica |
| --- | --- |
| `beebot_cache_lookups_total{family,outcome}` | Una decisione applicativa per lookup. Hit rate `HIT / (HIT + MISS)`. Negative hit, bypass, stale, invalid e indisponibilità restano leggibili a parte. |
| `beebot_redis_invalidated_keys_total` e `beebot_cache_mongo_fallbacks_total` | Chiavi rimosse e fallback verso Mongo per famiglia. |
| `beebot_redis_command_duration_seconds` e `beebot_mongo_command_duration_seconds` | Latenze client distinte dal checkout pool. Redis indica comando e famiglia, Mongo comando e collection controllata. |
| `beebot_http_mongo_commands` | Distribuzione dei comandi per richiesta completata e route, distinguendo validazione e recupero quando attribuibili. Include anche richieste senza span campionato. |
| `beebot_workers_active`, `beebot_workers_capacity`, `beebot_queue_pending` | Occupazione, capacità e coda per worker/route controllata. |
| `beebot_champion_matches_processed_total`, `beebot_champion_event_bytes_total`, `beebot_last_success_timestamp_seconds` | Carico fisico e freshness a livello di pubblicazione. |

- [ ] Scrivere fixture per alert di scrape, stallo per fase, backlog, freshness, pressione heap, qualità timeline e pool. Inserire le regole Riot 429 e connettori insieme ai task che forniscono i rispettivi segnali.
- [ ] Importare dashboard con datasource parametrico. Overview mostra `up` e i probe esterni. Cache Intelligence mostra hit rate, durata dei comandi Redis, query Mongo per request, errori, invalidazioni e stato pool. Lavoro dopo la risposta resta attribuito al job.
- [ ] Eseguire `promtool check rules`, `promtool test rules` e import in Grafana di prova. Partire da scrape 10 s. Misurare durata scrape, serie attive, CPU e disco prima di promuovere. Verificare stop/riavvio, staleness e dataset senza traffico. Mantenere soglie di 5 minuti e calo del 50% come ipotesi da calibrare su carichi comparabili.

### 9. Tracking, rank, import, profile, Riot e Data Dragon · P1

**File** — `lol/tracker/Tracker.java`, `lol/service/RankService.java`, `lol/service/SummonerService.java`, `lol/service/MatchService.java`, `lol/service/StaticDataService.java`, `lol/queue/scheduler/RiotScheduler.java` e confine HTTP effettivamente usato da R4J. Registrare lì i contatori e i timer Riot.

**Interfacce** — Progressi riusano `Job.setWorkProgress`. Gli esiti inserito e già presente si derivano dall'operazione Mongo che vince l'upsert. Le metriche Riot distinguono chiamata logica e tentativi effettivamente osservabili.

- [ ] In `lol/service/RankObservationTest.java`, fissare high elo con entry fallita e pagina ripetuta dallo stesso checkpoint. In `lol/tracker/TrackingObservationTest.java`, fissare due summoner che incontrano lo stesso match con due esiti account e un solo inserimento effettivo.
- [ ] Raccogliere selezionati, elaborati e saltati per regione, candidati match, scaricati, inseriti, duplicati e mancanti. Per tracking esporre summoner elaborati/selezionati per regione e fase effettiva. Per high elo usare le entry selezionate per refresh/queue/regione/tier, con fasi fetch, persistenza e attesa tracker distinte. Per il paginato mantenere il denominatore ignoto finché non è accertato. I totali del database non entrano nel progresso del sottoinsieme. Per pagine usare pagina, entry e checkpoint. Per profili e import osservare job, esiti e durata. Aggiungere richieste Riot per operazione e routing region, 429/timeout/retry, latenza e rate limit quando disponibile. Per Data Dragon registrare versione attiva nello status e ultimo refresh riuscito.
- [ ] Verificare con `mvn test` e import controllato con record esistente. Provare una regione in pausa per tracker e un 429 simulato. Il checkpoint avanza dopo persistenza riuscita.

### 10. Discord e Twitch · P1

Per Discord, usare stato JDA, guild, utenti in cache, ping e connessioni vocali. Registrare nome, durata ed esito nel dispatch esistente, al completamento effettivo. Per Twitch, riusare lo stato di connessione e le callback di `TwitchClient` e `TwitchEventsHandler`. Misurare subscription attive quando disponibili, eventi, consegne Discord e durata delle operazioni.

### 11. Audio, soundboard, cache e R2 · P1

Aggiungere gauge, contatori e timer nei punti esistenti di `PlayerManager`, `GuildMusicManager`, `TrackScheduler` e `SoundFiles`. Coprire player e voice connection, brani, suoni, errori, download, cache e durata caricamenti. R2 espone upload, download, durata, byte ed errori. Frame audio, mixing, profiling PCM/Opus e underrun sono rimandati.

### 12. Chronos, Bravery, community e regole Grafana · P1/P2

**File** — `bot/Chronos.java`, chiamanti periodici in `App.java`, `lol/queue/scheduler/ComputeScheduler.java` e `lol/tracker/TrackerScheduler.java`, `lol/service/BraveryService.java`, `BraveryTrollService.java` nello stesso package, `lol/message/BraveryReviewHandler.java`, `spring/controller/beebot/SoundCommunityController.java`; regole e pannelli in `ops/observability/`.

**Interfacce** — Chiavi stabili per schedulazioni esplicitamente registrate. L'esito del tick Chronos misura esecuzione/inoltro. Il relativo job mantiene il proprio esito funzionale. Bravery registra pubblicazione verificata come evento distinto dalla moderazione.

- [ ] In `bot/ChronosObservationTest.java`, fissare un tick in ritardo e un errore periodico. In `lol/service/BraveryObservationTest.java`, fissare un'approvazione a cui segue una pubblicazione fallita.
- [ ] Registrare nel codice esistente esecuzioni, durata, errori e prossimo tick Chronos quando disponibile. Per Bravery misurare generazioni per modalità, approvazioni, rifiuti ed errori.
- [ ] Estendere le dashboard del task 8 con pagine LoL, Discord/Audio, Applicazione e Infrastruttura. Aggiungere regole per i segnali introdotti dai task 9–12.
- [ ] Verificare con `mvn test`, `promtool check rules`, fixture delle regole con `promtool test rules` e import delle dashboard sul Grafana di prova. Partire da soglie misurate; finestra di 5 minuti per stallo e 50% di calo rispetto al baseline sono ipotesi da calibrare.

### 13. Tracing correlato e pilot Tempo · dopo il P0

**File** — `lol/queue/Router.java`, `lol/queue/Registry.java`, `spring/controller/lol/LolController.java`, confine HTTP e callback monitorati sopra. Riutilizzare l’agent e la propagazione del contesto OpenTelemetry verificati nel task 6. Nel checkout Iodid identificare l'entry point SvelteKit server e il client BeeBot prima della modifica. In `ops/observability/` versionare setup del pilot, dopo verifica delle versioni installate.

**Dipendenze** — Task 6 per il contesto, gli span BeeBot e la correlazione. Questo task estende il percorso a SvelteKit, attiva il pilot con Tempo e verifica il collegamento in Grafana.

- [ ] Fissare con test che due richieste concorrenti sullo stesso refresh generano un'esecuzione, che il contesto sopravvive al `202` e che il worker non eredita il contesto del job precedente.
- [ ] Riutilizzare il pilot agent e gli span semantici BeeBot del task 6. Collegare SvelteKit → BeeBot → job → Riot/Mongo/Redis, poi estendere a job notturni, tracking/rank, import, Bravery, Twitch→Discord e caricamenti audio. Per lavori lunghi produrre trace per fasi o gruppi di batch con link. Il browser è una fase successiva dopo verifica di runtime, origin e volume.
- [ ] Provare OTLP con Tempo locale se il budget disco lo permette. Misurare byte e span al secondo, memoria e occupazione locale. Ipotesi iniziale 5% per HTTP e retention 24 h. Campionamento esplicito per job principali, con granularità limitata. Alloy entra quando serve filtrare o fare tail sampling. Validare R2 solo con volume e costo noti. Loki è opzionale.
- [ ] Verificare con `mvn test` e trace end-to-end di successo, timeout e deduplica. Controllare attributi automatici, chiavi Redis, URI, errori e campi query per evitare dati personali. Collegare un exemplar al Tempo in Grafana dopo aver verificato export OpenMetrics e supporto della versione Prometheus.

## Fasi successive dopo i 13 task

- **Data Quality.** Audit on demand o schedulato con budget, campioni e checkpoint incrementali. Verificare consistenza fra match, timeline, `match_index`, aggregati, snapshot, checkpoint e R2. Esporre esiti, timestamp e dimensione del campione da ultimo snapshot. Testare mismatch e correzioni concorrenti su fixture. Le scansioni restano fuori dal percorso di scrape.
- **Metriche native Iodid/SvelteKit.** Strumentare origin HTTP e SSR, processo Node.js, event loop, GC, fetch verso BeeBot e cache applicative. Dashboards o datasource distinti per origin, Cloudflare edge e browser. Correlare con il task 13 dove disponibile. Verificare hit edge senza richiesta all'origin, SSR con fetch, e costo di strumenti abilitati/disabilitati.

## Lettura operativa

- Overview risponde a stato dei componenti, lavoro in corso, prossime schedulazioni e freschezza.
- Prometheus/Grafana risponde a quantità, latenza, saturazione, regressioni ed errori nel tempo. Lo status operativo risponde a PID, fase, unità, totale se noto, ultimo avanzamento ed esito.
- Tempo risponde a dove è finito il tempo di un'operazione campionata. I log conservano il contesto operativo degli esiti. Collegamenti Grafana→trace disponibili per campioni con exemplar.
- Prima della produzione verificare porte, versioni e accessi reali sulla VPS, accesso operativo al JSON e lettura delle metriche da eventuali client autorizzati. Per interrogare i dati dalla chat serve un'integrazione di sola lettura abilitata separatamente.

## Attivazione e rollback

- P0 in ambiente di prova, con BeeBot locale o canary, Redis/Mongo di prova e scrape loopback. Verificare i contratti REST/MCP contro le fixture del checkout di base. Per la VPS verificare prima versione di Prometheus, datasource Grafana, porta libera, retention e spazio effettivo.
- Attivare lo scrape prima di alert e dashboard. Registrare baseline di CPU, heap dopo GC, durata scrape, serie e disco. Tenere l'exporter disattivabile via YAML e le regole rimovibili in modo indipendente. In caso di regressione disabilitare exporter e agent separatamente, conservando i dati pubblicati.
- Provare il tracing sul runtime BeeBot prima di SvelteKit. Per Tempo verificare la versione installata, storage locale o a oggetti, OTLP, costo e disco. L'accesso da chat richiede un client privato di sola lettura abilitato separatamente.

## Riferimenti tecnici

- [Registry Prometheus Micrometer](https://docs.micrometer.io/micrometer/reference/implementations/prometheus)
- [Strumentazioni supportate dall'agent Java](https://opentelemetry.io/docs/zero-code/java/agent/supported-libraries/)
- [Storage di Tempo](https://grafana.com/docs/tempo/latest/reference-tempo-architecture/object-storage/) e [datasource Grafana](https://grafana.com/docs/grafana/latest/datasources/tempo/)
