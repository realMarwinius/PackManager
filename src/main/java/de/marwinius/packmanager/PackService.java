package de.marwinius.packmanager;

import com.google.gson.JsonElement;
import de.marwinius.packmanager.merge.PackMerger;
import de.marwinius.packmanager.merge.SourcePack;
import de.marwinius.packmanager.net.PackHost;
import de.marwinius.packmanager.net.Packets;
import de.marwinius.packmanager.net.PlayerLink;
import de.marwinius.packmanager.net.Routes;
import de.marwinius.packmanager.source.Learned;
import de.marwinius.packmanager.source.LinkCache;
import de.marwinius.packmanager.source.PackReader;
import de.marwinius.packmanager.source.SourceFinder;
import net.kyori.adventure.resource.ResourcePackInfo;
import net.kyori.adventure.resource.ResourcePackRequest;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Builds the merged pack in the background and gets it to the players. */
public final class PackService implements PlayerLink.Owner {

    /** Same id every time, so a new version replaces the old one on the client. */
    private static final UUID PACK_ID = UUID.nameUUIDFromBytes("packmanager:merged".getBytes(StandardCharsets.UTF_8));
    private static final MiniMessage MM = MiniMessage.miniMessage();

    /** One merged pack in the finished build. */
    public record Part(String name, String origin, int files) {
    }

    /**
     * A finished build.
     *
     * @param sha1    null if there was nothing to merge
     * @param keys    packs of other plugins this build contains (SHA-1 or link); grows when more are recognised
     * @param skipped the same for packs that are turned off in config.yml
     */
    public record Build(String sha1, int files, long bytes, List<Part> parts, List<PackMerger.Conflict> conflicts,
                        List<String> disabled, Set<String> contents, Set<String> keys,
                        Set<String> skippedContents, Set<String> skipped) {
    }

    private static final class Viewer {
        final Player player;
        final PlayerLink link;
        volatile List<String> addresses = List.of();
        volatile Build sent;
        /** The addresses, best first; the pack is sent with the one at {@code route}. */
        volatile List<String> routes;
        volatile int route;
        volatile int discarded;
        /** Counts the sends, so a late check knows whether it is still about the same one. */
        volatile int sends;
        volatile boolean accepted;
        volatile boolean done;

        Viewer(Player player, PlayerLink link) {
            this.player = player;
            this.link = link;
        }

        String address() {
            List<String> r = routes;
            return r == null ? null : r.get(Math.min(route, r.size() - 1));
        }
    }

