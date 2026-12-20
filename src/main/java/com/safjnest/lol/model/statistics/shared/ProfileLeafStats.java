package com.safjnest.lol.model.statistics.shared;

import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.safjnest.lol.model.match.Participant;
import com.safjnest.lol.utils.KdaUtils;

import no.stelar7.api.r4j.basic.constants.types.lol.TeamType;

public class ProfileLeafStats extends LeafStats {

    @JsonIgnore
    public Object reference;

    public long blueGames;
    public long blueWins;
    public long redGames;
    public long redWins;

    public long damage;
    public long damageBuilding;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Long damageTaken;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Long damageTakenGames;
    public long healing;
    public long vision;
    public long ward;
    public long wardKilled;

    public long cs;
    public long gold;
    public long lpGain;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Long championLevelTotal;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Long championLevelGames;

    public long doubles;
    public long triples;
    public long quadruples;
    public long pentas;

    public long q;
    public long w;
    public long e;
    public long r;
    public long d;
    public long f;

    @JsonProperty("D")
    public Map<Integer, Long> spellDCasts = new LinkedHashMap<>();
    @JsonProperty("F")
    public Map<Integer, Long> spellFCasts = new LinkedHashMap<>();

    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public long arenaFirst;
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public long arenaSecond;
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public long arenaThird;
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public long arenaPlacementSum;

    public long playtime;
    public long lastPlayedAt;

    public double killParticipationSum;
    public double deathShareSum;

    public double goldDiffAt15Sum;
    public long goldDiffAt15Games;
    public double csDiffAt15Sum;
    public long csDiffAt15Games;
    public double xpDiffAt15Sum;
    public long xpDiffAt15Games;
    public double killDiffAt15Sum;
    public long killDiffAt15Games;
    public double levelDiffAt15Sum;
    public long levelDiffAt15Games;
    public double plateDiffAt15Sum;
    public long plateDiffAt15Games;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean isOtp;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Double adjustedWinrate;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Double weightedDelta;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Double matchupScore;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String tier;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean reliable;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Double kda;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Double goldPerMinute;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Double killParticipation;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Double deathShare;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Double goldDiffAt15;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Double csDiffAt15;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Double xpDiffAt15;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Double killDiffAt15;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Double levelDiffAt15;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Double turretPlateDiffAt15;

    public ProfileLeafStats() {}

    public void accumulate(Participant participant, long timeStart, long timeEnd, int teamKills, int enemyTeamKills, boolean arena) {
        if (participant == null) return;
        int[] values = KdaUtils.parse(participant.kda);
        damageTakenGames = addSamples(samples(damageTakenGames, damageTaken, games), participant.damageTaken == null ? 0L : 1L);
        championLevelGames = addSamples(samples(championLevelGames, championLevelTotal, games), participant.championLevel == null ? 0L : 1L);
        games++;
        if (participant.win) wins++;
        if (participant.team == TeamType.BLUE) {
            blueGames++;
            if (participant.win) blueWins++;
        } else if (participant.team == TeamType.RED) {
            redGames++;
            if (participant.win) redWins++;
        }
        kills += values[0]; deaths += values[1]; assists += values[2];
        damage += participant.damage; damageBuilding += participant.damageBuilding;
        damageTaken = sum(damageTaken, participant.damageTaken == null ? null : participant.damageTaken.longValue());
        healing += participant.healing; vision += participant.visionScore; ward += participant.ward; wardKilled += participant.wardKilled;
        cs += participant.cs; gold += participant.goldEarned;
        lpGain += participant.rankProgress == null || participant.rankProgress.gain == null ? 0 : participant.rankProgress.gain;
        championLevelTotal = sum(championLevelTotal, participant.championLevel == null ? null : participant.championLevel.longValue());
        doubles += participant.doubles; triples += participant.triples; quadruples += participant.quadruples; pentas += participant.pentas;
        q += participant.q; w += participant.w; e += participant.e; r += participant.r; d += participant.d; f += participant.f;
        accumulateSpellCasts(participant);
        if (arena) {
            arenaFirst += participant.subTeamPlacement == 1 ? 1 : 0;
            arenaSecond += participant.subTeamPlacement == 2 ? 1 : 0;
            arenaThird += participant.subTeamPlacement == 3 ? 1 : 0;
            arenaPlacementSum += participant.subTeamPlacement;
        }
        playtime += Math.max(0, timeEnd - timeStart);
        lastPlayedAt = Math.max(lastPlayedAt, timeStart);
        if (teamKills > 0) killParticipationSum += (double) (values[0] + values[2]) / teamKills * 100;
        if (enemyTeamKills > 0) deathShareSum += (double) values[1] / enemyTeamKills * 100;
    }

    public double winratePercent() {
        return games == 0 ? 0 : (double) wins / games * 100;
    }

    public double kdaVal() {
        return deaths == 0 ? kills + assists : (double) (kills + assists) / deaths;
    }

