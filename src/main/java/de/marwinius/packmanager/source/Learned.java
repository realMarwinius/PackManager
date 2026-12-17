package de.marwinius.packmanager.source;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Iterator;
import java.util.Map;
import java.util.TreeMap;
import java.util.logging.Logger;

/** What PackManager found out by watching which packs other plugins send. Saved in data/learned.json. */
public final class Learned {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final int FORGET_AFTER_DAYS = 14;

    private static final class Link {
        String url;
        String lastSeen;
    }

    private static final class Data {
        /** Pack id a plugin uses -> link it sends. */
        Map<String, Link> links = new TreeMap<>();
        /** SHA-1 of a pack a plugin sends -> content hash of the same pack as we found it ourselves. */
        Map<String, String> same = new TreeMap<>();
    }

    private final Path file;
    private final Logger log;
    private Data data = new Data();

    public Learned(Path file, Logger log) {
        this.file = file;
        this.log = log;
        if (!Files.exists(file)) return;
        try {
            Data d = GSON.fromJson(Files.readString(file), Data.class);
            if (d != null && d.links != null && d.same != null) data = d;
        } catch (IOException | RuntimeException e) {
            log.warning("Could not read " + file + ", starting without it: " + e.getMessage());
        }
        LocalDate limit = LocalDate.now().minusDays(FORGET_AFTER_DAYS);
        for (Iterator<Link> it = data.links.values().iterator(); it.hasNext(); ) {
            Link l = it.next();
            if (l.url == null || l.lastSeen == null || LocalDate.parse(l.lastSeen).isBefore(limit)) it.remove();
        }
    }

    /** Pack id -> link. */
    public synchronized Map<String, String> links() {
        Map<String, String> out = new TreeMap<>();
        data.links.forEach((id, l) -> out.put(id, l.url));
        return out;
    }

    public synchronized Map<String, String> same() {
        return new TreeMap<>(data.same);
    }

    public synchronized void addLink(String packId, String url) {
        Link l = new Link();
        l.url = url;
        l.lastSeen = LocalDate.now().toString();
        data.links.put(packId, l);
        save();
    }

    /** Keeps a link alive while its plugin still sends it; links nobody sends anymore are dropped after two weeks. */
    public synchronized void seen(String packId) {
        Link l = data.links.get(packId);
        String today = LocalDate.now().toString();
        if (l == null || today.equals(l.lastSeen)) return;
        l.lastSeen = today;
        save();
    }

    public synchronized void addSame(String sha1, String contentHash) {
        if (!contentHash.equals(data.same.put(sha1, contentHash))) save();
    }

    private void save() {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(data));
        } catch (IOException e) {
            log.warning("Could not save " + file + ": " + e.getMessage());
        }
    }
}
