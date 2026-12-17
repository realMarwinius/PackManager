package de.marwinius.packmanager.net;

import de.marwinius.packmanager.net.Packets.Push;
import de.marwinius.packmanager.net.Packets.Status;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Sits in one player's connection and makes the merged pack stand in for the packs other plugins send.
 *
 * <p>A pack that is already part of the merged pack is not sent to the player. Its plugin still gets the normal
 * answer ("accepted", "loaded", "declined") under its own pack id, so it works as if its pack had been sent.
 * If the merged pack can't be downloaded, the held back packs are sent after all.
 *
 * <p>Everything here runs on the connection's network thread.
 */
public final class PlayerLink extends ChannelDuplexHandler {

    public static final String NAME = "packmanager";
    private static final int MAX_WAIT_SECONDS = 30;

    public enum Answer {
        /** Part of the merged pack. */
        MERGED,
        /** Not decided yet (still building, or the pack is being looked at). {@link #recheck} follows. */
        WAIT,
        /** Not part of the merged pack. */
        SEPARATE
    }

    public interface Owner {
        UUID packId();

        Answer check(PlayerLink link, Push push);

        void status(PlayerLink link, Status status);
    }

    private final Packets packets;
    private final Owner owner;
    private final UUID player;
    private ChannelHandlerContext ctx;

    /** Packs the merged pack stands in for. */
    private final Map<UUID, Push> replaced = new LinkedHashMap<>();
    private final Map<UUID, Push> waiting = new LinkedHashMap<>();
    /** Packs of other plugins the player really got. */
    private final Set<UUID> separate = new HashSet<>();
    private boolean sent;
    /** Final answer of the player to the merged pack, null while downloading. */
    private Status result;

    public PlayerLink(Packets packets, Owner owner, UUID player) {
        this.packets = packets;
        this.owner = owner;
        this.player = player;
    }

    public UUID player() {
        return player;
    }

    public void attach(Channel channel) {
        channel.eventLoop().execute(() -> {
            if (channel.isActive() && channel.pipeline().get("packet_handler") != null && channel.pipeline().get(NAME) == null) {
                channel.pipeline().addBefore("packet_handler", NAME, this);
            }
        });
    }

    public void detach() {
        run(() -> ctx.pipeline().remove(this));
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        this.ctx = ctx;
    }

    // ---- server -> player -----------------------------------------------------------------

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        Push push = packets.push(msg);
        if (push != null) {
            if (push.id().equals(owner.packId())) {
                sent = true;
                result = null;
            } else if (!failed() && hold(push)) {
                promise.trySuccess();
                return;
            } else {
                separate.add(push.id());
            }
        } else if (sent && !failed() && packets.isPop(msg)) {
            remove(packets.popId(msg));
            promise.trySuccess();
            return;
        }
        super.write(ctx, msg, promise);
    }

    /** @return false if the pack has to go to the player */
    private boolean hold(Push push) {
        switch (owner.check(this, push)) {
            case MERGED -> {
                waiting.remove(push.id());
                replaced.put(push.id(), push);
                if (result != null) answer(push.id(), result);
                return true;
            }
            case WAIT -> {
                waiting.put(push.id(), push);
                ctx.executor().schedule(() -> {
                    if (waiting.remove(push.id(), push)) forward(push);
                }, MAX_WAIT_SECONDS, TimeUnit.SECONDS);
                return true;
            }
            default -> {
                replaced.remove(push.id());
                return false;
            }
        }
    }

    /**
     * Some plugins (and Paper's setResourcePack) remove all packs before adding theirs, which would throw out
     * the merged pack. So "remove all" only removes the packs that were really sent separately.
     */
    private void remove(UUID id) {
        List<UUID> gone = new ArrayList<>();
        if (id == null) {
            gone.addAll(separate);
        } else if (separate.contains(id)) {
            gone.add(id);
        } else {
            replaced.remove(id);
            waiting.remove(id);
        }
        for (UUID g : gone) {
            separate.remove(g);
            ctx.writeAndFlush(packets.newPop(g));
        }
    }

    private void forward(Push push) {
        separate.add(push.id());
        ctx.writeAndFlush(push.packet());
    }

    /** Looks at the waiting packs again, after a build or when a pack was looked at. */
    public void recheck() {
        run(() -> {
            for (Push p : List.copyOf(waiting.values())) {
                if (!waiting.containsKey(p.id())) continue;
                Answer a = failed() ? Answer.SEPARATE : owner.check(this, p);
                if (a == Answer.WAIT) continue;
                waiting.remove(p.id());
                if (a == Answer.SEPARATE) {
                    forward(p);
                } else {
                    replaced.put(p.id(), p);
                    if (result != null) answer(p.id(), result);
                }
            }
        });
    }

    // ---- player -> server -----------------------------------------------------------------

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        super.channelRead(ctx, msg);
        if (!packets.isStatus(msg) || !owner.packId().equals(packets.statusId(msg))) return;
        Status s = packets.status(msg);
        switch (s) {
            case ACCEPTED, DOWNLOADED -> replaced.keySet().forEach(id -> answer(id, s));
            case SUCCESSFULLY_LOADED, DECLINED -> {
                result = s;
                replaced.keySet().forEach(id -> answer(id, s));
            }
            default -> {
                result = s;
                List<Push> all = new ArrayList<>(replaced.values());
                all.addAll(waiting.values());
                replaced.clear();
                waiting.clear();
                all.forEach(this::forward);
            }
        }
        owner.status(this, s);
    }

    private void answer(UUID id, Status s) {
        // Not directly: the plugin that just sent the pack should be finished with that first.
        ctx.executor().execute(() -> {
            if (!ctx.isRemoved()) ctx.fireChannelRead(packets.newStatus(id, s));
        });
    }

    private boolean failed() {
        return result != null && result != Status.SUCCESSFULLY_LOADED && result != Status.DECLINED;
    }

    private void run(Runnable r) {
        ChannelHandlerContext c = ctx;
        if (c == null) return;
        c.executor().execute(() -> {
            if (!c.isRemoved()) r.run();
        });
    }
}
