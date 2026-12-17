package de.marwinius.packmanager.source;

import com.sun.net.httpserver.HttpServer;
import de.marwinius.packmanager.merge.SourcePack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceFinderTest {

    @TempDir
    Path dir;
    private HttpServer web;
    private String url;
    private byte[] online = pack("online");
    private int downloads;

    @BeforeEach
    void start() throws Exception {
        web = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        web.createContext("/", ex -> {
            String tag = SourcePack.sha1Hex(online);
            boolean same = tag.equals(ex.getRequestHeaders().getFirst("If-None-Match"));
            ex.getResponseHeaders().set("ETag", tag);
            ex.sendResponseHeaders(same ? 304 : 200, same ? -1 : online.length);
            if (!same) {
                downloads++;
                ex.getResponseBody().write(online);
            }
            ex.close();
        });
        web.start();
        url = "http://127.0.0.1:" + web.getAddress().getPort() + "/Pack.zip";
    }

    @AfterEach
    void stop() {
        web.stop(0);
    }

    private static byte[] zip(Object... files) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(out)) {
            for (int i = 0; i < files.length; i += 2) {
                z.putNextEntry(new ZipEntry((String) files[i]));
                z.write(files[i + 1] instanceof byte[] b ? b : ((String) files[i + 1]).getBytes(StandardCharsets.UTF_8));
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        return out.toByteArray();
    }

    private static byte[] pack(String content) {
        return zip("pack.mcmeta", "{}", "assets/a/x.txt", content);
    }

    private SourceFinder.PluginInfo plugin(String name, Object... files) throws Exception {
        Path jar = dir.resolve(name + ".jar");
        Files.write(jar, zip(files));
        return new SourceFinder.PluginInfo(name, jar, dir.resolve("plugins/" + name));
    }

    private final SourceFinder.Settings settings = new SourceFinder.Settings(true, List.of(), List.of(), List.of());

    private SourceFinder finder() {
        Path data = dir.resolve("plugins/PackManager");
        return new SourceFinder(data, dir, new LinkCache(data.resolve("cache"), Logger.getAnonymousLogger()), Logger.getAnonymousLogger());
    }

    private static List<String> names(SourceFinder.Found f) {
        return f.packs().stream().map(SourcePack::name).toList();
    }

    @Test
    void findsPacksInJarsLinksAndFolder() throws Exception {
        byte[] inner = pack("zip in jar");
        Path packs = dir.resolve("plugins/PackManager/packs");
        Files.createDirectories(packs);
        Files.write(packs.resolve("mine.zip"), zip("MyPack/pack.mcmeta", "{}", "MyPack/assets/a/y.txt", "y", "MyPack/.DS_Store", "x"));
        var plugins = List.of(
                plugin("Zip", "pack/Zip-pack.zip", inner, "data/other.zip", zip("readme.txt", "hi")),
                plugin("Folder", "pack/pack.mcmeta", "{}", "pack/assets/b/x.txt", "folder in jar", "pack.sha1", "ABC\n", "config.yml", "pack:\n  url: " + url),
                plugin("Link", "config.yml", "resource-pack:\n  url: \"" + url + "\"\nwebsite: https://x.y/z.zip\n"),
                plugin("Off", "config.yml", "resource-pack:\n  enabled: false\n  url: " + url.replace("Pack", "Other") + "\n"),
                plugin("None", "plugin.yml", "name: None"));
        SourceFinder.Found f = finder().find(settings, plugins, Map.of());
        assertEquals(List.of("mine.zip", "Zip", "Folder", "Link"), names(f));
        assertEquals(Set.of("pack.mcmeta", "assets/a/y.txt"), f.packs().get(0).files().keySet());
        assertTrue(f.packs().get(1).keys().contains(SourcePack.sha1Hex(inner)));
        assertEquals(Set.of("abc"), f.packs().get(2).keys());
        assertTrue(f.packs().get(3).keys().containsAll(Set.of(url, SourcePack.sha1Hex(online))));

        // The config on disk counts more than the one in the jar.
        Files.createDirectories(dir.resolve("plugins/Link"));
        Files.writeString(dir.resolve("plugins/Link/config.yml"), "resource-pack:\n  url: ''\n");
        assertEquals(List.of("mine.zip", "Zip", "Folder"), names(finder().find(settings, plugins, Map.of())));
    }

    @Test
    void orderDisabledAndDuplicates() throws Exception {
        var plugins = List.of(plugin("A", "pack/pack.mcmeta", "{}", "pack/assets/a/x.txt", "online"),
                plugin("B", "p/pack.mcmeta", "{}", "p/assets/a/x.txt", "b"), plugin("C", "p/pack.mcmeta", "{}", "p/assets/a/x.txt", "c"));
        var s = new SourceFinder.Settings(true, List.of(), List.of("c"), List.of("b"));
        SourceFinder.Found f = finder().find(s, plugins, Map.of("id", url));
        assertEquals(List.of("C", "A"), names(f));
        assertEquals("B", f.disabled().get(0).name());
        // The learned link is the same pack as A, so it only adds its keys.
        assertTrue(f.packs().get(1).keys().contains(url));
    }

    @Test
    void linksAreOnlyDownloadedWhenChangedAndSurviveAnOutage() throws Exception {
        var p = List.of(plugin("Link", "config.yml", "pack:\n  url: " + url));
        String first = finder().find(settings, p, Map.of()).packs().get(0).contentHash();
        finder().find(settings, p, Map.of());
        assertEquals(1, downloads);
        online = pack("new");
        String second = finder().find(settings, p, Map.of()).packs().get(0).contentHash();
        assertNotEquals(first, second);
        web.stop(0);
        assertEquals(second, finder().find(settings, p, Map.of()).packs().get(0).contentHash());
    }

    @Test
    void fingerprintSeesNewFiles() throws Exception {
        Path packs = dir.resolve("plugins/PackManager/packs");
        Files.createDirectories(packs);
        String before = finder().fingerprint(settings, dir.resolve("icon.png"));
        assertEquals(before, finder().fingerprint(settings, dir.resolve("icon.png")));
        Files.write(packs.resolve("a.zip"), online);
        assertNotEquals(before, finder().fingerprint(settings, dir.resolve("icon.png")));
    }
}
