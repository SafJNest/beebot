# Contratto degli eventi Redis tra BeeGraph e Beebot

Il bridge ha **7 richieste Pub/Sub, 4 comandi Redis Streams e 1 notifica di risposta Pub/Sub**. BeeGraph decide quando pubblicare. Beebot esegue il lavoro e salva il risultato nella fonte che BeeGraph rilegge.

Questo documento descrive il codice nel checkout Beebot e nella patch BeeGraph. L'integrazione con Redis reale e il deploy restano da verificare.

## Dove ascoltare

| Redis | Chi scrive | Chi legge | Cosa si riceve |
| --- | --- | --- | --- |
| Canale `iodid:events:request` | BeeGraph | `RedisEventHandler` in Beebot | Una stringa JSON con `type`, `requestId` UUID e `payload`. Il campo `type` identifica una delle sette richieste. |
| Canale `iodid:events:live-ready` | Beebot | BeeGraph | Una **stringa semplice** con la chiave dello snapshot, per esempio `iodid:live:EUW1:player`. |
| Stream `iodid:commands` | BeeGraph | `LolCommandWorker` in Beebot, gruppo `league` | Una voce Stream con ID Redis e campo `request`. Il valore di `request` è lo stesso envelope JSON. |
| Chiave `registry:job:<requestId>` | BeeGraph all'accettazione, poi Beebot | BeeGraph tramite `job(id:)` | La voce di registro di ogni comando Stream e di ogni richiesta Pub/Sub. |
| Chiave `registry:owner:<ownerId>:jobs` | Beebot | Chi controlla un bot | Lista degli ID dei job presi da quel bot, i più recenti per primi, al massimo 128, TTL 24 h. |
| Chiave `registry:lookup:<kind>:<shard>:<identità>` | Beebot | BeeGraph | L'esito di un lookup, con la stessa voce di registro. |

```json
{
  "type": "live-game.lookup",
  "requestId": "550e8400-e29b-41d4-a716-446655440000",
  "payload": { "shard": "EUW1", "puuid": "player" }
}
```

Il `requestId` delle richieste Pub/Sub viene generato da BeeGraph. Per i comandi coincide con il `jobId` e lo fornisce il chiamante GraphQL. I numeri di database Redis non isolano i canali Pub/Sub. Produzione e canary concorrenti usano istanze Redis separate, ciascuna condivisa dalla propria coppia BeeGraph–Beebot.

Per osservare richieste e notifiche, si può aprire `redis-cli` sull'istanza condivisa e sottoscrivere entrambi i canali nella stessa sessione.

```redis
SUBSCRIBE iodid:events:request iodid:events:live-ready
```

In una seconda sessione, `XREAD BLOCK 10000 STREAMS iodid:commands $` mostra le nuove voci dello Stream senza entrare nel gruppo del worker. Da lì il `requestId` permette di leggere lo stato con `GET registry:job:<requestId>` anche dopo la rimozione della voce dallo Stream.

## Voce di registro

Job dello Stream, richieste Pub/Sub ed esiti dei lookup usano sempre lo stesso body:

```json
{
  "id": "550e8400-e29b-41d4-a716-446655440000",
  "type": "summoner.resolve",
  "owner": "1234567890",
  "payload": { "shard": "EUW1", "gameName": "Sunyx", "tagLine": "0117" },
  "status": "FAILED",
  "progress": null,
  "result": null,
  "error": {
    "code": "RIOT_UNAVAILABLE",
    "message": "Riot did not answer.",
    "cause": "IllegalStateException: Riot account lookup failed",
    "traceId": null
  },
  "createdAt": "2026-12-17T13:00:00Z",
  "updatedAt": "2026-12-17T13:00:01Z"
}
```

- `id` è il `requestId`. È `null` negli esiti dei lookup, che appartengono all'identità cercata e non alla singola richiesta.
- `owner` è l'ID Discord del bot che esegue il lavoro, lo stesso di `registry:owner:<ownerId>`. È `null` finché nessun bot ha preso la richiesta.
- `status` vale `QUEUED`, `RUNNING`, `READY` o `FAILED`. `progress` conserva l'ultimo avanzamento anche a conclusione. `READY` porta `result` (può essere `null` per le richieste che accodano soltanto), `FAILED` porta `error`.
- `error.cause` è l'eccezione all'origine, `error.traceId` la traccia OpenTelemetry attiva, se c'è.

