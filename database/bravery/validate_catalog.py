#!/usr/bin/env python3
import argparse
import datetime
import json
import re
import sys
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DEFAULT_BUILDS = ROOT / "src/main/resources/bravery/builds"
DEFAULT_REF_DIR = Path(__file__).resolve().parent / "ref"
DDRAGON = "https://ddragon.leagueoflegends.com/cdn/{version}/data/en_US/{file}"

SCHEMA_VERSION = 1
ROLES = {"TOP", "JUNGLE", "MID", "BOT", "UTILITY"}
STATUSES = {"DRAFT", "PENDING_REVIEW", "APPROVED", "REJECTED", "ARCHIVED"}
PROVENANCES = {"INTERNAL", "COMMUNITY"}
VERIFICATIONS = {"THEORETICAL", "TESTED"}
SKILLS = {"Q", "W", "E"}
RATINGS = ("playability", "originality", "trollFactor")
OVERRIDABLE = {"startingItems", "items", "situationalItems", "runes", "summonerSpells", "skillOrder", "firstLevels", "notes"}
ID_PATTERN = re.compile(r"^[a-z0-9]+(-[a-z0-9]+)+$")
DATE_PATTERN = re.compile(r"^\d{4}-\d{2}-\d{2}$")

SMITE = 11
CASSIOPEIA = 69
STARTING_GOLD = 500
JUNGLE_PETS = {1101, 1102, 1103}
SUPPORT_ITEMS = {3869, 3870, 3871, 3876, 3877}
SUPPORT_STARTER = 3865
EXTRA_BOOTS = {3172}
SHARDS = [{5005, 5007, 5008}, {5001, 5008, 5010}, {5001, 5011, 5013}]
EXCLUSIVE_GROUPS = {
    "HYDRA": {3074, 3748, 6698},
    "LIFELINE": {3053, 3156, 6673, 2525},
    "MANA_CHARGE": {3003, 3004, 3119},
    "LAST_WHISPER": {3033, 3036, 6694},
    "BLIGHT": {3135, 3137},
    "QUICKSILVER": {3139, 6035},
    "SPELLBLADE": {3057, 3078, 3100, 3508, 6662, 2510, 3877},
}

REQUIRED = {
    "schemaVersion": int, "id": str, "championId": int, "championKey": str, "patch": str, "name": str,
    "description": str, "synergy": str, "primaryRole": str, "optionalRoles": list, "startingItems": list,
    "items": list, "situationalItems": list, "runes": dict, "summonerSpells": list, "skillOrder": list,
    "roleOverrides": dict, "tags": list, "ratings": dict, "provenance": str, "author": str,
    "inspirations": list, "verification": str, "status": str, "createdAt": str, "updatedAt": str,
}


class Reference:

    def __init__(self, data):
        self.version = data["version"]
        self.champions = {int(key): value for key, value in data["champions"].items()}
        self.items = {int(key): value for key, value in data["items"].items()}
        self.runes = {int(key): rows for key, rows in data["runes"].items()}
        self.spells = set(data["spells"])
        self.rune_rows = {}
        for style, rows in self.runes.items():
            for row, ids in enumerate(rows):
                for rune in ids:
                    self.rune_rows[rune] = (style, row)

    def name(self, item):
        return self.items[item][0] if item in self.items else str(item)

    def is_boots(self, item):
        return item in self.items and (self.items[item][2] == 1 or item in EXTRA_BOOTS)

    def is_upgraded_boots(self, item):
        return self.is_boots(item) and self.items[item][1] == 0

    def is_final(self, item):
        if item not in self.items or item == 1001:
            return False
        entry = self.items[item]
        if item in JUNGLE_PETS or item in SUPPORT_ITEMS:
            return True
        if self.is_boots(item):
            return entry[3] == 1
        return entry[1] == 0 and entry[3] == 1

    def is_starter(self, item):
        return item in self.items and self.items[item][3] == 0

    def gold(self, item):
        entry = self.items.get(item)
        return entry[4] if entry and len(entry) > 4 else None


