# Contratto Redis per comandi, job ed eventi LoL

Piano di progettazione per BeeBot e BeeGraph. Il primo passaggio copre la risoluzione di un summoner, l'import dello storico e la matrice champion. Il [piano del bridge](2026-12-13-lol-redis-bridge.md) e il [contratto Redis attuale](../../redis-events.md) descrivono il punto di partenza.

## Contratto comune

```ts
type Message<Kind, Type, Payload> = {
  version: 1;
  id: string;
  kind: Kind; // COMMAND oppure EVENT
  type: Type;
  createdAt: string; // ISO 8601 UTC
  correlationId?: string;
  payload: Payload;
};

type JobSnapshot<Type, Progress, Result> = {
  version: 1;
  id: string;
  type: Type;
  scopeKey?: string;
  status: "QUEUED" | "RUNNING" | "READY" | "FAILED";
  revision: number;
  attempt: number;
  createdAt: string;
  updatedAt: string;
  startedAt?: string;
  finishedAt?: string;
  retryAt?: string;
  progress?: Progress;
  result?: Result;
  failure?: {
    code: string;
    message: string;
    retryable: boolean;
  };
};
```

Il registro dei tipi associa a ogni comando lo schema del payload, del progresso e del risultato. Un comando usa come ID lo stesso UUID esposto al sito come `jobId`. L'ID assegna un'identità alla richiesta. Lo scope identifica il lavoro che più richieste possono condividere.

- BeeGraph accoda il comando in `iodid:commands` e scrive lo snapshot `QUEUED` in `iodid:job:<id>` nella stessa operazione atomica. Un retry con lo stesso UUID e lo stesso input restituisce il job già registrato. Lo stesso UUID con un input diverso produce un conflitto. L'input si confronta dopo la normalizzazione.
- Per i lavori condivisi, l'operazione riusa l'`activeJobId` per lo scope oppure registra il nuovo job e aggiorna il puntatore. Alla conclusione il worker può rimuovere il puntatore solo se indica ancora il job che sta chiudendo.
- BeeBot scrive `RUNNING` alla presa in carico e incrementa `revision` a ogni aggiornamento. Durante un retry mantiene `RUNNING` con `retryAt`. Lo snapshot terminale viene scritto prima dell'ack dello Stream e resta leggibile per 24 ore dalla conclusione. `READY` richiede un risultato. `FAILED` richiede un errore pubblico e può conservare l'ultimo progresso.
- Le query sulle risorse espongono disponibilità, `refreshing` ed eventuale `activeJobId`. Una pubblicazione già leggibile può servire le richieste mentre il job produce la successiva. Lo snapshot del job resta leggibile tramite `job(id:)`.
- Se serve la notifica in tempo reale, `job.updated` usa il formato `EVENT` con payload `{ jobId, revision }`. BeeBot pubblica dopo aver scritto lo snapshot. BeeGraph rilegge lo snapshot alla notifica e alla riconnessione.

## Prime operazioni

| Tipo | Payload | Progresso | Risultato |
|---|---|---|---|
| `summoner.resolve` | `{ shard, gameName, tagLine }` oppure `{ shard, puuid }` | Facoltativo, per esempio `{ phase: "LOOKUP" }` | `{ puuid, region }` |
| `match-history.import` | `{ shard, puuid }` | `{ phase, total, processed, imported, skipped, failed, pausedForTracker, etaSeconds }` | `{ puuid, total, processed, imported, skipped, failed }` |
| `champion-matrix.ensure` | `{ patch, queue }` | `{ phase }`, per esempio `PUBLISH_MATRIX` o `PUBLISH_STATS` | `{ patch, queue, combinations, skipped, generated, empty, persistedChampions }` |

### Risoluzione del summoner

Registrare `summoner.resolve` sullo Stream e riusare `SummonerService` anche dall'ingresso Pub/Sub durante la migrazione. Entrambe le forme di input restituiscono il PUUID quando il profilo base è leggibile. Un 404 Riot confermato produce `FAILED / NOT_FOUND`. Un errore Riot o di persistenza produce un codice distinto. Rank e mastery seguono l'idratazione esistente.

BeeGraph espone la mutation `resolveSummoner`. Il sito segue `job(id:)` e apre `summoner(puuid:)` a completamento.

### Import dello storico

Lo scope è `shard + puuid`. Il worker pubblica il progresso da `MatchHistoryStatus`, con `total: null` durante la scoperta, e riusa l'import attivo per lo stesso profilo. Un import arrivato in fondo con singole partite fallite è `READY` con il numero di fallimenti nel riepilogo. Un import interrotto è `FAILED` con l'ultimo progresso disponibile.

BeeGraph aggiunge la mutation `importMatchHistory`. Il sito usa l'ID restituito per il polling e rilegge la lista delle partite alla conclusione.

### Matrice champion

Lo scope è `patch + queue`. Il worker segue la future restituita da `ComputeScheduler.enqueueChampionStatsMatrix`. Il job termina dopo la pubblicazione, con il riepilogo della matrice. Tier list e facet per lo stesso scope possono riferirsi al medesimo `activeJobId`. Rank e regione restano dimensioni delle viste. La disponibilità di ogni vista si verifica sul suo manifest, anche dopo la conclusione della matrice.

BeeGraph collega `ChampionProducer` al comando `champion-matrix.ensure` e propaga `activeJobId` negli stati delle viste interessate.

## Modifiche per repository

- [ ] **BeeBot.** Estendere `LolEvents` e `LolCommandWorker` con il registro dei tipi, la validazione, la gestione delle transizioni, il retry e la finalizzazione. Registrare i tre handler e delegare il lavoro a `SummonerService`, `MatchService` e `ComputeScheduler`. Per storico e matrice agganciare le richieste anche al lavoro già partito da un altro ingresso.
- [ ] **BeeGraph.** Estendere `LeagueBridge.command()` con `requestId` facoltativo e deduplica per scope. Mantenere `job(id:)` e aggiungere a `LeagueJob` i campi `type`, `revision`, `result` e `failure`, con varianti GraphQL tipizzate per risultato e progresso. Conservare `error: String` come codice per i client esistenti durante la migrazione. Collegare le due mutation e il producer champion.
- [ ] **Contratto condiviso.** Versionare gli schemi per tipo e verificare gli stessi esempi JSON in Java e TypeScript. Distribuire il consumer compatibile prima che BeeGraph invii i nuovi comandi.

## Verifica

- [ ] Due richieste concorrenti sullo stesso scope ottengono lo stesso job. Il retry usa lo stesso ID a parità di input. Un input diverso sullo stesso ID produce un conflitto.
- [ ] La risoluzione distingue profilo già noto, profilo nuovo, 404 confermato ed errore temporaneo. A `READY`, BeeGraph può leggere il profilo.
- [ ] L'import espone scoperta, pausa per il tracker, contatori, completamento con partite fallite e interruzione. Il riepilogo resta leggibile dopo la rimozione della voce dallo Stream.
- [ ] Tier list e facet si agganciano alla stessa matrice, anche se il lavoro è già partito nello scheduler. Una vista già pubblicata resta leggibile durante il ricalcolo. A completamento, BeeGraph rilegge i manifest delle viste interessate.