| Codice | Quando |
| --- | --- |
| `NOT_FOUND` | Riot conferma con un 404 che summoner o match non esistono, oppure il profilo da importare o aggiornare è sconosciuto. |
| `EXCLUDED` | Il match è un remake e non viene salvato. |
| `RIOT_UNAVAILABLE` | Riot non ha risposto o ha risposto con un errore. |
| `PERSISTENCE_FAILED` | Riot ha risposto, ma il dato non si salva o non si rilegge. |
| `IMPORT_FAILED`, `IMPORT_STATUS_LOST` | L'import di un match o dello storico si è interrotto, o se ne è perso lo stato. |
| `DISCORD_DELIVERY_FAILED` | La review Bravery non arriva su Discord dopo sei tentativi. |
| `INVALID_REQUEST`, `UNKNOWN_REQUEST`, `UNKNOWN_COMMAND`, `REQUEST_REJECTED` | Richiesta non valida, tipo sconosciuto o rifiutata dal dominio. |
| `WORK_FAILED` | Qualsiasi altro errore. |

Le voci delle richieste Pub/Sub durano un'ora, quelle dei job Stream 24 ore dalla conclusione, gli esiti dei lookup 60 secondi.

## Richieste su `iodid:events:request`

| `type` | Cosa lo fa partire | `payload` ricevuto da Beebot | Cosa fa Beebot | Cosa vede BeeGraph |
| --- | --- | --- | --- | --- |
| `live-game.lookup` | Il campo `Summoner.liveGame` viene selezionato e lo snapshot Redis manca. | `{ "shard": "EUW1", "puuid": "player" }` | `SummonerService.getLiveGameFromRedis` usa il dato Spectator in cache o interroga Riot. Se c'è una partita arricchisce i partecipanti, li registra e può accodare il loro aggiornamento rank. | Legge `iodid:live:EUW1:player`. Beebot pubblica `live-ready` con quella chiave dopo aver scritto lo snapshot. |
| `summoner.resolve` | `summonerLookup` non trova il profilo esatto in MongoDB né un esito utile in Redis. | Per PUUID `{ "shard": "EUW1", "puuid": "player" }`. Per Riot ID `{ "shard": "EUW1", "gameName": "Sunyx", "tagLine": "0117" }`. | `SummonerService.resolveSummonerFromRedis` risolve l'identità tramite Riot quando necessario. Salva il profilo e recupera rank e mastery mancanti. | Alla prima richiesta `PENDING` se la pubblicazione raggiunge un subscriber. Ai tentativi successivi `READY` dal DB o `NOT_FOUND` dalla chiave di lookup. La variante per Riot ID può leggere il PUUID risolto da Redis. Nessuna notifica di ritorno. |
| `profile.hydrate` | Un Summoner esiste e BeeGraph carica esplicitamente rank salvati o mastery. Il campo richiesto è assente o `null`. | `{ "shard": "EUW1", "puuid": "player" }` | `SummonerService.hydrateProfileFromRedis` rilegge il profilo e recupera rank o mastery mancanti attraverso i servizi esistenti. | La query corrente espone ciò che ha già letto. Le successive rileggono profilo e proiezioni. Nessuna notifica di ritorno. |
| `match.ensure` | `matchLookup` riceve un ID completo valido, il match manca in MongoDB e Redis non ha un esito terminale. | `{ "gameId": "EUW1_1234567890" }` | Il listener ricava lo shard dall'ID. `MatchService.getDetailFromRedis` mette il fetch in background e riusa l'import di match e timeline. | `READY` quando il match compare in MongoDB, `NOT_FOUND` su 404 Riot o `EXCLUDED` per un remake escluso. Gli ultimi due sono marker Redis. Nessuna notifica di ritorno. |
| `profile-analytics.ensure` | BeeGraph seleziona una pubblicazione personale mancante o, per statistiche, attività e matchup, scaduta per un profilo attivo. | `{ "shard": "EUW1", "puuid": "player", "filterKey": "<chiave canonica>", "section": "statistics" }` | `ProfileService.ensureAnalyticsFromRedis` rilegge la pubblicazione e accoda la sezione necessaria al `ComputeScheduler`. | I dati già pubblicati sono subito leggibili. Una sezione mancante può risultare `null` finché Beebot pubblica la nuova generazione in MongoDB. Nessuna notifica di ritorno. |
| `champion-analytics.ensure` | `Champion.analytics` trova stats o build mancanti/vecchie. Anche `championTierList` lo emette se la pubblicazione manca o è scaduta sulla patch corrente. | Oggetto con `patch`, `queue` e selezione delle parti. Per il dettaglio può contenere `championId`, `shard`, `rank`, `lane`, `stats`, `build`. | `ChampionService.ensureAnalyticsFromRedis` avvia la matrice per patch e queue quando `championId` è omesso o zero. Con un campione definito risolve lo scope, verifica la freschezza e accoda stats e build necessarie. | Rilegge `champion_manifest`, `champion_stats` e `champion_builds`. Il dettaglio può mostrare dati disponibili con `refreshing: true`, oppure `PENDING` per una parte mancante. Nessuna notifica di ritorno. |
| `leaderboard.ensure-index` | Viene selezionato `globalRanking` o `regionRanking`, la posizione è indisponibile e manca il segmento o il conteggio non è un hash. | `{ "queue": "RANKED_SOLO_5X5", "scope": "GLOBAL", "division": "GOLD_IV" }`. Per uno shard, per esempio `"scope": "EUW1"`. | `LeaderboardService.ensureIndexFromRedis` ripubblica o rigenera i conteggi della queue e prepara lo ZSET della divisione se manca. | Rilegge i due indici alla query successiva. Lo scope già disponibile può restituire la propria posizione subito. Nessuna notifica di ritorno. |

