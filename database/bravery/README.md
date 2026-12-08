# Curated Bravery catalog

The curated catalog feeds the `EDITORIAL` Bravery strategy with hand-written
off-meta builds. The engine exposes approved builds with `source: CURATED`;
where a build came from is tracked separately by `provenance`
(`INTERNAL` or `COMMUNITY`).

## Layout

```text
src/main/resources/bravery/
├── build.schema.json
└── builds/
    └── <patch>/              e.g. 16.23 (Data Dragon 16.23.1)
        └── <championId>/     Riot numeric champion key
            └── <buildId>.json
```

One file holds one build. `buildId` is `<championKey lowercase>-<slug>` and must
never change once published; a champion can have any number of builds.

## Build contract

The loadout fields follow the engine response (`BraveryBuild`):

- `items`: up to six final items in purchase order. `UTILITY` builds put the
  support item upgrade in the list and start with World Atlas, `JUNGLE` builds put
  the jungle pet in the list and start with it, as `BraveryService.enforceRole` does.
  Tier 3 boots are only valid in `MID`.
- `runes`: the `RuneSignature` shape. `statShards` are offense, flex, defense.
- `summonerSpells`: two `CLASSIC` spells, Smite only and always in `JUNGLE`.
- `skillOrder`: max order of Q, W, E. `firstLevels` is the optional level 1-3 path.
- `evolutionOrder`: null unless the champion has evolutions or augments.

Catalog fields: `primaryRole`, `optionalRoles` and `roleOverrides` (one build
covers several roles; an override may replace `startingItems`, `items`,
`situationalItems`, `runes`, `summonerSpells`, `skillOrder`, `firstLevels` and
add `notes`), `ratings` (`playability`, `originality`, `trollFactor`, 1 to 5,
editorial and not statistics), `tags`, `author`, `inspirations`, `verification`
(`THEORETICAL` or `TESTED` in a real game), `status`, `reviewedBy`, `createdAt`,
`updatedAt`.

## Review workflow

`DRAFT` → `PENDING_REVIEW` → `APPROVED` or `REJECTED`; `ARCHIVED` retires a
build without deleting it. Only `APPROVED` builds are public. A build becomes
`APPROVED` only through a human review that sets `reviewedBy`; AI-written builds
(`author: iodid-ai`) are never approved automatically.

## Validation

```bash
python3 database/bravery/validate_catalog.py
python3 database/bravery/validate_catalog.py --patch 16.23 --report /tmp/bravery-report.json
python3 database/bravery/validate_catalog.py --fetch 16.24.1
```

The validator reads a compact Data Dragon reference from `database/bravery/ref/`
(the newest one by default, or `--ref FILE`). `--fetch VERSION` downloads a new
patch and writes its reference. It checks schema fields, ids and folders,
champion keys, final items, boots, support and jungle items, exclusive item
groups (`BraveryRules` groups plus Spellblade), starting gold when the reference
has prices, rune trees and rows, stat shard rows, summoner spells, skill order
and every role override.

On a new patch, run it against the new reference: builds that use removed items,
runes or spells are listed as `NEEDS_REVIEW` and are never rewritten. Ability
changes cannot be detected from Data Dragon, so patch notes still need a manual
pass for the champions they touch.

Future publication to R2 (`bravery/catalog/manifest.json` and
`bravery/catalog/champions/<championId>.json`) should export only `APPROVED`
builds; drafts and pending builds stay in the repository.
