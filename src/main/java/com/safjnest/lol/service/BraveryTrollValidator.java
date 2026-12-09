package com.safjnest.lol.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import com.safjnest.exception.Exception;
import com.safjnest.exception.Exception.Type;
import com.safjnest.lol.champion.RuneSignature;
import com.safjnest.lol.model.ChaosLevel;
import com.safjnest.lol.model.TrollBuild;
import com.safjnest.lol.model.TrollSubmission;

import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.LaneType;

public final class BraveryTrollValidator {

    public static final int MAX_REASON = 300;

    private static final String CODE = "invalid_troll_build";
    private static final String SUPPORT = "SUPPORT";
    private static final List<LaneType> ROLES = List.of(LaneType.TOP, LaneType.JUNGLE, LaneType.MID, LaneType.BOT, LaneType.UTILITY);
    private static final List<String> SKILLS = List.of("Q", "W", "E");
    private static final int BUILD_SIZE = 6;
    private static final int SPELL_COUNT = 2;
    private static final int MAX_STARTER = 4;
    private static final int PRIMARY_ROWS = 3;
    private static final int SECONDARY_COUNT = 2;
    private static final int MAX_EMAIL = 254;
    private static final int MAX_PUUID = 100;
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");

    private BraveryTrollValidator() {
    }

    public static TrollBuild build(TrollSubmission.Request request, String patch, BraveryCatalog catalog, long now) {
        if (request == null)
            throw invalid("body", "is required");
        if (request.engineVersion() != BraveryService.ENGINE_VERSION)
            throw invalid("engineVersion", "must be " + BraveryService.ENGINE_VERSION);
        if (request.chaos() != ChaosLevel.TROLL)
            throw invalid("chaos", "must be TROLL");

        TrollBuild build = new TrollBuild(null, BraveryService.ENGINE_VERSION, ChaosLevel.TROLL, patch, null,
            request.championId(), request.roles(), request.summonerSpells(), request.starter(), request.items(),
            request.supportItem(), request.jungleItem(), request.runes(), request.skillOrder(), null, null,
            request.troll(), request.summoner(), null, null, now, now);
        return validate(build, catalog);
    }

    public static TrollBuild validate(TrollBuild build, BraveryCatalog catalog) {
        if (!catalog.champions().contains(build.championId()))
            throw invalid("championId", "must identify a known champion");

        List<String> roles = roles(build.roles());
        Set<String> roleSet = new HashSet<>(roles);
        List<Integer> spells = spells(build.summonerSpells(), catalog);
        List<Integer> starter = starter(build.starter());
        List<Integer> items = items(build.items(), build.championId(), roles, catalog);
        Integer supportItem = roleItem("supportItem", build.supportItem(), roleSet.contains(LaneType.UTILITY.name()),
            catalog.supportItems(), items, catalog);
        Integer jungleItem = roleItem("jungleItem", build.jungleItem(), roleSet.contains(LaneType.JUNGLE.name()),
            catalog.jungleItems(), items, catalog);
        RuneSignature runes = runes(build.runes(), catalog);
        List<String> skillOrder = skillOrder(build.skillOrder());
        TrollBuild.Troll troll = troll(build.troll());
        TrollBuild.Summoner summoner = summoner(build.summoner());

        return new TrollBuild(build.id(), build.engineVersion(), build.chaos(), catalog.patch(), build.status(),
            build.championId(), roles, spells, starter, items, supportItem, jungleItem, runes, skillOrder,
            build.evolutionOrder(), build.roleOverrides(), troll, summoner, build.reviewId(), build.reviewedBy(),
            build.createdAt(), build.updatedAt());
    }

    public static String email(TrollSubmission.Contact contact) {
        String email = contact == null ? null : strip(contact.email());
        if (email == null || email.length() > MAX_EMAIL || !EMAIL.matcher(email).matches())
            throw invalid("contact.email", "must be a valid email address");

        return email.toLowerCase(Locale.ROOT);
    }

    public static String reason(String value) {
        String reason = strip(value);
        if (reason == null || reason.isEmpty())
            return null;
        if (reason.length() > MAX_REASON || hasControl(reason, true))
            throw new Exception(Type.INVALID_REQUEST, "invalid_reason", "reason must be at most " + MAX_REASON + " characters");

        return reason;
    }

