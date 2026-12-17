package de.marwinius.packmanager.merge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Merges packs into one zip. The same input always gives the same bytes, so the SHA-1 only changes when
 * something in the pack changed and players keep using the copy they already downloaded.
 */
public final class PackMerger {

    private static final LocalDateTime FIXED_TIME = LocalDateTime.of(1980, 1, 1, 0, 0);

    /** Two packs have a different version of the same file and only the winner's is used. */
    public record Conflict(String path, String winner, String loser) {
    }

    public record Result(byte[] zip, String sha1, int files, List<Conflict> conflicts) {
    }

    private record Entry(byte[] data, String from) {
    }

    private PackMerger() {
    }

    /**
     * @param packs       highest priority first
     * @param description the pack description as a text component
     * @param icon        PNG for pack.png, or null for none
     */
    public static Result merge(List<SourcePack> packs, JsonElement description, byte[] icon) throws IOException {
        TreeMap<String, Entry> out = new TreeMap<>();
        List<Conflict> conflicts = new ArrayList<>();
        PackMeta meta = new PackMeta();

        for (int i = packs.size() - 1; i >= 0; i--) {
            SourcePack pack = packs.get(i);
            JsonObject packMeta = JsonMerge.parse(pack.files().get("pack.mcmeta"));
            // Two packs can both have an overlay folder called e.g. "new", so each gets its own name.
            String prefix = "o" + i + "_" + pack.name().toLowerCase().replaceAll("[^a-z0-9]", "") + "_";
            List<String> overlays = PackMeta.overlays(packMeta).stream().map(PackMeta.Overlay::directory).distinct().toList();
            meta.add(packMeta, dir -> prefix + dir);

            for (Map.Entry<String, byte[]> file : pack.files().entrySet()) {
                String path = file.getKey();
                if (path.equals("pack.mcmeta") || path.equals("pack.png")) continue;
                if (!path.startsWith("assets/")) {
                    if (overlays.stream().noneMatch(o -> path.startsWith(o + "/assets/"))) continue;
                    out.put(prefix + path, new Entry(file.getValue(), pack.name()));
                    continue;
                }
                Entry below = out.get(path);
                byte[] data = file.getValue();
                if (below != null && !java.util.Arrays.equals(below.data, data)) {
                    byte[] joined = JsonMerge.merge(path, data, below.data);
                    if (joined != null) data = joined;
                    else conflicts.add(new Conflict(path, pack.name(), below.from));
                }
                out.put(path, new Entry(data, pack.name()));
            }
        }

        byte[] mcmeta = JsonMerge.GSON.toJson(meta.build(description)).getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.setLevel(Deflater.BEST_COMPRESSION);
            put(zip, "pack.mcmeta", mcmeta);
            if (icon != null) put(zip, "pack.png", icon);
            for (Map.Entry<String, Entry> e : out.entrySet()) put(zip, e.getKey(), e.getValue().data);
        }
        byte[] zip = bytes.toByteArray();
        return new Result(zip, SourcePack.sha1Hex(zip), out.size(), conflicts);
    }

    private static void put(ZipOutputStream zip, String path, byte[] data) throws IOException {
        ZipEntry e = new ZipEntry(path);
        e.setTimeLocal(FIXED_TIME);
        zip.putNextEntry(e);
        zip.write(data);
        zip.closeEntry();
    }
}
