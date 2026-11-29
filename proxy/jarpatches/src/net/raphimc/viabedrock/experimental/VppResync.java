package net.raphimc.viabedrock.experimental;

import com.viaversion.viaversion.api.connection.UserConnection;
import com.viaversion.viaversion.api.protocol.packet.State;
import net.raphimc.viabedrock.api.util.PacketFactory;
import net.raphimc.viabedrock.protocol.storage.InventoryTracker;

import java.util.concurrent.TimeUnit;

/**
 * ViaProxyPlus helper: pushes the tracked player inventory to the Java client
 * shortly after a block break/place, so inventory changes feel vanilla instead
 * of waiting for the next periodic resync. The delay lets the server's own
 * slot updates arrive and apply to the tracker first.
 */
public final class VppResync {

    private VppResync() {
    }

    // Diagnostic: track recently player-broken block positions per connection so
    // the UPDATE_BLOCK handler can detect server-side break reverts.
    private static final java.util.concurrent.ConcurrentHashMap<UserConnection, java.util.concurrent.ConcurrentHashMap<Long, Long>> RECENT_BREAKS =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static long packPosition(final com.viaversion.viaversion.api.minecraft.BlockPosition pos) {
        return ((long) (pos.x() & 0x3FFFFFF) << 38) | ((long) (pos.z() & 0x3FFFFFF) << 12) | (pos.y() & 0xFFF);
    }

    public static void noteBroken(final UserConnection user, final com.viaversion.viaversion.api.minecraft.BlockPosition pos) {
        final java.util.concurrent.ConcurrentHashMap<Long, Long> map = RECENT_BREAKS.computeIfAbsent(user, u -> new java.util.concurrent.ConcurrentHashMap<>());
        final long now = System.currentTimeMillis();
        map.put(packPosition(pos), now);
        if (map.size() > 64) {
            map.entrySet().removeIf(e -> now - e.getValue() > 10_000);
        }
    }

    // Per-tick client position history, used to apply server movement
    // corrections as a delta against where the client actually was at that
    // tick instead of hard-teleporting to a stale position.
    private static final java.util.concurrent.ConcurrentHashMap<UserConnection, java.util.concurrent.ConcurrentSkipListMap<Long, float[]>> TICK_POSITIONS =
            new java.util.concurrent.ConcurrentHashMap<>();

    public static void recordTickPosition(final UserConnection user, final long tick, final float x, final float y, final float z) {
        final java.util.concurrent.ConcurrentSkipListMap<Long, float[]> map =
                TICK_POSITIONS.computeIfAbsent(user, u -> new java.util.concurrent.ConcurrentSkipListMap<>());
        map.put(tick, new float[]{x, y, z});
        while (map.size() > 200) {
            map.pollFirstEntry();
        }
    }

    public static float[] getTickPosition(final UserConnection user, final long tick) {
        final java.util.concurrent.ConcurrentSkipListMap<Long, float[]> map = TICK_POSITIONS.get(user);
        return map == null ? null : map.get(tick);
    }

    // Bedrock legacy-inventory pickup emulation. On Realms, item pickups send
    // TAKE_ITEM_ENTITY plus a WorldInteraction-only transaction - the client is
    // expected to insert the item into its own inventory locally. Real Bedrock
    // clients do; we emulate the same insertion (merge stacks, then first empty
    // slot, hotbar first). Server-side full content pushes correct any drift.
    private static final java.util.concurrent.ConcurrentHashMap<UserConnection, java.util.concurrent.ConcurrentHashMap<Long, net.raphimc.viabedrock.protocol.model.BedrockItem>> ITEM_ENTITIES =
            new java.util.concurrent.ConcurrentHashMap<>();

    public static void rememberItemEntity(final UserConnection user, final long runtimeId, final net.raphimc.viabedrock.protocol.model.BedrockItem item) {
        if (item == null || item.isEmpty()) return;
        final java.util.concurrent.ConcurrentHashMap<Long, net.raphimc.viabedrock.protocol.model.BedrockItem> map =
                ITEM_ENTITIES.computeIfAbsent(user, u -> new java.util.concurrent.ConcurrentHashMap<>());
        if (map.size() > 512) map.clear();
        map.put(runtimeId, item);
    }

    public static net.raphimc.viabedrock.protocol.model.BedrockItem takeItemEntity(final UserConnection user, final long runtimeId) {
        final java.util.concurrent.ConcurrentHashMap<Long, net.raphimc.viabedrock.protocol.model.BedrockItem> map = ITEM_ENTITIES.get(user);
        return map == null ? null : map.remove(runtimeId);
    }

