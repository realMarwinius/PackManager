package de.marwinius.packmanager.merge;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;

/**
 * One resource pack that goes into the merged pack.
 *
 * @param name        shown in the console and used in config.yml (priority, disabled)
 * @param origin      where it came from, for humans
 * @param files       path inside the pack -> content
 * @param keys        SHA-1s and links under which plugins send this same pack
 * @param contentHash same for two packs with the same files, no matter how they were zipped
 */
public record SourcePack(String name, String origin, SortedMap<String, byte[]> files, Set<String> keys, String contentHash) {

    public static SourcePack of(String name, String origin, SortedMap<String, byte[]> files, Set<String> keys) {
        MessageDigest sha = sha1();
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            if (e.getKey().equals("pack.mcmeta") || e.getKey().equals("pack.png")) continue;
            sha.update(e.getKey().getBytes(StandardCharsets.UTF_8));
            sha.update((byte) 0);
            sha.update(sha1().digest(e.getValue()));
        }
        return new SourcePack(name, origin, files, Set.copyOf(keys), HexFormat.of().formatHex(sha.digest()));
    }

    public static String sha1Hex(byte[] data) {
        return HexFormat.of().formatHex(sha1().digest(data));
    }

    private static MessageDigest sha1() {
        try {
            return MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