def fetch_reference(version):
    def load(file):
        with urllib.request.urlopen(DDRAGON.format(version=version, file=file), timeout=30) as response:
            return json.load(response)

    champions = load("champion.json")["data"]
    items = load("item.json")["data"]
    runes = load("runesReforged.json")
    spells = load("summoner.json")["data"]

    compact_items = {}
    for key, item in items.items():
        if int(key) >= 10000 or not item.get("maps", {}).get("11") or not item["gold"].get("purchasable"):
            continue
        if item.get("inStore") is False or item.get("requiredChampion") or item.get("requiredAlly"):
            continue
        compact_items[key] = [item["name"], 1 if item.get("into") else 0, 1 if "Boots" in item.get("tags", []) else 0,
                              1 if item.get("from") else 0, item["gold"]["total"]]

    return {
        "version": version,
        "champions": {champion["key"]: champion["id"] for champion in champions.values()},
        "items": compact_items,
        "runes": {str(style["id"]): [[rune["id"] for rune in slot["runes"]] for slot in style["slots"]] for style in runes},
        "spells": sorted(int(spell["key"]) for spell in spells.values() if "CLASSIC" in spell.get("modes", [])),
    }


def check_runes(runes, ref, errors):
    keys = {"primaryTree", "keystone", "primaryRunes", "secondaryTree", "secondaryRunes", "statShards"}
    if set(runes) != keys:
        errors.append(f"runes: expected keys {sorted(keys)}")
        return

    primary, secondary = runes["primaryTree"], runes["secondaryTree"]
    if primary not in ref.runes or secondary not in ref.runes:
        errors.append(f"runes: unknown tree {primary}/{secondary}")
        return
    if primary == secondary:
        errors.append("runes: primary and secondary tree must differ")

    if ref.rune_rows.get(runes["keystone"]) != (primary, 0):
        errors.append(f"runes: keystone {runes['keystone']} is not in tree {primary}")

    rows = sorted(ref.rune_rows.get(rune, (None, -1))[1] for rune in runes["primaryRunes"]
                  if ref.rune_rows.get(rune, (None,))[0] == primary)
    if len(runes["primaryRunes"]) != 3 or rows != [1, 2, 3]:
        errors.append(f"runes: primaryRunes {runes['primaryRunes']} must be one per row of tree {primary}")

    rows = [ref.rune_rows.get(rune, (None, -1))[1] for rune in runes["secondaryRunes"]
            if ref.rune_rows.get(rune, (None,))[0] == secondary]
    if len(runes["secondaryRunes"]) != 2 or len(rows) != 2 or len(set(rows)) != 2 or 0 in rows:
        errors.append(f"runes: secondaryRunes {runes['secondaryRunes']} must be two different rows of tree {secondary}")

    shards = runes["statShards"]
    if len(shards) != 3 or any(shard not in SHARDS[row] for row, shard in enumerate(shards)):
        errors.append(f"runes: statShards {shards} must follow offense, flex, defense rows")


