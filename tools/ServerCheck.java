import de.marwinius.packmanager.net.*;
import de.marwinius.packmanager.net.PlayerLink.Answer;
import io.netty.buffer.*;
import io.netty.channel.*;
import io.netty.channel.embedded.EmbeddedChannel;

import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Runs the network part against the classes of a real Paper server (without starting the server), to notice
 * when a new version changes something PackManager needs. Run by tools/server-check.sh.
 */
public class ServerCheck {

    static final UUID OURS = UUID.randomUUID(), A = UUID.randomUUID(), B = UUID.randomUUID();
    static final String COMMON = "net.minecraft.network.protocol.common.";
    static int checks;

    public static void main(String[] args) throws Exception {
        fields();
        for (String s : List.of("loaded", "declined", "failed", "late", "waiting", "removeAll", "unknown")) {
            ServerCheck.class.getDeclaredMethod(s).invoke(null);
            System.out.println("ok: " + s);
        }
        http();
        System.out.println("ok: http on the Minecraft port");
        if (args.length > 0) for (String a : args) meta(Path.of(a));
        System.out.println(checks + " checks passed");
    }

    static void is(Object expected, Object got) {
        checks++;
        if (!Objects.equals(expected, got)) throw new AssertionError("expected " + expected + " but got " + got);
    }

    // ---- a player's connection with real packets ------------------------------------------

    static class Net {
        final List<String> toPlayer = new ArrayList<>(), toServer = new ArrayList<>();
        int retries;
        Map<String, Answer> answers = new HashMap<>();
        final List<String> status = new ArrayList<>();
        final EmbeddedChannel ch;
        final PlayerLink link;

        Net() throws Exception {
            link = new PlayerLink(new Packets(), new PlayerLink.Owner() {
                public UUID packId() { return OURS; }
                public Answer check(PlayerLink l, Packets.Push p) { return answers.get(p.key()); }
                public boolean retry(PlayerLink l, Packets.Status s) { return retries-- > 0; }
                public void status(PlayerLink l, Packets.Status s) { status.add(s.name()); }
            }, UUID.randomUUID());
            ch = new EmbeddedChannel(new ChannelOutboundHandlerAdapter() {
                @Override public void write(ChannelHandlerContext c, Object m, ChannelPromise p) { toPlayer.add(name(m)); p.setSuccess(); }
            });
            ch.pipeline().addLast("packet_handler", new ChannelInboundHandlerAdapter() {
                @Override public void channelRead(ChannelHandlerContext c, Object m) { toServer.add(name(m)); }
            });
            link.attach(ch);
            ch.runPendingTasks();
        }

        void push(UUID id, String hash) throws Exception {
            Class<?> c = Class.forName(COMMON + "ClientboundResourcePackPushPacket");
            ch.writeAndFlush(c.getConstructors()[0].newInstance(id, "http://x/" + hash, hash, false, Optional.empty()));
            ch.runPendingTasks();
        }