### Cosa leggere dopo un lookup

| Chiave | Valore | TTL imposto dal bridge |
| --- | --- | --- |
| `iodid:live:<shard>:<puuid>` | JSON del live game, JSON con `notInGame: true`, oppure `{"status":"UNKNOWN"}`. | 30 s |
| `registry:lookup:summoner:<shard>:<puuid>` | Voce di registro. `READY` con `result: { puuid }`, oppure `FAILED` con `NOT_FOUND`, `RIOT_UNAVAILABLE` o `PERSISTENCE_FAILED`. | 60 s |
| `registry:lookup:summoner-name:<shard>:<nome>#<tag>` | Come sopra. Nome e tag sono normalizzati in minuscolo. Per esempio `registry:lookup:summoner-name:EUW1:sunyx#0117`. | 60 s |
| `registry:lookup:match:<shard>:<gameId>` | Voce di registro. `READY` con `result: { gameId }`, oppure `FAILED` con `NOT_FOUND`, `EXCLUDED`, `RIOT_UNAVAILABLE` o `IMPORT_FAILED`. | 60 s |
| `iodid:leaderboard:segment:<queue>:<scope>:<division>` | ZSET con score MMR e membro binario deterministico del giocatore. | Il segmento ordinario scade dopo 60 s e quello high elo è persistente. |
| `iodid:leaderboard:counts:<queue>:<scope>` | Hash con un campo per divisione e il numero di giocatori. Permette di sommare le divisioni superiori alla posizione nel segmento. | Persistente |

`PENDING` su un lookup indica che il publish ha raggiunto un subscriber, senza confermare l'avvio o il completamento del lavoro. Se il publish fallisce o non raggiunge subscriber, BeeGraph può rispondere `UNAVAILABLE`. BeeGraph accorpa le pubblicazioni dello stesso tipo e scope per 5 secondi. Errori Riot transitori finiscono in `RIOT_UNAVAILABLE` e non diventano `NOT_FOUND`.

La query `summonerByRiotId`, la ricerca per prefisso e la query `match` leggono senza avviare i lookup esterni descritti qui. I campi selezionati su un Summoner già trovato possono comunque avviare idratazione, analytics o ranking.

### Scope di analytics