    public double avgKills() { return games == 0 ? 0 : (double) kills / games; }
    public double avgDeaths() { return games == 0 ? 0 : (double) deaths / games; }
    public double avgAssists() { return games == 0 ? 0 : (double) assists / games; }
    public double avgDamage() { return games == 0 ? 0 : (double) damage / games; }
    public double avgDamageBuilding() { return games == 0 ? 0 : (double) damageBuilding / games; }
    public double avgHealing() { return games == 0 ? 0 : (double) healing / games; }
    public double avgVision() { return games == 0 ? 0 : (double) vision / games; }
    public double avgWard() { return games == 0 ? 0 : (double) ward / games; }
    public double avgWardKilled() { return games == 0 ? 0 : (double) wardKilled / games; }
    public double avgCs() { return games == 0 ? 0 : (double) cs / games; }
    public double avgGold() { return games == 0 ? 0 : (double) gold / games; }
    public double avgLpGain() { return games == 0 ? 0 : (double) lpGain / games; }
    public double avgArenaPlacement() { return games == 0 ? 0 : (double) arenaPlacementSum / games; }
    public double avgKillParticipation() { return games == 0 ? 0 : killParticipationSum / games; }
    public double avgDeathShare() { return games == 0 ? 0 : deathShareSum / games; }

    public void accumulateSpellCasts(Participant participant) {
        if (participant == null) return;
        if (participant.d > 0) spellDCasts.merge(participant.summonerSpell1, (long) participant.d, Long::sum);
        if (participant.f > 0) spellFCasts.merge(participant.summonerSpell2, (long) participant.f, Long::sum);
    }

    @Override
    public void merge(LeafStats other) {
        if (other instanceof ProfileLeafStats o) {
            damageTakenGames = addSamples(samples(damageTakenGames, damageTaken, games), samples(o.damageTakenGames, o.damageTaken, o.games));
            championLevelGames = addSamples(samples(championLevelGames, championLevelTotal, games), samples(o.championLevelGames, o.championLevelTotal, o.games));
            blueGames += o.blueGames;
            blueWins += o.blueWins;
            redGames += o.redGames;
            redWins += o.redWins;
            damage += o.damage;
            damageBuilding += o.damageBuilding;
            damageTaken = sum(damageTaken, o.damageTaken);
            healing += o.healing;
            vision += o.vision;
            ward += o.ward;
            wardKilled += o.wardKilled;
            cs += o.cs;
            gold += o.gold;
            lpGain += o.lpGain;
            championLevelTotal = sum(championLevelTotal, o.championLevelTotal);
            doubles += o.doubles;
            triples += o.triples;
            quadruples += o.quadruples;
            pentas += o.pentas;
            q += o.q;
            w += o.w;
            e += o.e;
            r += o.r;
            d += o.d;
            f += o.f;
            mergeSpellCasts(spellDCasts, o.spellDCasts);
            mergeSpellCasts(spellFCasts, o.spellFCasts);
            arenaFirst += o.arenaFirst;
            arenaSecond += o.arenaSecond;
            arenaThird += o.arenaThird;
            arenaPlacementSum += o.arenaPlacementSum;
            playtime += o.playtime;
            lastPlayedAt = Math.max(lastPlayedAt, o.lastPlayedAt);
            killParticipationSum += o.killParticipationSum;
            deathShareSum += o.deathShareSum;
            goldDiffAt15Sum += o.goldDiffAt15Sum;
            goldDiffAt15Games += o.goldDiffAt15Games;
            csDiffAt15Sum += o.csDiffAt15Sum;
            csDiffAt15Games += o.csDiffAt15Games;
            xpDiffAt15Sum += o.xpDiffAt15Sum;
            xpDiffAt15Games += o.xpDiffAt15Games;
            killDiffAt15Sum += o.killDiffAt15Sum;
            killDiffAt15Games += o.killDiffAt15Games;
            levelDiffAt15Sum += o.levelDiffAt15Sum;
            levelDiffAt15Games += o.levelDiffAt15Games;
            plateDiffAt15Sum += o.plateDiffAt15Sum;
            plateDiffAt15Games += o.plateDiffAt15Games;
        }
        super.merge(other);
    }

    // Older publications only stored sums. A non-null sum over several games has unknown coverage.
    private static Long samples(Long count, Long total, long games) {
        if (count != null)
            return count;
        if (total == null)
            return 0L;
        if (games == 1)
            return 1L;
        return null;
    }

    private static Long addSamples(Long a, Long b) {
        return a == null || b == null ? null : a + b;
    }

    private static Long sum(Long a, Long b) {
        if (b == null) return a;
        if (a == null) return b;
        return a + b;
    }

    private static void mergeSpellCasts(Map<Integer, Long> target, Map<Integer, Long> source) {
        if (target == null || source == null) return;
        for (Map.Entry<Integer, Long> entry : source.entrySet())
            if (entry.getKey() != null && entry.getValue() != null) target.merge(entry.getKey(), entry.getValue(), Long::sum);
    }
}
