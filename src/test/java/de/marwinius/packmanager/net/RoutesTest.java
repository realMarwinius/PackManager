package de.marwinius.packmanager.net;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RoutesTest {

    @Test
    void workingAddressesComeFirstAndAreRemembered(@TempDir Path dir) throws Exception {
        int open;
        int closed;
        try (ServerSocket a = new ServerSocket(0); ServerSocket b = new ServerSocket(0)) {
            open = a.getLocalPort();
            closed = b.getLocalPort();
        }
        PackHost host = new PackHost();
        host.startOwnPort(open);
        host.publish("abc", new byte[]{1});
        try {
            String bad = "http://127.0.0.1:" + closed;
            String good = "http://127.0.0.1:" + open;
            String name = "http://localhost:" + open;
            Logger log = Logger.getAnonymousLogger();
            Routes r = new Routes(dir.resolve("data/address.txt"), log);
            assertEquals(List.of(good, name, bad), r.order(List.of(bad, good, name, bad), PackHost.path("abc")).get());
            r.worked(bad); // what players report counts more than the server's own test
            assertEquals(List.of(bad, good), r.order(List.of(good, bad), PackHost.path("abc")).get());
            for (int i = 0; i < 50 && !bad.equals(new Routes(dir.resolve("data/address.txt"), log).good()); i++) Thread.sleep(50);
            assertEquals(bad, new Routes(dir.resolve("data/address.txt"), log).good());
            r.stop();
        } finally {
            host.stop();
        }
    }
}