- `profile-analytics.ensure` accetta `statistics`, `activity`, `matchups` e `records`. `filterKey` è la chiave canonica della pubblicazione costruita da BeeGraph. I record già pubblicati con zero risultati sono una pubblicazione valida. Per le altre sezioni, BeeGraph considera scadute pubblicazioni di 30–44 giorni se il profilo è stato visto negli ultimi 60 giorni. Beebot verifica lo stato prima di accodare.
- `champion-analytics.ensure` con `{"patch":"16.24","queue":"TEAM_BUILDER_RANKED_SOLO","stats":true}` richiede la matrice. Con `{"championId":103,"patch":"16.24","queue":"TEAM_BUILDER_RANKED_SOLO","lane":"MID","stats":false,"build":true}` richiede la build di Ahri per quello scope. `shard` e `rank` sono facoltativi. Se la queue usa lane e BeeGraph non può determinarla, prima chiede la matrice. Il dettaglio considera vecchie stats e build con almeno sette giorni.
- `leaderboard.ensure-index` opera sulla queue e sulla divisione. Il payload non include il PUUID. Un giocatore assente da uno ZSET già presente con un hash dei conteggi valido non attiva la ricostruzione. Le queue supportate sono `RANKED_SOLO_5X5`, `RANKED_FLEX_SR` e `RANKED_PREMADE_5X5`.

## Notifica `iodid:events:live-ready`

Chi si iscrive a questo canale riceve una stringa come:

```text
iodid:live:EUW1:player
```

La chiave identifica la richiesta anche quando più client stanno aspettando lo stesso Summoner. Dopo il messaggio, `GET iodid:live:EUW1:player` legge il risultato. Per esempio, un profilo esistente senza partita attiva produce uno snapshot con `notInGame: true` e liste vuote.

| Esito GraphQL | Da dove viene |
| --- | --- |
| `AVAILABLE` | Snapshot con `notInGame: false`, ID partita e partecipanti. BeeGraph espone anche queue, mappa, orari, ban, rune e relazioni dei partecipanti quando selezionati. |
| `NOT_IN_GAME` | Snapshot con `notInGame: true`, dopo aver verificato il profilo. |
| `UNKNOWN` | Identità ignota, impossibile da risolvere o risposta priva dei campi validi per identificare la partita. |
| `UNAVAILABLE` | Snapshot indisponibile e fallback assente o fallito. |

BeeGraph legge prima la cache e, sul miss, attende la notifica fino a circa 800 ms. Alla scadenza rilegge comunque la chiave. Quando il fallback REST è configurato può usarlo se manca ancora lo snapshot. Un errore temporaneo del provider Spectator non viene salvato come `NOT_IN_GAME`.

## Comandi su `iodid:commands`

Le mutation GraphQL e `job(id:)` richiedono `Authorization: Bearer <LOL_COMMAND_TOKEN>`. Lo Stream contiene l'envelope JSON nel campo `request`. Questo è il messaggio del comando di refresh:

```json
{
  "type": "profile.refresh",
  "requestId": "550e8400-e29b-41d4-a716-446655440001",
  "payload": { "shard": "EUW1", "puuid": "player" }
}
```

| `type` | Trigger GraphQL e input Redis | Cosa esegue Beebot | Esito da leggere |
| --- | --- | --- | --- |
| `profile.refresh` | Mutation `refreshProfile(requestId:, puuid:, region:)`. Payload con `puuid` e `shard`. | `SummonerService.refreshProfileFromRedis` verifica il profilo, aggiorna account, identità, rank e mastery, importa le partite recenti, aggiorna analytics e controlla il live. Riusa il cooldown di 2 minuti. | `READY` con `result: { puuid, nextRefreshAt }`, `nextRefreshAt` in millisecondi Unix, e `progress: { inGame, gameId }`. Un profilo sconosciuto produce `FAILED` con `NOT_FOUND`. I dati aggiornati si leggono dal profilo e dalla match history. |
| `match-history.import` | Mutation `importMatchHistory(requestId:, puuid:, region:)`. Payload con `puuid` e `shard`. | Verifica il Summoner, trova gli ID Riot mancanti e importa le partite rispettando il pacing e la priorità del tracker. `MatchService.importHistoryFromRedis` legge il progresso ogni 2 s. | `RUNNING` con lo snapshot `MatchHistoryStatus` in `progress`, poi `READY` con lo snapshot finale in `result`, o `FAILED`. `FAILED` può riportare `NOT_FOUND`, `IMPORT_FAILED` o `IMPORT_STATUS_LOST`. |
| `bravery.generate` | Mutation `generateBravery(requestId:, options:)`. Payload con `championId`, `role`, `chaos`, `seed` e `patch`, tutti facoltativi. | `BraveryService.generateFromRedis` usa il generatore esistente. `chaos` è `STANDARD` di default. Se il seed manca, lo deriva dall'UUID. Se manca la patch, memorizza quella corrente nel job per i retry. | `READY` con `result: { buildId }`. Leggere `braveryBuild(id:)` per il risultato. |
| `bravery.submit` | Mutation `submitBravery(requestId:, submission:)`. Il payload Redis è direttamente l'oggetto `submission`. | `BraveryTrollService.submitFromRedis` valida e salva la submission, riusa l'UUID come `reviewId` e avvia la notifica Discord di revisione se il canale è configurato. | `READY` con `result: { reviewId }`. Leggere `braveryReview(id:)` per `PENDING`, `ACCEPTED` o `REJECTED` e per l'eventuale `buildId`. Un problema di invio persistente termina in `FAILED` con `DISCORD_DELIVERY_FAILED` e il `reviewId` nel messaggio. |

