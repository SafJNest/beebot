# Bravery API: design

Data: 2026-12-08. Stato: da approvare (rev. 2).

## Intento

Endpoint pubblico `GET /api/lol/bravery` che sostituisce la dipendenza da ultimate-bravery.net. Stateless, deterministico, centralizzato nel backend Java. BeeBot e Iodid condividono una build con `champion + role + chaos + seed`, senza salvarla.

Regola: **stesso seed + stessi parametri + stessi dati + stessa `engineVersion` = stessa build.** Per i livelli basati sugli snapshot i dati cambiano col refresh notturno: accettato.

## Obiettivi / non-obiettivi

- Quattro livelli: `STANDARD`, `SPICY`, `EXTREME`, `UNHINGED`. `OFF_META` eliminato.
- Build sempre legali (gruppi esclusivi, item di campione, Cassiopeia senza stivali).
- Non si tocca il bot (`UltimateBravery`, `LeagueHandler.getBraveryBuildJSON`, `commands.json`).
- Niente persistenza nuova, niente aggregazioni nuove: si leggono solo snapshot già pubblicati e dati statici.
- Anti-goal: build illegali, oppure la stessa URL che dà build diverse a parità di dati.

## Approcci

- **A. Engine unico con switch sul chaos** (scelto). STANDARD/SPICY/EXTREME condividono la sorgente (snapshot) e il passo `shuffle`; UNHINGED ha un metodo a parte. Pochi file, logica in un posto.
- B. Una classe per livello: classi quasi vuote, lo shuffle andrebbe comunque condiviso.
- C. Tutto random: contratto che mente su STANDARD/SPICY.

## Livelli

| Livello | Sorgente | Trasformazione |
|---|---|---|
| STANDARD | una variante dello snapshot del campione/ruolo, scelta dal seed | nessuna: core + slot 4-6, prima pagina rune, prime spell, skill order ed evolution order così come sono |
| SPICY | come STANDARD | `shuffle` |
| EXTREME | build "peggiore": tra tutti gli item/rune/spell giocati sul campione nello snapshot, i peggiori per winrate e poi per partite | `shuffle` |
| UNHINGED | catalogo statico completo | nessuna: ogni elemento estratto a caso dal suo array |

### `shuffle(build)` (metodo unico, usato da SPICY ed EXTREME)

- **Rune**: restano `primaryStyle`, `secondaryStyle` e keystone. Le 3 rune primarie non-keystone vengono riestratte, una per riga dello stesso albero. Le 2 secondarie vengono riestratte da due righe diverse dello stesso albero secondario. Shard: una per riga, random.
- **Stivali**: uno stivale estratto tra quelli acquistabili che **non** sono nei `boots` consigliati della variante (se sono tutti consigliati, qualsiasi).
- **Item**: i 5 leggendari vengono permutati a caso (Fisher-Yates col seed): il core può finire in qualsiasi posizione. Lo stivale va in una posizione random tra le 6.
- **Skill order**: permutazione random di Q/W/E (ordine di max). Stesso per l'evolution order, se il campione ce l'ha.
- **Summoner spell**: quelle della sorgente, ordine invariato.

### Build "peggiore" (EXTREME)

- Pool item: unione di `coreItems`, `itemSlots` e `coreBuilds[].items` di tutte le varianti, senza stivali, senza duplicati. Ordinati per `winrate` asc, poi `matches` asc, poi ID.
- Si prendono i peggiori `K = 10` e se ne estraggono 5 col seed, rispettando i gruppi esclusivi. K > 5 serve perché seed diversi diano build diverse (scelta mia).
- Rune: la `RuneOption` con winrate più basso (poi meno partite), su tutte le varianti.
- Spell: la `SummonerSpellOption` con winrate più basso.
- Poi `shuffle`.

### UNHINGED

- Champion: random da tutti i campioni. Ruolo: random tra 5, scollegato da tutto.
- Stivale: random tra tutti. 5 item: random da leggendari ∪ item supporto, max 1 per gruppo.
- Rune: stile primario random, keystone + 1 per riga; secondario diverso, 2 da righe diverse; shard random.
- Spell: 2 distinte random tra quelle `CLASSIC`, Smite inclusa.
- Skill/evolution order: permutazione random.

## Contratto

`GET /api/lol/bravery`, auth Bearer come tutto `/api/lol`.

| Parametro | Formato | Se assente |
|---|---|---|
| `champion` | ID numerico o nome (`26`, `Zilean`) | estratto dal seed |
| `role` | `TOP`, `JUNGLE`, `MID`, `BOT`, `UTILITY` (`SUPPORT` alias) | estratto dal seed |
| `chaos` | `STANDARD`, `SPICY`, `EXTREME`, `UNHINGED` | `STANDARD` |
| `seed` | intero `0..2^53-1` | generato in `0..2^31-1` e restituito |

Errori: 400 per champion/role/chaos/seed non validi (`LolApiParameters.invalid`). 404 `bravery_build_unavailable` se per STANDARD/SPICY/EXTREME non c'è uno snapshot pubblicato per quel campione/ruolo. 503 se i dati statici non si caricano.

