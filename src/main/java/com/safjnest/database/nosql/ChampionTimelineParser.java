package com.safjnest.database.nosql;

import java.io.IOException;
import java.math.BigDecimal;

import org.json.JSONArray;
import org.json.JSONObject;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.safjnest.lol.utils.MatchupTimelineUtils;

final class ChampionTimelineParser {

    private static final JsonFactory JSON = JsonFactory.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .build();

    private ChampionTimelineParser() {}

    static JSONObject read(String data, boolean builds, boolean stats) {
        try (JsonParser parser = JSON.createParser(data)) {
            if (parser.nextToken() != JsonToken.START_OBJECT)
                return MatchupTimelineUtils.eventObject(data);

            JSONObject timeline = new JSONObject();
            String field;
            while ((field = parser.nextFieldName()) != null) {
                JsonToken value = parser.nextToken();
                switch (field) {
                    case "participants" -> timeline.put(field, readValue(parser));
                    case "item_events", "skill_events", "level_events" ->
                        timeline.put(field, readSection(parser, value, builds));
                    case "snapshots", "champion_kills", "turret_plate_events" ->
                        timeline.put(field, readSection(parser, value, stats));
                    default -> parser.skipChildren();
                }
            }
            if (parser.currentToken() == JsonToken.END_OBJECT && parser.nextToken() == null)
                return timeline;
        } catch (IOException ignored) {
            // Older timelines can contain JSON syntax accepted by JSONObject.
        }
        return MatchupTimelineUtils.eventObject(data);
    }

    private static Object readSection(JsonParser parser, JsonToken token, boolean used) throws IOException {
        if (used || token == JsonToken.VALUE_STRING)
            return readValue(parser);
        parser.skipChildren();
        // Even an unused array counts towards hasTimeline().
        return token == JsonToken.START_ARRAY ? new JSONArray() : null;
    }

    private static Object readValue(JsonParser parser) throws IOException {
        return switch (parser.currentToken()) {
            case START_OBJECT -> {
                JSONObject object = new JSONObject();
                String key;
                while ((key = parser.nextFieldName()) != null) {
                    parser.nextToken();
                    object.put(key, readValue(parser));
                }
                yield object;
            }
            case START_ARRAY -> {
                JSONArray array = new JSONArray();
                while (parser.nextToken() != JsonToken.END_ARRAY)
                    array.put(readValue(parser));
                yield array;
            }
            case VALUE_STRING -> parser.getText();
            case VALUE_NUMBER_INT -> {
                Number value = parser.getNumberValue();
                if (value instanceof Integer number && number == 0 && "-0".equals(parser.getText()))
                    yield -0.0d;
                yield value;
            }
            case VALUE_NUMBER_FLOAT -> {
                BigDecimal value = parser.getDecimalValue();
                if (value.signum() == 0 && parser.getText().startsWith("-"))
                    yield -0.0d;
                yield value;
            }
            case VALUE_TRUE -> Boolean.TRUE;
            case VALUE_FALSE -> Boolean.FALSE;
            case VALUE_NULL -> JSONObject.NULL;
            default -> throw new IOException("Unexpected timeline token " + parser.currentToken());
        };
    }
}
