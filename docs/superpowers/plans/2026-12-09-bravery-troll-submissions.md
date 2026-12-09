# Bravery Troll Build Submissions Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Gli utenti inviano troll build dal sito; Sunyx le modera da un canale Discord privato (Approve/Reject) o via PATCH; solo le build accettate entrano nel catalogo curated, che passa da R2 a Mongo, e sono elencate da `GET /api/lol/bravery/troll-builds`.

**Architecture:** Un solo owner del caso d'uso, `BraveryTrollService` (`lol/service`), usato sia da Spring (`BraveryController`, `BraveryModerationController`) sia da Discord (`BraveryReviewHandler`), come da ADR "Discord e HTTP condividono owner delle mutazioni". Persistenza in Mongo (collection `bravery_troll_submission`, `_id` = reviewId), transizione di stato atomica con `findOneAndUpdate` filtrato su `status = PENDING`. Il catalogo curated si sposta da R2 a Mongo (collection esistente `bravery_build`, documenti con `kind: "CURATED"` e `_id` = `curated/<patch>/<id>`, accanto alla cache delle build generate): `BraveryCurated` legge da Mongo, un comando owner `!test migrate bravery-curated [patch]` copia una volta i JSON da R2. L'approvazione scrive nel catalogo Mongo dopo la persistenza della decisione, poi invalida la cache `BraveryCurated`.

**Tech Stack:** Java 25, Spring MVC 7 (Tomcat embedded), JDA 6 (components v1 buttons + modal), MongoDB sync driver, AWS S3 SDK verso Cloudflare R2 (solo lettura, per l'import), JUnit 5 + spring-test `MockMvc`.

**Spec:** richiesta di Sunyx nel thread del 2026-12-09 (riportata in fondo, sezione "Spec"). Contesto Bravery: `docs/superpowers/specs/2026-12-08-bravery-api-design.md`, schema curated `src/main/resources/bravery/build.schema.json`, `database/bravery/README.md`.

## Global Constraints

- `engineVersion` del payload deve valere `6` (`BraveryService.ENGINE_VERSION`), `chaos` deve valere `TROLL`.
- Stati: `PENDING`, `ACCEPTED`, `REJECTED`. Data decisione `decidedAt` (epoch ms) e `rejectionReason` opzionale (max 300 caratteri).
- POST per la creazione, PATCH per le transizioni di stato. Nessun PUT (la submission non si sostituisce).
- Namespace pubblico: `/api/lol/bravery/troll-builds` (Bearer `api.lolBearerToken`, come tutto `/api/lol`). Moderazione HTTP: `/api/beebot/bravery/troll-builds/submissions/{reviewId}` (sessione Discord, solo `ownerId`/`coOwnersIds` del profilo bot).
- Catalogo curated (deciso da Sunyx 2026-12-09): collection `bravery_build` (`BRAVERY_COLLECTION` esistente), documenti con `kind: "CURATED"`, `_id` `curated/<patch>/<id>` (non collide con le chiavi generate `patch|engine|chaos|champ|role|seed`) + JSON conforme a `build.schema.json` + `importedAt`/`publishedAt`. Le build generate restano senza `kind` e si leggono solo per `_id`: `findBraveryBuild`/`saveBraveryBuild` invariati. Ogni query sul catalogo filtra `kind: "CURATED"`.
- R2 diventa sola lettura per Bravery: l'import non cancella né modifica gli oggetti `bravery/<patch>/<championId>/*.json`.
- `contact.email` non esce mai: né status view, né lista, né catalogo. Nell'embed solo mascherata.
- Stile Java di `AGENTS.md`: tipi espliciti, niente Lombok/Optional/DI nuova nel codice nuovo, body di `if/for` a capo, costanti → tipi annidati → campi → costruttori → metodi → helper privati, banner `// ====` prima degli helper.
- Mongo: indici creati a mano dall'operatore con lo script in `database/nosql/mongo/`, mai dal codice.
- Commit solo quando Sunyx lo chiede; commit e push sono autorizzazioni separate.

## Review Focus

1. **Doppia decisione concorrente** (doppio click, Approve da Discord mentre arriva un PATCH Reject): una sola vince, l'altra riceve `409 bravery_submission_decided` / messaggio effimero. Test: `BraveryTrollServiceTest.decide_concurrentSecondDecisionConflicts` (Task 5).
2. **Scrittura nel catalogo fallita dopo l'accettazione**: la submission resta `ACCEPTED` con `published=false`, non compare nella lista, ripetere Approve/PATCH `ACCEPTED` ritenta solo la pubblicazione. Test: `decide_publishFailureKeepsAcceptedAndRetryPublishes` (Task 5).
3. **Cambio patch tra submit e approve**: la build viene rivalidata sul catalogo della patch corrente; se non è più legale l'approvazione fallisce con `409 bravery_build_outdated` e resta `PENDING`. Test: `decide_revalidatesOnCurrentPatch` (Task 5).
4. **Spam e duplicati** dal form pubblico: max 3 `PENDING` per email, max 100 `PENDING` globali (`429 bravery_submission_limit`), stessa build (fingerprint) già `PENDING`/`ACCEPTED` → `409 bravery_submission_duplicate`. Test: `submit_limitsPendingPerEmail`, `submit_rejectsDuplicateFingerprint` (Task 5).
5. **Leak dell'email**: assente da view, lista, documento del catalogo. Test: `render_excludesContactAndSummoner` (Task 4), `status_viewHasNoEmail` (Task 5), `status_responseHasNoEmailField` (Task 7).

---

## File Structure

Create:
- `src/main/java/com/safjnest/lol/model/TrollBuildPayload.java` — DTO della richiesta POST (riusa `BraveryCurated.Runes`).
- `src/main/java/com/safjnest/lol/model/TrollSubmission.java` — documento persistito + `Status` + `View` (risposta status).
- `src/main/java/com/safjnest/lol/model/TrollBuild.java` — elemento pubblico della lista.
- `src/main/java/com/safjnest/lol/model/TrollBuildPage.java` — pagina della lista (forma di `LeaderboardPage`).
- `src/main/java/com/safjnest/lol/service/BraveryTrollValidator.java` — validazione pura contro `BraveryCatalog`.
- `src/main/java/com/safjnest/lol/service/BraveryTrollPublisher.java` — render JSON curated + scrittura nel catalogo Mongo + invalidazione cache.
- `src/main/java/com/safjnest/lol/service/BraveryCuratedImport.java` — import R2 → Mongo (parsing puro + esecuzione).
- `database/nosql/mongo/bravery-curated-build-v1.mongosh.js` — indice parziale del catalogo su `bravery_build`.
- `src/main/java/com/safjnest/lol/service/BraveryTrollService.java` — owner: submit, status, approved, decide.
- `src/main/java/com/safjnest/lol/message/BraveryReviewMessage.java` — embed, bottoni, modal, parsing degli id.
- `src/main/java/com/safjnest/lol/message/BraveryReviewHandler.java` — listener JDA bottoni + modal; implementa `BraveryTrollService.Notifier`.
- `src/main/java/com/safjnest/spring/controller/beebot/BraveryModerationController.java` — PATCH owner-only.
- `database/nosql/mongo/bravery-troll-submission-v1.mongosh.js` — indici.
- Test sotto `src/test/java/com/safjnest/...` (vedi task).

Modify:
- `pom.xml` — `junit-jupiter-engine` (oggi c'è solo l'API: surefire non esegue JUnit 5).
- `src/main/java/com/safjnest/database/nosql/MongoDB.java` — collection e metodi troll (accanto a `findBraveryBuild`, riga ~792).
- `src/main/java/com/safjnest/lol/service/BraveryCurated.java` — legge da Mongo invece che da R2, `invalidate(String patch, int champion)`.
- `src/main/java/com/safjnest/bot/commands/owner/Test.java` — `!test migrate bravery-curated [patch]`.
- `src/main/java/com/safjnest/database/nosql/MongoMigration.java` — `importBraveryCurated(String patch)`.
- `src/main/java/com/safjnest/spring/controller/lol/BraveryController.java` — 3 endpoint + costruttore package-private.
- `src/main/java/com/safjnest/config/BotSettings.java`, `beebot.example.yml` — `braveryReviewChannelId`.
- `src/main/java/com/safjnest/bot/events/EventButtonHandler.java:115` — guard per il prefisso `bravery-` (altrimenti fa `deferEdit()` e il secondo ack fallisce).
- `src/main/java/com/safjnest/bot/Bot.java:232` — registra `BraveryReviewHandler`.
- `src/main/resources/bravery/build.schema.json`, `database/bravery/validate_catalog.py` — `ratings` può essere `null` se `provenance = COMMUNITY`.
- `docs/configuration.md`, `database/bravery/README.md` — config, indici, flusso community.

---

### Task 1: Payload DTO, validatore e infrastruttura test

**Files:**
- Modify: `pom.xml` (dopo `junit-jupiter-api`, riga ~180)
- Create: `src/main/java/com/safjnest/lol/model/TrollBuildPayload.java`
- Create: `src/main/java/com/safjnest/lol/service/BraveryTrollValidator.java`
- Test: `src/test/java/com/safjnest/lol/service/BraveryTrollValidatorTest.java`
- Test helper: `src/test/java/com/safjnest/lol/service/TrollFixtures.java`

**Interfaces:**
- Consumes: `BraveryCatalog` (record pubblico, costruibile nei test), `BraveryRules.canAdd`, `BraveryRules.SHARDS`, `BraveryRules.SMITE`, `BraveryRules.NO_BOOTS_CHAMPIONS`, `BraveryCurated.Runes`, `BraveryService.ENGINE_VERSION`, `ChaosLevel`.
- Produces:
  - `record TrollBuildPayload(int engineVersion, ChaosLevel chaos, int championId, List<String> roles, List<Integer> summonerSpells, List<Integer> starter, List<Integer> items, Integer supportItem, Integer jungleItem, BraveryCurated.Runes runes, List<String> skillOrder, Troll troll, Contact contact, SummonerLink summoner)` con annidati `record Troll(String name, String strategy, String description, String author)`, `record Contact(String email)`, `record SummonerLink(String puuid, String region)`. Annotato `@JsonIgnoreProperties(ignoreUnknown = false)`.
  - `final class BraveryTrollValidator` con `public static TrollBuildPayload validate(TrollBuildPayload payload, BraveryCatalog catalog)` → payload normalizzato (testi `strip()`, `SUPPORT` → `UTILITY`, ruoli in ordine `TOP, JUNGLE, MID, BOT, UTILITY`, email lowercase, region uppercase). Errore: `new Exception(Type.INVALID_REQUEST, "invalid_troll_build", "<campo>: <motivo>")`, primo errore trovato.
  - `public static String fingerprint(TrollBuildPayload payload)` → sha256 esadecimale di `championId|items ordinati|supportItem|jungleItem|runes|summonerSpells ordinati|skillOrder`.
  - `public static List<Integer> roleItems(List<Integer> items, int roleItem)` → `roleItem` in slot 0, poi `items` senza l'ultimo item non-stivale (stessa posizione in cui `enforceRole` inserisce l'item di ruolo, ma deterministico). Usato da validatore (per `canAdd`) e publisher.
  - Test helper `TrollFixtures.catalog()` (catalogo minimo: Galio 3, Lee Sin 64, Cassiopeia 69; spell 4, 12, 14, 11; stili 8400 e 8200 con righe reali come nell'esempio galio) e `TrollFixtures.payload()` (Galio TOP/MID dell'esempio `16.23/3/galio-gargoyle-of-durand.json`, email `player@example.com`).

