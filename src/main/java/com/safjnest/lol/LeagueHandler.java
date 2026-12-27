package com.safjnest.lol;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;

import com.jagrosh.jdautilities.command.CommandEvent;
import com.jagrosh.jdautilities.command.SlashCommandEvent;
import com.safjnest.graphql.generated.types.Competitive;
import com.safjnest.graphql.generated.types.LiveGame;
import com.safjnest.graphql.generated.types.LiveGameParticipant;
import com.safjnest.graphql.generated.types.Mastery;
import com.safjnest.graphql.generated.types.Summoner;
import com.safjnest.bot.cache.managers.GuildCache;
import com.safjnest.bot.cache.managers.UserCache;
import com.safjnest.bot.model.UserData;
import com.safjnest.bot.model.customemoji.CustomEmojiHandler;
import com.safjnest.bot.model.guild.GuildData;
import com.safjnest.database.nosql.MongoDB;
import com.safjnest.lol.model.Augment;
import com.safjnest.lol.model.rune.PageRunes;
import com.safjnest.lol.model.rune.Rune;
import com.safjnest.lol.service.SummonerService;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.safjnest.lol.service.StaticDataService;
import com.safjnest.lol.utils.ChampionUtils;
import com.safjnest.lol.utils.GameQueueTypeUtils;
import com.safjnest.lol.utils.LeagueMessageUtils;
import com.safjnest.lol.utils.LeagueShardUtils;
import com.safjnest.lol.utils.TierDivisionUtils;
import com.safjnest.utils.SafJNest;
import com.safjnest.config.Settings;

import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.emoji.RichCustomEmoji;
import no.stelar7.api.r4j.basic.APICredentials;
import no.stelar7.api.r4j.basic.calling.DataCall;
import no.stelar7.api.r4j.basic.constants.api.regions.LeagueShard;
import no.stelar7.api.r4j.basic.constants.types.lol.GameQueueType;
import no.stelar7.api.r4j.basic.constants.types.lol.TierDivisionType;
import no.stelar7.api.r4j.basic.constants.types.lol.TierType;
import no.stelar7.api.r4j.basic.cache.impl.EmptyCacheProvider;
import no.stelar7.api.r4j.impl.R4J;
import no.stelar7.api.r4j.pojo.shared.RiotAccount;