        void pop(Optional<UUID> id) throws Exception {
            ch.writeAndFlush(Class.forName(COMMON + "ClientboundResourcePackPopPacket").getConstructor(Optional.class).newInstance(id));
            ch.runPendingTasks();
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        void answer(UUID id, String action) throws Exception {
            Class<?> c = Class.forName(COMMON + "ServerboundResourcePackPacket");
            Class a = c.getMethod("action").getReturnType();
            ch.pipeline().firstContext().fireChannelRead(c.getConstructor(UUID.class, a).newInstance(id, Enum.valueOf(a, action)));
            ch.runPendingTasks();
        }

        static String name(Object m) {
            try {
                Object id = m.getClass().getMethod("id").invoke(m);
                if (id instanceof Optional<?> o) id = o.orElse(null);
                String who = id == null ? "all" : id.equals(OURS) ? "ours" : id.equals(A) ? "A" : "B";
                return switch (m.getClass().getSimpleName()) {
                    case "ClientboundResourcePackPushPacket" -> "push " + who;
                    case "ClientboundResourcePackPopPacket" -> "pop " + who;
                    default -> m.getClass().getMethod("action").invoke(m) + " " + who;
                };
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }
    }

    static void loaded() throws Exception {
        Net n = new Net();
        n.answers = Map.of("a", Answer.MERGED);
        n.push(OURS, "o");
        n.push(A, "A"); // hashes are compared in lower case
        is(List.of("push ours"), n.toPlayer);
        n.answer(OURS, "ACCEPTED");
        n.answer(OURS, "SUCCESSFULLY_LOADED");
        is(List.of("ACCEPTED ours", "ACCEPTED A", "SUCCESSFULLY_LOADED ours", "SUCCESSFULLY_LOADED A"), n.toServer);
        is(List.of("ACCEPTED", "SUCCESSFULLY_LOADED"), n.status);
        n.push(A, "a"); // e.g. /wrapped pack
        is("SUCCESSFULLY_LOADED A", n.toServer.get(4));
        is(1, n.toPlayer.size());
    }

    static void declined() throws Exception {
        Net n = new Net();
        n.answers = Map.of("a", Answer.MERGED);
        n.push(A, "a");
        n.push(OURS, "o");
        n.answer(OURS, "DECLINED");
        is(List.of("push ours"), n.toPlayer);
        is(List.of("DECLINED ours", "DECLINED A"), n.toServer);
    }

    static void failed() throws Exception {
        Net n = new Net();
        n.answers = Map.of("a", Answer.MERGED, "b", Answer.MERGED);
        n.push(OURS, "o");
        n.push(A, "a");
        n.answer(OURS, "FAILED_DOWNLOAD");
        n.push(B, "b");
        is(List.of("push ours"), n.toPlayer);
        is(List.of("FAILED_DOWNLOAD ours", "FAILED_DOWNLOAD A", "FAILED_DOWNLOAD B"), n.toServer);

        // The first address fails, the second one works: the plugin only hears about the success.
        n = new Net();
        n.retries = 1;
        n.answers = Map.of("a", Answer.MERGED);
        n.push(OURS, "o");
        n.push(A, "a");
        n.answer(OURS, "FAILED_DOWNLOAD");
        is(List.of(), n.toServer);
        n.push(OURS, "o");
        n.answer(OURS, "SUCCESSFULLY_LOADED");
        is(List.of("SUCCESSFULLY_LOADED ours", "SUCCESSFULLY_LOADED A"), n.toServer);
    }

    static void late() throws Exception {
        Net n = new Net();
        n.answers = Map.of("b", Answer.MERGED);
        n.push(OURS, "o");
        n.answer(OURS, "SUCCESSFULLY_LOADED");
        n.push(B, "b");
        is(List.of("SUCCESSFULLY_LOADED ours", "SUCCESSFULLY_LOADED B"), n.toServer);
    }

    static void waiting() throws Exception {
        Net n = new Net();
        n.answers = new HashMap<>(Map.of("a", Answer.WAIT, "b", Answer.WAIT));
        n.push(A, "a");
        n.push(B, "b");
        is(List.of(), n.toPlayer);
        n.answers.put("a", Answer.MERGED);
        n.answers.put("b", Answer.SEPARATE);
        n.link.recheck();
        n.ch.runPendingTasks();
        is(List.of("push B"), n.toPlayer);
        n.push(OURS, "o");
        n.answer(OURS, "SUCCESSFULLY_LOADED");
        is(List.of("SUCCESSFULLY_LOADED ours", "SUCCESSFULLY_LOADED A"), n.toServer);
    }

    static void removeAll() throws Exception {
        Net n = new Net();
        n.answers = Map.of("a", Answer.SEPARATE, "b", Answer.MERGED);
        n.push(OURS, "o");
        n.push(A, "a");
        n.pop(Optional.empty());
        n.push(B, "b");
        n.pop(Optional.of(B));
        is(List.of("push ours", "push A", "pop A"), n.toPlayer);
    }

    static void unknown() throws Exception {
        Net n = new Net();
        n.answers = Map.of("a", Answer.SEPARATE);
        n.push(A, "a");
        n.answer(A, "SUCCESSFULLY_LOADED");
        n.pop(Optional.empty());
        is(List.of("push A", "pop all"), n.toPlayer);
        is(List.of("SUCCESSFULLY_LOADED A"), n.toServer);
    }

    // ---- names used by reflection ---------------------------------------------------------

    static void fields() throws Exception {
        Class<?> craft = load("org.bukkit.craftbukkit.entity.CraftPlayer");
        Class<?> player = craft.getMethod("getHandle").getReturnType();
        Class<?> listener = find(player, "connection").getType();
        Class<?> connection = find(listener, "connection").getType();
        is(Channel.class, find(connection, "channel").getType());
        System.out.println("ok: path to the player's connection");
    }

    static Field find(Class<?> c, String name) throws Exception {
        for (; c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) if (f.getName().equals(name)) return f;
        }
        throw new NoSuchFieldException(name);
    }

