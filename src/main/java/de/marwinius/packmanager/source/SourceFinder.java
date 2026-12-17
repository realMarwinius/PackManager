package de.marwinius.packmanager.source;

import de.marwinius.packmanager.merge.SourcePack;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Finds every pack that should be merged. */
public final class SourceFinder {

    private static final Pattern PACK_LINK = Pattern.compile("https?://\\S+\\.zip(\\?\\S*)?", Pattern.CASE_INSENSITIVE);

    /** An installed plugin: its name, jar and data folder. */
    public record PluginInfo(String name, Path jar, Path dataFolder) {
    }

    public record Settings(boolean scanPlugins, List<String> extra, List<String> priority, List<String> disabled) {
    }

    /** @param disabled packs turned off in config.yml: not merged, their plugins keep sending them */
    public record Found(List<SourcePack> packs, List<SourcePack> disabled) {
    }

    private final Path dataFolder;
    private final Path serverRoot;
    private final LinkCache links;
    private final Logger log;

    public SourceFinder(Path dataFolder, Path serverRoot, LinkCache links, Logger log) {
        this.dataFolder = dataFolder;
        this.serverRoot = serverRoot;
        this.links = links;
        this.log = log;
    }

    /** Everything that is enabled, highest priority first. */
    public Found find(Settings settings, List<PluginInfo> plugins, Map<String, String> learnedLinks) {
        List<SourcePack> all = new ArrayList<>();
        folder(all);
        for (String extra : settings.extra) extra(all, extra);
        if (settings.scanPlugins) for (PluginInfo p : plugins) plugin(all, p);
        Set<String> known = new HashSet<>();
        all.forEach(p -> known.addAll(p.keys()));
        for (String url : new LinkedHashSet<>(learnedLinks.values())) {
            if (!known.contains(url)) link(all, linkName(url), url, "sent by a plugin: " + url);
        }

        List<SourcePack> unique = new ArrayList<>();
        Set<String> content = new HashSet<>();
        for (SourcePack p : all) {
            if (content.add(p.contentHash())) {
                unique.add(p);
                continue;
            }
            // The same pack found twice: keep one, but remember every key it is sent under.
            unique.replaceAll(u -> {
                if (!u.contentHash().equals(p.contentHash())) return u;
                Set<String> keys = new HashSet<>(u.keys());
                keys.addAll(p.keys());
                return new SourcePack(u.name(), u.origin(), u.files(), Set.copyOf(keys), u.contentHash());
            });
        }

        Set<String> off = new HashSet<>(lower(settings.disabled));
        List<SourcePack> disabled = unique.stream().filter(p -> off.contains(p.name().toLowerCase(Locale.ROOT))).toList();
        unique.removeAll(disabled);

        List<String> order = lower(settings.priority);
        // Stable sort: packs that aren't in the list keep the order folder > extra > plugins > learned.
        unique.sort((a, b) -> Integer.compare(rank(order, a), rank(order, b)));
        return new Found(unique, disabled);
    }

    private static int rank(List<String> order, SourcePack p) {
        int i = order.indexOf(p.name().toLowerCase(Locale.ROOT));
        return i < 0 ? Integer.MAX_VALUE : i;
    }

    private static List<String> lower(List<String> in) {
        return in.stream().map(s -> s.toLowerCase(Locale.ROOT)).toList();
    }

    // ---- plugins/PackManager/packs --------------------------------------------------------

    private void folder(List<SourcePack> out) {
        Path packs = dataFolder.resolve("packs");
        if (!Files.isDirectory(packs)) return;
        List<Path> entries;
        try (Stream<Path> s = Files.list(packs)) {
            entries = s.filter(p -> !p.getFileName().toString().startsWith(".")).sorted().toList();
        } catch (IOException e) {
            log.warning("Could not read " + packs + ": " + e.getMessage());
            return;
        }
        for (Path p : entries) {
            String name = p.getFileName().toString();
            if (Files.isDirectory(p) || name.toLowerCase(Locale.ROOT).endsWith(".zip")) local(out, name, p);
        }
    }

    private void extra(List<SourcePack> out, String extra) {
        if (extra.startsWith("http://") || extra.startsWith("https://")) {
            link(out, linkName(extra), extra, extra);
        } else {
            Path p = serverRoot.resolve(extra);
            local(out, p.getFileName().toString(), p);
        }
    }

