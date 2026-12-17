package de.marwinius.packmanager.source;

import de.marwinius.packmanager.merge.SourcePack;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.logging.Logger;

/**
 * Downloads packs from links and keeps a copy. The server is asked whether the file changed, so an unchanged
 * pack isn't downloaded again, and if a link is down the last copy is used.
 */
public final class LinkCache {

    private static final long MAX_BYTES = 250L * 1024 * 1024;

    private final Path dir;
    private final Logger log;
    private final HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public LinkCache(Path dir, Logger log) {
        this.dir = dir;
        this.log = log;
    }

    public Path get(String url) throws IOException {
        Files.createDirectories(dir);
        String id = SourcePack.sha1Hex(url.getBytes(StandardCharsets.UTF_8));
        Path file = dir.resolve(id + ".zip");
        Path tagFile = dir.resolve(id + ".etag");
        Path part = dir.resolve(id + ".part");
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(60)).header("User-Agent", "PackManager");
            if (Files.exists(file) && Files.exists(tagFile)) request.header("If-None-Match", Files.readString(tagFile));
            HttpResponse<InputStream> response = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = response.body()) {
                if (response.statusCode() == 304) return file;
                if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode());
                try (var out = Files.newOutputStream(part)) {
                    byte[] buffer = new byte[65536];
                    long total = 0;
                    for (int n; (n = in.read(buffer)) > 0; ) {
                        if ((total += n) > MAX_BYTES) throw new IOException("larger than 250 MB");
                        out.write(buffer, 0, n);
                    }
                }
            }
            Files.deleteIfExists(tagFile);
            Files.move(part, file, StandardCopyOption.REPLACE_EXISTING);
            var tag = response.headers().firstValue("etag");
            if (tag.isPresent()) Files.writeString(tagFile, tag.get());
            return file;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        } catch (IOException | IllegalArgumentException e) {
            Files.deleteIfExists(part);
            if (!Files.exists(file)) throw new IOException(reason(e), e);
            log.warning("Could not check " + url + " (" + reason(e) + "), using the last downloaded copy.");
            return file;
        }
    }

    private static String reason(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
