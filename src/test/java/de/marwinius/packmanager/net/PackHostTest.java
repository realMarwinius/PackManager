package de.marwinius.packmanager.net;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class PackHostTest {

    @Test
    void servesOnlyThePublishedPacks() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        byte[] big = new byte[20_000_000];
        new Random(1).nextBytes(big);
        PackHost host = new PackHost();
        host.startOwnPort(port);
        try (HttpClient http = HttpClient.newHttpClient()) {
            host.publish("aaaa", big);
            String base = "http://127.0.0.1:" + port;
            for (int i = 0; i < 3; i++) {
                var r = http.send(HttpRequest.newBuilder(URI.create(base + PackHost.path("aaaa"))).build(), HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(200, r.statusCode());
                assertArrayEquals(big, r.body());
            }
            assertEquals(404, http.send(HttpRequest.newBuilder(URI.create(base + "/server.properties")).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());
            for (String sha : new String[]{"b", "c", "d"}) host.publish(sha, new byte[]{1});
            assertEquals(404, http.send(HttpRequest.newBuilder(URI.create(base + PackHost.path("aaaa"))).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());
            // Something that isn't a web request is cut off.
            try (Socket s = new Socket("127.0.0.1", port); InputStream in = s.getInputStream()) {
                s.getOutputStream().write(new byte[]{16, 0, 1, 2});
                assertEquals(-1, in.read());
            }
            host.stop();
            host.startOwnPort(port); // like /packs reload
        } finally {
            host.stop();
        }
    }
}
