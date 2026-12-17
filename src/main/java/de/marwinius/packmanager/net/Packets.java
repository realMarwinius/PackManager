package de.marwinius.packmanager.net;

import io.netty.channel.Channel;
import org.bukkit.entity.Player;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Optional;
import java.util.UUID;

/** The few server internals that are needed, in one place. Names are the same on Paper 1.20.5 up to 26.x. */
public final class Packets {

    public enum Status {
        SUCCESSFULLY_LOADED, DECLINED, FAILED_DOWNLOAD, ACCEPTED, DOWNLOADED, INVALID_URL, FAILED_RELOAD, DISCARDED
    }

    /** "Download this pack", sent by the server. */
    public record Push(UUID id, String url, String hash, Object packet) {
        /** What identifies the pack: its SHA-1, or the link if the plugin sent none. */
        public String key() {
            return hash == null || hash.isBlank() ? url : hash.toLowerCase();
        }
    }

    private static final String COMMON = "net.minecraft.network.protocol.common.";

    private final Class<?> push;
    private final Method pushId;
    private final Method pushUrl;
    private final Method pushHash;
    private final Class<?> pop;
    private final Method popId;
    private final Constructor<?> newPop;
    private final Class<?> status;
    private final Method statusId;
    private final Method statusAction;
    private final Class<?> action;
    private final Constructor<?> newStatus;

    public Packets() throws ReflectiveOperationException {
        push = Class.forName(COMMON + "ClientboundResourcePackPushPacket");
        pushId = push.getMethod("id");
        pushUrl = push.getMethod("url");
        pushHash = push.getMethod("hash");
        pop = Class.forName(COMMON + "ClientboundResourcePackPopPacket");
        popId = pop.getMethod("id");
        newPop = pop.getConstructor(Optional.class);
        status = Class.forName(COMMON + "ServerboundResourcePackPacket");
        statusId = status.getMethod("id");
        statusAction = status.getMethod("action");
        action = statusAction.getReturnType();
        newStatus = status.getConstructor(UUID.class, action);
    }

    /** Null if the packet is something else. Runs for every packet, so the common case is one comparison. */
    Push push(Object packet) {
        if (packet.getClass() != push) return null;
        return new Push((UUID) call(pushId, packet), (String) call(pushUrl, packet), (String) call(pushHash, packet), packet);
    }

    boolean isPop(Object packet) {
        return packet.getClass() == pop;
    }

    /** Null = remove all packs. */
    UUID popId(Object packet) {
        return (UUID) ((Optional<?>) call(popId, packet)).orElse(null);
    }

    Object newPop(UUID id) {
        return create(newPop, Optional.of(id));
    }

    boolean isStatus(Object packet) {
        return packet.getClass() == status;
    }

    UUID statusId(Object packet) {
        return (UUID) call(statusId, packet);
    }

    Status status(Object packet) {
        return Status.valueOf(((Enum<?>) call(statusAction, packet)).name());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    Object newStatus(UUID id, Status s) {
        return create(newStatus, id, Enum.valueOf((Class) action, s.name()));
    }

    /** The network connection of a player. */
    public static Channel channel(Player player) throws ReflectiveOperationException {
        Object handle = player.getClass().getMethod("getHandle").invoke(player);
        Object listener = field(handle.getClass(), "connection").get(handle);
        Object connection = field(listener.getClass(), "connection").get(listener);
        return (Channel) field(connection.getClass(), "channel").get(connection);
    }

    private static Field field(Class<?> type, String name) throws NoSuchFieldException {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                // look in the superclass
            }
        }
        throw new NoSuchFieldException(type.getName() + "." + name);
    }

    private static Object call(Method m, Object on) {
        try {
            return m.invoke(on);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Object create(Constructor<?> c, Object... args) {
        try {
            return c.newInstance(args);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