    public static void emulatePickup(final UserConnection user, final net.raphimc.viabedrock.protocol.model.BedrockItem picked) {
        try {
            final InventoryTracker tracker = user.get(InventoryTracker.class);
            if (tracker == null) return;
            final net.raphimc.viabedrock.api.model.container.Container inv = tracker.getInventoryContainer();
            int remaining = picked.amount();
            for (int slot = 0; slot < inv.size() && remaining > 0; slot++) { // merge pass (slots 0-8 = hotbar first)
                final net.raphimc.viabedrock.protocol.model.BedrockItem cur = inv.getItem(slot);
                if (!cur.isEmpty() && cur.identifier() == picked.identifier() && cur.data() == picked.data()
                        && cur.tag() == null && picked.tag() == null && cur.amount() < 64) {
                    final int add = Math.min(64 - cur.amount(), remaining);
                    final net.raphimc.viabedrock.protocol.model.BedrockItem upd = (net.raphimc.viabedrock.protocol.model.BedrockItem) cur.copy();
                    upd.setAmount(cur.amount() + add);
                    inv.setItem(slot, upd);
                    remaining -= add;
                }
            }
            for (int slot = 0; slot < inv.size() && remaining > 0; slot++) { // first-empty pass
                if (inv.getItem(slot).isEmpty()) {
                    final net.raphimc.viabedrock.protocol.model.BedrockItem ni = (net.raphimc.viabedrock.protocol.model.BedrockItem) picked.copy();
                    ni.setAmount(remaining);
                    inv.setItem(slot, ni);
                    remaining = 0;
                }
            }
            net.raphimc.viabedrock.ViaBedrock.getPlatform().getLogger().log(java.util.logging.Level.INFO,
                    "[VP+ diag] pickup emulated: item=" + picked.identifier() + " x" + picked.amount()
                            + (remaining > 0 ? " (" + remaining + " didn't fit)" : ""));
            PacketFactory.sendJavaContainerSetContent(user, tracker.getInventoryContainer());
        } catch (Throwable e) {
            net.raphimc.viabedrock.ViaBedrock.getPlatform().getLogger().log(java.util.logging.Level.WARNING, "[VP+] pickup emulation failed", e);
        }
    }

    // Knockback synthesis: remember the last big correction per connection so
    // storms of corrections can be converted into one velocity arc.
    public static final class LastCorrection {
        public long wallTime;
        public long tick;
        public float x, y, z;
    }

    private static final java.util.concurrent.ConcurrentHashMap<UserConnection, LastCorrection> LAST_CORRECTIONS =
            new java.util.concurrent.ConcurrentHashMap<>();

    public static LastCorrection lastCorrection(final UserConnection user) {
        return LAST_CORRECTIONS.computeIfAbsent(user, u -> new LastCorrection());
    }

    // Movement-correction deadband: suppress small server rewinds so the client
    // isn't visibly yanked, but periodically let one through to re-anchor, and
    // always apply large ones.
    private static final double CORRECTION_DEADBAND = 1.5;
    private static final int MAX_SUPPRESSED_PER_WINDOW = 25;
    private static long suppressWindowStart;
    private static int suppressCount;

    public static synchronized boolean shouldSuppressCorrection(final double dist) {
        final long now = System.currentTimeMillis();
        if (now - suppressWindowStart > 5_000) {
            suppressWindowStart = now;
            suppressCount = 0;
        }
        if (dist >= CORRECTION_DEADBAND) {
            suppressCount = 0;
            return false;
        }
        if (++suppressCount > MAX_SUPPRESSED_PER_WINDOW) {
            suppressCount = 0;
            return false;
        }
        return true;
    }

    /** Milliseconds since this position was broken by the player, or -1 if not recent. */
    public static long brokenAgoMillis(final UserConnection user, final com.viaversion.viaversion.api.minecraft.BlockPosition pos) {
        final java.util.concurrent.ConcurrentHashMap<Long, Long> map = RECENT_BREAKS.get(user);
        if (map == null) return -1;
        final Long ts = map.get(packPosition(pos));
        if (ts == null) return -1;
        final long ago = System.currentTimeMillis() - ts;
        return ago <= 10_000 ? ago : -1;
    }

    public static void scheduleInventoryResync(final UserConnection user) {
        final io.netty.channel.Channel channel = user.getChannel();
        if (channel == null || !channel.isActive()) {
            return;
        }
        channel.eventLoop().schedule(() -> {
            try {
                if (!channel.isActive()) return;
                if (user.getProtocolInfo().getServerState() != State.PLAY) return;
                final InventoryTracker tracker = user.get(InventoryTracker.class);
                if (tracker == null) return;
                if (tracker.getCurrentContainer() != null || tracker.getPendingCloseContainer() != null) return;
                PacketFactory.sendJavaContainerSetContent(user, tracker.getInventoryContainer());
            } catch (Throwable ignored) {
            }
        }, 300, TimeUnit.MILLISECONDS);
    }


    // ---- Smooth movement corrections ----
    // A server correction is turned into a relative nudge that is spread over a few
    // ticks (a quick slide instead of a snap). Every nudge is logged with the client
    // tick it was applied at, so a later correction that refers to an earlier tick
    // doesn't apply the same error twice.