    static Class<?> load(String name) throws Exception {
        return Class.forName(name, false, ServerCheck.class.getClassLoader());
    }

    // ---- web requests on the Minecraft port ------------------------------------------------

    static EmbeddedChannel connect(List<byte[]> game) throws Exception {
        EmbeddedChannel ch = new EmbeddedChannel();
        ch.pipeline().addLast("timeout", new io.netty.handler.timeout.ReadTimeoutHandler(30));
        ch.pipeline().addLast("splitter", new ChannelInboundHandlerAdapter() {
            @Override public void channelRead(ChannelHandlerContext c, Object m) { game.add(ByteBufUtil.getBytes((ByteBuf) m)); }
        });
        load("io.papermc.paper.network.ChannelInitializeListenerHolder").getMethod("callListeners", Channel.class).invoke(null, ch);
        return ch;
    }

    static ByteBuf text(String s) {
        return Unpooled.copiedBuffer(s, StandardCharsets.ISO_8859_1);
    }

    static void http() throws Exception {
        PackHost host = new PackHost();
        host.startShared();
        host.publish("abc", "PACK".getBytes());

        List<byte[]> game = new ArrayList<>();
        EmbeddedChannel ch = connect(game);
        ch.writeInbound(text("GE"));
        ch.writeInbound(text("T " + PackHost.path("abc") + " HTTP/1.1\r\nHost: x\r\n"));
        ch.writeInbound(text("\r\n"));
        StringBuilder out = new StringBuilder();
        for (ByteBuf b; (b = ch.readOutbound()) != null; ) out.append(b.toString(StandardCharsets.ISO_8859_1));
        is(true, out.toString().startsWith("HTTP/1.1 200 OK") && out.toString().endsWith("\r\n\r\nPACK"));
        is(false, ch.isOpen());
        is(0, game.size());

        // A login of 71 bytes starts with 'G' too, and has to reach the server untouched.
        byte[] login = new byte[72];
        login[0] = 71;
        EmbeddedChannel mc = connect(game);
        mc.writeInbound(Unpooled.wrappedBuffer(login, 0, 1));
        mc.writeInbound(Unpooled.wrappedBuffer(login, 1, 71).slice());
        int total = game.stream().mapToInt(b -> b.length).sum();
        is(72, total);
        is(71, (int) game.get(0)[0]);
        is(null, mc.pipeline().get("packmanager_http"));
        is(true, mc.isOpen());

        host.stop();
        is(null, connect(game).pipeline().get("packmanager_http"));
    }

    // ---- does Minecraft accept the merged pack.mcmeta? --------------------------------------

    static void meta(Path zip) throws Exception {
        String json;
        try (var z = new java.util.zip.ZipFile(zip.toFile())) {
            json = new String(z.getInputStream(z.getEntry("pack.mcmeta")).readAllBytes(), StandardCharsets.UTF_8);
        }
        Class.forName("net.minecraft.SharedConstants").getMethod("tryDetectVersion").invoke(null);
        Class.forName("net.minecraft.server.Bootstrap").getMethod("bootStrap").invoke(null);
        Object root = com.google.gson.JsonParser.parseString(json);
        Object ops = Class.forName("com.mojang.serialization.JsonOps").getField("INSTANCE").get(null);
        for (String cls : List.of("net.minecraft.server.packs.metadata.pack.PackMetadataSection", "net.minecraft.server.packs.OverlayMetadataSection")) {
            for (Field f : Class.forName(cls).getFields()) {
                if (!f.getType().getSimpleName().equals("MetadataSectionType") || f.getName().contains("SERVER")) continue;
                Object type = f.get(null);
                String name = (String) type.getClass().getMethod("name").invoke(type);
                Object part = ((com.google.gson.JsonObject) root).get(name);
                if (part == null) continue;
                Object codec = type.getClass().getMethod("codec").invoke(type);
                Object result = Class.forName("com.mojang.serialization.Decoder")
                        .getMethod("parse", Class.forName("com.mojang.serialization.DynamicOps"), Object.class).invoke(codec, ops, part);
                System.out.println(zip.getFileName() + " " + cls.substring(cls.lastIndexOf('.') + 1) + "." + f.getName() + " -> " + result);
                if (f.getName().contains("CLIENT") || f.getName().equals("TYPE")) is(true, !result.toString().contains("Error"));
            }
        }
    }
}
