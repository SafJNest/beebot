# BeeBot Observability

Questo piano sostituisce la sequenza originale a tredici task. BeeBot espone le decisioni applicative e lo stato dei suoi lavori. Gli exporter già presenti sulla VPS osservano host, processo, database, HTTP e rete. OpenTelemetry raccoglie le trace delle operazioni supportate. Grafana mette in relazione i segnali.

| Fase | Stato locale | Criterio di completamento |
| --- | --- | --- |
| 1. Rimuovere il monitoraggio infrastrutturale duplicato | Implementata | Rimossi sampler, modelli e OSHI. Una lettura di status usa gli aggregati LoL aggiornati da Chronos. |
| 2. Ridurre la strumentazione di Redis e database | Implementata | Cache semantica, fallback Mongo e pool Hikari nativo. Il vecchio Task 5 MongoDB è annullato. |
| 3. Configurare OpenTelemetry Java Agent | Configurazione e propagazione verificate in locale | Verificare anche la catena reale SvelteKit, BeeBot, client Riot e JDBC MariaDB, e misurare il canary. |
| 4. Correlare trace e log | Log di accesso e correlazione implementati | Verificare i collegamenti nelle due direzioni tra log e Tempo, retention e perdita sotto carico. |
| 5. Strumentare le funzionalità BeeBot | HTTP, MCP, JDA, Twitch, comandi e audio strumentati | Verificare con i servizi reali. Completare i soli segnali mancanti con una fonte affidabile. |
| 6. Completare il progresso operativo dei job | Base consolidata e prime misure di dominio implementate | Affinare Champion per gruppi e pubblicazioni, tracking per esito dei match, Rank per esito del refresh. Calibrare i segnali di freshness. |
| 7. Collegare i segnali in Grafana | Dashboard importabile e istruzioni di correlazione | Validare i datasource, le query, le annotazioni, il collegamento al connettore Grafana e gli alert sui dati reali. |

## 1. Infrastruttura ed endpoint di status

- Eliminare `SystemMetricsSampler`, `MongoMetricsSampler`, `MongoCommandMonitor`, `MongoServerStatusSnapshot`, statistiche Redis globali, DTO dedicati, storici e OSHI.
- Mantenere `LeagueMetricsStore` aggiornato da Chronos, con cancellazione del refresh in shutdown. Le diagnostiche puntuali di indice, collection e chiavi restano operazioni esplicite.
- `GET /api/status` conserva `status`, `league`, `dispatchers`, `jobs`. I pannelli che leggevano `process`, `system`, `redis` e `mongo` migrano a Grafana. Il comando Discord `TrackerStatus` consuma `jobs`. CORS e mapping del percorso restano in uso. Cercare eventuali consumatori esterni dei campi rimossi prima del rilascio.
- Prometheus `up` copre la raggiungibilità dello scrape e Blackbox quella HTTP. Node Exporter, Process Exporter, Apache e Cloudflare Tunnel coprono risorse e traffico. Redis, MongoDB e MariaDB exporter coprono i server. BeeBot conserva i binder JVM, build info, configurazione Champion e Hikari.

## 2. Cache e database

- Mantenere `beebot_cache_lookups_total` per famiglia ed esito e `beebot_cache_mongo_fallbacks_total`. Distinguere unavailable, errori, invalidità, stale, bypass e hit negativi dove il servizio può determinarli.
- Il JSON invalido si misura nel punto di decodifica e lascia invariato il cooldown Redis. Restano valide le policy TTL, i ritorni del client e i percorsi di consistenza. Validare su cache fredda, calda, JSON non valido e indisponibilità usando i contratti correnti.
- Misurare i comandi e le dipendenze attraverso le trace agent e gli exporter server. Il pool Java MariaDB usa Hikari/Micrometer. Il vecchio Task 5, i timer manuali SQL e il monitoring custom MongoDB sono ritirati. Un eventuale binder pool MongoDB dipende da un'esigenza client concreta.

## 3. Agent e W3C Trace Context

- Usare Java Agent e API OpenTelemetry ufficiali. In BeeBot, esportare le trace via OTLP con metriche e log OTLP disattivati. Micrometer resta la fonte delle metriche applicative.
- Verificare Tomcat e MCP, Jedis, MongoDB, JDBC, Java HttpClient, transport `HttpURLConnection` usato da R4J, executor e virtual thread. Il Registry cattura e ripristina il contesto ufficiale nel worker o nel callback di coda, anche dopo HTTP 202. L'eventuale trace di un lavoro deduplicato appartiene all'esecuzione originaria. Le nuove richieste possono referenziare lo stesso PID.
- Prima della produzione verificare la propagazione dall'origin SvelteKit e gli attributi prodotti dalle versioni effettive. Le chiamate JDBC H2 in locale validano il meccanismo JDBC, mentre MariaDB e Riot reali richiedono un canary. Baggage, route grezze, nomi arbitrari, parametri, query e dati personali restano fuori dai segnali inviati a Grafana. Usare il percorso OTLP privato con redazione.

## 4. Log delle richieste

- Un record strutturato per completamento HTTP/MCP, con timestamp, metodo, route normalizzata, status, esito e durata. Aggiungere Trace ID quando presente, tool e primo job associabile quando disponibili. Il log è indipendente dallo scrape e dal sampling. Conservare il dettaglio dei singoli eventi nelle trace.
- Usare il logger accessi esistente in Logback con coda asincrona limitata e rotazione per spazio. La coda può scartare sotto saturazione. Misurare le perdite e la rotazione al canary. Correlare i log applicativi via MDC dell'agent. Nessun ID di richiesta, trace o job diventa label Prometheus o Loki.
- In Grafana configurare dal log un link a Tempo per Trace ID e da Tempo la ricerca dei log BeeBot. Per le richieste escluse dal sampling, il log rimane disponibile.