def check_loadout(build, role, ref, errors, label):
    champion = build["championId"]
    items = build["items"]
    starting = build["startingItems"]

    if not 1 <= len(items) <= 6 or len(set(items)) != len(items):
        errors.append(f"{label}items: 1..6 unique ids required")
    for item in items:
        if not ref.is_final(item):
            errors.append(f"{label}items: {item} ({ref.name(item)}) is not a purchasable final item on patch {ref.version}")

    boots = [item for item in items if ref.is_boots(item)]
    if champion == CASSIOPEIA and boots:
        errors.append(f"{label}items: Cassiopeia cannot buy boots")
    if len(boots) > 1:
        errors.append(f"{label}items: more than one pair of boots {boots}")
    if role != "MID" and any(ref.is_upgraded_boots(item) for item in boots):
        errors.append(f"{label}items: tier 3 boots are replaced by the engine outside MID")

    for name, group in EXCLUSIVE_GROUPS.items():
        owned = [item for item in items if item in group]
        if len(owned) > 1:
            errors.append(f"{label}items: exclusive group {name} violated by {owned}")

    support = [item for item in items if item in SUPPORT_ITEMS]
    pets = [item for item in items if item in JUNGLE_PETS]
    if role == "UTILITY":
        if len(support) != 1:
            errors.append(f"{label}items: UTILITY requires exactly one support item upgrade")
        if SUPPORT_STARTER not in starting:
            errors.append(f"{label}startingItems: UTILITY requires World Atlas ({SUPPORT_STARTER})")
    elif support or SUPPORT_STARTER in starting:
        errors.append(f"{label}items: support item outside UTILITY")
    if role == "JUNGLE":
        if len(pets) != 1:
            errors.append(f"{label}items: JUNGLE requires exactly one jungle pet")
        if not any(item in JUNGLE_PETS for item in starting):
            errors.append(f"{label}startingItems: JUNGLE requires a jungle pet")
    elif pets or any(item in JUNGLE_PETS for item in starting):
        errors.append(f"{label}items: jungle pet outside JUNGLE")

    for item in starting:
        if not ref.is_starter(item):
            errors.append(f"{label}startingItems: {item} ({ref.name(item)}) is not a base item")
    costs = [ref.gold(item) for item in starting]
    if costs and None not in costs and sum(costs) > STARTING_GOLD:
        errors.append(f"{label}startingItems: cost {sum(costs)} exceeds {STARTING_GOLD}")

    for item in build["situationalItems"]:
        if not ref.is_final(item) or item in SUPPORT_ITEMS or item in JUNGLE_PETS:
            errors.append(f"{label}situationalItems: {item} ({ref.name(item)}) is not a valid final item")
        if item in items:
            errors.append(f"{label}situationalItems: {item} duplicates a core item")

    spells = build["summonerSpells"]
    if len(spells) != 2 or len(set(spells)) != 2 or any(spell not in ref.spells for spell in spells):
        errors.append(f"{label}summonerSpells: two distinct CLASSIC spells required")
    if (SMITE in spells) != (role == "JUNGLE"):
        errors.append(f"{label}summonerSpells: Smite is required in JUNGLE and forbidden elsewhere")

    skills = build["skillOrder"]
    if sorted(skills) != sorted(SKILLS):
        errors.append(f"{label}skillOrder: must be a permutation of Q, W, E")
    first = build.get("firstLevels")
    if first is not None and (len(first) != 3 or any(skill not in SKILLS for skill in first)):
        errors.append(f"{label}firstLevels: three of Q, W, E required")

    check_runes(build["runes"], ref, errors)


def validate(build, path, patch_dir, champion_dir, ref):
    errors = []
    for key, kind in REQUIRED.items():
        if not isinstance(build.get(key), kind):
            errors.append(f"{key}: missing or not {kind.__name__}")
    if errors:
        return errors

    if build["schemaVersion"] != SCHEMA_VERSION:
        errors.append(f"schemaVersion: expected {SCHEMA_VERSION}")
    if not ID_PATTERN.match(build["id"]):
        errors.append("id: lowercase slug required")
    if path.stem != build["id"]:
        errors.append(f"id: file name {path.name} does not match id")
    if build["patch"] != patch_dir:
        errors.append(f"patch: {build['patch']} does not match folder {patch_dir}")
    if str(build["championId"]) != champion_dir:
        errors.append(f"championId: {build['championId']} does not match folder {champion_dir}")
    if build["championId"] not in ref.champions:
        errors.append(f"championId: {build['championId']} not found on patch {ref.version}")
    elif ref.champions[build["championId"]] != build["championKey"]:
        errors.append(f"championKey: expected {ref.champions[build['championId']]}")

    roles = [build["primaryRole"]] + build["optionalRoles"]
    if any(role not in ROLES for role in roles) or len(set(roles)) != len(roles):
        errors.append("roles: unknown or duplicated role")
    if build["status"] not in STATUSES:
        errors.append(f"status: {build['status']}")
    if build["provenance"] not in PROVENANCES:
        errors.append(f"provenance: {build['provenance']}")
    if build["verification"] not in VERIFICATIONS:
        errors.append(f"verification: {build['verification']}")
    if build["status"] == "APPROVED" and not build.get("reviewedBy"):
        errors.append("status: APPROVED requires reviewedBy")
    for key in ("createdAt", "updatedAt"):
        if not DATE_PATTERN.match(build[key]):
            errors.append(f"{key}: YYYY-MM-DD required")
    for key in RATINGS:
        value = build["ratings"].get(key)
        if not isinstance(value, int) or not 1 <= value <= 5:
            errors.append(f"ratings.{key}: integer 1..5 required")
    for inspiration in build["inspirations"]:
        if not isinstance(inspiration, dict) or not inspiration.get("source"):
            errors.append("inspirations: entries need a source")
    if not build["tags"]:
        errors.append("tags: at least one tag")
    evolutions = build.get("evolutionOrder")
    if evolutions is not None and (len(set(evolutions)) != len(evolutions) or any(skill not in SKILLS | {"R"} for skill in evolutions)):
        errors.append("evolutionOrder: distinct Q, W, E, R only")

    check_loadout(build, build["primaryRole"], ref, errors, "")

    for role, override in build["roleOverrides"].items():
        if role not in build["optionalRoles"]:
            errors.append(f"roleOverrides.{role}: role is not in optionalRoles")
            continue
        unknown = set(override) - OVERRIDABLE
        if unknown:
            errors.append(f"roleOverrides.{role}: fields {sorted(unknown)} cannot be overridden")
            continue
        merged = dict(build)
        merged.update(override)
        check_loadout(merged, role, ref, errors, f"roleOverrides.{role}.")

    for role in build["optionalRoles"]:
        if role in build["roleOverrides"]:
            continue
        sub = []
        check_loadout(build, role, ref, sub, f"optionalRoles.{role}.")
        if sub:
            errors.append(f"optionalRoles.{role}: needs a roleOverrides entry ({sub[0]})")

    return list(dict.fromkeys(errors))


