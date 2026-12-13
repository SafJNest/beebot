# Piano di implementazione del bridge Redis LoL

**Obiettivo** — BeeGraph serve GraphQL leggendo MongoDB e Redis. Quando una richiesta richiede Riot, calcolo, ingestione o una mutazione, Beebot esegue il lavoro con gli owner attuali.

Riferimenti di partenza: Beebot `a037da80`, BeeGraph `5afe0eb`, inventario `beegraph/docs/beebot-api-coverage.md` e stato `beegraph/docs/summoner-match-status.md`. Il perimetro di parità è costituito dalle 32 route REST `/api/lol`. I nomi e le firme qui sotto sono proposte da implementare nei due repository.

## 1. Separare le identità degli aggregati dalle chiavi Redis

- [ ] Tracciare le chiamate a `RedisKey.of()` che arrivano alla persistenza. In `AggregateService.Scope` introdurre `aggregateId()` e `redisKey()`. L'ID MongoDB conserva il formato esatto attuale, con i vecchi pattern e il prefisso storico di produzione o test. La chiave Redis segue il namespace attivo.
- [ ] Usare `aggregateId()` per lock locali, `UNPUBLISHED`, scritture, letture e contatori MongoDB. Usare `redisKey()` per lettura, pubblicazione e invalidazione Redis. Il rebuild continua a validare l'`_id` MongoDB attraverso `aggregateId()`.
- [ ] In `ProfileRecordService.changedCountKeys` restituire scope tipizzati di `AggregateService`. In `ProfileAnalyticsRefresh` passare gli ID stabili a `MongoAnalytics.publishProfileRecords`, che cancella i conteggi MongoDB nella transazione di pubblicazione. Passare gli scope all'invalidazione che elimina anche le rispettive chiavi Redis. Verificare anche la pubblicazione su MongoDB standalone.
- [ ] Test mirato su un aggregato esistente. Con la stessa fixture `_id`, una modifica di rank aggiorna un solo documento MongoDB e pubblica la chiave Redis configurata. Il rebuild riconosce le fixture legacy. L'invalidazione di un record tocca i conteggi globali, regionali e champion previsti.

## 2. Attivare il namespace condiviso

| Risorsa | Nome proposto |
| --- | --- |
| ZSET posizione per divisione | `iodid:leaderboard:segment:RANKED_SOLO_5X5:GLOBAL:GOLD_IV` |
| Hash conteggi per divisione | `iodid:leaderboard:counts:RANKED_SOLO_5X5:GLOBAL` |
| Rank history, cache condivisa | `iodid:cache:rank-history:<routingRegion>:<shard>:<puuid>:<season>` |
| Cache con rappresentazioni diverse | `r4j:…`, `iodid:cache:projection:…` |
| Risultato live, incluse assenze confermate | `iodid:live:<shard>:<puuid>` |
| Richieste Pub/Sub e notifica live | `iodid:events:request`, `iodid:events:live-ready` |
| Stream dei comandi e stato leggibile | `iodid:commands`, `iodid:job:<jobId>` |

- [ ] Usare lo stesso `REDIS_URL` per BeeBot e BeeGraph nello stesso ambiente. Usare istanze Redis separate per produzione e canary. Conservare gli identificatori di metrica e i TTL effettivi. Per esempio il segmento ordinario di ranking oggi ha TTL effettivo di 60 secondi, e l'high elo viene reso persistente dal servizio.
- [ ] In BeeGraph centralizzare le chiavi in `src/core/cache/keys.ts`. Collegare `RankingLoader`, `RankHistoryLoader` ed `EntityCache` in `src/server.ts`. Testare Java e TypeScript con gli stessi casi di chiave e fixture. Mantenere il membro binario dello ZSET, la queue canonica e l'ordine degli argomenti. La cache a proiezioni di BeeGraph e i formati Riot di Beebot usano chiavi proprie.
- [ ] Cambiare insieme i due processi per ambiente. Lo svuotamento delle cache legacy è manuale. Warmup high elo e conteggi dal dato esistente, segmenti secondari su richiesta, cache ordinarie a domanda. Ricreare il registro dei segmenti e l'hash degli accessi perché contengono nomi completi di altre chiavi. Verificare memoria durante la coesistenza dei due namespace. Il rollback usa gli stessi ID MongoDB e ricostruisce le cache legacy interessate prima di fidarsi delle chiavi rimaste. La pulizia del vecchio prefisso viene dopo la verifica di rollback.

## 3. Portare live game e ranking sul bridge

