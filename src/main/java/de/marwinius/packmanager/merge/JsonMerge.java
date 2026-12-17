package de.marwinius.packmanager.merge;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Combines two versions of the same JSON file where Minecraft itself would combine them (fonts, sounds,
 * languages, atlases), and where two packs commonly add custom items to the same vanilla item.
 */
final class JsonMerge {

    static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private static final Pattern FONT = Pattern.compile("assets/[^/]+/font/.+\\.json");
    private static final Pattern ATLAS = Pattern.compile("assets/[^/]+/atlases/.+\\.json");
    private static final Pattern LANG = Pattern.compile("assets/[^/]+/lang/.+\\.json");
    private static final Pattern SOUNDS = Pattern.compile("assets/[^/]+/sounds\\.json");
    private static final Pattern ITEM = Pattern.compile("assets/[^/]+/items/.+\\.json");
    private static final Pattern MODEL = Pattern.compile("assets/[^/]+/models/.+\\.json");

    private JsonMerge() {
    }

    /** The combined file, or null if the two can't be combined (then the higher pack's file wins). */
    static byte[] merge(String path, byte[] highBytes, byte[] lowBytes) {
        if (!path.endsWith(".json")) return null;
        JsonObject high;
        JsonObject low;
        try {
            high = parse(highBytes);
            low = parse(lowBytes);
        } catch (RuntimeException broken) {
            return null;
        }
        JsonObject out;
        if (FONT.matcher(path).matches()) {
            // The first provider that has a character wins, so the higher pack goes first.
            out = joinLists(high, low, "providers", true);
        } else if (ATLAS.matcher(path).matches()) {
            out = joinLists(high, low, "sources", false);
        } else if (LANG.matcher(path).matches()) {
            out = low.deepCopy();
            high.entrySet().forEach(e -> out.add(e.getKey(), e.getValue()));
        } else if (SOUNDS.matcher(path).matches()) {
            out = sounds(high, low);
        } else if (ITEM.matcher(path).matches()) {
            out = item(high, low);
        } else if (MODEL.matcher(path).matches()) {
            out = modelOverrides(high, low);
        } else {
            return null;
        }
        return out == null ? null : GSON.toJson(out).getBytes(StandardCharsets.UTF_8);
    }

    static JsonObject parse(byte[] data) {
        String s = new String(data, StandardCharsets.UTF_8);
        if (s.startsWith("\uFEFF")) s = s.substring(1);
        return JsonParser.parseString(s).getAsJsonObject();
    }

    private static JsonObject joinLists(JsonObject high, JsonObject low, String key, boolean highFirst) {
        JsonObject out = low.deepCopy();
        high.entrySet().forEach(e -> out.add(e.getKey(), e.getValue()));
        out.add(key, join(array(highFirst ? high : low, key), array(highFirst ? low : high, key)));
        return out;
    }

    private static JsonObject sounds(JsonObject high, JsonObject low) {
        JsonObject out = low.deepCopy();
        for (Map.Entry<String, JsonElement> e : high.entrySet()) {
            JsonElement below = low.get(e.getKey());
            JsonObject event = e.getValue().getAsJsonObject().deepCopy();
            boolean replace = event.has("replace") && event.get("replace").getAsBoolean();
            if (below != null && !replace) {
                event.add("sounds", join(array(below.getAsJsonObject(), "sounds"), array(event, "sounds")));
                // Keep "this event replaces the vanilla sound" if the lower pack asked for it.
                if (below.getAsJsonObject().has("replace")) event.add("replace", below.getAsJsonObject().get("replace"));
            }
            out.add(e.getKey(), event);
        }
        return out;
    }