    public static String fingerprint(TrollBuild build) {
        List<Integer> items = new ArrayList<>(build.items());
        List<Integer> spells = new ArrayList<>(build.summonerSpells());
        items.sort(null);
        spells.sort(null);

        String raw = build.championId() + "|" + items + "|" + build.supportItem() + "|" + build.jungleItem() + "|"
            + build.runes() + "|" + spells + "|" + build.skillOrder();
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    // ============================================================================

    private static List<String> roles(List<String> values) {
        if (values == null || values.isEmpty() || values.size() > ROLES.size())
            throw invalid("roles", "must contain between 1 and " + ROLES.size() + " roles");

        Set<LaneType> requested = new HashSet<>();
        for (String value : values) {
            LaneType role = role(value);
            if (role == null || !requested.add(role))
                throw invalid("roles", "must be distinct values of TOP, JUNGLE, MID, BOT, UTILITY");
        }

        List<String> roles = new ArrayList<>();
        for (LaneType role : ROLES) {
            if (requested.contains(role))
                roles.add(role.name());
        }
        return roles;
    }

    private static List<Integer> spells(List<Integer> values, BraveryCatalog catalog) {
        if (values == null || values.size() != SPELL_COUNT || values.contains(null) || values.get(0).equals(values.get(1)))
            throw invalid("summonerSpells", "must contain " + SPELL_COUNT + " distinct spells");

        for (Integer spell : values) {
            if (spell == BraveryRules.SMITE)
                throw invalid("summonerSpells", "Smite is added by the JUNGLE role, use jungleItem");
            if (!catalog.spells().contains(spell))
                throw invalid("summonerSpells", spell + " is not a Summoner's Rift spell");
        }
        return List.copyOf(values);
    }

    private static List<Integer> starter(List<Integer> values) {
        if (values == null || values.isEmpty() || values.size() > MAX_STARTER)
            throw invalid("starter", "must contain between 1 and " + MAX_STARTER + " items");

        for (Integer item : values) {
            if (item == null || item <= 0)
                throw invalid("starter", "must contain item IDs");
        }
        return List.copyOf(values);
    }

    private static List<Integer> items(List<Integer> values, int champion, List<String> roles, BraveryCatalog catalog) {
        if (values == null || values.size() != BUILD_SIZE)
            throw invalid("items", "must contain " + BUILD_SIZE + " items");

        boolean mid = roles.equals(List.of(LaneType.MID.name()));
        List<Integer> build = new ArrayList<>();
        int boots = 0;
        for (Integer item : values) {
            if (item == null || catalog.supportSet().contains(item) || catalog.jungleSet().contains(item))
                throw invalid("items", item + " is a role item, use supportItem or jungleItem");

            boolean legendary = catalog.legendaries().contains(item);
            boolean boot = catalog.bootSet().contains(item) || catalog.upgradedBootSet().contains(item);
            if (!legendary && !boot)
                throw invalid("items", item + " is not a completed Summoner's Rift item");
            if (catalog.upgradedBootSet().contains(item) && !mid)
                throw invalid("items", item + " upgraded boots are only allowed in a MID-only build");
            if (!BraveryRules.canAdd(build, item, catalog))
                throw invalid("items", item + " conflicts with another item");

            if (boot)
                boots++;
            build.add(item);
        }

        if (boots > 1)
            throw invalid("items", "must contain at most one pair of boots");
        if (boots > 0 && BraveryRules.NO_BOOTS_CHAMPIONS.contains(champion))
            throw invalid("items", "this champion cannot buy boots");
        return List.copyOf(build);
    }

    private static Integer roleItem(String field, Integer value, boolean required, List<Integer> allowed,
            List<Integer> items, BraveryCatalog catalog) {
        if (!required) {
            if (value != null)
                throw invalid(field, "is only allowed with its role");
            return null;
        }

        if (value == null || !allowed.contains(value))
            throw invalid(field, "is required and must be one of " + allowed);
        if (!BraveryRules.canAdd(items, value, catalog))
            throw invalid(field, value + " conflicts with another item");
        return value;
    }

    private static RuneSignature runes(RuneSignature runes, BraveryCatalog catalog) {
        if (runes == null)
            throw invalid("runes", "are required");

        BraveryCatalog.RuneStyle primary = catalog.runeStyles().get(runes.primaryTree());
        BraveryCatalog.RuneStyle secondary = catalog.runeStyles().get(runes.secondaryTree());
        if (primary == null || secondary == null || runes.primaryTree() == runes.secondaryTree())
            throw invalid("runes", "primaryTree and secondaryTree must be two different trees");
        if (!primary.rows().getFirst().contains(runes.keystone()))
            throw invalid("runes", "keystone must belong to the primary tree");
        if (runes.primaryRunes() == null || runes.primaryRunes().size() != PRIMARY_ROWS
                || rows(runes.primaryRunes(), primary).size() != PRIMARY_ROWS)
            throw invalid("runes", "primaryRunes must contain one rune for each primary row");
        if (runes.secondaryRunes() == null || runes.secondaryRunes().size() != SECONDARY_COUNT
                || rows(runes.secondaryRunes(), secondary).size() != SECONDARY_COUNT)
            throw invalid("runes", "secondaryRunes must contain two runes from different secondary rows");
        if (runes.statShards() == null || runes.statShards().size() != BraveryRules.SHARDS.size())
            throw invalid("runes", "statShards must contain " + BraveryRules.SHARDS.size() + " shards");

        for (int index = 0; index < BraveryRules.SHARDS.size(); index++) {
            if (!BraveryRules.SHARDS.get(index).contains(runes.statShards().get(index)))
                throw invalid("runes", "statShards[" + index + "] is not valid for its row");
        }
        return runes;
    }

    private static Set<Integer> rows(List<Integer> runes, BraveryCatalog.RuneStyle style) {
        Set<Integer> rows = new HashSet<>();
        for (Integer rune : runes) {
            for (int row = 1; row < style.rows().size(); row++) {
                if (style.rows().get(row).contains(rune))
                    rows.add(row);
            }
        }
        return rows;
    }

    private static List<String> skillOrder(List<String> values) {
        if (values == null || values.size() != SKILLS.size())
            throw invalid("skillOrder", "must be an order of Q, W, E");

        List<String> skills = new ArrayList<>();
        for (String value : values) {
            String skill = value == null ? null : value.strip().toUpperCase(Locale.ROOT);
            if (!SKILLS.contains(skill) || skills.contains(skill))
                throw invalid("skillOrder", "must be an order of Q, W, E");
            skills.add(skill);
        }
        return skills;
    }

    private static TrollBuild.Troll troll(TrollBuild.Troll troll) {
        if (troll == null)
            throw invalid("troll", "is required");

        return new TrollBuild.Troll(
            text("troll.name", troll.name(), 3, 60, false),
            text("troll.strategy", troll.strategy(), 10, 300, false),
            text("troll.description", troll.description(), 10, 1000, true),
            text("troll.author", troll.author(), 2, 32, false)
        );
    }

    private static TrollBuild.Summoner summoner(TrollBuild.Summoner summoner) {
        if (summoner == null || summoner.puuid() == null && summoner.region() == null)
            return null;

        String puuid = strip(summoner.puuid());
        String region = strip(summoner.region());
        if (puuid == null || puuid.isEmpty() || puuid.length() > MAX_PUUID || region == null)
            throw invalid("summoner", "puuid and region are both required");

        LeagueShard shard = shard(region);
        if (shard == null)
            throw invalid("summoner", "region must be a valid League shard");
        return new TrollBuild.Summoner(puuid, shard.name());
    }

    private static String text(String field, String value, int min, int max, boolean multiline) {
        String text = strip(value);
        if (text == null || text.length() < min || text.length() > max)
            throw invalid(field, "must be between " + min + " and " + max + " characters");
        if (hasControl(text, multiline))
            throw invalid(field, "contains control characters");
        return text;
    }

    private static boolean hasControl(String value, boolean multiline) {
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (Character.isISOControl(character) && !(multiline && character == '\n'))
                return true;
        }
        return false;
    }

    private static LaneType role(String value) {
        if (value == null)
            return null;

        String name = value.strip().toUpperCase(Locale.ROOT);
        if (SUPPORT.equals(name))
            return LaneType.UTILITY;
        for (LaneType role : ROLES) {
            if (role.name().equals(name))
                return role;
        }
        return null;
    }

    private static LeagueShard shard(String value) {
        try {
            LeagueShard shard = LeagueShard.valueOf(value.toUpperCase(Locale.ROOT));
            return shard == LeagueShard.UNKNOWN ? null : shard;
        } catch (IllegalArgumentException failure) {
            return null;
        }
    }

    private static String strip(String value) {
        return value == null ? null : value.strip();
    }

    private static Exception invalid(String field, String reason) {
        return new Exception(Type.INVALID_REQUEST, CODE, field + ": " + reason);
    }
}