def main():
    parser = argparse.ArgumentParser(description="Validate the curated Bravery build catalog against Data Dragon.")
    parser.add_argument("--builds", type=Path, default=DEFAULT_BUILDS)
    parser.add_argument("--patch", help="patch folder to validate, e.g. 16.23 (default: all)")
    parser.add_argument("--ref", type=Path, help="compact Data Dragon reference json")
    parser.add_argument("--fetch", metavar="VERSION", help="download Data Dragon VERSION (e.g. 16.24.1) into ref/ and use it")
    parser.add_argument("--report", type=Path, help="write a json report of builds that need review")
    args = parser.parse_args()

    if args.fetch:
        data = fetch_reference(args.fetch)
        DEFAULT_REF_DIR.mkdir(parents=True, exist_ok=True)
        target = DEFAULT_REF_DIR / f"ddragon-{args.fetch}.json"
        target.write_text(json.dumps(data, separators=(",", ":")), encoding="utf-8")
        ref_path = target
    elif args.ref:
        ref_path = args.ref
    else:
        candidates = sorted(DEFAULT_REF_DIR.glob("ddragon-*.json"), key=lambda path: [int(part) for part in path.stem[8:].split(".")])
        if not candidates:
            sys.exit("no Data Dragon reference: use --fetch VERSION or --ref FILE")
        ref_path = candidates[-1]
    ref = Reference(json.loads(ref_path.read_text(encoding="utf-8")))

    patches = [args.builds / args.patch] if args.patch else sorted(path for path in args.builds.iterdir() if path.is_dir())
    seen = {}
    flagged = []
    total = 0
    champions = set()
    for patch in patches:
        for path in sorted(patch.glob("*/*.json")):
            total += 1
            try:
                build = json.loads(path.read_text(encoding="utf-8"))
            except json.JSONDecodeError as error:
                flagged.append({"file": str(path.relative_to(args.builds)), "errors": [f"invalid json: {error}"]})
                continue
            errors = validate(build, path, patch.name, path.parent.name, ref)
            build_id = build.get("id")
            if build_id in seen:
                errors.append(f"id: duplicated with {seen[build_id]}")
            seen[build_id] = str(path.relative_to(args.builds))
            champions.add(build.get("championId"))
            if errors:
                flagged.append({"file": str(path.relative_to(args.builds)), "id": build_id, "status": build.get("status"), "errors": errors})

    missing = sorted(set(ref.champions) - champions)
    for entry in flagged:
        print(f"[NEEDS_REVIEW] {entry['file']}")
        for error in entry["errors"]:
            print(f"    - {error}")
    print(f"\nreference {ref.version}: {total} builds, {len(champions)} champions, {len(flagged)} flagged")
    if missing:
        print(f"champions without builds: {', '.join(ref.champions[champion] for champion in missing)}")

    if args.report:
        args.report.write_text(json.dumps({
            "reference": ref.version,
            "generatedAt": datetime.date.today().isoformat(),
            "builds": total,
            "flagged": flagged,
            "championsWithoutBuilds": [ref.champions[champion] for champion in missing],
        }, indent=2), encoding="utf-8")

    sys.exit(1 if flagged else 0)


if __name__ == "__main__":
    main()
