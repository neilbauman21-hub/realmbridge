package net.raphimc.viabedrock.experimental;

import com.viaversion.viaversion.api.connection.UserConnection;
import com.viaversion.viaversion.api.minecraft.BlockPosition;
import io.netty.channel.Channel;
import net.raphimc.viabedrock.api.util.PacketFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;

/**
 * ViaProxyPlus: hold Java "block changed" acks until the server's block update for that spot
 * has been sent. The Java client keeps its prediction (door opened, block placed/broken)
 * until the ack, then snaps to the last state the server told it. Acking instantly - before
 * the Bedrock server even answered - made doors flick shut and placed/broken blocks blink
 * back for a round trip.
 */
public final class VppAcks {

    private static final long TIMEOUT_MS = 1500; // server never answered (refused): give up the prediction
    private static final long AFTER_UPDATE_MS = 25; // let the block update reach the client first

    private record Pending(int sequence, Set<Long> positions) {
    }

    private static final class State {
        final List<Pending> pending = new ArrayList<>();
        int acked;
    }

    private static final Map<UserConnection, State> STATES = Collections.synchronizedMap(new WeakHashMap<>());

    private VppAcks() {
    }

    private static long key(final BlockPosition p) {
        return ((long) (p.x() & 0x3FFFFFF) << 38) | ((long) (p.z() & 0x3FFFFFF) << 12) | (p.y() & 0xFFF);
    }

    /** Defers the ack for {@code sequence} until one of {@code around} (and the blocks above/below) gets a server update. */
    public static void defer(final UserConnection user, final int sequence, final BlockPosition... around) {
        if (sequence <= 0) return;
        final Channel channel = user.getChannel();
        if (channel == null) {
            PacketFactory.sendJavaBlockChangedAck(user, sequence);
            return;
        }
        final Set<Long> positions = new HashSet<>();
        for (BlockPosition p : around) {
            if (p == null) continue;
            positions.add(key(p));
            positions.add(key(new BlockPosition(p.x(), p.y() + 1, p.z()))); // doors, tall plants
            positions.add(key(new BlockPosition(p.x(), p.y() - 1, p.z())));
        }
        final State st = STATES.computeIfAbsent(user, u -> new State());
        synchronized (st) {
            st.pending.add(new Pending(sequence, positions));
        }
        channel.eventLoop().schedule(() -> ackUpTo(user, sequence), TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    /** A server block update for {@code position} was just translated. */
    public static void onBlockUpdate(final UserConnection user, final BlockPosition position) {
        final State st = STATES.get(user);
        if (st == null) return;
        final long k = key(position);
        int resolved = 0;
        synchronized (st) {
            for (Pending p : st.pending) {
                if (p.positions().contains(k)) resolved = Math.max(resolved, p.sequence());
            }
        }
        if (resolved == 0) return;
        final int sequence = resolved;
        final Channel channel = user.getChannel();
        if (channel != null) {
            channel.eventLoop().schedule(() -> ackUpTo(user, sequence), AFTER_UPDATE_MS, TimeUnit.MILLISECONDS);
        }
    }

    private static void ackUpTo(final UserConnection user, final int sequence) {
        final State st = STATES.get(user);
        if (st == null) return;
        synchronized (st) {
            if (sequence <= st.acked) return; // acks are cumulative; already covered
            st.acked = sequence;
            st.pending.removeIf(p -> p.sequence() <= sequence);
        }
        try {
            PacketFactory.sendJavaBlockChangedAck(user, sequence);
        } catch (Throwable ignored) {
        }
    }

}
