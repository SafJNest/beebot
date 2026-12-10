# BeeBot Observability Implementation Plan

> **For agentic workers:** Use superpowers:executing-plans for sequential execution. Each task has a verification gate. Each release stays separable for review and rollback. Commit and deployment require explicit authorization.

**Obiettivo** — Capire che cosa sta facendo BeeBot, quanto lavoro resta, dove spende tempo e se Iodid serve dati freschi.

**Architettura** — I moduli applicativi possiedono il proprio stato e i propri esiti. `com.safjnest.observability` integra Micrometer, salute dei componenti e OpenTelemetry. Status operativo, Prometheus e log leggono i dati dagli stessi punti di raccolta. Grafana unisce metriche e trace.

**Stack** — Java 25 come target Maven, Spring MVC, Tomcat embedded, Micrometer Prometheus, OpenTelemetry W3C/OTLP, Prometheus, Grafana e Tempo per il pilot.

**Specifica** — Proposta Champion, tracking e rank nella conversazione. Estensioni [connettori e tracing](https://chatgpt.com/library?file_id=libfile_e2cd885ecc388191a257fab857732ac8&account_id=personal) e [audio, MCP e infrastruttura](https://chatgpt.com/library?file_id=libfile_adb7d1777ecc81918f612eca513ebecd&account_id=personal). Include il requisito P0 successivo su database, cache e lifecycle HTTP. Le decisioni di questo piano risolvono le differenze tra le tre proposte. Baseline BeeBot `main` a `9324bf2b`.

## Contratti comuni

- Exporter `GET /metrics` su listener di management configurabile in `Settings`, bind `127.0.0.1` per installazione sulla stessa VPS. Primo scrape ogni 10 s. Scrape di soli snapshot e contatori residenti in memoria.
- Metriche applicative prefissate `beebot_`, secondi e byte come unità base. Label con domini chiusi per componente, operazione, queue, regione, tier, fase ed esito dove pertinenti. Patch attiva nel pannello freshness. Escludere ID individuali, URL concreti, chiavi dei filtri, dettagli degli errori, payload e segreti dalle serie. In trace e log strutturati ammettere ID tecnici di correlazione e rimuovere payload, token, indirizzi di contatto, PUUID e dettagli personali.
- Stato salute `UP`, `DEGRADED`, `DOWN`, `DISABLED`, `UNKNOWN`. Conservare orario ultima osservazione, ultimo successo e fallimenti consecutivi. Un'integrazione a traffico sporadico richiede un segnale di disponibilità indipendente dall'ultimo evento. Eventuali probe sono a bassa frequenza, con timeout, fuori dallo scrape.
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
| Disco e Request History | ≤ 512 MiB di telemetria locale BeeBot. History JSONL a rotazione, ≤ 128 MiB totali o 7 giorni, al primo limite raggiunto. |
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
5. Silenzio Twitch e silenzio audio hanno significati diversi da disconnessione o underrun. Conservare entrambi i casi nelle verifiche dei task 10 e 11.

## Sequenza e responsabilità

| Rilascio | Task | Gate |
| --- | --- | --- |
| P0, base | 1–3 | Scrape locale, applicazione avviabile senza exporter, HTTP e scheduler con conteggi riconciliati. |
| P0, percorso richiesta | 4–6 | Cache fredda/calda, errori Redis isolati, query Mongo attribuite e trace del job oltre il 202. |
| P0, Iodid e Grafana | 7–8 | Champion e freshness verificati su una run controllata. Dashboard e alert riproducibili. |
| P1/P2, copertura operativa | 9–12 | Test per modulo e rilascio incrementale a parità di comportamento. |
| Pilot tracing | 13 | Dipende dal task 6. Può partire dopo il P0 mentre si completa la copertura operativa. |

Percorsi Java relativi a `src/main/java/com/safjnest`. Aggiungere i test sotto `src/test/java/com/safjnest` nei package indicati. Ogni task ha un gate autonomo. Rieseguire i test di baseline prima di aprire il diff successivo. Tenere configurazioni Grafana, Prometheus e procedure operative sotto `ops/observability/`. Evitare nuovi owner dello stato e centralizzare solo raccolta, export e correlazione.

### 1. Exporter locale, salute, JVM, pool e dati di deploy · P0

**File** — `pom.xml`, `App.java`, `config/Settings.java`, `beebot.example.yml`, `docs/configuration.md`, `database/sql/DatabaseHandler.java`, `database/nosql/MongoDB.java`. Creare `observability/Observability.java` e `observability/health/ComponentHealth.java` e `observability/metrics/MariaDbMetrics.java`. Per leggere le dimensioni effettive, usare le costanti di `MongoDB` e il getter in `ChampionService`. Usare `database/sql/AbstractDB.java` per timings al confine JDBC condiviso e `ops/observability/metrics.md` per il contratto.

**Interfacce** — `Observability.start(Settings.Runtime runtime)`, `Observability.close()`, `Observability.registry()` restituisce `MeterRegistry`; `ComponentHealth.snapshot()` restituisce stato, `observedAt`, `lastSuccessAt` e `consecutiveFailures` per componente. `runtime.observability.metricsPort` assente o a zero disabilita il listener. Il bind resta su loopback. Registry no-op nei test non osservati e se l'exporter non parte.

- [x] In `observability/ObservabilityTest.java`, fissare bind loopback, scrape con contatore noto, stato iniziale `UNKNOWN` e transizione a `DISABLED` esplicita.
- [x] Collegare il registry all'avvio e allo shutdown di BeeBot, aggiungere binder JVM e Hikari. I task 4 e 5 possiedono il monitoraggio dei driver Redis e Mongo. Hikari espone capacità, active, idle, pending, acquisizione e timeout. MariaDB espone inoltre durata query e transazioni nei punti d'accesso esistenti. Per Mongo distinguere checkout pool, operazione client e metriche server già disponibili.
- [x] Pubblicare `beebot_build_info` con versione build, commit Git e Java, e `beebot_start_time_seconds`. Esporre gauge per timeline worker, batch effettivi match/eventi/filtri/delta e strategia parser. Verificare che questi attributi non siano tag globali e predisporre nel contratto una query per annotazioni Grafana di avvio/deploy. Separare riavvio e cambio commit.
- [x] Verificare con `mvn test`, scrape locale e uno scenario di pool occupato. Il limite configurato Hikari di 500 è capacità nominale. Il dashboard deve mostrare separatamente le connessioni realmente aperte. Verificare che un errore del listener lasci avviare BeeBot.

**Verifica Task 1** — Il package Maven locale include 8 test di osservabilità, con chiusura del registry, bind fallito, riapertura sulla stessa porta e scrape ripetuti senza acquisizioni SQL aggiuntive. L'evidenza health oltre 60 s passa a UNKNOWN, mentre last success resta disponibile. Il microbenchmark H2 resta locale. Il canary sulla VPS e la verifica con MariaDB reale sono documentati in `docs/configuration.md` come sostituzione a istanza singola.

### 2. HTTP, MCP e autenticazione · P0

**File** — `spring/SpringServer.java`, `spring/config/AuthFilter.java`, `spring/config/LolBearerAuthFilter.java`, `spring/mcp/IodidMcpServlet.java`, `spring/controller/beebot/DiscordAuthController.java` e `spring/controller/lol/LolApiResponses.java`. Creare `observability/metrics/HttpObservationFilter.java`, `McpMetrics.java` e `RequestObservation.java` nello stesso package.

**Interfacce** — `HttpObservationFilter(MeterRegistry)` integra Servlet; `McpMetrics(MeterRegistry)` riceve metodo/tool da catalogo, durata, byte, versione normalizzata ed esito di protocollo o esecuzione.

- [x] In `spring/HttpObservationFilterTest.java`, fissare route parametrica, 401 e dispatch async concluso una volta. In `spring/mcp/IodidMcpObservationTest.java`, fissare errore JSON-RPC su HTTP 200 e rifiuto a pool pieno.
- [x] Montare il filtro sul contesto applicativo prima di auth e CORS. Misurare volume, in-flight, durata end-to-end, status, timeout e cancellazioni distinguibili lato server. Chiudere alla fine della risposta anche su ASYNC o ERROR, con guardia di completamento una sola volta. Aggiungere payload byte osservati quando misurabili senza buffering, timer controller facoltativo e connessioni Tomcat come metrica separata. Registrare 401/403, esiti autenticazione e sessioni create/logout e sessioni non valide quando osservate. Contare per MCP versione, metodo, tool, ready/partial, timeout, busy, rate limit ed errori. Il pool MCP usa `SynchronousQueue`: pannello con worker attivi/capacità e rifiuti.
- [x] Eseguire `mvn -Dtest=HttpObservationFilterTest,IodidMcpObservationTest test` e `mvn test`. Ripetere con chiamate locali a route MVC, risposta async, 404 e MCP. La tabella HTTP usa template e fallback fissi. Distinguere tempi di origin da quelli del browser/CDN.

**Verifica Task 2** — Package Maven con 21 test riusciti. Tomcat embedded verifica completamento singolo, async ripetuto e redispatch immediato con timeout. Le richieste simulate mantengono le intestazioni di autenticazione, CORS e cache origin. MCP espone codice funzionale, deadline e saturazione indipendentemente da HTTP 200. Campioni e overhead locali in `ops/observability/metrics.md`.

### 3. Scheduler, lifecycle e progresso condiviso · P0

**File** — `lol/queue/job/Job.java`, `lol/queue/Registry.java`, `lol/queue/Router.java`, `lol/queue/worker/JobWorker.java`, `lol/queue/scheduler/AbstractScheduler.java`, `status/StatusService.java`. Creare `lol/queue/job/ProgressUnit.java`, `WorkProgress.java` nello stesso package e `observability/metrics/JobMetrics.java`.

**Interfacce** — `Job.setWorkProgress(ProgressScope scope, ProgressUnit unit, long current, Long total)` aggiorna uno snapshot immutabile per coppia scope/unità. `Job.workProgress()` restituisce `Map<ProgressKey, WorkProgress>`, con `ProgressKey(ProgressScope scope, ProgressUnit unit)`. `WorkProgress(long current, Long total)` usa totale nullable. Lo scope identifica gerarchia globale, queue, gruppo e batch, e conserva regione/tier se pertinenti. Aggiornare in modo atomico per chiave, conservando contemporaneamente gli scope attivi e limitando la memoria dei batch conclusi. Il registro conserva l'ultimo avanzamento utile, esito di esecuzione ed esito del lavoro, anche con figli o callback. Il dettaglio è disponibile sul listener operativo loopback autenticato, `GET /ops/jobs/{pid}`, con query obbligatoria `instanceId` e 404 per PID non disponibile o istanza diversa. Lo status esistente mantiene il proprio contratto.

- [x] In `lol/queue/RegistryObservationTest.java`, fissare due submission sullo stesso lavoro, un solo completamento esecutivo e un incremento deduplica. Fissare anche parent in attesa, totale ignoto, terminale con item fallito e avanzamento utile propagato dal figlio. Aggiornare scope globali, queue, gruppi e batch concorrenti con la stessa unità e verificare che nessun valore venga sovrascritto.
- [x] Integrare snapshot, timer dalla coda al primo avvio, priorità, retry, deduplica, esiti, capacità, depth e worker occupati. Il gauge di occupazione viene da `JobWorker`, con unità e scope tipizzati in memoria. Assegnare la fase corrente con valori fissi, mantenendo batch e filtri fuori dalle label. Esporre game elaborati/totali, percentuale con denominatore noto e positivo, throughput su finestra osservata, trascorso ed ETA solo a ritmo positivo e per il medesimo scope. Includere la fase effettiva per scope.
- [x] Aggiungere `GET /ops/summary` con risposta leggera e `GET /ops/jobs`, `/ops/jobs/{pid}`, `/ops/scheduler`, `/ops/health`, `/ops/freshness`, `/ops/errors`. Accesso amministrativo autenticato di sola lettura, credenziali dedicate, limiti su liste e errori sanitizzati. Il summary contiene l’identità dell’istanza per la consultazione dei dettagli. Verificare 401 senza credenziale, 200 autorizzato e 405 per mutazioni. Per la consultazione da ChatGPT predisporre un MCP amministrativo separato con soli tool di lettura, usando gli stessi handler applicativi e un trasporto privato autenticato. Lasciare intatto il MCP pubblico. Freshness ed errori possono partire come UNKNOWN/vuoti fino ai task 6–7.
- [x] Eseguire `mvn -Dtest=RegistryObservationTest test` e `mvn test`. Verificare che un parent in attesa dei figli non occupi un worker già rilasciato e che gli endpoint pubblici conservino JSON e status.

**Verifica Task 3** — Package Maven riuscito con 28 test. Coperti concorrenza, deduplica, cancellazione, callback fallita, attese legittime, progresso multidimensionale, risultati parziali e azzeramento delle metriche live. API e MCP amministrativi verificati in loopback. Il replay completo del catalogo HTTP/MCP e il controllo promtool sono nel contratto metriche. Canary, MariaDB reale e verifica Cloudflare edge restano aperti.

**Revisione prima del Task 4** — Le API amministrative REST restano disponibili con un executor dedicato. Il trasporto MCP amministrativo è rimandato e il protocollo condiviso resta nel MCP pubblico. Lo storico operativo è raccolto solo con exporter e credenziale operativa abilitati.

### 4. Redis e semantica della cache · P0

**File** — `database/redis/RedisClient.java`, `RedisKey.java` nello stesso package e chiamanti verificati nella matrice sotto. Creare `observability/metrics/CacheMetrics.java`.

**Interfacce** — Le API Redis esistenti conservano ritorni null, false, mappe e gestione degli errori. Aggiungere ingressi tipizzati `get(RedisKey, Class<T>, Object...)` e `get(RedisKey, TypeReference<T>, Object...)` per le risorse auditate. MGET e delete batch ricevono la famiglia quando il chiamante la conosce. Gli ingressi legacy con stringhe restano compatibili e usano una famiglia dichiarata o `other`. Separare esiti del comando e decisioni applicative della cache.

- [ ] In `database/redis/RedisClientObservationTest.java`, fissare JSON invalido seguito da GET valido immediato, MGET misto con gli stessi ritorni del codice attuale, pool in errore e assenza accertata. Verificare TTL a 60 s, eccezione al valore dichiarato e valore zero. Aggiungere casi stale e negative hit ai test dei rispettivi owner.
- [ ] **RedisClient.** Misurare GET, SET, MGET, DELETE, pipeline, sorted set, invalidazioni e scadenze. Separare durata acquisizione, esecuzione comando e JSON encode/decode. Distinguere connessione, acquisizione/pool, comando e deserializzazione anche se il client restituisce il fallback storico. Nei GET tipizzati e MGET il decode avviene oggi dentro il catch che chiama `markUnavailable()`. Isolarlo e verificare che `INVALID` non apra il cooldown di 30 s. Registrare `MISS` solo per assenza accertata. `UNAVAILABLE` indica accesso impedito da indisponibilità o cooldown. `ERROR` conserva la causa normalizzata del fallimento. Classificare `STALE`, `BYPASS` e `NEGATIVE_HIT` nei livelli che conoscono freshness, percorso e marker negativi. Non contare il risultato raw e quello finale due volte nei pannelli.
- [ ] **Pool e TTL Redis.** Esporre active, idle, waiting, capacità e tempo di acquisizione JedisPool. Misurare byte e latenza per operazione e famiglia. Osservare il TTL realmente passato al comando, distinguendo persistente/scadenza e applicazione o rinnovo. Misurare TTL residuo solo nei percorsi che lo leggono già o nelle prove, senza aggiungere una richiesta per ogni hit. Verificare storico Git, eccezioni nell'enum e override espliciti. `TEMPORARY_CACHE_TTL_SECONDS` compare in `e9bf1585`. Il messaggio del commit non ne spiega la motivazione. Conservare la policy dei 60 s e fissare in test casi con TTL dichiarato, override e valore zero.
- [ ] Eseguire `mvn -Dtest=RedisClientObservationTest test` e `mvn test`. Su Redis di prova riconciliare comandi, fallback e byte misurati. Lasciare capacità, query, policy TTL e server invariati.

### 5. MongoDB, command e pool monitoring · P0

**File** — `database/nosql/MongoDB.java`, `MongoCommandMonitor.java` nello stesso package, `status/MongoMetricsSampler.java`. Creare `observability/metrics/MongoMetrics.java`.

**Interfacce** — `MongoCommandMonitor.listener()` resta il punto d'ingresso delle metriche command, previa rimozione dei payload esportabili. Aggiungere `MongoMetrics.poolListener(MeterRegistry)` con ritorno `ConnectionPoolListener`. `getMore` conta come comando del cursor, mentre il lavoro logico applicativo si annota al suo confine.

- [ ] In `database/nosql/MongoClientObservationTest.java`, fissare find riuscito e fallito, checkout e attesa pool, timeout, getMore, rimozione del comando pendente dopo l'esito e assenza del filtro BSON negli snapshot. Verificare che lo scrape non generi query.
- [ ] **MongoClient Java.** Collegare un solo percorso di command monitoring e il listener del pool in `MongoClientSettings`. `MongoCommandMonitor` è già presente ma il builder attuale non lo registra. Riutilizzare solo le parti che non conservano filtri, valori BSON o dati personali. Esporre command count, durata, errori, timeout, checkout e attesa pool per categorie osservabili, con collection a dominio chiuso. Misurare `getMore`, chiusure ed errori dei cursori quando osservabili. Validazione freshness e recupero dei dati si distinguono negli span applicativi. I listener raccolgono aggregati; l'agent produce gli span driver quando supportato. Evitare profiling globale e duplicati.
- [ ] Eseguire `mvn -Dtest=MongoClientObservationTest test` e `mvn test`. Su Mongo di prova verificare separatamente contatori server già presenti, operazione client e attesa pool. Tenere profiling e configurazione del server intatti.

### 6. Request lifecycle, correlazione e audit dei percorsi · P0

**File** — `spring/SpringServer.java`, `spring/config/LolApiConfig.java`, `spring/mcp/IodidMcpServlet.java`, `lol/queue/Router.java`, `lol/queue/Registry.java`, `lol/queue/worker/JobWorker.java` e servizi della matrice. Creare `observability/tracing/RequestObservation.java` e `JobTracing.java`. Salvare l'audit in `ops/observability/cache-paths.md`.

**Interfacce** — Il filtro del task 2 possiede lo scope HTTP e lo chiude una volta. Catturare `io.opentelemetry.context.Context` al submit, aprire uno scope per l'esecuzione reale del job e ripristinarlo anche su errore. Registrare il legame al job condiviso dal follower. Request History produce un record strutturato per ogni completamento HTTP/MCP, indipendentemente dal sampling OTel, includendo il lavoro fino al termine della risposta.

- [ ] In `spring/RequestObservationTest.java` usare exporter OTel in memoria e fissare 401, MVC/MCP, async, eccezione e 202 seguito da job. Verificare due richieste concorrenti sullo stesso refresh, una sola esecuzione e nessun contesto residuo sul worker seguente.
- [ ] **Lifecycle HTTP e job.** Registrare il confine servlet prima di auth/CORS, fuori dal listener `/metrics`. Riutilizzare il filtro del task 2 per MVC e MCP, con un solo riepilogo al completamento anche su redispatch e timeout. Propagare W3C Trace Context attraverso HTTP, executor, virtual thread, `CompletableFuture` e scheduler. Usare l'agent per servlet, client HTTP e driver supportati. Aggiungere span manuali per lookup, validazione, fallback, fill, serializzazione reale MVC/MCP e chiamate esterne dove manca il significato applicativo. Correlare `trace_id` e `request_id` nei log. Generare il request ID al confine BeeBot e conservarlo per tutta la richiesta, senza modificare il contratto di risposta. Disattivare export metriche duplicato dell'agent e verificare gli span sottostanti prima di aggiungerne di manuali. Produrre un record Request History con request ID, trace ID se valido, route normalizzata e tool da catalogo, durata, status HTTP, esito funzionale, contatori Mongo/Redis/Riot, esiti cache e riferimenti ai job effettivi. Una richiesta MCP produce un record HTTP con sezione tool. Scrivere JSONL tramite coda limitata con offerta non bloccante, rotazione e retention secondo budget. Esporre depth e record scartati per causa (coda, dimensione, I/O); sanificare prima di accodare. Ultimi errori operativi da buffer limitato, accessibili solo all'interfaccia amministrativa.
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
| `beebot_cache_lookup_total{resource,outcome}` | Una decisione applicativa per lookup. Hit rate `HIT / (HIT + MISS)`. Negative hit, bypass, stale, invalid e indisponibilità restano leggibili a parte. |
| `beebot_cache_lookup_duration_seconds` | Latenza per risorsa ed esito applicativo. |
| `beebot_cache_invalidations_total` | Famiglia ed esito dell'invalidazione. |
| `beebot_redis_command_duration_seconds` e `beebot_mongo_command_duration_seconds` | Latenze client distinte dal checkout pool. Redis indica comando e famiglia, Mongo comando e collection controllata. |
| `beebot_http_mongo_commands` | Distribuzione dei comandi per richiesta completata e route, distinguendo validazione e recupero quando attribuibili. Include anche richieste senza span campionato. |
| `beebot_workers_active`, `beebot_workers_capacity`, `beebot_queue_pending` | Occupazione, capacità e coda per worker/route controllata. |
| `beebot_champion_matches_processed_total`, `beebot_champion_event_bytes_total`, `beebot_last_success_timestamp_seconds` | Carico fisico e freshness a livello di pubblicazione. |

- [ ] Scrivere fixture per alert di scrape, stallo per fase, backlog, freshness, pressione heap, qualità timeline e pool. Inserire le regole Riot 429 e connettori insieme ai task che forniscono i rispettivi segnali.
- [ ] Importare dashboard con datasource parametrico. Overview mostra `UNKNOWN` senza campioni, distingue `DISABLED` e segnala i dati vecchi. Cache Intelligence mostra hit rate e latenza per risorsa, query Mongo per request, errori, invalidazioni e stato pool. Lavoro dopo la risposta resta attribuito al job.
- [ ] Eseguire `promtool check rules`, `promtool test rules` e import in Grafana di prova. Partire da scrape 10 s. Misurare durata scrape, serie attive, CPU e disco prima di promuovere. Verificare stop/riavvio, staleness e dataset senza traffico. Mantenere soglie di 5 minuti e calo del 50% come ipotesi da calibrare su carichi comparabili.

### 9. Tracking, rank, import, profile, Riot e Data Dragon · P1

**File** — `lol/tracker/Tracker.java`, `lol/service/RankService.java`, `lol/service/SummonerService.java`, `lol/service/MatchService.java`, `lol/service/StaticDataService.java`, `lol/queue/scheduler/RiotScheduler.java` e confine HTTP effettivo usato da R4J. Creare `observability/metrics/TrackingMetrics.java`, `RankMetrics.java` e `RiotMetrics.java` nello stesso package.

**Interfacce** — Progressi riusano `Job.setWorkProgress`. Gli esiti inserito e già presente si derivano dall'operazione Mongo che vince l'upsert. Le metriche Riot distinguono chiamata logica e tentativi effettivamente osservabili.

- [ ] In `lol/service/RankObservationTest.java`, fissare high elo con entry fallita e pagina ripetuta dallo stesso checkpoint. In `lol/tracker/TrackingObservationTest.java`, fissare due summoner che incontrano lo stesso match con due esiti account e un solo inserimento effettivo.
- [ ] Raccogliere selezionati, elaborati e saltati per regione, candidati match, scaricati, inseriti, duplicati e mancanti. Per tracking esporre summoner elaborati/selezionati per regione e fase effettiva. Per high elo usare le entry selezionate per refresh/queue/regione/tier, con fasi fetch, persistenza e attesa tracker distinte. Per il paginato mantenere il denominatore ignoto finché non è accertato. I totali del database non entrano nel progresso del sottoinsieme. Per pagine usare pagina, entry e checkpoint. Per profili e import osservare job, esiti e durata. Aggiungere richieste Riot per operazione e routing region, 429/timeout/retry, latenza e rate limit quando disponibile. Per Data Dragon registrare versione attiva nello status e ultimo refresh riuscito.
- [ ] Verificare con `mvn test` e import controllato con record esistente. Provare una regione in pausa per tracker e un 429 simulato. Il checkpoint avanza dopo persistenza riuscita.

### 10. Discord e Twitch · P1

**File** — `bot/Bot.java`, `bot/events/CommandEventHandler.java`, handler delle interazioni esistenti, `utils/twitch/TwitchClient.java`, `utils/twitch/TwitchEventsHandler.java`. Creare `observability/metrics/DiscordMetrics.java` e `TwitchMetrics.java`.

**Interfacce** — Riutilizzare `ComponentHealth`. Raccogliere esiti di comandi/interazioni al termine del lavoro e consegne Twitch al completamento del callback Discord. Memorizzare l'ultimo inventario verificato da Helix fuori dallo scrape.

- [ ] In `utils/twitch/TwitchObservationTest.java`, fissare un invio accettato da `queue()` e poi fallito, un reconnect e un periodo senza eventi con socket connesso.
- [ ] Esportare Gateway, ping, reconnect/resume, guild, membri in cache, voice connections, cache JDA, interazioni e REST dove osservabile. Esporre stato socket e shard, streamer configurati, subscription enabled del conduit, data verifica, Helix, eventi, ricollegamenti e consegne per esito. Verificare visibilità del message ID prima di esportare il conteggio duplicati Twitch.
- [ ] Verificare con `mvn test` e ripetere in un ambiente Discord/Twitch di prova una consegna riuscita e una rifiutata. Ottenere l'inventario subscription da tutte le pagine.

### 11. Audio, soundboard, cache e R2 · P1

**File** — `bot/audio/PlayerManager.java`, `GuildMusicManager.java`, `TrackScheduler.java`, `AudioForwarder.java`, `AudioEffects.java`, `SoundFiles.java` nello stesso package, `sound/SoundService.java`, `bot/cache/CacheAdapter.java`, `database/R2.java`. Creare `observability/metrics/AudioMetrics.java`, `SoundMetrics.java` e `StorageMetrics.java` nello stesso package. Riutilizzare `CacheMetrics` del task 4 per le cache locali.

**Interfacce** — Aggregare frame e budget da 20 ms localmente. Registrare le durate campionate di mixing/Opus con distribuzione dedicata. Misurare il tempo di preparazione sul percorso effettivamente eseguito.

- [ ] In `bot/audio/AudioObservationTest.java`, fissare che pausa/silenzio non aumentano gli underrun, un frame atteso indisponibile li aumenta e un cache miss con file assente ha un esito distinto.
- [ ] Misurare connessioni vocali, player, coda, caricamenti per provider, playlist, play/pause/skip, fine/stuck, effetti sovrapposti, mixer/Opus e budget. Per soundboard contare richieste e avvii di playback, greet, upload, dimensioni, durata, file mancanti, fetch locale/R2/CDN, effetto e occupazione disco. Esporre hit/miss, load, eviction e invalidazioni per cache locale e operazioni R2 per famiglia. Redis e i perimetri semantici LoL sono coperti dal task 4. Per cold storage esporre byte prima/dopo compressione, oggetti scritti, letture cold e byte recuperati soltanto quando il workflow esegue davvero quel passaggio.
- [ ] Verificare con `mvn test` e riproduzione concorrente controllata. Confrontare CPU e latenza audio con metriche attive e disattive. Verificare il lifecycle degli effetti dopo fine naturale prima di proporre modifiche al rilascio dei player.

### 12. Chronos, Bravery, community e regole Grafana · P1/P2

**File** — `bot/Chronos.java`, chiamanti periodici in `App.java`, `lol/queue/scheduler/ComputeScheduler.java` e `lol/tracker/TrackerScheduler.java`, `lol/service/BraveryService.java`, `BraveryTrollService.java` nello stesso package, `lol/message/BraveryReviewHandler.java`, `spring/controller/beebot/SoundCommunityController.java`; regole e pannelli in `ops/observability/`.

**Interfacce** — Chiavi stabili per schedulazioni esplicitamente registrate. L'esito del tick Chronos misura esecuzione/inoltro. Il relativo job mantiene il proprio esito funzionale. Bravery registra pubblicazione verificata come evento distinto dalla moderazione.

- [ ] In `bot/ChronosObservationTest.java`, fissare un tick in ritardo e un errore periodico. In `lol/service/BraveryObservationTest.java`, fissare un'approvazione a cui segue una pubblicazione fallita.
- [ ] Esportare ultimo/prossimo tick, ritardo, durata, errori consecutivi e sovrapposizioni. Per Bravery esporre generazioni, modalità/engine, fallback, errori, pending, esiti e tempi review, notifica Discord e pubblicazione. Per community esporre volume ed esito di ricerca, voti, commenti, analytics e creazione soundboard.
- [ ] Estendere le dashboard del task 8 con pagine LoL, Discord/Audio, Applicazione e Infrastruttura. Aggiungere regole per i segnali introdotti dai task 9–12.
- [ ] Verificare con `mvn test`, `promtool check rules`, fixture delle regole con `promtool test rules` e import delle dashboard sul Grafana di prova. Partire da soglie misurate; finestra di 5 minuti per stallo e 50% di calo rispetto al baseline sono ipotesi da calibrare.

### 13. Tracing correlato e pilot Tempo · dopo il P0

**File** — `lol/queue/Router.java`, `lol/queue/Registry.java`, `spring/controller/lol/LolController.java`, confine HTTP e callback monitorati sopra. Riutilizzare `observability/tracing/JobTracing.java` del task 6. Nel checkout Iodid identificare l'entry point SvelteKit server e il client BeeBot prima della modifica. In `ops/observability/` versionare setup del pilot, dopo verifica delle versioni installate.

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
