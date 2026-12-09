package com.safjnest.spring.mcp;

import static com.safjnest.spring.mcp.IodidMcpResponse.fields;
import static com.safjnest.spring.mcp.IodidMcpResponse.slug;
import static com.safjnest.spring.mcp.IodidMcpResponse.toolResult;
import static com.safjnest.spring.mcp.IodidMcpTool.invalid;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.springframework.ai.mcp.annotation.McpTool;

import com.safjnest.lol.service.StaticDataService;
import com.safjnest.lol.utils.ChampionUtils;
import com.safjnest.lol.utils.PatchUtils;
import com.safjnest.spring.mcp.IodidMcpTool.Arguments;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import no.stelar7.api.r4j.pojo.lol.staticdata.item.Item;
import no.stelar7.api.r4j.pojo.lol.staticdata.shared.Gold;

public final class IodidMcpStaticData {

    static final List<String> DATASETS = List.of("champions", "items", "runes", "summonerSpells");
    static final int DEFAULT_LIMIT = 20;

    private record Entry(int id, String name, Supplier<Map<String, Object>> details) {
        Map<String, Object> data() {
            Map<String, Object> data = fields("id", id, "name", name);
            data.putAll(details.get());
            return data;
        }
    }

    @McpTool(name = "get_static_data",
        description = "Look up League of Legends champions, items, runes and rune paths, or summoner spells in Riot Data Dragon. Use this to resolve IDs from builds and matches, or browse by name and patch.")
    public CallToolResult staticDataTool(CallToolRequest request) {
        return toolResult(request, this::staticData);
    }

    private Map<String, Object> staticData(Arguments args) {
        String version;
        try {
            version = StaticDataService.resolveVersion(args.text("patch"));
        } catch (IllegalArgumentException unknown) {
            throw invalid("patch", unknown.getMessage());
        }

        String dataset = args.text("dataset");
        List<Entry> entries = switch (dataset) {
            case "champions" -> ChampionUtils.getChampions(version).values().stream()
                .map(champion -> new Entry(champion.getId(), champion.getName(),
                    () -> fields("key", champion.getKey(), "title", champion.getTitle(), "tags", champion.getTags())))
                .toList();
            case "items" -> StaticDataService.getItems(version).entrySet().stream()
                .map(entry -> {
                    Item item = entry.getValue();
                    return new Entry(entry.getKey(), item.getName(), () -> itemDetails(item));
                }).toList();
            case "runes" -> runes(version);
            case "summonerSpells" -> StaticDataService.getSummonerSpells(version).values().stream()
                .map(spell -> new Entry(spell.getId(), spell.getName(), () -> fields("description", spell.getDescription(),
                    "modes", spell.getModes(), "summonerLevel", spell.getSummonerLevel())))
                .toList();
            default -> throw invalid("dataset", "must be one of " + DATASETS);
        };

        String query = args.has("query") ? args.text("query").strip() : null;
        String normalized = query == null ? null : slug(query);
        if (normalized != null && normalized.isEmpty())
            throw invalid("query", "must contain a name or numeric ID");

        boolean numericQuery = query != null && query.matches("[0-9]+");
        List<Entry> matches = entries.stream()
            .filter(entry -> normalized == null || (numericQuery
                ? query.equals(Integer.toString(entry.id())) : slug(entry.name()).contains(normalized)))
            .sorted(Comparator.comparingInt(Entry::id))
            .toList();
        int offset = args.integer("offset");
        int limit = args.has("limit") ? args.integer("limit") : DEFAULT_LIMIT;
        int end = Math.min(offset + limit, matches.size());
        return fields("status", "ready", "dataset", dataset, "patch", PatchUtils.patchMajor(version), "version", version,
            "total", matches.size(), "offset", offset, "nextOffset", end < matches.size() ? end : null,
            "results", matches.subList(Math.min(offset, end), end).stream().map(Entry::data).toList());
    }

    private static Map<String, Object> itemDetails(Item item) {
        Gold gold = item.getGold();
        return fields("description", item.getDescription() == null ? null : item.getSanitizedDescription(),
            "gold", gold == null ? null : gold.getTotal(), "purchasable", gold == null ? null : gold.getPurchasable(),
            "buildsFrom", item.getFrom(), "buildsInto", item.getInto(), "tags", item.getTags(), "maps", item.getMaps());
    }

    private static List<Entry> runes(String version) {
        List<Entry> entries = new ArrayList<>();
        for (Object value : StaticDataService.getRunePages(version)) {
            JSONObject path = (JSONObject) value;
            int pathId = ((Number) path.get("id")).intValue();
            String pathName = (String) path.get("name");
            entries.add(new Entry(pathId, pathName, () -> fields("kind", "path", "icon", path.get("icon"))));

            JSONArray slots = (JSONArray) path.get("slots");
            for (int slot = 0; slot < slots.size(); slot++) {
                JSONArray runes = (JSONArray) ((JSONObject) slots.get(slot)).get("runes");
                int slotIndex = slot;
                for (Object runeValue : runes) {
                    JSONObject rune = (JSONObject) runeValue;
                    entries.add(new Entry(((Number) rune.get("id")).intValue(), (String) rune.get("name"),
                        () -> fields("kind", "rune", "pathId", pathId, "path", pathName, "slot", slotIndex,
                            "description", rune.get("shortDesc"), "icon", rune.get("icon"))));
                }
            }
        }
        return entries;
    }
}