    /** 1.21.4+ item definitions: two packs that both switch on e.g. custom_model_data for the same item. */
    private static JsonObject item(JsonObject high, JsonObject low) {
        if (!isObject(high, "model") || !isObject(low, "model")) return null;
        JsonObject h = high.getAsJsonObject("model");
        JsonObject l = low.getAsJsonObject("model");
        String type = plain(h, "type");
        if (!type.equals(plain(l, "type"))) return null;
        String list;
        String match;
        if (type.equals("range_dispatch")) {
            list = "entries";
            match = "threshold";
        } else if (type.equals("select")) {
            list = "cases";
            match = "when";
        } else {
            return null;
        }
        // Everything that decides what is compared (property, index, scale, ...) must be the same.
        if (!settings(h, list).equals(settings(l, list))) return null;

        Set<JsonElement> taken = new HashSet<>();
        JsonArray joined = new JsonArray();
        for (JsonElement e : array(h, list)) {
            taken.addAll(values(e.getAsJsonObject().get(match)));
            joined.add(e);
        }
        for (JsonElement e : array(l, list)) {
            JsonObject entry = e.getAsJsonObject().deepCopy();
            List<JsonElement> free = new ArrayList<>(values(entry.get(match)));
            free.removeIf(taken::contains);
            if (free.isEmpty()) continue;
            if (entry.get(match).isJsonArray()) {
                JsonArray left = new JsonArray();
                free.forEach(left::add);
                entry.add(match, left);
            }
            joined.add(entry);
        }
        JsonObject out = high.deepCopy();
        JsonObject model = out.getAsJsonObject("model");
        model.add(list, joined);
        if (!model.has("fallback") && l.has("fallback")) model.add("fallback", l.get("fallback"));
        return out;
    }

    private static JsonObject settings(JsonObject model, String list) {
        JsonObject out = model.deepCopy();
        out.remove(list);
        out.remove("fallback");
        out.remove("type");
        if (out.has("property")) out.addProperty("property", plain(out, "property"));
        if (!out.has("index")) out.addProperty("index", 0);
        if (!out.has("scale")) out.addProperty("scale", 1.0);
        return out;
    }

    /** Before 1.21.4: "overrides" with custom_model_data inside the vanilla item model. */
    private static JsonObject modelOverrides(JsonObject high, JsonObject low) {
        if (!high.has("overrides") || !low.has("overrides")) return null;
        Set<JsonElement> taken = new HashSet<>();
        List<JsonObject> all = new ArrayList<>();
        for (JsonObject pack : List.of(high, low)) {
            Set<JsonElement> here = new HashSet<>();
            for (JsonElement e : array(pack, "overrides")) {
                JsonElement predicate = e.getAsJsonObject().get("predicate");
                if (taken.contains(predicate)) continue;
                here.add(predicate);
                all.add(e.getAsJsonObject());
            }
            taken.addAll(here);
        }
        // Minecraft takes the last override that matches, so they have to go from small to large.
        all.sort(Comparator.comparingDouble(o -> {
            JsonElement p = o.get("predicate");
            return p != null && p.getAsJsonObject().has("custom_model_data")
                    ? p.getAsJsonObject().get("custom_model_data").getAsDouble() : 0;
        }));
        JsonArray sorted = new JsonArray();
        all.forEach(sorted::add);
        JsonObject out = high.deepCopy();
        out.add("overrides", sorted);
        return out;
    }

    private static JsonArray join(JsonArray first, JsonArray second) {
        JsonArray out = new JsonArray();
        Set<JsonElement> seen = new HashSet<>();
        for (JsonArray a : List.of(first, second)) {
            for (JsonElement e : a) if (seen.add(e)) out.add(e);
        }
        return out;
    }

    static JsonArray array(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonArray() ? e.getAsJsonArray() : new JsonArray();
    }

    private static boolean isObject(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonObject();
    }

    private static List<JsonElement> values(JsonElement e) {
        if (e == null) return List.of();
        return e.isJsonArray() ? e.getAsJsonArray().asList() : List.of(e);
    }

    private static String plain(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive()) return "";
        String s = e.getAsString();
        return s.startsWith("minecraft:") ? s.substring("minecraft:".length()) : s;
    }
}
