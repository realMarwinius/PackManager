package de.marwinius.packmanager.merge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

/** Reads and combines pack.mcmeta files. */
final class PackMeta {

    /** Last resource pack format before 1.21.9. Older clients need the old fields, newer ones forbid them. */
    static final int LAST_OLD_FORMAT = 64;

    record Range(int min, int max) {
        Range with(Range o) {
            return o == null ? this : new Range(Math.min(min, o.min), Math.max(max, o.max));
        }
    }

    record Overlay(String directory, Range range) {
    }

    private Range range;
    private final List<Overlay> overlays = new ArrayList<>();
    private final JsonArray filter = new JsonArray();
    private final JsonObject languages = new JsonObject();

    /** Call from the lowest to the highest pack. */
    void add(JsonObject meta, java.util.function.UnaryOperator<String> overlayName) {
        JsonObject pack = object(meta, "pack");
        Range r = range(pack, "supported_formats", "pack_format");
        if (r != null) range = r.with(range);
        for (Overlay o : overlays(meta)) overlays.add(new Overlay(overlayName.apply(o.directory), o.range));
        JsonMerge.array(object(meta, "filter"), "block").forEach(filter::add);
        object(meta, "language").entrySet().forEach(e -> languages.add(e.getKey(), e.getValue()));
    }

    static List<Overlay> overlays(JsonObject meta) {
        List<Overlay> out = new ArrayList<>();
        for (JsonElement e : JsonMerge.array(object(meta, "overlays"), "entries")) {
            JsonObject o = e.getAsJsonObject();
            Range r = range(o, "formats", "formats");
            if (o.has("directory") && r != null) out.add(new Overlay(o.get("directory").getAsString(), r));
        }
        return out;
    }

    JsonObject build(JsonElement description) {
        Range r = range == null ? new Range(LAST_OLD_FORMAT + 1, LAST_OLD_FORMAT + 1) : range;
        boolean old = r.min <= LAST_OLD_FORMAT;
        JsonObject pack = new JsonObject();
        pack.add("description", description);
        if (old) {
            pack.addProperty("pack_format", r.min);
            pack.add("supported_formats", list(r));
        }
        pack.addProperty("min_format", r.min);
        pack.addProperty("max_format", r.max);

        JsonObject root = new JsonObject();
        root.add("pack", pack);
        if (!overlays.isEmpty()) {
            JsonArray entries = new JsonArray();
            for (Overlay o : overlays) {
                JsonObject e = new JsonObject();
                e.addProperty("directory", o.directory);
                if (old) e.add("formats", list(o.range));
                e.addProperty("min_format", o.range.min);
                e.addProperty("max_format", o.range.max);
                entries.add(e);
            }
            JsonObject box = new JsonObject();
            box.add("entries", entries);
            root.add("overlays", box);
        }
        if (!filter.isEmpty()) {
            JsonObject box = new JsonObject();
            box.add("block", filter);
            root.add("filter", box);
        }
        if (!languages.isEmpty()) root.add("language", languages);
        return root;
    }

    private static Range range(JsonObject o, String listKey, String singleKey) {
        if (o.has("min_format") && o.has("max_format")) {
            return new Range(major(o.get("min_format")), major(o.get("max_format")));
        }
        JsonElement f = o.has(listKey) ? o.get(listKey) : o.get(singleKey);
        if (f == null) return null;
        if (f.isJsonArray()) {
            return new Range(f.getAsJsonArray().get(0).getAsInt(), f.getAsJsonArray().get(1).getAsInt());
        }
        if (f.isJsonObject()) {
            return new Range(f.getAsJsonObject().get("min_inclusive").getAsInt(), f.getAsJsonObject().get("max_inclusive").getAsInt());
        }
        return new Range(f.getAsInt(), f.getAsInt());
    }

    /** Formats are either 75 or [75, 1]. */
    private static int major(JsonElement e) {
        return e.isJsonArray() ? e.getAsJsonArray().get(0).getAsInt() : e.getAsInt();
    }

    private static JsonArray list(Range r) {
        JsonArray a = new JsonArray();
        a.add(r.min);
        a.add(r.max);
        return a;
    }

    private static JsonObject object(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonObject() ? e.getAsJsonObject() : new JsonObject();
    }
}