    private void local(List<SourcePack> out, String name, Path p) {
        try {
            SortedMap<String, byte[]> files = Files.isDirectory(p) ? PackReader.folder(p) : PackReader.zip(p);
            if (files == null) {
                log.warning(p + " is not a resource pack (no pack.mcmeta or no assets folder), skipping it.");
                return;
            }
            Set<String> keys = Files.isDirectory(p) ? Set.of() : Set.of(SourcePack.sha1Hex(Files.readAllBytes(p)));
            out.add(SourcePack.of(name, p.toString(), files, keys));
        } catch (IOException e) {
            log.warning("Could not read " + p + ", skipping it: " + e.getMessage());
        }
    }

    private void link(List<SourcePack> out, String name, String url, String origin) {
        try {
            Path file = links.get(url);
            SortedMap<String, byte[]> files = PackReader.zip(file);
            if (files == null) {
                log.warning(url + " is not a resource pack, skipping it.");
                return;
            }
            out.add(SourcePack.of(name, origin, files, Set.of(url, SourcePack.sha1Hex(Files.readAllBytes(file)))));
        } catch (IOException e) {
            log.warning("Could not get the pack of " + name + " from " + url + ", it is missing in the merged pack: " + e.getMessage());
        }
    }

    // ---- plugins --------------------------------------------------------------------------

    private void plugin(List<SourcePack> out, PluginInfo plugin) {
        int before = out.size();
        try {
            for (var e : PackReader.jar(plugin.jar, dataFolder.resolve("cache")).entrySet()) {
                Set<String> keys = e.getValue().sha1() == null ? Set.of() : Set.of(e.getValue().sha1());
                out.add(SourcePack.of(number(plugin.name, out.size() - before), "inside the plugin jar (" + e.getKey() + ")",
                        e.getValue().files(), keys));
            }
        } catch (IOException e) {
            log.warning("Could not look for a pack inside " + plugin.jar + ": " + e.getMessage());
        }
        // The pack inside the jar always fits the installed version, so a link in the config is only used without one.
        if (out.size() > before) return;
        for (String url : configLinks(plugin)) link(out, number(plugin.name, out.size() - before), url, url);
    }

    private static String number(String name, int index) {
        return index == 0 ? name : name + "-" + (index + 1);
    }

    /** Links to a .zip in the plugin's config.yml under a setting that has "pack" in its name. */
    private Set<String> configLinks(PluginInfo plugin) {
        Set<String> out = new LinkedHashSet<>();
        YamlConfiguration yml = new YamlConfiguration();
        Path file = plugin.dataFolder.resolve("config.yml");
        try {
            if (Files.isRegularFile(file)) {
                yml.loadFromString(Files.readString(file));
            } else {
                try (ZipFile jar = new ZipFile(plugin.jar.toFile())) {
                    ZipEntry e = jar.getEntry("config.yml");
                    if (e == null) return out;
                    try (Reader r = new InputStreamReader(jar.getInputStream(e), StandardCharsets.UTF_8)) {
                        yml.load(r);
                    }
                }
            }
        } catch (Exception broken) {
            return out; // the plugin itself will complain about its config
        }
        for (String key : yml.getKeys(true)) {
            if (!key.toLowerCase(Locale.ROOT).contains("pack") || !yml.isString(key)) continue;
            String value = yml.getString(key, "").trim();
            if (!PACK_LINK.matcher(value).matches()) continue;
            int dot = key.lastIndexOf('.');
            ConfigurationSection section = dot < 0 ? yml : yml.getConfigurationSection(key.substring(0, dot));
            if (dot >= 0 && section != null && !section.getBoolean("enabled", true)) continue;
            out.add(value);
        }
        return out;
    }

    private static String linkName(String url) {
        String path = url.replaceAll("[?#].*", "");
        String name = path.substring(path.lastIndexOf('/') + 1);
        return name.isEmpty() ? "link" : name;
    }

    // ---- change detection -----------------------------------------------------------------

    /** Changes whenever a local pack or the icon is added, removed or edited. */
    public String fingerprint(Settings settings, Path icon) {
        StringBuilder sb = new StringBuilder();
        stamp(sb, dataFolder.resolve("packs"));
        stamp(sb, icon);
        for (String e : settings.extra) {
            if (!e.startsWith("http://") && !e.startsWith("https://")) stamp(sb, serverRoot.resolve(e));
        }
        return SourcePack.sha1Hex(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void stamp(StringBuilder sb, Path root) {
        if (!Files.exists(root)) return;
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.filter(Files::isRegularFile).sorted().toList()) {
                sb.append(p).append('|').append(Files.size(p)).append('|').append(Files.getLastModifiedTime(p).toMillis()).append('\n');
            }
        } catch (IOException | java.io.UncheckedIOException changing) {
            sb.append(System.nanoTime()); // a file vanished while looking: check again next time
        }
    }
}