## 5. Funzionalità interne

- JDA espone guild, utenti in cache, gateway connesso, ping e voice. I callback Chewtils registrano la durata del dispatcher di comandi prefix e slash e il suo esito. Le operazioni Discord partite con callback asincroni hanno il loro lifecycle, fuori dal timer del dispatcher.
- Twitch misura lo stato del socket nativo visto dal client, stream-online ricevuti e invii Discord riusciti o falliti. Il totale delle subscription richiede una fonte già disponibile che rappresenti l'intera popolazione.
- L'audio misura player attivi, playback iniziati, errori osservabili e durata ed esito dei trasferimenti R2 del suono. La voce usa il gauge JDA. I contatori e timer vivono nei callback esistenti.
- HTTP e MCP mantengono rate, in-flight, status/esiti, timeout e istogrammi aggregabili. Per Bravery, Chronos e altre integrazioni, aggiungere direttamente solo misure applicative utili dopo aver identificato un confine reale per ciascun esito.

## 6. Job e scheduler

- Preservare parent/child, deduplica, retry, cancellazioni, esito funzionale separato, attese e reale occupazione dei worker. Esporre stato e dettaglio via `/ops` autenticato e privato. Ogni PID è associato all'ID dell'istanza. Le risposte sono limitate e distinguono troncamento da dettaglio eliminato.
- Champion distingue code lavorate, gruppi di filtri in batch, partite del batch d'input, letture fisiche ripetute e timeline preparate. Il totale del batch viene dagli ID selezionati. Un totale per coda o refresh richiede un piano sugli stessi filtri e snapshot, con costo di preparazione misurato. Le letture fisiche restano conteggi prive di denominatore; percentuale ed ETA appaiono soltanto per progressi con totale e rate significativi. Estendere a pubblicazione effettiva dei filtri e alle fasi della pipeline.
- Tracking conta i summoner selezionati nel ciclo globale e per regione. Un summoner elaborato indica un tentativo concluso, che può avere un esito negativo. Misurare separatamente partite scoperte, presenti e inserite nel percorso che conosce l'esito reale.
- Rank distingue regione, queue, tier e fase. Il denominatore high elo è la dimensione della risposta selezionata. Per la paginazione mostrare pagina in corso, ultimo checkpoint salvato e tentativi fisici separati dalle entry consolidate.
- I controlli di consistenza fra match, timeline, `match_index`, aggregati, snapshot, checkpoint e R2 sono attività esplicite e successive. Usare il timestamp della pubblicazione riuscita per freshness quando il dominio lo rende disponibile. Gli scrape leggono snapshot in memoria.

## 7. Grafana, canary e rollback

Usare la [dashboard BeeBot origin](../../../ops/observability/grafana/beebot-origin.json) e il [contratto delle metriche](../../../ops/observability/metrics.md). Tenere overview infrastrutturale, metriche BeeBot origin e segnali Cloudflare in dashboard o pannelli riconoscibili. Trace e log usano i datasource Tempo e Loki, separati da Prometheus. Successivamente strumentare HTTP/SSR, Node, event loop, GC, fetch e cache nell'origin SvelteKit. I livelli edge e browser mantengono misure proprie.

Nel canary autorizzato usare una singola istanza BeeBot. Confrontare carico e mix equivalenti con agent ed exporter attivi e disattivi. Leggere CPU del processo, latenza e throughput separatamente e misurare il budget di ogni segnale.

| Segnale | Soglia iniziale proposta per il canary |
| --- | --- |
| Scrape BeeBot a 10 s | P95 < 200 ms, timeout 2 s, < 1 MiB per scrape |
| Cardinalità | < 10.000 serie attive BeeBot con catalogo HTTP/MCP e comandi coperto |
| Processo | CPU +3% relativo, throughput −3%, P95 +5% a carico comparabile, heap post-GC +64 MiB |
| Access log | Archivio locale circa 60 MiB, coda 1.024 eventi, perdita < 0,1% misurata contro completamenti |
| Trace | Sampling iniziale 5% per trace radice, coda agent 2.048 span e timeout export 5 s. Verificare volume e record scartati. Definire quota e retention Tempo sul disco reale prima dell'attivazione. |

Queste soglie vanno verificate con MariaDB reale, traffico edge autorizzato e tutti i cataloghi usati per il dimensionamento. L'overhead storico del P95 HTTP (+63,2%, circa 1,4 ms) e il microbenchmark H2 sono dati locali pre-revisione. Verificare funzionamento, uso di risorse e perdita di telemetria anche con collector, Prometheus o Grafana indisponibili.

Per il rollback disattivare separatamente il listener via YAML, l'agent tramite le JVM flags, e la raccolta log/datasource a livello operativo. Commit, merge, VPS e deploy richiedono autorizzazione esplicita.

## Evidenza locale

La build Maven ha ricompilato 508 sorgenti Java. La prova isolata ha usato
Tomcat, Redis 7.4.2, MongoDB 8.2, H2 e un ricevitore OTLP su loopback. Ha
verificato la lettura Redis dopo un JSON invalido, l'ingresso MCP, il Trace ID
della richiesta 202 fino al worker, il file di accesso caricato da BotLogger,
le risposte operative autenticate e lo scrape HTTP/MCP con 62 campioni.
Promtool ha validato le 20 espressioni PromQL della dashboard e dell'annotazione.
Il canary resta la verifica di cardinalità, latenza, CPU, throughput, MariaDB,
Cloudflare edge e collegamento effettivo Grafana–Tempo/Loki.