Regole (ognuna è un ramo del validatore):

| Campo | Regola |
|---|---|
| `engineVersion` | `== 6` |
| `chaos` | `== TROLL` |
| `championId` | in `catalog.champions()` |
| `roles` | 1..5, distinti, tra `TOP, JUNGLE, MID, BOT, UTILITY` (`SUPPORT` alias), combinabili liberamente |
| `summonerSpells` | 2 distinti in `catalog.spells()`, Smite escluso (per JUNGLE lo aggiunge l'override) |
| `supportItem` | obbligatorio sse `UTILITY` in `roles`, in `catalog.supportItems()`; altrimenti deve essere `null` |
| `jungleItem` | obbligatorio sse `JUNGLE` in `roles`, in `catalog.jungleItems()`; altrimenti deve essere `null` |
| `starter` | 1..4 id > 0 (ripetizioni ammesse, es. due pozioni) |
| `items` | 6, distinti, ognuno in legendaries ∪ boots ∪ upgradedBoots (support item e pet vanno nei campi dedicati, mai qui); `BraveryRules.canAdd` aggiungendoli in ordine; stivali max 1 e 0 se campione in `NO_BOOTS_CHAMPIONS`; stivali tier 3 solo se `roles == [MID]` (come `enforceRole`). Anche le liste di `roleItems` devono passare `canAdd` |
| `runes` | `primaryTree` in `catalog.styles()`, `keystone` nella riga 0, `primaryRunes` una per riga 1..3, `secondaryTree` ≠ primario, `secondaryRunes` 2 da righe diverse 1..3, `statShards[i]` in `BraveryRules.SHARDS.get(i)` |
| `skillOrder` | permutazione di `Q, W, E` |
| `troll.name` | 3..60 |
| `troll.strategy` | 10..300 |
| `troll.description` | 10..1000, unico campo dove `\n` è ammesso |
| `troll.author` | 2..32 |
| testi | nessun carattere di controllo (`Character.isISOControl`, tranne `\n` in description) |
| `contact.email` | obbligatoria, ≤ 254, `^[^@\s]+@[^@\s]+\.[^@\s]+$` |
| `summoner` | opzionale; se presente `puuid` (1..100 caratteri) e `region` (`LeagueShard.valueOf` ≠ `UNKNOWN`; `LolApiParameters.region` lancia errori HTTP e resta nel controller) entrambi obbligatori |

- [ ] **Step 1: Aggiungere `junit-jupiter-engine` 5.12.0-M1 scope test in `pom.xml` e un test vuoto `TrollFixtures` che compila**

Run: `mvn -q -o test -Dtest=BraveryTrollValidatorTest -DfailIfNoTests=false`
Expected: BUILD SUCCESS (se `-o` fallisce per dipendenza mancante, ripetere senza `-o`).

- [ ] **Step 2: Scrivere i test che falliscono**

```java
@Test void validate_acceptsReferenceBuild()           { assertEquals(List.of("TOP", "MID"), BraveryTrollValidator.validate(TrollFixtures.payload(), TrollFixtures.catalog()).roles()); }
@Test void validate_mapsSupportAlias()                // roles ["SUPPORT"] + supportItem → roles == ["UTILITY"]
@Test void validate_requiresSupportItemForUtility()   // roles ["TOP","UTILITY"] senza supportItem → "supportItem:"
@Test void validate_requiresJungleItemForJungle()     // roles ["JUNGLE"] senza jungleItem → "jungleItem:"
@Test void validate_rejectsRoleItemWithoutRole()      // supportItem con roles ["TOP"] → "supportItem:"
@Test void validate_rejectsRoleItemInsideItems()      // pet 1101 dentro items → "items:"
@Test void roleItems_putsRoleItemFirstAndDropsLastNonBoot() // items [boots,A,B,C,D,E] + supportItem S → [S,boots,A,B,C,D]
@Test void validate_rejectsEngineVersion()            // engineVersion 5 → message startsWith "engineVersion:"
@Test void validate_rejectsChaosNotTroll()            // chaos EXTREME → "chaos:"
@Test void validate_rejectsUnknownChampion()          // 999999 → "championId:"
@Test void validate_rejectsSmiteInSpells()            // [4, 11] → "summonerSpells:" anche con JUNGLE
@Test void validate_rejectsExclusiveGroupConflict()   // 3074 + 3748 (HYDRA) → "items:"
@Test void validate_rejectsTwoBoots()                 // → "items:"
@Test void validate_rejectsBootsOnCassiopeia()        // championId 69 con stivale → "items:"
@Test void validate_rejectsUpgradedBootsOutsideMid()  // → "items:"
@Test void validate_rejectsKeystoneFromWrongTree()    // → "runes:"
@Test void validate_rejectsSecondaryRunesSameRow()    // → "runes:"
@Test void validate_rejectsSkillOrderWithR()          // ["Q","W","R"] → "skillOrder:"
@Test void validate_rejectsControlCharsInName()       // "Gar\u0007goyle" → "troll.name:"
@Test void validate_rejectsMissingEmail()             // contact null → "contact.email:"
@Test void validate_rejectsHalfSummonerLink()         // puuid senza region → "summoner:"
@Test void fingerprint_ignoresItemOrderAndText()      // stessi item permutati + nome diverso → stesso fingerprint
```

Ogni test di rifiuto: `Exception error = assertThrows(Exception.class, () -> validate(...)); assertEquals("invalid_troll_build", error.getCode()); assertTrue(error.getMessage().startsWith("<campo>:"));` (verificare il nome reale del getter del codice in `com.safjnest.exception.Exception`).

- [ ] **Step 3: Eseguire e verificare che falliscano**

Run: `mvn -q test -Dtest=BraveryTrollValidatorTest`
Expected: FAIL di compilazione (`BraveryTrollValidator` non esiste).

- [ ] **Step 4: Implementare `TrollBuildPayload` e `BraveryTrollValidator`**

Validatore stateless con helper privati per sezione (`roles`, `spells`, `items`, `runes`, `skills`, `text`, `contact`, `summoner`), nell'ordine della tabella. Ruoli: riusare l'enum `LaneType`.

- [ ] **Step 5: Eseguire e verificare che passino**

Run: `mvn -q test -Dtest=BraveryTrollValidatorTest`
Expected: PASS, 22 test.

- [ ] **Step 6: Commit (solo se autorizzato)**

```bash
git add pom.xml src/main/java/com/safjnest/lol/model/TrollBuildPayload.java src/main/java/com/safjnest/lol/service/BraveryTrollValidator.java src/test/java/com/safjnest/lol/service
git commit -m "feat(bravery): validate troll build submissions"
```

---

### Task 2: Modello submission e persistenza Mongo

**Files:**
- Create: `src/main/java/com/safjnest/lol/model/TrollSubmission.java`
- Modify: `src/main/java/com/safjnest/database/nosql/MongoDB.java` (costante accanto a `BRAVERY_COLLECTION` riga 134, metodi dopo `braveryBuilds()` riga ~811)
- Create: `database/nosql/mongo/bravery-troll-submission-v1.mongosh.js`
- Test: `src/test/java/com/safjnest/lol/model/TrollSubmissionTest.java`

**Interfaces:**
- Consumes: `TrollBuildPayload` (Task 1), `JsonCodec.toDocument/fromDocument`.
- Produces:
  - `record TrollSubmission(String reviewId, Status status, long submittedAt, Long decidedAt, String decidedBy, String rejectionReason, String patch, String fingerprint, TrollBuildPayload build, String buildId, Long publishedAt, String discordMessageId)` (`build` contiene `contact` e `summoner`).
  - `enum TrollSubmission.Status { PENDING, ACCEPTED, REJECTED }`.
  - `record TrollSubmission.View(String reviewId, Status status, long submittedAt, Long decidedAt, String rejectionReason, String buildId, boolean published)` e `View view()`; `rejectionReason` valorizzato solo se `REJECTED`, `buildId` solo se pubblicata.
  - `static TrollSubmission pending(String reviewId, TrollBuildPayload build, String patch, String fingerprint, long now)`.
  - `boolean published()` → `publishedAt != null`.
  - `record TrollBuildPage.Query(LaneType role, Integer championId, String puuid, LeagueShard region, int page, int limit)`: creare qui `TrollBuildPage.java` con solo `Query` (serve alla firma Mongo); il record pagina arriva nel Task 5.
  - `MongoDB`:
    - `static void insertTrollSubmission(TrollSubmission submission)`
    - `static TrollSubmission findTrollSubmission(String reviewId)`
    - `static TrollSubmission decideTrollSubmission(String reviewId, TrollSubmission.Status target, long decidedAt, String decidedBy, String reason)` — `findOneAndUpdate({_id, status: "PENDING"}, $set{status, decidedAt, decidedBy, rejectionReason}, returnDocument AFTER)`, `null` se nessun match.
    - `static void markTrollPublished(String reviewId, String patch, String buildId, long publishedAt)`
    - `static void attachTrollMessage(String reviewId, String messageId)`
    - `static long countPendingTroll(String email)` (`email == null` → conteggio globale)
    - `static boolean trollFingerprintTaken(String fingerprint)` — `status in [PENDING, ACCEPTED]`
    - `static List<TrollSubmission> findApprovedTroll(TrollBuildPage.Query query)` e `static long countApprovedTroll(TrollBuildPage.Query query)` — filtro `status: ACCEPTED, publishedAt: {$ne: null}` + `build.championId`, `build.roles`, `build.summoner.puuid`/`build.summoner.region`; sort `decidedAt` desc, `_id` asc; `skip((page-1)*limit)`, `limit`.
  - Script indici:
    - `{ status: 1, "build.contact.email": 1 }`
    - `{ fingerprint: 1, status: 1 }`
    - `{ status: 1, decidedAt: -1, _id: 1 }`
    - `{ status: 1, "build.championId": 1, decidedAt: -1 }`
    - `{ status: 1, "build.roles": 1, decidedAt: -1 }`
    - `{ status: 1, "build.summoner.puuid": 1, "build.summoner.region": 1, decidedAt: -1 }` (partial: `build.summoner` exists)

- [ ] **Step 1: Test che falliscono**

```java
@Test void pending_startsUndecided()       // status PENDING, decidedAt null, publishedAt null, published() false
@Test void view_hidesReasonUnlessRejected() // ACCEPTED con reason → view.rejectionReason() null
@Test void view_hidesBuildIdUntilPublished() // ACCEPTED, buildId "x", publishedAt null → view.buildId() null, published false
@Test void jsonRoundTrip_keepsBuild()       // JsonCodec.fromDocument(JsonCodec.toDocument(s), TrollSubmission.class).equals(s)
```

- [ ] **Step 2: Run** `mvn -q test -Dtest=TrollSubmissionTest` → FAIL (classe mancante).
- [ ] **Step 3: Implementare `TrollSubmission`, `TrollBuildPage.Query`, metodi `MongoDB`, script indici.** Documento: `JsonCodec.toDocument(submission)` con `_id = reviewId`, rimuovere `reviewId` duplicato non serve (lasciarlo, `findBraveryBuild` rimuove `_id` prima del decode: fare lo stesso).
- [ ] **Step 4: Run** `mvn -q test -Dtest=TrollSubmissionTest` → PASS, 4 test. Poi `mvn -q compile` → BUILD SUCCESS.
- [ ] **Step 5: Verifica manuale su Mongo di test** (`runtime.testing: true`): `mongosh <uri> database/nosql/mongo/bravery-troll-submission-v1.mongosh.js` poi `db.bravery_troll_submission.getIndexes()` → 7 indici (incluso `_id`). Da fare sul Mac/VPS, non dalla VM cloud.
- [ ] **Step 6: Commit (solo se autorizzato)** `feat(bravery): persist troll submissions`

---

### Task 3: Catalogo curated su Mongo e import da R2

**Files:**
- Create: `src/main/java/com/safjnest/lol/service/BraveryCuratedImport.java`
- Create: `database/nosql/mongo/bravery-curated-build-v1.mongosh.js`
- Modify: `src/main/java/com/safjnest/lol/service/BraveryCurated.java` (`load` e `parse`, righe ~140-180)
- Modify: `src/main/java/com/safjnest/database/nosql/MongoDB.java` (accanto ai metodi `bravery_build`)
- Modify: `src/main/java/com/safjnest/database/nosql/MongoMigration.java`
- Modify: `src/main/java/com/safjnest/bot/commands/owner/Test.java` (`MIGRATION_OPERATIONS` riga 75, switch di `queueMigration` riga ~438)
- Test: `src/test/java/com/safjnest/lol/service/BraveryCuratedImportTest.java`

**Interfaces:**
- Consumes: `R2.list/read/bucket` (esistenti), `BraveryCurated.CuratedBuild.valid()`, `QueueHandler.background` tramite `queueMigrationOperation` (esistente).
- Produces:
  - `MongoDB` (su `braveryBuilds()`, costante privata `CURATED_KIND = "CURATED"`): `static List<Document> findCuratedBuilds(String patch, int champion)` (filtro `kind`, `patch`, `championId`, sort `id`), `static void saveCuratedBuild(Document build)` (imposta `kind`, `replaceOne` upsert su `_id`), `static Document findCuratedBuild(String id)`.
  - `BraveryCurated`: `load(patch, champion)` legge `MongoDB.findCuratedBuilds` e converte con il `MAPPER` già presente in `BraveryCurated` (`FAIL_ON_UNKNOWN_PROPERTIES` false, così `_id`, `kind`, `importedAt`, `publishedAt` vengono ignorati; passare da `document.toJson()`) scartando gli invalidi come oggi (stessi log `[Bravery] curated skip`); niente più dipendenza da `R2`. Nuovo `public static void invalidate(String patch, int champion)` → `CACHE.remove(patch + "|" + champion)`. Cache 10 min, `EXCLUDED` e regole di `valid()` invariati.
  - `BraveryCuratedImport`:
    - `record Entry(String key, Document document, String skipReason)`
    - `record Report(int read, int imported, int unchanged, int skipped, List<String> skippedKeys)`
    - `static Entry parse(String key, byte[] json)` (pura): chiave diversa da `bravery/<patch>/<championId>/<file>.json` → skip `"key"`; JSON illeggibile → skip `"json"`; `patch` o `championId` del documento diversi dalla chiave → skip `"path mismatch"`; `CuratedBuild.valid()` false → skip `"invalid"`; altrimenti `Document` = JSON intero + `_id` `curated/<patch>/<id>` + `kind` `CURATED` + `importedAt` (epoch ms).
    - `static Report run(String patch)` → `patch == null` importa tutto `bravery/`, altrimenti `bravery/<patch>/`. Per ogni entry valida: se esiste un documento con lo stesso `_id` e `provenance == "COMMUNITY"` non lo tocca (unchanged); se esiste ed è uguale escluso `importedAt` → unchanged; altrimenti `saveCuratedBuild`. A fine run `BraveryCurated.invalidate` per ogni `(patch, championId)` toccato.
  - `MongoMigration.importBraveryCurated(String patch)` → chiama `BraveryCuratedImport.run` e logga il `Report` con `BotLogger.info("[BraveryImport] ...")`.
  - `Test`: `MIGRATION_OPERATIONS` aggiunge `"bravery-curated [patch]"`; case `"bravery-curated"` → `queueMigrationOperation(event, "bravery-curated", "Bravery curated import", () -> MongoMigration.importBraveryCurated(patch))`, con `patch` validato come `major.minor` (stessa regex di `BraveryController`) o assente.
  - Script indici: `{ kind: 1, patch: 1, championId: 1, id: 1 }` su `bravery_build` con `partialFilterExpression: { kind: "CURATED" }` (le build generate non entrano nell'indice).

Uso: `!test migrate bravery-curated` (tutto) oppure `!test migrate bravery-curated 16.23`. Idempotente: rilanciarlo non duplica e non sovrascrive le build community.

- [ ] **Step 1: Test che falliscono**

```java
@Test void parse_acceptsCatalogFile()        // file galio dell'esempio, key "bravery/16.23/3/galio-gargoyle-of-durand.json" → document _id "curated/16.23/galio-gargoyle-of-durand", kind "CURATED", skipReason null
@Test void parse_skipsWrongKeyLayout()       // "bravery/16.23/galio.json" → "key"
@Test void parse_skipsBrokenJson()           // "{" → "json"
@Test void parse_skipsPathMismatch()         // key con championId 4, documento con 3 → "path mismatch"
@Test void parse_skipsInvalidBuild()         // items di 5 → "invalid"
@Test void parse_keepsAllSchemaFields()      // document contiene ratings, tags, roleOverrides come nel file
@Test void parse_doesNotCollideWithGeneratedKeys() // _id non contiene "|"
@Test void curatedFromDocument_matchesFile() // MAPPER.readValue(parse(...).document().toJson(), CuratedBuild.class).forRole(MID).summonerSpells() == [4, 14]
```

- [ ] **Step 2: Run** `mvn -q test -Dtest=BraveryCuratedImportTest` → FAIL.
- [ ] **Step 3: Implementare metodi `MongoDB`, `BraveryCurated` su Mongo, `BraveryCuratedImport`, `MongoMigration`, case in `Test`, script indici.** Aggiungere `bravery-curated [patch]` all'help di `test` in `rsc/commands.json` se l'help elenca le migrazioni.
- [ ] **Step 4: Run** `mvn -q test -Dtest=BraveryCuratedImportTest` → PASS, 8 test; `mvn -q compile` → BUILD SUCCESS.
- [ ] **Step 5: Verifica manuale su canary** (Mac/VPS): script indici, poi `!test migrate bravery-curated 16.23` → log `[BraveryImport] read=174 imported=174 unchanged=0 skipped=0`; rilanciato → `imported=0 unchanged=174`. `GET /api/lol/bravery?chaos=TROLL&champion=3&role=TOP&seed=<nuovo>` → `source: CURATED`; `db.bravery_build.find({kind: "CURATED"}).explain("executionStats")` con filtro patch/championId → IXSCAN.
- [ ] **Step 6: Commit (solo se autorizzato)** `feat(bravery): move curated catalog to Mongo with R2 import`

---

### Task 4: Rendering e pubblicazione nel catalogo Mongo

**Files:**
- Create: `src/main/java/com/safjnest/lol/service/BraveryTrollPublisher.java`
- Modify: `src/main/resources/bravery/build.schema.json`, `database/bravery/validate_catalog.py` (righe ~48 e ~261)
- Test: `src/test/java/com/safjnest/lol/service/BraveryTrollPublisherTest.java`

**Interfaces:**
- Consumes: `TrollSubmission` (Task 2), `MongoDB.saveCuratedBuild(Document)` e `BraveryCurated.invalidate` (Task 3), `ChampionUtils.getChampion(int).getKey()` per `championKey`.
- Produces:
  - `public static String buildId(TrollSubmission submission)` → `slug(troll.name)` (lowercase ASCII, non alfanumerici → `-`, trim `-`, max 40) + `-` + primi 8 caratteri del reviewId senza `-`. Deve rispettare `^[a-z0-9]+(-[a-z0-9]+)+$`; nome vuoto dopo slug → `community`.
  - `public static ObjectNode render(TrollSubmission submission, String patch, String championKey, String reviewer, LocalDate today)`.
  - `public String publish(TrollSubmission submission, String patch, String reviewer)` → `MongoDB.saveCuratedBuild(JsonCodec.toDocument(render(...)))` con `publishedAt`, poi `BraveryCurated.invalidate(patch, championId)`, ritorna `buildId`. Errore Mongo → `Exception(Type.UNAVAILABLE, "bravery_publish_failed", ...)`.

Mappa dei campi di `render` (tutti i campi `required` dello schema, nessun altro):

| Campo JSON | Valore |
|---|---|
| `schemaVersion` | `1` |
| `id` | `buildId(submission)` |
| `championId`, `championKey`, `patch` | da submission / parametri |
| `name`, `description` | `troll.name`, `troll.description` |
| `synergy` | `troll.strategy` |
| `primaryRole`, `optionalRoles` | `roles[0]`, `roles[1..]` |
| `startingItems` | `starter` |
| `items`, `runes`, `summonerSpells`, `skillOrder` | dal payload |
| `situationalItems`, `inspirations` | `[]` |
| `evolutionOrder` | `null` |
| `roleOverrides` | `UTILITY` → `{ "items": roleItems(items, supportItem) }`; `JUNGLE` → `{ "items": roleItems(items, jungleItem), "summonerSpells": [summonerSpells[0], 11] }`; nessuno dei due → `{}` |
| `tags` | `["community"]` |
| `ratings` | `null` |
| `provenance` | `"COMMUNITY"` |
| `author` | `troll.author` |
| `verification` | `"THEORETICAL"` |
| `status` | `"APPROVED"` |
| `reviewedBy` | `reviewer` (`"discord:<userId>"`) |
| `createdAt` | data di `submittedAt` (Europe/Rome, `yyyy-MM-dd`) |
| `updatedAt` | `today` |

Schema: `ratings` diventa `"oneOf": [{ ...oggetto attuale... }, { "type": "null" }]`; il validatore Python accetta `null` solo con `provenance == "COMMUNITY"`.

- [ ] **Step 1: Test che falliscono**

```java
@Test void buildId_slugsNameAndSuffixesReviewId()  // name "Gargoyle of Durand!!", reviewId "1a2b3c4d-..." → "gargoyle-of-durand-1a2b3c4d"
@Test void buildId_fallsBackWhenNameHasNoAscii()   // name "———" → startsWith "community-"
@Test void render_hasExactlySchemaFields()         // fieldNames == required dello schema (leggere build.schema.json dal classpath)
@Test void render_mapsTrollAndRoles()              // synergy == strategy, primaryRole "TOP", optionalRoles ["MID"], provenance "COMMUNITY", status "APPROVED", ratings isNull
@Test void render_excludesContactAndSummoner()     // render.toString() non contiene "player@example.com" né il puuid
@Test void render_isReadableByBraveryCurated()     // MAPPER di BraveryCurated legge il JSON in CuratedBuild e valid() == true
@Test void render_roleOverridesCarryRoleItems()    // roles [TOP, JUNGLE, UTILITY]: forRole(UTILITY).items().get(0) == supportItem, forRole(JUNGLE).summonerSpells() contiene 11, forRole(TOP).items() == items
```

Per `render_isReadableByBraveryCurated` `CuratedBuild.valid()` è package-private: il test sta in `com.safjnest.lol.service`, quindi è visibile.

- [ ] **Step 2: Run** `mvn -q test -Dtest=BraveryTrollPublisherTest` → FAIL.
- [ ] **Step 3: Implementare `BraveryTrollPublisher`, modifiche schema e validatore Python.**
- [ ] **Step 4: Run** `mvn -q test -Dtest=BraveryTrollPublisherTest` → PASS, 7 test.
- [ ] **Step 5: Verificare il validatore Python** — salvare l'output di `render` della fixture in `/tmp/troll/16.23/3/<id>.json` (stampato da un test temporaneo o da jshell) e lanciare `python3 database/bravery/validate_catalog.py /tmp/troll` (controllare in `database/bravery/README.md` la sintassi esatta della root). Expected: 0 errori. Poi sul catalogo reale `python3 database/bravery/validate_catalog.py` → stesso esito di prima della modifica (174 build).
- [ ] **Step 6: Commit (solo se autorizzato)** `feat(bravery): publish approved community builds to the curated catalog`

---

### Task 5: `BraveryTrollService` (owner del caso d'uso)

**Files:**
- Create: `src/main/java/com/safjnest/lol/service/BraveryTrollService.java`
- Create: `src/main/java/com/safjnest/lol/model/TrollBuild.java`
- Modify: `src/main/java/com/safjnest/lol/model/TrollBuildPage.java` (aggiungere il record pagina)
- Test: `src/test/java/com/safjnest/lol/service/BraveryTrollServiceTest.java`, `src/test/java/com/safjnest/lol/service/FakeTrollStore.java`

**Interfaces:**
- Consumes: Task 1 (`validate`, `fingerprint`), Task 2 (`TrollSubmission`, metodi `MongoDB`, `TrollBuildPage.Query`), Task 4 (`BraveryTrollPublisher.publish`), `PatchUtils.getPatch()`, `BraveryCatalog.forPatch`, `MongoDB.findSummonersByPuuids(List<String>)`.
- Produces:
  - `record TrollBuild(String buildId, String patch, int championId, List<String> roles, List<Integer> summonerSpells, List<Integer> starter, List<Integer> items, Integer supportItem, Integer jungleItem, BraveryCurated.Runes runes, List<String> skillOrder, TrollBuildPayload.Troll troll, Summoner summoner, long approvedAt)` con `record Summoner(String puuid, String region, String riotId)`; `riotId` nullable.
  - `record TrollBuildPage(int page, int pageSize, long total, long pages, List<TrollBuild> builds)` + `Query` del Task 2.
  - In `BraveryTrollService`:
    - `public static final int MAX_PENDING_PER_EMAIL = 3;`, `public static final int MAX_PENDING = 100;`, `public static final int MAX_REASON = 300;`
    - `interface Store` con gli stessi metodi del Task 2 senza prefisso `MongoDB` (`insert`, `find`, `decide`, `markPublished`, `attachMessage`, `countPending(String email)`, `fingerprintTaken`, `findApproved`, `countApproved`, `riotIds(List<String> puuids) → Map<String, String>`); impl privata `MongoStore` che delega a `MongoDB`.
    - `interface Publisher { String publish(TrollSubmission submission, String patch, String reviewer); }`
    - `interface Notifier { void submitted(TrollSubmission submission, Consumer<String> messageId); void decided(TrollSubmission submission); }` con `Notifier.NONE` no-op.
    - `public static void notifier(Notifier value)` — registrazione statica fatta da `Bot` (Task 6); default `Notifier.NONE` così l'API funziona senza bot.
    - `public BraveryTrollService()` e `BraveryTrollService(Store store, Publisher publisher, Function<String, BraveryCatalog> catalogs, Supplier<String> currentPatch, Clock clock)` package-private; il notifier si legge dal campo statico (per i test: setter statico + reset in `@AfterEach`).
    - `public TrollSubmission.View submit(TrollBuildPayload payload)`
    - `public TrollSubmission.View status(String reviewId)`
    - `public TrollBuildPage approved(TrollBuildPage.Query query)`
    - `public TrollSubmission.View decide(String reviewId, TrollSubmission.Status target, String reason, String moderatorId)`

Comportamento (decisioni che i test fissano):

- `submit`: patch = `currentPatch`, `validate(payload, catalogs.apply(patch))`, limiti nell'ordine: globale (`countPending(null) >= 100`) → per email (`>= 3`) entrambi `Exception(RATE_LIMITED, "bravery_submission_limit")`; fingerprint preso → `Exception(CONFLICT, "bravery_submission_duplicate")`. reviewId = `UUID.randomUUID().toString()`. `insert`, poi `notifier.submitted(s, id -> store.attachMessage(reviewId, id))` in try/catch: un errore del notifier si logga e non cambia la risposta.
- `status`: reviewId non UUID valido o non trovato → `Exception(NOT_FOUND, "bravery_submission_not_found")`.
- `decide`:
  - `target == PENDING` → `INVALID_REQUEST "invalid_status"`; `reason` > 300 → `INVALID_REQUEST "invalid_reason"`; `reason` con `ACCEPTED` → ignorato.
  - submission assente → `NOT_FOUND`.
  - già nello stato `target`: `REJECTED` → ritorna la view invariata; `ACCEPTED` e pubblicata → view invariata; `ACCEPTED` non pubblicata → ritenta solo `publish` (retry).
  - stato diverso da `PENDING` e da `target` → `CONFLICT "bravery_submission_decided"`.
  - `ACCEPTED` da `PENDING`: patch = `currentPatch`; se ≠ `submission.patch()` rivalidare con `catalogs.apply(patch)`, errore → `CONFLICT "bravery_build_outdated"` (nessun cambio di stato). Poi `store.decide(...)`; `null` → rileggere e rispondere `CONFLICT "bravery_submission_decided"` (CAS perso). Poi `publisher.publish(s, patch, "discord:" + moderatorId)`, `store.markPublished(...)`; errore di publish → stato resta `ACCEPTED` non pubblicato, `notifier.decided(s)` comunque, poi rilanciare `UNAVAILABLE "bravery_publish_failed"`.
  - `REJECTED` da `PENDING`: `store.decide` con reason `strip()` (vuota → `null`).
  - Dopo ogni cambio di stato riuscito: `notifier.decided(updated)` (errori loggati).
- `approved`: `pages = ceil(total / limit)`, riotId risolti in batch solo per le build con summoner.

`FakeTrollStore`: mappa in memoria che emula il CAS (`decide` cambia solo se `PENDING`), con flag `failNextDecide` per simulare il CAS perso.

- [ ] **Step 1: Test che falliscono**

```java
@Test void submit_storesPendingAndReturnsReviewId()           // view.status PENDING, UUID valido, store.find(reviewId).patch == "16.23"
@Test void submit_notifierFailureDoesNotFailRequest()          // notifier lancia RuntimeException → view PENDING
@Test void submit_attachesDiscordMessageId()                   // notifier chiama consumer("123") → store.find(id).discordMessageId == "123"
@Test void submit_limitsPendingPerEmail()                      // 3 pending con stessa email (fingerprint diversi) → 4ª RATE_LIMITED "bravery_submission_limit"
@Test void submit_limitsPendingGlobally()                      // countPending(null) == 100 → RATE_LIMITED
@Test void submit_rejectsDuplicateFingerprint()                // stessa build due volte → CONFLICT "bravery_submission_duplicate"
@Test void status_unknownIsNotFound()                          // "not-a-uuid" e UUID casuale → NOT_FOUND
@Test void status_viewHasNoEmail()                             // JsonMapper.writeValueAsString(view) non contiene "email"
@Test void decide_acceptPublishesAndSetsDecision()             // status ACCEPTED, decidedAt == clock, published true, publisher chiamato 1 volta con reviewer "discord:42"
@Test void decide_rejectStoresTrimmedReason()                  // reason "  meh  " → "meh"; publisher mai chiamato
@Test void decide_rejectBlankReasonIsNull()
@Test void decide_reasonTooLongIsInvalid()                     // 301 caratteri → INVALID_REQUEST "invalid_reason"
@Test void decide_pendingTargetIsInvalid()
@Test void decide_concurrentSecondDecisionConflicts()          // failNextDecide → CONFLICT "bravery_submission_decided", publisher mai chiamato
@Test void decide_rejectAfterAcceptConflicts()
@Test void decide_sameTargetIsIdempotent()                     // REJECTED due volte → stessa view, notifier.decided chiamato 1 volta
@Test void decide_publishFailureKeepsAcceptedAndRetryPublishes() // publisher fallisce → UNAVAILABLE, find().status ACCEPTED, published false; secondo decide ACCEPTED con publisher ok → published true
@Test void decide_revalidatesOnCurrentPatch()                  // currentPatch "16.24" con catalogo senza l'item 3111 → CONFLICT "bravery_build_outdated", status PENDING
@Test void decide_publishesUnderCurrentPatch()                 // currentPatch "16.24" catalogo compatibile → markPublished con patch "16.24"
@Test void approved_paginatesAndResolvesRiotId()               // 3 accettate, limit 2, page 2 → 1 build, total 3, pages 2, riotId risolto
@Test void approved_excludesUnpublished()
```

- [ ] **Step 2: Run** `mvn -q test -Dtest=BraveryTrollServiceTest` → FAIL.
- [ ] **Step 3: Implementare `TrollBuild`, `TrollBuildPage`, `BraveryTrollService`.**
- [ ] **Step 4: Run** `mvn -q test -Dtest=BraveryTrollServiceTest` → PASS, 21 test.
- [ ] **Step 5: Commit (solo se autorizzato)** `feat(bravery): troll submission service with moderation flow`

---

### Task 6: Moderazione Discord

**Files:**
- Create: `src/main/java/com/safjnest/lol/message/BraveryReviewMessage.java`
- Create: `src/main/java/com/safjnest/lol/message/BraveryReviewHandler.java`
- Modify: `src/main/java/com/safjnest/config/BotSettings.java` (campo dopo `coOwnersIds`), `beebot.example.yml` (entrambi i profili `beebot` e `canary`)
- Modify: `src/main/java/com/safjnest/bot/events/EventButtonHandler.java:115` (accanto al guard `LeagueMessage.BUTTON_ID_PREFIX`)
- Modify: `src/main/java/com/safjnest/bot/Bot.java:232`
- Test: `src/test/java/com/safjnest/lol/message/BraveryReviewMessageTest.java`

**Interfaces:**
- Consumes: `BraveryTrollService.decide`, `BraveryTrollService.notifier(Notifier)`, `TrollSubmission`, `ChampionUtils.getChampion(id).getName()` e `getChampionProfilePic(id)`, `Bot.getJDA()`, `Bot.getSettings()`.
- Produces:
  - `BraveryReviewMessage`:
    - `public static final String PREFIX = "bravery";`
    - `public static final String APPROVE = "bravery-approve-";`, `REJECT = "bravery-reject-";`, `REASON = "reason";`
    - `public static MessageEmbed embed(TrollSubmission submission, Function<Integer, String> itemNames)`
    - `public static List<ActionRow> components(TrollSubmission submission)` — `PENDING` → [Approve SUCCESS, Reject DANGER]; `ACCEPTED` non pubblicata → [Retry publish SUCCESS con id `APPROVE`]; altrimenti lista vuota.
    - `public static Modal rejectModal(String reviewId)` — titolo `Reject build`, TextInput `REASON` PARAGRAPH, opzionale, max 300.
    - `public static String reviewId(String componentId)` — togli `APPROVE`/`REJECT`, ritorna `null` se il prefisso non combacia.
    - `static String maskEmail(String email)` → `p***@example.com` (primo carattere + `***` + dominio).
  - `BraveryReviewHandler extends ListenerAdapter implements BraveryTrollService.Notifier`:
    - `onButtonInteraction`: ignora se non inizia con `PREFIX + "-"`; utente non owner/co-owner → reply effimera `You can't moderate troll builds.`; Approve → `deferEdit()`, `decide(id, ACCEPTED, null, userId)` su executor (mai sul thread JDA: Mongo è bloccante); Reject → `replyModal(rejectModal(id))`.
    - `onModalInteraction`: modal id inizia con `REJECT` → `deferEdit()`, `decide(id, REJECTED, reason, userId)`.
    - Errori di `decide` (`Exception`) → `event.getHook().sendMessage(message).setEphemeral(true)`.
    - `submitted(s, messageId)`: canale `Bot.getSettings().getBraveryReviewChannelId()`; assente o canale non trovato → log warn e ritorno; altrimenti `sendMessageEmbeds(embed).setComponents(components).queue(m -> messageId.accept(m.getId()), failure -> log)`.
    - `decided(s)`: se `discordMessageId == null` ritorno; altrimenti `editMessageEmbedsById(...).setComponents(components(s)).queue(null, log)`.
  - `BotSettings.braveryReviewChannelId` (`String`).

Embed (testi in inglese, come gli altri embed del bot; colore `Bot.getColor()` per PENDING, `0x2ECC71` ACCEPTED, `0xE74C3C` REJECTED):
- Title: `troll.name`; author: `<ChampionName> · <roles joined " / ">`; thumbnail: icona campione.
- Description: `troll.strategy` (escape con `MarkdownSanitizer.escape`).
- Fields inline: `Items` (nomi via `itemNames`, uno per riga), `Starter`, `Spells`, `Skill order` (`W > Q > E`), `Runes` (id keystone + alberi), `Support item` / `Jungle item` (solo se presenti), `Author` (`troll.author`), `Contact` (`maskEmail`), `Summoner` (`puuid` abbreviato + region, solo se presente).
- Field non inline `Description`: `troll.description` troncata a 1024.
- Field `Decision` (solo se decisa): `Accepted by <@id> · <t:epoch:R>` oppure `Rejected by <@id> · <t:epoch:R>` + `\nReason: ...`; `ACCEPTED` non pubblicata aggiunge `\nPublish failed, retry.`.
- Footer: `Review <reviewId> · patch <patch>`; timestamp `submittedAt`.

Registrazione in `Bot`: `BraveryReviewHandler bravery = new BraveryReviewHandler(); jda.addEventListener(bravery); BraveryTrollService.notifier(bravery);`.

- [ ] **Step 1: Test che falliscono**

```java
@Test void components_pendingHasApproveAndReject()   // custom id "bravery-approve-<id>" e "bravery-reject-<id>", stili SUCCESS/DANGER
@Test void components_unpublishedAcceptedHasRetry()  // un solo bottone, id "bravery-approve-<id>", label "Retry publish"
@Test void components_decidedHasNone()
@Test void reviewId_parsesBothPrefixes()            // e null per "sound-x"
@Test void embed_masksEmail()                       // nessun field contiene "player@example.com", Contact == "p***@example.com"
@Test void embed_showsRejectionReason()             // field Decision contiene "Reason: meh"
@Test void embed_truncatesLongDescription()         // description 1000 → field value length <= 1024
@Test void customIdsFitDiscordLimit()               // APPROVE + UUID length <= 100
```

- [ ] **Step 2: Run** `mvn -q test -Dtest=BraveryReviewMessageTest` → FAIL.
- [ ] **Step 3: Implementare messaggio, handler, setting, guard in `EventButtonHandler`, registrazione in `Bot`.**
- [ ] **Step 4: Run** `mvn -q test -Dtest=BraveryReviewMessageTest` → PASS, 8 test; `mvn -q compile` → BUILD SUCCESS.
- [ ] **Step 5: Verifica manuale su canary** (Mac/VPS, profilo `canary`, `braveryReviewChannelId` impostato): una POST (Task 7) produce l'embed; Approve da un account non owner → messaggio effimero; Approve da owner → embed verde senza bottoni e build nel catalogo Mongo; Reject con motivo → embed rosso con `Reason`.
- [ ] **Step 6: Commit (solo se autorizzato)** `feat(bravery): discord review for troll submissions`

---

### Task 7: Endpoint HTTP

**Files:**
- Modify: `src/main/java/com/safjnest/spring/controller/lol/BraveryController.java`
- Create: `src/main/java/com/safjnest/spring/controller/beebot/BraveryModerationController.java`
- Test: `src/test/java/com/safjnest/spring/controller/lol/BraveryControllerTest.java`, `src/test/java/com/safjnest/spring/controller/beebot/BraveryModerationControllerTest.java`

**Interfaces:**
- Consumes: `BraveryTrollService` (Task 5), `LolApiParameters.optionalChampion/region/page/limit/validateQueryParameters`, `BraveryController.role(String)` (esistente, privato: riusarlo nello stesso controller), `AuthFilter.AUTH_CONTEXT`, `AuthContext.user().id()`, `ApiExceptionHandler`.
- Produces:
  - `BraveryController(BraveryService braveryService, BraveryTrollService trollService)` package-private; il costruttore pubblico esistente crea entrambi.
  - `@PostMapping(value = "/bravery/troll-builds/submissions", consumes = APPLICATION_JSON_VALUE)` → `201 Created`, `Location: /api/lol/bravery/troll-builds/submissions/{reviewId}`, body `TrollSubmission.View`.
  - `@GetMapping("/bravery/troll-builds/submissions/{reviewId}")` → `200 View`.
  - `@GetMapping("/bravery/troll-builds")` parametri `role`, `champion`, `puuid`, `region`, `page` (default 1), `limit` (default 20, 1..50); `puuid` senza `region` o viceversa → 400; parametri sconosciuti → 400 (`validateQueryParameters`). Niente `@Cached`.
  - `BraveryModerationController` `@RequestMapping("/api/beebot/bravery/troll-builds")`, `@PatchMapping("/submissions/{reviewId}")` body `record Decision(TrollSubmission.Status status, String reason)` → `200 View`; utente non in `ownerId ∪ coOwnersIds` → `Exception(FORBIDDEN, "forbidden")`. Owner e co-owner letti da `Bot.getSettings()` tramite un `Predicate<String> moderator` iniettabile nel costruttore package-private.
  - Body POST > 16 KB → 413: impostare `maxPostSize`/controllo `Content-Length` nel controller (`request.getContentLengthLong() > 16384` → `Exception(INVALID_REQUEST, "payload_too_large")`; verificare se `ApiErrors` mappa un tipo più adatto).

Contratto (handoff frontend):

```http
POST /api/lol/bravery/troll-builds/submissions
Authorization: Bearer <lolBearerToken>
Content-Type: application/json

{
  "engineVersion": 6,
  "chaos": "TROLL",
  "championId": 3,
  "roles": ["TOP", "MID"],
  "summonerSpells": [4, 12],
  "starter": [1054, 2003],
  "items": [3111, 6664, 2504, 4401, 8020, 3065],
  "supportItem": null,
  "jungleItem": null,
  "runes": { "primaryTree": 8400, "keystone": 8437, "primaryRunes": [8446, 8444, 8242],
             "secondaryTree": 8200, "secondaryRunes": [8226, 8237], "statShards": [5007, 5001, 5011] },
  "skillOrder": ["W", "Q", "E"],
  "troll": { "name": "Gargoyle of Durand", "strategy": "Stack only magic resist...", "description": "...", "author": "Sunyx" },
  "contact": { "email": "player@example.com" },
  "summoner": { "puuid": "...", "region": "EUW1" }
}

201 Created
Location: /api/lol/bravery/troll-builds/submissions/6f1c...e2
{ "reviewId": "6f1c...e2", "status": "PENDING", "submittedAt": 1765270000000,
  "decidedAt": null, "rejectionReason": null, "buildId": null, "published": false }
```

```http
GET /api/lol/bravery/troll-builds?role=TOP&champion=3&page=1&limit=20
200 { "page": 1, "pageSize": 20, "total": 1, "pages": 1, "builds": [ { "buildId": "gargoyle-of-durand-6f1c0a9b", "patch": "16.23", "championId": 3, "roles": ["TOP","MID"], ..., "troll": {...}, "summoner": { "puuid": "...", "region": "EUW1", "riotId": "Name#TAG" }, "approvedAt": 1765280000000 } ] }
```

```http
PATCH /api/beebot/bravery/troll-builds/submissions/{reviewId}
Authorization: Bearer <sessione Discord>
{ "status": "REJECTED", "reason": "Items in conflict" }
200 View | 403 forbidden | 404 bravery_submission_not_found | 409 bravery_submission_decided | 409 bravery_build_outdated | 503 bravery_publish_failed
```

- [ ] **Step 1: Test che falliscono** (`MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new ApiExceptionHandler())`, service costruito con `FakeTrollStore` del Task 5 — spostarlo in un package test condiviso o duplicare un fake minimo)

```java
// BraveryControllerTest
@Test void submit_returns201WithLocation()          // header Location endsWith reviewId, jsonPath $.status == "PENDING"
@Test void submit_unknownFieldIs400()               // campo "foo" nel body
@Test void submit_invalidBuildIs400WithCode()       // engineVersion 5 → code "invalid_troll_build" (verificare il nome del campo nella risposta di ApiErrors)
@Test void submit_tooLargeIsRejected()
@Test void status_responseHasNoEmailField()         // body non contiene "email"
@Test void status_unknownIs404()
@Test void list_supportAliasFiltersUtility()        // role=SUPPORT → query.role UTILITY
@Test void list_puuidWithoutRegionIs400()
@Test void list_limitOutOfRangeIs400()              // limit=51
@Test void list_unknownParameterIs400()
// BraveryModerationControllerTest
@Test void patch_nonModeratorIs403()
@Test void patch_acceptReturnsView()                // $.status ACCEPTED, $.published true
@Test void patch_pendingTargetIs400()
@Test void patch_alreadyDecidedIs409()
```

`AuthContext` nei test: impostare la request attribute `AuthFilter.AUTH_CONTEXT` con `requestAttr(...)`, costruendo `AuthContext`/`AuthUser` con valori finti.

- [ ] **Step 2: Run** `mvn -q test -Dtest='Bravery*ControllerTest'` → FAIL.
- [ ] **Step 3: Implementare gli endpoint.**
- [ ] **Step 4: Run** `mvn -q test -Dtest='Bravery*ControllerTest'` → PASS, 14 test.
- [ ] **Step 5: Suite completa** `mvn -q test` → PASS (Task 1–7, 86 test).
- [ ] **Step 6: Commit (solo se autorizzato)** `feat(bravery): troll build submission and moderation endpoints`

---

### Task 8: Documentazione operativa e verifica end-to-end

**Files:**
- Modify: `docs/configuration.md` (sezione bot profile + Mongo indexes + catalogo Bravery), `database/bravery/README.md` (sezione "Community submissions"), `database/nosql/mongo/README.md`

**Interfaces:**
- Consumes: tutto il resto.
- Produces: documentazione di `braveryReviewChannelId`, script indici, ciclo di vita `PENDING → ACCEPTED|REJECTED`, documenti `kind: CURATED` in `bravery_build`, nota "le build già salvate in `bravery_build` non vedono build approvate dopo", limiti anti-spam, comando di import e passaggio del catalogo da R2 a Mongo.

- [ ] **Step 1: Aggiornare i tre file.**
- [ ] **Step 2: `git diff --check`** → nessun output.
- [ ] **Step 3: Verifica in ambiente reale (canary)**: POST con curl e token Bearer → 201; embed nel canale; GET status → PENDING; Approve → GET status `ACCEPTED` + `published: true`; documento presente in `bravery_build` con `_id` `curated/<patch>/<buildId>` e `kind: "CURATED"`; `GET /api/lol/bravery?chaos=TROLL&champion=<id>&role=<role>&seed=<nuovo>` può restituire `source: CURATED` con il nome inviato (entro 10 minuti senza invalidazione, subito con invalidazione); `GET /api/lol/bravery/troll-builds?champion=<id>` la elenca. Reject di una seconda submission → status `REJECTED` con motivo, niente nel catalogo.
- [ ] **Step 4: Riportare a Sunyx cosa è verificato da test, cosa in canary.** Commit solo se richiesto.

---

## Spec

Richiesta di Sunyx (2026-12-09):

- API per inviare una build dal sito; salvataggio iniziale `pending` con `review_id` per consultarne lo stato.
- Embed semplice nel canale Discord privato con pulsanti Approve e Reject.
- Stati pending, accepted, rejected con data decisione ed eventuale motivazione del rifiuto.
- Collegamento opzionale al summoner tramite PUUID e regione.
- Solo le build approvate nel catalogo Bravery. Aggiornamento 2026-12-09: il catalogo passa da R2 a Mongo `bravery_build` (con `kind`), con un comando che copia le build da R2 a Mongo.
- La submission deve specificare support item e jungle item.
- Endpoint `troll-builds` sotto il namespace Bravery con lista delle approvate, filtri role, champion, summoner, paginazione.
- Endpoint di stato tramite `review_id`.
- Payload: `engineVersion` 6, `chaos` TROLL, `championId`, `roles`, `summonerSpells`, `starter`, `items`, `runes`, `skillOrder`, `troll` (`name`, `strategy`, `description`, `author`), `contact.email`.
- POST per la creazione, PATCH per le transizioni di stato. Riusare DTO, servizi, repository e handler Discord esistenti.
