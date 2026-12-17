package de.marwinius.packmanager.source;

import de.marwinius.packmanager.merge.SourcePack;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Reads the files of a pack from a zip, a folder or the inside of a plugin jar. */
public final class PackReader {

    private static final long MAX_UNPACKED = 512L * 1024 * 1024;
    private static final String META = "pack.mcmeta";

    private PackReader() {
    }

    /** Reads a pack zip. Also works if someone zipped the folder around the pack. Null if it isn't a resource pack. */
    public static SortedMap<String, byte[]> zip(Path file) throws IOException {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            String root = zip.stream().map(ZipEntry::getName)
                    .filter(n -> n.equals(META) || n.endsWith("/" + META))
                    .min((a, b) -> Integer.compare(depth(a), depth(b))).orElse(null);
            if (root == null) return null;
            return check(read(zip, root.substring(0, root.length() - META.length())));
        }
    }

    public static SortedMap<String, byte[]> folder(Path dir) throws IOException {
        if (!Files.isRegularFile(dir.resolve(META))) return null;
        TreeMap<String, byte[]> out = new TreeMap<>();
        long total = 0;
        List<Path> all;
        try (Stream<Path> walk = Files.walk(dir)) {
            all = walk.filter(Files::isRegularFile).toList();
        }
        for (Path p : all) {
            String name = dir.relativize(p).toString().replace('\\', '/');
            if (!wanted(name)) continue;
            byte[] data = Files.readAllBytes(p);
            total = limit(total + data.length);
            out.put(name, data);
        }
        return check(out);
    }

    /** Every pack inside a plugin jar: folders with a pack.mcmeta, and zips that contain one. Key = path in the jar. */
    public static Map<String, Embedded> jar(Path jar, Path tempDir) throws IOException {
        Map<String, Embedded> out = new LinkedHashMap<>();
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            List<String> names = new ArrayList<>(zip.stream().filter(e -> !e.isDirectory()).map(ZipEntry::getName).toList());
            Collections.sort(names);
            Set<String> roots = new HashSet<>();
            for (String n : names) {
                if (n.endsWith("/" + META)) {
                    String root = n.substring(0, n.length() - META.length());
                    if (roots.stream().anyMatch(root::startsWith)) continue;
                    SortedMap<String, byte[]> files = check(read(zip, root));
                    if (files == null) continue;
                    roots.add(root);
                    String name = root.substring(0, root.length() - 1);
                    // Optional "pack.sha1" next to the folder "pack": the SHA-1 under which the plugin sends this pack.
                    ZipEntry sha1 = zip.getEntry(name + ".sha1");
                    String sentAs = null;
                    if (sha1 != null) {
                        try (InputStream in = zip.getInputStream(sha1)) {
                            sentAs = new String(in.readNBytes(100), StandardCharsets.UTF_8).trim().toLowerCase();
                        }
                    }
                    out.put(name, new Embedded(files, sentAs));
                } else if (n.toLowerCase().endsWith(".zip")) {
                    byte[] data;
                    try (InputStream in = zip.getInputStream(zip.getEntry(n))) {
                        data = in.readNBytes((int) MAX_UNPACKED);
                    }
                    Files.createDirectories(tempDir);
                    Path tmp = Files.createTempFile(tempDir, "embedded", ".zip");
                    try {
                        Files.write(tmp, data);
                        SortedMap<String, byte[]> files = zip(tmp);
                        if (files != null) out.put(n, new Embedded(files, SourcePack.sha1Hex(data)));
                    } catch (IOException notAPack) {
                        // some other zip the plugin ships, not our business
                    } finally {
                        Files.deleteIfExists(tmp);
                    }
                }
            }
        }
        return out;
    }

    /** @param sha1 SHA-1 of the zip as the plugin would send it, or null if unknown */
    public record Embedded(SortedMap<String, byte[]> files, String sha1) {
    }

    private static TreeMap<String, byte[]> read(ZipFile zip, String root) throws IOException {
        TreeMap<String, byte[]> out = new TreeMap<>();
        long total = 0;
        for (ZipEntry e : Collections.list(zip.entries())) {
            if (e.isDirectory() || !e.getName().startsWith(root)) continue;
            String name = e.getName().substring(root.length());
            if (!wanted(name)) continue;
            byte[] data;
            try (InputStream in = zip.getInputStream(e)) {
                data = in.readNBytes((int) (MAX_UNPACKED - total) + 1);
            }
            total = limit(total + data.length);
            out.put(name, data);
        }
        return out;
    }

    /** A pack needs a pack.mcmeta and at least one asset. */
    private static SortedMap<String, byte[]> check(TreeMap<String, byte[]> files) {
        boolean assets = files.keySet().stream().anyMatch(n -> n.startsWith("assets/") || n.contains("/assets/"));
        return files.containsKey(META) && assets ? files : null;
    }

    /** Leaves out hidden files and the leftovers of macOS, Windows and image editors. */
    private static boolean wanted(String name) {
        if (name.equals(META) || name.equals("pack.png")) return true;
        if (!name.contains("/") || name.contains("\\")) return false;
        for (String part : name.split("/")) {
            if (part.isEmpty() || part.startsWith(".") || part.equals("__MACOSX")) return false;
        }
        String lower = name.toLowerCase();
        return !(lower.endsWith("thumbs.db") || lower.endsWith("desktop.ini") || lower.endsWith(".psd")
                || lower.endsWith(".xcf") || lower.endsWith(".bbmodel"));
    }

    private static int depth(String path) {
        return (int) path.chars().filter(c -> c == '/').count();
    }

    private static long limit(long total) throws IOException {
        if (total > MAX_UNPACKED) throw new IOException("pack is larger than 512 MB unpacked");
        return total;
    }
}