`MatchHistoryStatus` contiene `state` (`discovering`, `running`, `completed`, `failed`), `total`, `processed`, `imported`, `skipped`, `failed`, `pausedForTracker`, `intervalMillis` ed `etaSeconds`. Un import `completed` può riportare singoli match falliti nel contatore `failed`.

`bravery.submit` usa il contratto di dominio `TrollSubmission.Request`. Comprende `engineVersion` del generatore Bravery, `chaos: "TROLL"`, `championId`, `roles`, `summonerSpells`, `starter`, `items`, eventuali `supportItem` e `jungleItem`, `runes`, `skillOrder`, `troll: { name, strategy, description, author }`, `contact: { email }` ed eventuale `summoner: { puuid, region }`. Le rune usano `primaryTree`, `keystone`, `primaryRunes`, `secondaryTree`, `secondaryRunes` e `statShards`. Il campo `engineVersion` appartiene alla build e all'oggetto submission. L'envelope Redis ha solo i tre campi mostrati sopra.

### Come arriva il risultato

1. BeeGraph aggiunge il comando allo Stream e registra lo stato `QUEUED` in `registry:job:<requestId>`. La mutation restituisce lo stato disponibile in quel momento, anche se il worker è già passato a `RUNNING` o `READY`.
2. Beebot consuma il comando, aggiorna la stessa chiave a `RUNNING` e scrive lo stato terminale `READY` o `FAILED`. Per lo storico aggiorna anche `progress`. Un comando sintatticamente valido ma sconosciuto termina con `UNKNOWN_COMMAND`. Gli altri errori generici includono `INVALID_REQUEST`, `REQUEST_REJECTED` e `WORK_FAILED`.
3. BeeGraph legge lo stato con `job(id:)`. Dopo la conclusione, Beebot conferma e rimuove la voce dallo Stream. Lo stato terminale e il fingerprint della richiesta restano leggibili per 24 ore.
4. Riutilizzare lo stesso `requestId` con lo stesso input restituisce il job già registrato. Riutilizzarlo con un input diverso produce un errore. Il worker prende in carico i messaggi pendenti sotto un lease Redis. La conservazione attraverso un riavvio di Redis dipende dalla persistenza e dalla policy di eviction.

```graphql
query {
  job(id: "550e8400-e29b-41d4-a716-446655440001") {
    id
    status
    resourceId
    nextRefreshAt
    progress
    error
  }
}
```

Chi è iscritto a `iodid:events:live-ready` riceve solo notifiche del live. I cambi di stato dei comandi e il completamento di lookup, ranking e analytics si osservano rileggendo lo stato o il dato pubblicato. Il bridge pubblica una sola tipologia di risposta Pub/Sub, quella del live game.

## Sorgenti Beebot

- [Chiavi, canali e tipi di evento](../src/main/java/com/safjnest/lol/events/RedisEventKeys.java)
- [Registrazione dei gestori e pubblicazione degli esiti](../src/main/java/com/safjnest/lol/events/RedisEventHandler.java)
- [Consumer dello Stream, lease e stato dei job](../src/main/java/com/safjnest/lol/events/LolCommandWorker.java)
- [Configurazione Redis](configuration.md#league-redis-bridge)