/**
 * This class is used to handle all the League of Legends related stuff
 *
 * @author <a href="https://github.com/NeutronSun">NeutronSun</a>
 */

 public class LeagueHandler {

    private static R4J riotApi;

    private static final Cache<String, HashMap<String, PageRunes>> RUNES =
        Caffeine.newBuilder().maximumSize(8).build();

    private static ArrayList<Augment> augments = new ArrayList<>();

    static {

        LeagueHandler.riotApi = new R4J(new APICredentials(Settings.get().services().getRiot().getKey()));
        DataCall.setCacheProvider(EmptyCacheProvider.INSTANCE);
        loadAugments();
    }

    public static HashMap<String, PageRunes> getRunesHandler() {
        return getRunesHandler(StaticDataService.currentVersion());
    }

    public static HashMap<String, PageRunes> getRunesHandler(String version) {
        return RUNES.get(version, LeagueHandler::loadRunes);
    }

    public static boolean isMatchDBCached(String gameId) {
        return MongoDB.hasMatch(gameId);
    }

    public static ArrayList<Augment> getAugments() {
        return augments;
    }

    public static R4J getRiotApi(){
        return riotApi;
    }

    public static String convertSpellToId(String name) {
        String id = "";
        switch (name) {
            case "Flash":
                id = "4";
            break;
            case "Heal":
                id = "7";
            break;
            case "Barrier":
                id = "21";
            break;
            case "Ghost":
                id = "6";
            break;
            case "Exhaust":
                id = "3";
            break;
            case "Teleport":
                id = "12";
            break;
            case "Ignite":
                id = "14";
            break;
            case "Cleanse":
                id = "1";
            break;
            case "Smite":
                id = "11";
            break;
            case "Mark":
                id = "32";
            break;
            case "Dash":
                id = "30";
            break;
            case "Clarity":
                id = "13";
            break;
            case "Garrison":
                id = "17";
            break;
            case "To the King!":
                id = "31";
            break;
        }
        return id;
    }

    public static String getSpellName(int id) {
        return StaticDataService.getSummonerSpell(LeagueMessageUtils.normalizeSpellId(id)).getName();
    }

//   ▄█        ▄██████▄     ▄████████ ████████▄           ███        ▄█    █▄     ▄█  ███▄▄▄▄      ▄██████▄     ▄████████
//  ███       ███    ███   ███    ███ ███   ▀███      ▀█████████▄   ███    ███   ███  ███▀▀▀██▄   ███    ███   ███    ███
//  ███       ███    ███   ███    ███ ███    ███         ▀███▀▀██   ███    ███   ███▌ ███   ███   ███    █▀    ███    █▀
//  ███       ███    ███   ███    ███ ███    ███          ███   ▀  ▄███▄▄▄▄███▄▄ ███▌ ███   ███  ▄███          ███
//  ███       ███    ███ ▀███████████ ███    ███          ███     ▀▀███▀▀▀▀███▀  ███▌ ███   ███ ▀▀███ ████▄  ▀███████████
//  ███       ███    ███   ███    ███ ███    ███          ███       ███    ███   ███  ███   ███   ███    ███          ███
//  ███▌    ▄ ███    ███   ███    ███ ███   ▄███          ███       ███    ███   ███  ███   ███   ███    ███    ▄█    ███
//  █████▄▄██  ▀██████▀    ███    █▀  ████████▀          ▄████▀     ███    █▀    █▀    ▀█   █▀    ████████▀   ▄████████▀
//  ▀

    private static HashMap<String, PageRunes> loadRunes(String version) {
        HashMap<String, PageRunes> runesHandler = new HashMap<>();

        JSONArray file = StaticDataService.getRunePages(version);

        for (Object value : file) {
            JSONObject page = (JSONObject) value;
            runesHandler.put(String.valueOf(page.get("id")), new PageRunes(
                String.valueOf(page.get("id")),
                String.valueOf(page.get("id")),
                String.valueOf(page.get("key")),
                String.valueOf(page.get("icon")),
                String.valueOf(page.get("name"))
            ));
            JSONArray slots = (JSONArray)page.get("slots");
            for(int j=0; j<slots.size(); j++) {
                JSONObject rowRunes = (JSONObject)slots.get(j);
                JSONArray runes = (JSONArray)rowRunes.get("runes");
                for(int k = 0; k < runes.size(); k++) {
                    JSONObject rune = (JSONObject)runes.get(k);
                    Rune r = new Rune(
                        String.valueOf(rune.get("id")),
                        String.valueOf(rune.get("key")),
                        String.valueOf(rune.get("icon")),
                        String.valueOf(rune.get("name")),
                        String.valueOf(rune.get("shortDesc")),
                        String.valueOf(rune.get("longDesc"))
                    );
                    runesHandler.get(String.valueOf(page.get("id"))).insertRune(r.getId(), r);
                }
            }
        }
        return runesHandler;
    }

    private static void loadAugments() {
        try {
            FileReader reader = new FileReader("rsc" + File.separator + "testing" + File.separator + "lol_testing" + File.separator + "augments.json");
            JSONParser parser = new JSONParser();
            JSONObject file = (JSONObject) parser.parse(reader);
            JSONArray augmentsArray = (JSONArray) file.get("augments");

            for (Object obj : augmentsArray) {
                JSONObject augment = (JSONObject) obj;

                HashMap<String, String> spellDataValues = new HashMap<>();
                JSONObject spellData = (JSONObject) augment.get("dataValues");
                for (Object key : spellData.keySet()) {
                    spellDataValues.put(String.valueOf(key), String.valueOf(spellData.get(key)));
                }
                augments.add(new Augment(
                    String.valueOf(augment.get("id")),
                    String.valueOf(augment.get("name")),
                    String.valueOf(augment.get("tooltip")),
                    spellDataValues
                ));
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

//     ▄████████ ███    █▄    ▄▄▄▄███▄▄▄▄     ▄▄▄▄███▄▄▄▄    ▄██████▄  ███▄▄▄▄      ▄████████    ▄████████
//    ███    ███ ███    ███ ▄██▀▀▀███▀▀▀██▄ ▄██▀▀▀███▀▀▀██▄ ███    ███ ███▀▀▀██▄   ███    ███   ███    ███
//    ███    █▀  ███    ███ ███   ███   ███ ███   ███   ███ ███    ███ ███   ███   ███    █▀    ███    ███
//    ███        ███    ███ ███   ███   ███ ███   ███   ███ ███    ███ ███   ███  ▄███▄▄▄      ▄███▄▄▄▄██▀
//  ▀███████████ ███    ███ ███   ███   ███ ███   ███   ███ ███    ███ ███   ███ ▀▀███▀▀▀     ▀▀███▀▀▀▀▀
//           ███ ███    ███ ███   ███   ███ ███   ███   ███ ███    ███ ███   ███   ███    █▄  ▀███████████
//     ▄█    ███ ███    ███ ███   ███   ███ ███   ███   ███ ███    ███ ███   ███   ███    ███   ███    ███
//   ▄████████▀  ████████▀   ▀█   ███   █▀   ▀█   ███   █▀   ▀██████▀   ▀█   █▀    ██████████   ███    ███
//                                                                                              ███    ███


    public static String getFormattedSummonerName(com.safjnest.lol.model.summoner.Summoner s) {
        if (s.riotId() != null && !s.riotId().isBlank()) return s.riotId();
        String dbName = MongoDB.getSummonerNameById(s.puuid(), s.region());
        if (dbName != null) return dbName;
        RiotAccount account = SummonerService.getRiotAccount(s.puuid(), s.region());
        if (account == null) return "";
        return account.getName() + "#" + account.getTag();
    }

    public static String getFormattedSummonerName(no.stelar7.api.r4j.pojo.lol.summoner.Summoner s) {
        String dbName = MongoDB.getSummonerNameById(s.getPUUID(), s.getPlatform());
        if (dbName != null) return dbName;
        RiotAccount account = SummonerService.getRiotAccountFromSummoner(s);
        if (account == null) return "";
        return account.getName() + "#" + account.getTag();
    }

    public static com.safjnest.lol.model.summoner.Summoner getSummonerFromDB(String userId){
        return getSummonerByUserData(UserCache.getUser(userId));
    }

    public static com.safjnest.lol.model.summoner.Summoner getSummonerByUserData(UserData user){
        try {
            Map<String, com.safjnest.lol.model.summoner.Summoner> accounts = user.getRiotAccounts();
            if (accounts == null || accounts.isEmpty()) return null;

            return accounts.values().iterator().next();
        } catch (Exception e) {return null;}
    }

    public static int getNumberOfProfile(String userId){
        try {
            return UserCache.getUser(userId).getRiotAccounts().size();
        } catch (Exception e) { return 0; }
    }

    public static Summoner getSummonerByArgs(CommandEvent event) {
        String args = event.getArgs();
        GuildData guild = GuildCache.getGuildOrPut(event.getGuild().getId());

        if (args.isEmpty()) {
            return getLinkedSummoner(event.getAuthor().getId());
        }

        if (event.getMessage().getMentions().getMembers().size() != 0) {
            return getLinkedSummoner(event.getMessage().getMentions().getMembers().get(0).getId());
        }

        if (SafJNest.longIsParsable(args) && event.getJDA().getUserById(args) != null) {
            return getLinkedSummoner(args);
        }

        args = args.replaceAll("[\\p{C}]", ""); //when you copy the name from riot chat it adds some weird characters

        String name = "";
        String tag = "";
        if (!args.contains("#")) {
            name = args;
            tag = LeagueShardUtils.getRegionCode(guild.getLeagueShard(event.getChannel().getId()));
        } else {
            name = args.split("#", 2)[0];
            tag = args.split("#", 2)[1];
        }
        LeagueShard shard = guild.getLeagueShard(event.getChannel().getId());
        return LeagueGraph.findSummoner(name, tag, shard);
    }

    public static Summoner getSummonerByArgs(SlashCommandEvent event) {
        GuildData guild = event.isFromGuild() ? GuildCache.getGuildOrPut(event.getGuild().getId()) : null;

        User user = event.getOption("user") != null ? event.getOption("user").getAsUser() : event.getUser();

        if (event.getOption("summoner") == null) {
            return getLinkedSummoner(user.getId());
        }

        LeagueShard guildShard = event.isFromGuild()  ? guild.getLeagueShard(event.getChannel().getId()) : LeagueShard.EUW1;
        LeagueShard shard = event.getOption("region") != null ? LeagueShard.valueOf(event.getOption("region").getAsString()) : guildShard;

        String option = event.getOption("summoner").getAsString();
        Summoner s = option.contains("#") ? null : LeagueGraph.getSummoner(option, null, shard);
        if (s != null) return s;

        String summoner = option.replaceAll("[\\p{C}]", ""); //when you copy the name from riot chat it adds some weird characters
        String tag = summoner.contains("#") ? summoner.split("#", 2)[1] : LeagueShardUtils.getRegionCode(shard);
        String name = summoner.contains("#") ? summoner.split("#", 2)[0] : summoner;

        return LeagueGraph.findSummoner(name, tag, shard);
    }

    private static Summoner getLinkedSummoner(String userId) {
        com.safjnest.lol.model.summoner.Summoner account = getSummonerFromDB(userId);
        return account == null ? null : LeagueGraph.getSummoner(account.puuid(), account.riotId(), account.region());
    }

//     ▄███████▄  ▄█   ▄████████
//    ███    ███ ███  ███    ███
//    ███    ███ ███▌ ███    █▀
//    ███    ███ ███▌ ███
//  ▀█████████▀  ███▌ ███
//    ███        ███  ███    █▄
//    ███        ███  ███    ███
//   ▄████▀      █▀   ████████▀
//

    public static String getSummonerProfilePic(Summoner s){
        return getSummonerProfilePic(s.getProfileIconId() == null ? 0 : s.getProfileIconId());
    }

    public static String getSummonerProfilePic(int id){
        return "https://ddragon.leagueoflegends.com/cdn/"+StaticDataService.currentVersion()+"/img/profileicon/"+id+".png";
    }

//     ▄████████ ███▄▄▄▄       ███        ▄████████ ▄██   ▄
//    ███    ███ ███▀▀▀██▄ ▀█████████▄   ███    ███ ███   ██▄
//    ███    █▀  ███   ███    ▀███▀▀██   ███    ███ ███▄▄▄███
//   ▄███▄▄▄     ███   ███     ███   ▀  ▄███▄▄▄▄██▀ ▀▀▀▀▀▀███
//  ▀▀███▀▀▀     ███   ███     ███     ▀▀███▀▀▀▀▀   ▄██   ███
//    ███    █▄  ███   ███     ███     ▀███████████ ███   ███
//    ███    ███ ███   ███     ███       ███    ███ ███   ███
//    ██████████  ▀█   █▀     ▄████▀     ███    ███  ▀█████▀
//                                       ███    ███

    public static String getRankStats(Summoner s, GameQueueType queue) {
        Competitive rank = getRank(s, queue);
        if (rank == null) return CustomEmojiHandler.getFormattedEmoji("Unranked") + " Unranked";

        TierDivisionType division = TierDivisionUtils.getDivision(rank.getTier(), rank.getDivision());
        int wins = rank.getWins() == null ? 0 : rank.getWins();
        int losses = rank.getLosses() == null ? 0 : rank.getLosses();
        int games = wins + losses;
        long wrPercent = games > 0 ? (long) Math.ceil((wins * 100.0) / games) : 0;
        return CustomEmojiHandler.getFormattedEmoji(division.getTier()) + " "
            + division.prettyName().toUpperCase() + " " + rank.getLeaguePoints() + " LP\n"
            + "`(" + wins + "W/" + losses + "L) - " + wrPercent + "% WR`";
    }

    public static Competitive getRank(Summoner s, GameQueueType queue) {
        if (s == null || s.getCompetitive() == null) return null;
        for (Competitive rank : s.getCompetitive()) {
            if (rank.getQueue() == queue && rank.getTier() != null && rank.getTier() != TierType.UNRANKED) return rank;
        }
        return null;
    }

    public static Competitive getGameRank(Summoner s, GameQueueType queue) {
        Competitive rank = queue == GameQueueType.RANKED_FLEX_SR ? getRank(s, queue) : null;
        return rank != null ? rank : getRank(s, GameQueueType.RANKED_SOLO_5X5);
    }

    public static String getRankIcon(Competitive rank) {
        return CustomEmojiHandler.getFormattedEmoji(rank != null ? rank.getTier().name() : "unranked");
    }

    public static String getMastery(Summoner s, int nChamp) {
        List<Mastery> list = s.getMasteries() == null ? new ArrayList<>() : new ArrayList<>(s.getMasteries());
        list.sort(Comparator.comparing(Mastery::getPoints).reversed());
        if (nChamp < 1 || nChamp > list.size()) {
            return "";
        }
        Mastery mastery = list.get(nChamp - 1);
        DecimalFormat df = new DecimalFormat("#,##0", new DecimalFormatSymbols(Locale.US));
        try {
            return formatMasteryLine(mastery)
                + StaticDataService.getChampion(mastery.getChampionId()).getName()
                + " " + df.format(mastery.getPoints())
                + " points";
        } catch (Exception e) {
            return "";
        }
    }

    public static HashMap<Integer, Mastery> getMastery(Summoner s) {
        HashMap<Integer, Mastery> masteries = new HashMap<>();
        if (s.getMasteries() == null) return masteries;
        for (Mastery mastery : s.getMasteries()) {
            masteries.put(mastery.getChampionId(), mastery);
        }
        return masteries;
    }

    public static String getMasteryByChamp(Summoner s, int champId) {
        if (s == null) return "";
        Mastery mastery = getMastery(s).get(champId);
        try {
            return mastery == null ? "" : formatMasteryLine(mastery);
        } catch (Exception e) {
            return "";
        }
    }

    private static String formatMasteryLine(Mastery mastery) {
        return CustomEmojiHandler.getFormattedEmoji("mastery" + Math.min(10, mastery.getLevel())) + " "
            + CustomEmojiHandler.getFormattedEmoji(StaticDataService.getChampion(mastery.getChampionId()).getName())
            + " **[" + mastery.getLevel() + "]** ";
    }

    public static EmbedBuilder getActivity(EmbedBuilder eb, Summoner s) {
        LiveGame game = s.getLiveGame();
        if (game != null && game.getParticipants() != null) {
            for (LiveGameParticipant participant : game.getParticipants()) {
                if (!s.getPuuid().equals(participant.getPuuid())) continue;
                RichCustomEmoji icon = CustomEmojiHandler.getRichEmoji(StaticDataService.getChampion(participant.getChampionId()).getName());
                return eb.setFooter("Playing a " + GameQueueTypeUtils.prettyName(game.getQueue()), icon == null ? null : icon.getImageUrl());
            }
        }
        return eb.setFooter("Currently not in a game", getSummonerProfilePic(s));
    }

//     ▄████████ ███    █▄  ███▄▄▄▄      ▄████████
//    ███    ███ ███    ███ ███▀▀▀██▄   ███    ███
//    ███    ███ ███    ███ ███   ███   ███    █▀
//   ▄███▄▄▄▄██▀ ███    ███ ███   ███  ▄███▄▄▄
//  ▀▀███▀▀▀▀▀   ███    ███ ███   ███ ▀▀███▀▀▀
//  ▀███████████ ███    ███ ███   ███   ███    █▄
//    ███    ███ ███    ███ ███   ███   ███    ███
//    ███    ███ ████████▀   ▀█   █▀    ██████████
//    ███    ███

    public static String getFatherRune(String son){
        for(PageRunes page : getRunesHandler().values()){
            for(String id : page.getRunes().keySet()){
                if(id.equals(son))
                    return page.getName();
            }
        }
        return null;
    }

    public static String getFatherRune(int son){
        for(PageRunes page : getRunesHandler().values()){
            for(String id : page.getRunes().keySet()){
                if(id.equals(String.valueOf(son)))
                    return page.getName();
            }
        }
        return null;
    }

    public static String getFatherRuneById(int son){
        return getRunesHandler().get(String.valueOf(son)).getName();
    }

    public static String convertRuneRootToId(String name) {
        name = name.toLowerCase();
        String id = "";
        switch (name) {
            case "precision":
                id = "8000";
            break;
            case "domination":
                id = "8100";
            break;
            case "sorcery":
                id = "8200";
            break;
            case "resolve":
                id = "8400";
            break;
            case "inspiration":
                id = "8300";
            break;
        }
        return id;
    }

//  ▀█████████▄     ▄████████    ▄████████  ▄█    █▄     ▄████████    ▄████████ ▄██   ▄
//    ███    ███   ███    ███   ███    ███ ███    ███   ███    ███   ███    ███ ███   ██▄
//    ███    ███   ███    ███   ███    ███ ███    ███   ███    █▀    ███    ███ ███▄▄▄███
//   ▄███▄▄▄██▀   ▄███▄▄▄▄██▀   ███    ███ ███    ███  ▄███▄▄▄      ▄███▄▄▄▄██▀ ▀▀▀▀▀▀███
//  ▀▀███▀▀▀██▄  ▀▀███▀▀▀▀▀   ▀███████████ ███    ███ ▀▀███▀▀▀     ▀▀███▀▀▀▀▀   ▄██   ███
//    ███    ██▄ ▀███████████   ███    ███ ███    ███   ███    █▄  ▀███████████ ███   ███
//    ███    ███   ███    ███   ███    ███ ███    ███   ███    ███   ███    ███ ███   ███
//  ▄█████████▀    ███    ███   ███    █▀   ▀██████▀    ██████████   ███    ███  ▀█████▀
//                 ███    ███                                        ███    ███



    public static String getBraveryBuildJSON(int level, String[] roles, String[] champions) {
        try {
            URL url = new URI("https://api2.ultimate-bravery.net/bo/api/ultimate-bravery/v1/classic/dataset").toURL();
            HttpURLConnection con = (HttpURLConnection) url.openConnection();
            con.setRequestMethod("POST");
            con.setRequestProperty("Content-Type", "application/json");
            con.setRequestProperty("Accept", "application/json");
            con.setDoOutput(true);
            String jsonInputString = "{\"map\": 11,\"level\": " + level + ",\"roles\": [" + String.join(",", roles) +"],\"language\": \"en\",\"champions\": [" + String.join(",", champions) + "]}";
            try (OutputStream os = con.getOutputStream()) {
                byte[] input = jsonInputString.getBytes("utf-8");
                os.write(input, 0, input.length);
            }

            String json = null;
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(con.getInputStream(), "utf-8"))) {
                StringBuilder response = new StringBuilder();
                String responseLine = null;
                while ((responseLine = br.readLine()) != null) {
                    response.append(responseLine.trim());
                }
                json = response.toString();
            }
            return json;
        } catch (Exception e) {
            e.printStackTrace();
            return null;
        }

    }

    public static String getBraveryBuildJSON() {
        int lvl = 20;
        String[] roles = {"0", "1", "2", "3", "4"};
        String[] champs = ChampionUtils.getChampionsNames().stream().toArray(String[]::new);
        return getBraveryBuildJSON(lvl, roles, champs);
    }

//   ▄████████    ▄████████  ▄████████    ▄█    █▄       ▄████████
//  ███    ███   ███    ███ ███    ███   ███    ███     ███    ███
//  ███    █▀    ███    ███ ███    █▀    ███    ███     ███    █▀
//  ███          ███    ███ ███         ▄███▄▄▄▄███▄▄  ▄███▄▄▄
//  ███        ▀███████████ ███        ▀▀███▀▀▀▀███▀  ▀▀███▀▀▀
//  ███    █▄    ███    ███ ███    █▄    ███    ███     ███    █▄
//  ███    ███   ███    ███ ███    ███   ███    ███     ███    ███
//  ████████▀    ███    █▀  ████████▀    ███    █▀      ██████████
//

//     ▄████████    ▄███████▄  ▄█        ▄█      ███
//    ███    ███   ███    ███ ███       ███  ▀█████████▄
//    ███    █▀    ███    ███ ███       ███▌    ▀███▀▀██
//    ███          ███    ███ ███       ███▌     ███   ▀
//  ▀███████████ ▀█████████▀  ███       ███▌     ███
//           ███   ███        ███       ███      ███
//     ▄█    ███   ███        ███▌    ▄ ███      ███
//   ▄████████▀   ▄████▀      █████▄▄██ █▀      ▄████▀
//                            ▀


}