```json
{
  "engineVersion": 1,
  "seed": 117,
  "patch": "26.23",
  "chaos": "SPICY",
  "championId": 26,
  "role": "UTILITY",
  "items": [3110, 3009, 3107, 3865, 4629, 3190],
  "runes": {
    "primaryStyle": 8200,
    "secondaryStyle": 8400,
    "primary": [8229, 8275, 8210, 8232],
    "secondary": [8444, 8451],
    "shards": [5007, 5008, 5001]
  },
  "summonerSpells": [4, 3],
  "skillOrder": ["E", "Q", "W"],
  "evolutionOrder": null,
  "source": "STATISTICAL"
}
```

`source`: `STATISTICAL` per STANDARD/SPICY/EXTREME (partono dagli snapshot), `RANDOM` per UNHINGED, `CURATED` per TROLL quando esiste una build curata su R2 (`<soundBucket>/bravery/<patch>/<championId>/**.json`, escluse REJECTED/ARCHIVED, cache 10 min; senza role richiesto il ruolo si sceglie tra quelli della build). `evolutionOrder` è `null` per i campioni senza evoluzioni.

## Selezione champion/ruolo

- STANDARD/SPICY/EXTREME: pool di coppie `(champion, role)` da `ChampionService.getIndexables()` con `games > 0`, riordinate per `(champion, role)`. Filtro per `champion` e/o `role` se passati, poi una estrazione. Con solo `role` il campione viene quindi da quelli realmente giocati in quel ruolo.
- UNHINGED: champion da tutti i campioni, ruolo dai 5, estrazioni separate.
- Snapshot: `ChampionService.findBuilds(resolveFilter(champion, patch, null, null, null, role))`. Varianti ordinate per `coreBuilds[0].id` prima dell'estrazione.

## Determinismo

1. Un solo `new Random(seed)` per richiesta, passato a ogni passo. Nessun'altra fonte di casualità, nessuna iterazione di `HashMap`.
2. Ogni pool è una `List<Integer>` (o lista di record) ordinata prima dell'estrazione.
3. **Ogni estrazione consuma esattamente un `random.nextLong()`**: `index = Math.floorMod(random.nextLong(), size)`. `nextInt(bound)` può consumare più valori (rejection sampling). Così la stessa estrazione su un pool filtrato (size 1, link con champion+role) o non filtrato (size N, solo seed) lascia il generatore nello stesso stato, e il link Iodid con tutti i parametri riproduce la build generata su Discord.
4. Ordine fisso dei passi: champion/role, sorgente, rune, stivali, item, spell, skill order, evolution order. Cambiarlo vuol dire incrementare `ENGINE_VERSION`.
5. Il seed non garantisce riproducibilità tra patch o dopo il refresh notturno degli snapshot.

## Componenti

- `lol.model.ChaosLevel` (enum): `STANDARD, SPICY, EXTREME, UNHINGED`.
- `lol.model.BraveryBuild` (record): campi della risposta, con `RunePage` annidato ed enum `Source { STATISTICAL, RANDOM, CURATED }`.
- `lol.service.BraveryCatalog` (record per patch, cache in `ConcurrentHashMap<String, BraveryCatalog>`): `champions`, `legendaries` (`ItemUtils.isCoreItem` + `maps["11"]` + `inStore != false` + senza `requiredChampion`/`requiredAlly`), `boots` (`ItemUtils.isBoots`, non `isUnupgradedBoots`), `supportItems`, `spells` (`modes` con `CLASSIC`), `runeStyles` (`styleId -> 4 righe`, parsato da `StaticDataService.getText(RedisKey.DDRAGON_RUNES, ...)` perché `PageRunes` perde la riga), `shards`.
- `lol.service.BraveryRules` (utility statica, hardcoded): gruppi esclusivi (hydra, lifeline, tear, support, ...), `EXCLUDED`, `NO_BOOTS_CHAMPIONS` (Cassiopeia 69), `SHARDS`, `SUPPORT_ITEMS`, `canAdd(build, item)`.
- `lol.service.BraveryService`: `generate(BraveryOptions)`; metodi `standard`, `worst`, `shuffle`, `unhinged` e helper `draw`/`permute`.
- `spring.controller.lol.BraveryController`: `@GetMapping("/bravery")`. Nessun `@Cached`.

```
generate(options)
    seed    = options.seed != null ? options.seed : nuovo seed
    random  = new Random(seed)
    catalog = BraveryCatalog.forPatch(patch)

    return switch (chaos)
        STANDARD -> standard(pick(options, random), random)
        SPICY    -> shuffle(standard(pick(options, random), random), catalog, random)
        EXTREME  -> shuffle(worst(pick(options, random), random), catalog, random)
        UNHINGED -> unhinged(options, catalog, random)
```

## Verifica

- Test JUnit (già nel pom) con catalogo e snapshot fittizi: stesso seed = stessa build; link con `champion+role` = build generata solo col seed; nessuna violazione dei gruppi su 10.000 seed; SPICY mantiene alberi e keystone della sorgente.
- Prova manuale con `curl` sull'istanza locale.

## Lasciato al builder

- ID esatti di gruppi, support item, shard ed esclusi sulla patch corrente.
- Nomi dei nuovi metodi in `LolApiParameters`.
- Gestione di `itemSlots` con meno di 3 slot (si completa dal pool `coreItems`).