- [ ] Usare `RedisEventKeys` per chiavi e canali, `LolEvents` per il contratto e `RedisEventHandler` per registrare i gestori. I metodi `…FromRedis` risiedono nei servizi LoL. Far partire il subscriber da `App` dopo `QueueHandler`, e chiuderlo prima degli scheduler. Usare una connessione dedicata per `SUBSCRIBE`, riconnessione con backoff e il pool esistente per GET/SET e publish. Il callback inoltra ai servizi e lascia liberi i thread di I/O per i messaggi successivi. In BeeGraph usare una connessione dedicata per il subscriber di `live-ready` e il client di comandi per il resto.
- [ ] Usare l'envelope `{ type, requestId, payload }`. Per i lavori impliciti, deduplicare sullo scope con finestre brevi in BeeGraph e chiavi di lavoro stabili in Beebot. Un publish riuscito indica solo che Redis ha ricevuto il comando. Un lookup resta riprovabile se manca il subscriber o se Beebot cade prima di eseguirlo. Ciascuna coppia di servizi comunica sulla propria istanza Redis.
- [ ] Per `live-game.lookup`, rendere disponibile da `SummonerService` un esito tipizzato che distingua partita presente, Spectator 404 su profilo noto, identità ignota e errore upstream. Conservare arricchimento e ingestion dei partecipanti. Beebot scrive lo snapshot Redis prima di pubblicare `live-ready` con la chiave del risultato. BeeGraph legge la cache, registra l'attesa, pubblica sul miss e rilegge alla notifica o alla scadenza del budget. Timeout iniziale proposto di 800 ms, con snapshot breve anche per il 404 Spectator confermato. Nessuna cache negativa su 429, 5xx o timeout.
- [ ] Per `leaderboard.ensure-index` aggiungere un ingresso a `LeaderboardService` per queue, scope e divisione. Riutilizzare rebuild, warmup e scala di priorità esistenti. Distinguere chiave mancante, segmenti noti vuoti (oggi il builder può scrivere una stringa vuota come sentinel) e membro assente da uno ZSET sano. Se manca solo l'hash dei conteggi, ripubblicare i conteggi. Un touch limitato nel tempo estende il TTL dei segmenti temporanei letti spesso. In caso di hit, Graphast calcola il ranking, con zero messaggi di lavoro. Nessuna risposta Pub/Sub per il ranking.
- [ ] Verificare concorrenza su uno stesso subject live e su `GLOBAL:GOLD_IV`, subscriber scollegato, notifica mancata con cache popolata, `NOT_IN_GAME` distinto da errore Riot, ranking regionale presente anche se quello globale manca. Rimuovere il fallback REST live da BeeGraph dopo la parità.

### Esempio Java del listener

La registrazione indica il servizio responsabile. L'handler pubblica lo snapshot live dopo che il servizio ha restituito l'esito.

```java
on(RedisEventKeys.LIVE_GAME_LOOKUP, this::onLiveGame);
on(RedisEventKeys.LEADERBOARD_ENSURE_INDEX, RedisEventHandler::onRanking);

private void onLiveGame(JsonNode data) {
    LeagueShard shard = shard(data);
    String puuid = LolEvents.required(data, "puuid");
    String key = RedisEventKeys.liveResult(shard, puuid);
    if (!RedisClient.exists(key))
        lookup(key, () -> SummonerService.getLiveGameFromRedis(puuid, shard)
            .thenAccept(game -> publishLiveGame(key, game)));
}
```

### Esempio TypeScript dal loader live

```ts
async function loadLiveGame(puuid: string, shard: Region): Promise<LiveGame> {
  const key = redisKeys.liveGame(shard, puuid);
  const cached = await liveResults.get(key);
  if (cached) return cached;

  const waiter = liveNotices.watch(key, 800);
  try {
    await events.publishOnce({
      type: "live-game.lookup",
      requestId: randomUUID(),
      payload: { shard, puuid },
    });
    await waiter.done;
    return (await liveResults.get(key)) ?? UNAVAILABLE;
  } finally {
    waiter.close();
  }
}
```

`watch` registra l'attesa su una subscription condivisa già aperta e `done` si risolve anche al timeout. `publishOnce` distingue un publish fallito da una richiesta già accodata localmente, e usa un timeout sul comando. L'adapter del loader traduce l'errore Redis in `UNAVAILABLE`. I nuovi miss ritentano dopo il cooldown breve, anche quando il primo publish è andato perso.

## 4. Aggiungere i miss risolvibili da Beebot

| Tipo | Beebot | Verifica di parità |
| --- | --- | --- |
| `summoner.resolve` | `SummonerService` cerca per PUUID oppure Riot ID e shard. Pubblica l'esito negativo solo dopo un 404 autorevole per l'identità richiesta. | Mongo hit e ricerca per prefisso vuota emettono zero eventi. Il polling passa da `PENDING` a `READY` o `NOT_FOUND`. Una query con il solo PUUID richiede uno shard determinabile o l'estensione del contratto. |
| `profile.hydrate` | Usa l'idratazione esistente per rank e mastery mancanti. | Una lista vuota o un giocatore unranked non scatena richieste ripetute. |
| `match.ensure` | Riusa `MatchService.queue` rendendo distinguibili persistenza riuscita, remake, Riot 404, indisponibilità e persistenza fallita. | Graphast prova prima le fonti leggibili. Verificare il contratto dell'archivio cold prima di interpretare i miss MongoDB dei match storici. |
| `profile-analytics.ensure` | `ComputeScheduler` riceve scope canonico e sezioni stats, activity, matchups e records; riconvalida la pubblicazione prima di accodare. | Una vecchia pubblicazione può accompagnare `refreshing`. Un cache miss con pubblicazione corrente si risolve dal DB. Un record set vuoto verificato resta `READY`. |
| `champion-analytics.ensure` | `ComputeScheduler.startChampionData` e matrice stats ricevono parti e filtri canonici. La tier list singola richiede la matrice quando serve. | Stats e build pubblicate indipendentemente, inclusa Arena. Bulk e facets parziali mantengono il comportamento di lettura. |