    public static final class MoveState {
        float remX, remY, remZ;
        int stepsLeft;
        final java.util.ArrayDeque<float[]> applied = new java.util.ArrayDeque<>(); // {tick, dx, dy, dz}
        // telemetry for the current window
        int corrections, agreed, smoothed, hard, chunkHolds;
        final java.util.Map<String, Integer> teleports = new java.util.TreeMap<>();
        double errSum, errMax;
        long windowStart = System.currentTimeMillis();
    }

    private static final java.util.Map<UserConnection, MoveState> MOVE_STATES =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    public static MoveState moveState(final UserConnection user) {
        return MOVE_STATES.computeIfAbsent(user, u -> new MoveState());
    }

    /** Nudges applied at or after {@code tick}, plus what is still queued. */
    public static float[] correctionSince(final UserConnection user, final long tick) {
        final MoveState st = moveState(user);
        synchronized (st) {
            float x = st.remX, y = st.remY, z = st.remZ;
            for (float[] a : st.applied) {
                if ((long) a[0] >= tick) {
                    x += a[1];
                    y += a[2];
                    z += a[3];
                }
            }
            return new float[]{x, y, z};
        }
    }

    /** Replaces any queued slide with a new one of {@code steps} ticks. */
    public static void queueSlide(final UserConnection user, final float dx, final float dy, final float dz, final int steps) {
        final MoveState st = moveState(user);
        synchronized (st) {
            st.remX = dx;
            st.remY = dy;
            st.remZ = dz;
            st.stepsLeft = Math.max(1, steps);
        }
    }

    public static void clearSlide(final UserConnection user) {
        final MoveState st = moveState(user);
        synchronized (st) {
            st.remX = st.remY = st.remZ = 0F;
            st.stepsLeft = 0;
            st.applied.clear();
        }
    }

    /** Applies one step of the queued slide (call once per client tick, after the tick position is recorded). */
    public static void stepSlide(final UserConnection user, final net.raphimc.viabedrock.api.model.entity.ClientPlayerEntity player) {
        final MoveState st = moveState(user);
        final float dx, dy, dz;
        synchronized (st) {
            if (st.stepsLeft <= 0) return;
            dx = st.remX / st.stepsLeft;
            dy = st.remY / st.stepsLeft;
            dz = st.remZ / st.stepsLeft;
            st.remX -= dx;
            st.remY -= dy;
            st.remZ -= dz;
            st.stepsLeft--;
            st.applied.addLast(new float[]{(float) player.age(), dx, dy, dz});
            while (st.applied.size() > 64) st.applied.pollFirst();
        }
        player.sendRelativeCorrection(dx, dy, dz);
    }

    public static void noteCorrection(final UserConnection user, final double err, final String outcome) {
        final MoveState st = moveState(user);
        synchronized (st) {
            st.corrections++;
            st.errSum += err;
            st.errMax = Math.max(st.errMax, err);
            switch (outcome) {
                case "agreed" -> st.agreed++;
                case "smoothed" -> st.smoothed++;
                default -> st.hard++;
            }
        }
    }

    /** Counts an absolute teleport sent to the Java client, tagged with the code that asked for it. */
    public static void noteTeleport(final UserConnection user) {
        final String reason = StackWalker.getInstance().walk(frames -> frames
                .filter(f -> !f.getClassName().endsWith("ClientPlayerEntity") && !f.getClassName().endsWith("VppResync"))
                .findFirst()
                .map(f -> f.getClassName().substring(f.getClassName().lastIndexOf('.') + 1) + ":" + f.getLineNumber())
                .orElse("?"));
        noteTeleportReason(user, reason);
    }

    public static void noteTeleportReason(final UserConnection user, final String reason) {
        final MoveState st = moveState(user);
        synchronized (st) {
            st.teleports.merge(reason, 1, Integer::sum);
        }
    }

    public static void noteChunkHold(final UserConnection user) {
        final MoveState st = moveState(user);
        synchronized (st) {
            st.chunkHolds++;
        }
    }

    /** One-line summary of the movement window, or null if nothing happened. Resets the window. */
    public static String drainMoveStats(final UserConnection user) {
        final MoveState st = MOVE_STATES.get(user);
        if (st == null) return null;
        synchronized (st) {
            final long now = System.currentTimeMillis();
            final long secs = Math.max(1, (now - st.windowStart) / 1000);
            String line = null;
            if (st.corrections > 0 || st.chunkHolds > 0 || !st.teleports.isEmpty()) {
                line = String.format("[VP+ move] last %ds: %d server corrections (%d ignored, %d smoothed, %d hard), avg err %.2f max %.2f, %d chunk-edge holds, teleports %s",
                        secs, st.corrections, st.agreed, st.smoothed, st.hard,
                        st.corrections == 0 ? 0 : st.errSum / st.corrections, st.errMax, st.chunkHolds, st.teleports);
            }
            st.teleports.clear();
            st.corrections = st.agreed = st.smoothed = st.hard = st.chunkHolds = 0;
            st.errSum = st.errMax = 0;
            st.windowStart = now;
            return line;
        }
    }
}
