package de.marwinius.packmanager.net;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Logger;

/**
 * Finds out under which address players can download the pack. The server tries every possible address itself first,
 * and an address that worked for a player is remembered (also over restarts) and used first from then on.
 */
public final class Routes {

    private static final String WORKS = "works";

    private final Path file;
    private final Logger log;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private final ExecutorService threads = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "PackManager-Check");
        t.setDaemon(true);
        return t;
    });
    /** Address -> {@link #WORKS} or what went wrong. */
    private final Map<String, CompletableFuture<String>> tests = new ConcurrentHashMap<>();
    private volatile String good;

    public Routes(Path file, Logger log) {
        this.file = file;
        this.log = log;
        try {
            if (Files.exists(file)) good = Files.readString(file).trim();
        } catch (IOException e) {
            log.warning("Could not read " + file + ": " + e.getMessage());
        }
    }

    /** The given addresses, the most promising first. Completes after every new one was tested (a few seconds). */
    public CompletableFuture<List<String>> order(Collection<String> addresses, String path) {
        List<String> all = new ArrayList<>(new LinkedHashSet<>(addresses));
        List<CompletableFuture<String>> running = all.stream().map(a -> test(a, path)).toList();
        return CompletableFuture.allOf(running.toArray(CompletableFuture[]::new)).thenApply(done -> {
            List<String> sorted = new ArrayList<>(all);
            // Addresses that failed the test stay at the end: some networks can't reach themselves from inside.
            sorted.sort(Comparator.comparingInt(a -> a.equals(good) ? 0 : WORKS.equals(tests.get(a).join()) ? 1 : 2));
            return sorted;
        });
    }

    private CompletableFuture<String> test(String address, String path) {
        return tests.computeIfAbsent(address, a -> CompletableFuture.supplyAsync(() -> {
            String result = request(a + path);
            log.info("Pack address " + a + ": " + result);
            return result;
        }, threads));
    }

    private String request(String url) {
        try {
            int code = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5))
                    .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
            return code == 200 ? WORKS : "wrong answer (HTTP " + code + ")";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "stopped";
        } catch (IOException | IllegalArgumentException e) {
            return "not reachable (" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()) + ")";
        }
    }

    /** A player downloaded the pack from here. */
    public void worked(String address) {
        if (address.equals(good)) return;
        good = address;
        log.info("Players can download the pack from " + address);
        threads.execute(() -> {
            try {
                Files.createDirectories(file.getParent());
                Files.write(file, address.getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                log.warning("Could not save " + file + ": " + e.getMessage());
            }
        });
    }

    public String good() {
        return good;
    }

    /** Address -> result, for the console. */
    public Map<String, String> results(Collection<String> addresses) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String a : addresses) {
            CompletableFuture<String> t = tests.get(a);
            out.put(a, t == null ? "not tested" : t.getNow("testing"));
        }
        return out;
    }

    public void forgetTests() {
        tests.clear();
    }

    public void stop() {
        threads.shutdownNow();
    }
}
