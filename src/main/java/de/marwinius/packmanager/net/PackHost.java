package de.marwinius.packmanager.net;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.ByteToMessageDecoder;
import net.kyori.adventure.key.Key;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * A tiny web server for the merged pack. Normally it answers on the Minecraft port itself: a web request starts
 * with "GET ", which no Minecraft client ever sends, so both can share the port and nothing has to be opened.
 */
public final class PackHost {

    private static final Key LISTENER = Key.key("packmanager", "http");
    private static final int MAX_REQUEST = 8192;
    /** A new pack doesn't cut off players who are still downloading the previous one. */
    private static final int KEEP = 3;

    private final Map<String, ByteBuf> packs = new LinkedHashMap<>();
    private NioEventLoopGroup group;
    private Channel server;
    private boolean shared;
    /** Player IP -> what happened with the last download from there. */
    private final Map<String, String> downloads = new ConcurrentHashMap<>();

    /** Puts a pack online at {@link #path}. */
    public synchronized void publish(String sha1, byte[] zip) {
        if (packs.containsKey(sha1)) return;
        // One direct buffer for everyone, so 100 players joining at once don't need 100 copies.
        packs.put(sha1, Unpooled.directBuffer(zip.length, zip.length).writeBytes(zip));
        for (Iterator<ByteBuf> it = packs.values().iterator(); packs.size() > KEEP; ) {
            it.next().release();
            it.remove();
        }
    }

    public static String path(String sha1) {
        return "/packmanager/" + sha1 + ".zip";
    }

    /** "started", "finished" or "was cut off" for the last download from this IP, null if none arrived. */
    public String download(String ip) {
        return downloads.get(ip);
    }

    public void forgetDownload(String ip) {
        downloads.remove(ip);
    }

    private synchronized ByteBuf find(String path) {
        for (Map.Entry<String, ByteBuf> e : packs.entrySet()) {
            if (path.equals(path(e.getKey()))) return e.getValue().retainedDuplicate();
        }
        return null;
    }

    /** Answers on the Minecraft port. */
    public void startShared() throws ReflectiveOperationException {
        Class<?> holder = Class.forName("io.papermc.paper.network.ChannelInitializeListenerHolder");
        Class<?> type = Class.forName("io.papermc.paper.network.ChannelInitializeListener");
        Object listener = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) ->
                switch (method.getName()) {
                    case "afterInitChannel" -> {
                        ((Channel) args[0]).pipeline().addFirst("packmanager_http", new Handler(true));
                        yield null;
                    }
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> "PackManager";
                });
        holder.getMethod("addListener", Key.class, type).invoke(null, LISTENER, listener);
        shared = true;
    }

    /** Answers on its own port. */
    @SuppressWarnings("deprecation") // still the way that works on every Netty version Paper ships
    public void startOwnPort(int port) throws Exception {
        group = new NioEventLoopGroup(2);
        server = new ServerBootstrap().group(group).channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        ch.pipeline().addLast(new Handler(false));
                    }
                }).bind(port).sync().channel();
    }

    public synchronized void stop() {
        if (shared) {
            try {
                Class.forName("io.papermc.paper.network.ChannelInitializeListenerHolder")
                        .getMethod("removeListener", Key.class).invoke(null, LISTENER);
            } catch (ReflectiveOperationException ignored) {
                // it worked when starting
            }
            shared = false;
        }
        // Wait until the port is free, so a reload can open it again.
        if (server != null) server.close().syncUninterruptibly();
        server = null;
        if (group != null) group.shutdownGracefully(0, 2, TimeUnit.SECONDS);
        group = null;
        packs.values().forEach(ByteBuf::release);
        packs.clear();
    }

    private final class Handler extends ByteToMessageDecoder {

        private final boolean minecraftPort;
        private boolean answered;

        Handler(boolean minecraftPort) {
            this.minecraftPort = minecraftPort;
        }

        @Override
        protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
            if (answered) {
                in.skipBytes(in.readableBytes());
                return;
            }
            if (!startsLike(in, "GET ") && !startsLike(in, "HEAD ")) {
                // A normal Minecraft connection: step aside, the bytes read so far go on to the server.
                if (minecraftPort) ctx.pipeline().remove(this);
                else ctx.close();
                return;
            }
            String request = in.toString(in.readerIndex(), Math.min(in.readableBytes(), MAX_REQUEST), StandardCharsets.ISO_8859_1);
            if (!request.contains("\r\n\r\n")) {
                if (in.readableBytes() >= MAX_REQUEST) ctx.close();
                return;
            }
            in.skipBytes(in.readableBytes());
            answered = true;
            // The server drops Minecraft connections that are silent for 30 s, slow downloads need longer.
            if (minecraftPort && ctx.pipeline().get("timeout") != null) ctx.pipeline().remove("timeout");
            ctx.executor().schedule(() -> ctx.close(), 15, TimeUnit.MINUTES);

            String[] line = request.substring(0, request.indexOf("\r\n")).split(" ");
            ByteBuf pack = line.length < 2 ? null : find(line[1]);
            String head = pack == null
                    ? "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    : "HTTP/1.1 200 OK\r\nContent-Type: application/zip\r\nContent-Length: " + pack.readableBytes()
                    + "\r\nConnection: close\r\n\r\n";
            ctx.write(Unpooled.copiedBuffer(head, StandardCharsets.ISO_8859_1));
            if (pack != null && line[0].equals("HEAD")) {
                pack.release();
                pack = null;
            }
            String ip = pack != null && ctx.channel().remoteAddress() instanceof InetSocketAddress a && a.getAddress() != null
                    ? a.getAddress().getHostAddress() : null;
            if (ip != null) downloads.put(ip, "started");
            ctx.writeAndFlush(pack == null ? Unpooled.EMPTY_BUFFER : pack).addListener(f -> {
                if (ip != null) downloads.put(ip, f.isSuccess() ? "finished" : "was cut off");
            }).addListener(ChannelFutureListener.CLOSE);
        }

        private static boolean startsLike(ByteBuf in, String word) {
            for (int i = 0; i < word.length() && i < in.readableBytes(); i++) {
                if (in.getByte(in.readerIndex() + i) != word.charAt(i)) return false;
            }
            return true;
        }
    }
}