- [ ] Collegare i nuovi ingressi in `src/core/loaders/` e i campi di stato in `src/graph/` e `src/relations/` di BeeGraph. Pubblicare solo per campi selezionati. Per i risultati già persistiti, rileggere il dato autorevole. Per l'assenza confermata, conservare un marker con TTL, usando scope e normalizzazione condivisi. Timeout e 429 lasciano il lookup riprovabile.
- [ ] Verificare richieste simultanee, fallimenti Riot e recovery a processo riavviato. Conservare la differenza tra un errore infrastrutturale e la risposta valida senza risultati.

## 5. Portare le mutation e la lettura dello stato

- [ ] Esporre mutation per `profile.refresh`, `match-history.import`, `bravery.generate` e `bravery.submit`. Le mutation usano un `requestId` stabile sui retry anche dopo un timeout GraphQL. Usare lo stesso identificativo come `jobId`, nello scope del chiamante autorizzato. Su Redis eseguire insieme accettazione del comando e stato iniziale `QUEUED`, con una sola operazione atomica che riusa un job già registrato. Una query `job(id:)` legge gli snapshot `QUEUED`, `RUNNING`, `READY` o `FAILED` con eventuale progresso, riferimento al risultato o errore pubblico. Mappare il progresso esistente di `MatchService` senza coinvolgere `/ops/jobs`. Conservare il cooldown di 2 minuti del refresh.
- [ ] Leggere con consumer group e connessione dedicata per `XREADGROUP BLOCK`. Riutilizzare gli scheduler esistenti. Fare `XACK` dopo esito persistito o consegna registrata in uno storage recuperabile. Il worker stabile riprende i messaggi pendenti sotto un lease Redis rinnovabile per ambiente. Conservare stato e fingerprint durante il lavoro. Alla chiusura, fare ack e rimuovere la voce dello Stream, mantenendo lo stato terminale e la deduplica per 24 ore. Verificare persistenza ed eviction del Redis VPS prima di considerare `QUEUED` recuperabile anche dopo un riavvio di Redis. Se resta una cache evictable, usare MongoDB come registro durabile dei comandi accettati e Redis come notifica.
- [ ] Rendere riusabili gli effetti di una consegna ripetuta. Refresh e import si deduplicano per soggetto oltre al `requestId`; l'import riparte dagli ID ancora mancanti. Fissare il seed di Bravery prima del lavoro affinché un retry restituisca lo stesso ID. Per la submission rendere univoco l'ID del comando persistito con la submission e riusare il `reviewId`. Tracciare la consegna Discord sullo stesso review ID, verificando il caso di arresto fra persistenza e invio. Uno Stream consente consegna ripetuta, quindi la consegna Discord richiede una sua riconciliazione se si vuole recuperare anche quell'interruzione.
- [ ] Verificare con Redis reale che Beebot possa ricevere un comando dopo un riavvio, che un replay dopo la scrittura renda lo stesso ID e che Graphast possa leggere lo stato dopo la perdita di una notifica. Verificare autorizzazione, validazione e limiti attuali delle mutation. Le chiavi di stato esposte da GraphQL contengono la sola vista pubblica dell'esito.

## 6. Togliere il REST per gruppi di route

- [ ] Confrontare i 32 contratti con fixture e dati reali. Completare le query su leaderboard, tier list, facets, global records, indexables e Bravery. Per `/ai/training` preservare il download in streaming con un export HTTP nel servizio che lo sostituisce, se l'export è ancora necessario.
- [ ] Migrare Iodid e verificare i chiamanti effettivi per famiglia. Spegnere progressivamente le route migrate. Verificare a parte le superfici `/api/status`, `/mcp`, `/ops` e la moderazione Bravery sotto `/api/beebot`.
- [ ] Eseguire `mvn test` in Beebot e `npm run typecheck`, `npm test` e `npm run build` in BeeGraph. Eseguire anche la suite d'integrazione con `TEST_REDIS_URL` su uno spazio di test. Sul canary misurare hit/miss live, job accodati o deduplicati, segmenti ranking ricostruiti, tempo di risposta e traffico REST residuo.