    private final PackManagerPlugin plugin;
    private final Logger log;
    private final Path data;
    private final LinkCache links;
    private final Learned learned;
    private final SourceFinder finder;
    private final Routes routes;
    /** All building, downloading and learning happens here, one after the other. */
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "PackManager");
        t.setDaemon(true);
        return t;
    });

    private final Map<UUID, Viewer> viewers = new ConcurrentHashMap<>();
    private final Set<String> learning = ConcurrentHashMap.newKeySet();
    private final Set<String> rejected = ConcurrentHashMap.newKeySet();
    private PackHost host;
    private Packets packets;
    private volatile Build build;
    private ScheduledFuture<?> planned;
    private String builtFrom = "";
    private String lastSeen = "";
    private long nextLinkCheck = Long.MAX_VALUE;
    private volatile long nextFailHint;
    private volatile String publicIp;
    private volatile boolean ownPortOpen;

    PackService(PackManagerPlugin plugin) {
        this.plugin = plugin;
        this.log = plugin.getLogger();
        this.data = plugin.getDataFolder().toPath();
        this.links = new LinkCache(data.resolve("cache"), log);
        this.learned = new Learned(data.resolve("data/learned.json"), log);
        this.routes = new Routes(data.resolve("data/address.txt"), log);
        this.finder = new SourceFinder(data, Path.of("").toAbsolutePath(), links, log);
    }

    void enable() {
        try {
            Files.createDirectories(data.resolve("packs"));
        } catch (IOException e) {
            log.warning("Could not create the packs folder: " + e.getMessage());
        }
        if (!Files.exists(data.resolve("icon.png"))) plugin.saveResource("icon.png", false);
        try {
            packets = new Packets();
        } catch (ReflectiveOperationException e) {
            log.log(Level.WARNING, "This server version is not fully supported: plugins will also send their own packs.", e);
        }
        upgradeConfig();
        startHost();
        warnings();
        worker.execute(this::findPublicIp);
        worker.scheduleWithFixedDelay(this::watch, 3, 3, TimeUnit.SECONDS);
    }

    void disable() {
        worker.shutdownNow();
        routes.stop();
        viewers.values().forEach(v -> {
            if (v.link != null) v.link.detach();
        });
        viewers.clear();
        if (host != null) host.stop();
    }

    private FileConfiguration config() {
        return plugin.getConfig();
    }

    private boolean ownPort() {
        return "own-port".equalsIgnoreCase(config().getString("hosting.mode", "minecraft-port"));
    }

    private int port() {
        return config().getInt("hosting.port", 8164);
    }

    /** Both ways are always open if possible, so there is a second one if players can't use the first. */
    private void startHost() {
        host = new PackHost();
        try {
            host.startShared();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            log.log(Level.WARNING, "Could not use the Minecraft port for the pack", e);
        }
        ownPortOpen = false;
        if (port() <= 0) return;
        try {
            host.startOwnPort(port());
            ownPortOpen = true;
        } catch (Exception e) {
            log.warning("Port " + port() + " is already in use, so the pack is only offered on the Minecraft port. (" + e.getMessage() + ")");
        }
    }

    /** 1.0.0 had another default port. StatsLeaderboard used 8164 before, so that one is usually open already. */
    private void upgradeConfig() {
        Path file = data.resolve("config.yml");
        try {
            String old = Files.readString(file);
            String now = old.replaceFirst("(?m)^(\\s+port:) 8170\\s*$", "$1 8164");
            if (now.equals(old)) return;
            Files.writeString(file, now);
            plugin.reloadConfig();
        } catch (IOException e) {
            log.warning("Could not update config.yml: " + e.getMessage());
        }
    }

    private void findPublicIp() {
        String ip = plugin.getServer().getIp();
        if (ip != null && !ip.isBlank() && !ip.equals("0.0.0.0") && !ip.startsWith("127.")) {
            publicIp = ip;
            return;
        }
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            String found = http.send(HttpRequest.newBuilder(URI.create("https://api.ipify.org")).timeout(Duration.ofSeconds(5)).build(),
                    HttpResponse.BodyHandlers.ofString()).body().trim();
            if (found.matches("[0-9.]+")) publicIp = found;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            log.info("Could not look up the public IP of this server (" + e.getMessage() + "), using the address players join with.");
        }
    }

    private void warnings() {
        String serverPack = plugin.getServer().getResourcePack();
        if (serverPack != null && !serverPack.isBlank()) {
            log.warning("server.properties also sends a resource pack. To merge it too, add its link under 'extra' in "
                    + "config.yml and clear resource-pack= in server.properties.");
        }
        if (!publicUrl().isEmpty()) return;
        boolean velocity = yaml("config/paper-global.yml").getBoolean("proxies.velocity.enabled");
        boolean bungee = yaml("spigot.yml").getBoolean("settings.bungeecord");
        if (velocity || bungee) {
            log.warning("This server runs behind a proxy, so players can't reach it directly. Set hosting.public-url in config.yml "
                    + "to an address that leads to this server, if players can't download the pack.");
        }
    }

    private static YamlConfiguration yaml(String file) {
        return YamlConfiguration.loadConfiguration(new java.io.File(file));
    }

    // ---- building -------------------------------------------------------------------------

    void rebuildSoon(String reason, int seconds) {
        submit(() -> {
            if (planned != null) planned.cancel(false);
            planned = worker.schedule(() -> rebuild(reason), seconds, TimeUnit.SECONDS);
        });
    }

    /** /packs reload: new config, every link is checked again. */
    void reload(Runnable done) {
        plugin.reloadConfig();
        host.stop();
        startHost();
        routes.forgetTests();
        viewers.values().forEach(v -> v.routes = null);
        submit(() -> {
            rejected.clear();
            build = build == null ? null : withoutSha(build);
            rebuild("reload");
            done.run();
        });
    }

    /** Makes the next build count as changed, because the web server started empty. */
    private static Build withoutSha(Build b) {
        return new Build(null, b.files, b.bytes, b.parts, b.conflicts, b.disabled, b.contents, b.keys, b.skippedContents, b.skipped);
    }

    private SourceFinder.Settings settings() {
        return new SourceFinder.Settings(config().getBoolean("plugins.scan", true), config().getStringList("extra"),
                config().getStringList("priority"), config().getStringList("disabled"));
    }

    private Path icon() {
        return data.resolve(config().getString("icon", "icon.png"));
    }

    /** Runs every few seconds: rebuilds when a local pack or the icon changed and nobody is still copying files. */
    private void watch() {
        try {
            if (build == null) return;
            String now = finder.fingerprint(settings(), icon());
            boolean changed = !now.equals(builtFrom) && now.equals(lastSeen);
            lastSeen = now;
            if (changed) rebuild("files changed");
            else if (System.nanoTime() > nextLinkCheck) rebuild("checking links");
        } catch (RuntimeException e) {
            log.log(Level.WARNING, "Could not check for changed packs", e);
        }
    }

    private void rebuild(String reason) {
        Build old = build;
        try {
            builtFrom = finder.fingerprint(settings(), icon());
            lastSeen = builtFrom;
            int minutes = config().getInt("check-links-minutes", 0);
            nextLinkCheck = minutes > 0 ? System.nanoTime() + TimeUnit.MINUTES.toNanos(minutes) : Long.MAX_VALUE;

            SourceFinder.Found found = finder.find(settings(), installedPlugins(), learned.links());
            PackMerger.Result result = null;
            if (!found.packs().isEmpty()) {
                JsonElement description = GsonComponentSerializer.gson()
                        .serializeToTree(MM.deserialize(config().getString("description", "Server pack")));
                result = PackMerger.merge(found.packs(), description, Icon.load(icon(), log));
            }
            finish(old, found, result, reason);
        } catch (Exception e) {
            log.log(Level.SEVERE, "Could not build the merged pack" + (old == null ? ", plugins send their own packs." : ", keeping the last one."), e);
            if (old == null) build = new Build(null, 0, 0, List.of(), List.of(), List.of(), Set.of(), keySet(), Set.of(), keySet());
        }
        viewers.values().forEach(v -> {
            if (v.link != null) v.link.recheck();
        });
    }

    private void finish(Build old, SourceFinder.Found found, PackMerger.Result result, String reason) throws IOException {
        Set<String> contents = new HashSet<>();
        Set<String> keys = keySet();
        List<Part> parts = new ArrayList<>();
        for (SourcePack p : found.packs()) {
            contents.add(p.contentHash());
            keys.addAll(p.keys());
            parts.add(new Part(p.name(), p.origin(), p.files().size()));
        }
        Set<String> skippedContents = new HashSet<>();
        Set<String> skipped = keySet();
        for (SourcePack p : found.disabled()) {
            skippedContents.add(p.contentHash());
            skipped.addAll(p.keys());
        }
        learned.same().forEach((sha1, content) -> {
            if (contents.contains(content)) keys.add(sha1);
            else if (skippedContents.contains(content)) skipped.add(sha1);
        });

        boolean changed = old == null || result == null || !result.sha1().equals(old.sha1);
        if (result != null && changed) {
            host.publish(result.sha1(), result.zip());
            Files.createDirectories(data.resolve("output"));
            Files.write(data.resolve("output/pack.zip"), result.zip());
        }
        Build fresh = new Build(result == null ? null : result.sha1(), result == null ? 0 : result.files(),
                result == null ? 0 : result.zip().length, List.copyOf(parts), result == null ? List.of() : result.conflicts(),
                found.disabled().stream().map(SourcePack::name).toList(), contents, keys, skippedContents, skipped);
        build = fresh;

        if (result == null) {
            log.info("No resource packs to merge (" + reason + ").");
            return;
        }
        if (!changed) {
            if (!reason.equals("checking links")) log.info("Merged pack is up to date (" + reason + ").");
            return;
        }
        log.info("Merged " + parts.size() + " packs into one (" + reason + "): "
                + String.join(", ", parts.stream().map(Part::name).toList())
                + " - " + fresh.files + " files, " + fresh.bytes / 1024 + " KB, sha1 " + fresh.sha1);
        for (PackMerger.Conflict c : fresh.conflicts) {
            log.warning("Conflict: " + c.path() + " is in " + c.winner() + " and " + c.loser() + ", using the one from " + c.winner() + ".");
        }

        boolean live = config().getBoolean("update-online-players", false);
        int waiting = 0;
        for (Viewer v : viewers.values()) {
            if (v.sent == null || live) send(v);
            else waiting++;
        }
        if (waiting > 0) log.info(waiting + " online players get the new pack when they rejoin. To send it now: /packs send all");
    }

    private static Set<String> keySet() {
        return ConcurrentHashMap.newKeySet();
    }

    private List<SourceFinder.PluginInfo> installedPlugins() {
        List<SourceFinder.PluginInfo> out = new ArrayList<>();
        for (Plugin p : plugin.getServer().getPluginManager().getPlugins()) {
            if (p == plugin || !p.isEnabled()) continue;
            try {
                CodeSource source = p.getClass().getProtectionDomain().getCodeSource();
                Path jar = source == null ? null : Path.of(source.getLocation().toURI());
                if (jar != null && Files.isRegularFile(jar)) {
                    out.add(new SourceFinder.PluginInfo(p.getName(), jar, p.getDataFolder().toPath()));
                }
            } catch (Exception e) {
                log.warning("Could not find the jar of " + p.getName() + ": " + e.getMessage());
            }
        }
        out.sort((a, b) -> a.name().compareToIgnoreCase(b.name()));
        return out;
    }

    // ---- packs other plugins send ---------------------------------------------------------

    @Override
    public UUID packId() {
        return PACK_ID;
    }

    @Override
    public PlayerLink.Answer check(PlayerLink link, Packets.Push push) {
        Build b = build;
        if (b == null) return PlayerLink.Answer.WAIT;
        String key = push.key();
        if (b.sha1 != null && b.keys.contains(key)) {
            Viewer v = viewers.get(link.player());
            // The player still has an older build without this pack.
            if (v != null && v.sent != null && v.sent != b && !v.sent.keys.contains(key)) send(v);
            submit(() -> learned.seen(push.id().toString()));
            return PlayerLink.Answer.MERGED;
        }
        if (!config().getBoolean("plugins.learn", true) || b.skipped.contains(key) || b.skipped.contains(push.url())
                || rejected.contains(key)) {
            return PlayerLink.Answer.SEPARATE;
        }
        if (learning.add(key)) submit(() -> learn(push));
        return PlayerLink.Answer.WAIT;
    }

    /** A plugin sends a pack we don't know yet: fetch it, and merge it unless it's one we already have. */
    private void learn(Packets.Push push) {
        String key = push.key();
        try {
            Path file = links.get(push.url());
            SortedMap<String, byte[]> files = PackReader.zip(file);
            if (files == null) throw new IOException("not a resource pack");
            String content = SourcePack.of("", "", files, Set.of()).contentHash();
            Build b = build;
            if (b.skippedContents.contains(content)) {
                b.skipped.add(key);
                learned.addSame(key, content);
            } else {
                if (!b.contents.contains(content)) {
                    log.info("A plugin sends a pack that isn't merged yet, adding it: " + push.url());
                    if (!b.keys.contains(push.url())) learned.addLink(push.id().toString(), push.url());
                    rebuild("new pack");
                    b = build;
                }
                if (b.contents.contains(content)) {
                    b.keys.add(key);
                    learned.addSame(key, content);
                } else {
                    rejected.add(key);
                }
            }
        } catch (IOException | RuntimeException e) {
            rejected.add(key);
            log.warning("Could not merge the pack a plugin sends from " + push.url() + " (" + e.getMessage() + "). Players get it separately.");
        } finally {
            learning.remove(key);
            viewers.values().forEach(v -> {
                if (v.link != null) v.link.recheck();
            });
        }
    }

    // ---- players --------------------------------------------------------------------------

    void join(Player player) {
        if (player.getUniqueId().getMostSignificantBits() == 0) return; // Bedrock (Floodgate) can't use Java packs
        PlayerLink link = null;
        if (packets != null) {
            try {
                link = new PlayerLink(packets, this, player.getUniqueId());
                link.attach(Packets.channel(player));
            } catch (ReflectiveOperationException | RuntimeException e) {
                link = null;
                log.log(Level.WARNING, "Could not watch the packs of " + player.getName() + ", plugins will also send their own.", e);
            }
        }
        Viewer v = new Viewer(player, link);
        viewers.put(player.getUniqueId(), v);
        player.getScheduler().runDelayed(plugin, t -> {
            if (v.sent == null) send(v);
        }, null, 5L);
    }

    void quit(Player player) {
        viewers.remove(player.getUniqueId());
    }

    /** @return false if there is nothing to send to this player */
    boolean send(Player player) {
        Viewer v = viewers.get(player.getUniqueId());
        return v != null && send(v);
    }

    private boolean send(Viewer v) {
        Build b = build;
        if (b == null || b.sha1 == null) return false;
        v.sent = b;
        v.discarded = 0;
        // If somebody else found a working address in the meantime, sort again and start with that one.
        String good = routes.good();
        if (v.routes != null && (good == null || v.routes.get(0).equals(good))) {
            v.route = 0;
            push(v, b);
            return true;
        }
        v.addresses = addresses(v.player);
        routes.order(v.addresses, PackHost.path(b.sha1)).thenAccept(list -> {
            if (list.isEmpty()) {
                log.warning("No address known for the pack. Set hosting.public-url in config.yml.");
                return;
            }
            v.route = 0;
            v.routes = list;
            push(v, v.sent);
        });
        return true;
    }

    private void push(Viewer v, Build b) {
        String address = v.address();
        if (address == null) return; // /packs reload just now: the new build is sent instead
        v.sends++;
        v.accepted = false;
        v.done = false;
        String ip = ip(v.player);
        if (ip != null) host.forgetDownload(ip);
        log.info("Sending the pack to " + v.player.getName() + ": " + address + PackHost.path(b.sha1));
        checkLater(v);
        v.player.getScheduler().run(plugin, t -> v.player.sendResourcePacks(ResourcePackRequest.resourcePackRequest()
                .packs(ResourcePackInfo.resourcePackInfo(PACK_ID, URI.create(address + PackHost.path(b.sha1)), b.sha1))
                .required(required(v.player))
                .replace(false)
                .prompt(MM.deserialize(config().getString("prompt", "")))
                .build()), null);
    }

    /** The next address to try; if another player found one that works, that one. */
    private int next(Viewer v) {
        String good = routes.good();
        int i = good == null ? -1 : v.routes.indexOf(good);
        return i > v.route ? i : v.route + 1;
    }

    private static String ip(Player player) {
        InetSocketAddress a = player.getAddress();
        return a == null || a.getAddress() == null ? null : a.getAddress().getHostAddress();
    }

    /** Says in the console where it hangs if the pack isn't loaded after a while. */
    private void checkLater(Viewer v) {
        int send = v.sends;
        try {
            worker.schedule(() -> {
                if (v.done || v.sends != send || viewers.get(v.player.getUniqueId()) != v) return;
                String ip = ip(v.player);
                String state = ip == null ? null : host.download(ip);
                String why;
                if (!v.accepted) {
                    why = "The game hasn't answered the question yet.";
                } else if (state == null) {
                    why = "Accepted, but no download arrived here: " + v.address() + " seems blocked between the player and the server.";
                } else {
                    why = "Accepted, the download " + state + ", but the game didn't report that the pack is loaded.";
                }
                log.warning(v.player.getName() + " doesn't have the pack after 30 seconds. " + why);
            }, 30, TimeUnit.SECONDS);
        } catch (RejectedExecutionException stopping) {
            // the server is shutting down
        }
    }

    @Override
    public boolean retry(PlayerLink link, Packets.Status status) {
        Viewer v = viewers.get(link.player());
        if (v == null || v.routes == null || v.sent == null) return false;
        switch (status) {
            case FAILED_DOWNLOAD, INVALID_URL -> {
                if (v.route + 1 >= v.routes.size()) return false;
                log.info(v.player.getName() + " could not download the pack from " + v.address() + ", trying the next address.");
                v.route = next(v);
            }
            case DISCARDED -> {
                // Minecraft drops all packs when one of them fails, even the good ones.
                if (++v.discarded > 2) return false;
            }
            default -> {
                return false;
            }
        }
        push(v, v.sent);
        return true;
    }

    private boolean required(Player player) {
        return config().getBoolean("required", true) && !player.hasPermission("packmanager.bypass");
    }

    @Override
    public void status(PlayerLink link, Packets.Status status) {
        Viewer v = viewers.get(link.player());
        if (v == null) return;
        if (status != Packets.Status.ACCEPTED && status != Packets.Status.DOWNLOADED) v.done = true;
        switch (status) {
            case ACCEPTED -> {
                v.accepted = true;
                log.info(v.player.getName() + " accepted the pack.");
            }
            case DOWNLOADED -> log.info(v.player.getName() + " downloaded the pack, the game is loading it.");
            case SUCCESSFULLY_LOADED -> {
                log.info(v.player.getName() + " loaded the merged pack.");
                String address = v.address();
                if (address != null) routes.worked(address);
            }
            case DECLINED -> {
                log.info(v.player.getName() + " declined the merged pack.");
                v.player.getScheduler().run(plugin, t -> {
                    if (required(v.player)) v.player.kick(MM.deserialize(config().getString("kick-message", "")));
                }, null);
            }
            default -> {
                log.warning(v.player.getName() + " could not load the merged pack (" + status + ").");
                if (v.routes != null) v.route = 0;
                long now = System.currentTimeMillis();
                if (status == Packets.Status.FAILED_DOWNLOAD && now > nextFailHint) {
                    nextFailHint = now + TimeUnit.MINUTES.toMillis(10);
                    log.warning("None of these addresses worked for the player (result of this server's own test behind it):");
                    routes.results(v.addresses).forEach((address, result) -> log.warning("  " + address + " - " + result));
                    log.warning("Open port " + port() + " (TCP) for this server: add it as an allocation in the panel and allow it in the "
                            + "firewall, then restart. Or set hosting.public-url.");
                }
            }
        }
    }

    private String publicUrl() {
        String url = config().getString("hosting.public-url", "").trim();
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        return url;
    }

    /** Every address that could lead to the pack: the one this player joined with and the server's IP, on both ports. */
    private List<String> addresses(Player player) {
        Set<String> out = new LinkedHashSet<>();
        String fixed = publicUrl();
        if (!fixed.isEmpty()) out.add(fixed.contains("://") ? fixed : "http://" + fixed);

        String joined = null;
        int joinedPort = plugin.getServer().getPort();
        InetSocketAddress used = player.getVirtualHost();
        if (used != null) {
            joined = used.getHostString().split("[\0/]", 2)[0]; // mod loaders and proxies append extra data
            if (joined.endsWith(".")) joined = joined.substring(0, joined.length() - 1);
            if (joined.contains(":") && !joined.startsWith("[")) joined = "[" + joined + "]";
            if (!joined.matches("[A-Za-z0-9._-]+|\\[[0-9a-fA-F:.]+]")) joined = null;
            if (used.getPort() > 0) joinedPort = used.getPort();
        }
        Set<String> game = new LinkedHashSet<>();
        Set<String> own = new LinkedHashSet<>();
        if (joined != null) {
            game.add("http://" + joined + ":" + joinedPort);
            own.add("http://" + joined + ":" + port());
        }
        if (publicIp != null) {
            game.add("http://" + publicIp + ":" + plugin.getServer().getPort());
            own.add("http://" + publicIp + ":" + port());
        }
        if (!ownPortOpen) own.clear();
        out.addAll(ownPort() ? own : game);
        out.addAll(ownPort() ? game : own);
        return List.copyOf(out);
    }

    /** Where players get the pack from, null if nobody has loaded it yet. */
    String address() {
        return routes.good();
    }

    Build build() {
        return build;
    }

    private void submit(Runnable r) {
        try {
            worker.execute(() -> {
                try {
                    r.run();
                } catch (RuntimeException e) {
                    log.log(Level.WARNING, "Background task failed", e);
                }
            });
        } catch (RejectedExecutionException stopping) {
            // the server is shutting down
        }
    }
}
