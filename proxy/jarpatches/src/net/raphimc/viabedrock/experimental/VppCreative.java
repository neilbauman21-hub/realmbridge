package net.raphimc.viabedrock.experimental;

import com.viaversion.viaversion.api.connection.UserConnection;
import com.viaversion.viaversion.api.minecraft.item.Item;
import com.viaversion.viaversion.api.protocol.packet.PacketWrapper;
import com.viaversion.viaversion.api.type.Types;
import io.netty.buffer.ByteBuf;
import net.raphimc.viabedrock.ViaBedrock;
import net.raphimc.viabedrock.api.model.container.Container;
import net.raphimc.viabedrock.api.util.PacketFactory;
import net.raphimc.viabedrock.protocol.BedrockProtocol;
import net.raphimc.viabedrock.protocol.ServerboundBedrockPackets;
import net.raphimc.viabedrock.protocol.data.enums.bedrock.generated.ContainerEnumName;
import net.raphimc.viabedrock.protocol.model.BedrockItem;
import net.raphimc.viabedrock.protocol.model.FullContainerName;
import net.raphimc.viabedrock.protocol.rewriter.ItemRewriter;
import net.raphimc.viabedrock.protocol.storage.InventoryTracker;
import net.raphimc.viabedrock.protocol.types.BedrockTypes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

/**
 * ViaProxyPlus: creative inventory on server-authoritative servers.
 * <p>
 * The Java creative screen reports results ("slot 36 now holds 64 stone",
 * "slot 12 is now empty"), while Bedrock servers only accept item stack
 * requests that describe actions ("craft creative item #N into the cursor,
 * place it in hotbar slot 0"). This class keeps the server's creative item
 * list, turns each Java slot change into the matching request, predicts the
 * result locally and applies the stack ids the server answers with.
 */
public final class VppCreative {

    // Action ids (protocol 2225): varint action type, then a byte. The varint uses the compacted
    // table (CraftCreative = 12; 14 is parsed as repair/disenchant and the server drops us as malformed).
    private static final int TAKE = 0, PLACE = 1, SWAP = 2, DROP = 3, DESTROY = 4;
    private static final int CRAFT_CREATIVE_ID = 12, CRAFT_CREATIVE_ENUM = 14;
    private static final int CRAFT_RESULTS_ID = 18, CRAFT_RESULTS_ENUM = 20;
    private static final int CREATED_OUTPUT_SLOT = 50;
    private static final long LIFT_TIMEOUT_MS = 1500;
    private static final boolean OPEN_INVENTORY = true;

    private record CreativeEntry(int netId, BedrockItem item) {
    }

    private record Slot(Container container, int index, ContainerEnumName name) {
    }

    private record Lifted(Slot slot, BedrockItem item, long at) {
    }

    private static final class State {
        final List<CreativeEntry> entries = new ArrayList<>();
        Map<Integer, CreativeEntry> byJavaId;
        int nextRequestId = -1;
        final Map<Integer, Runnable> reverts = new HashMap<>();
        Lifted lifted;
        boolean warnedUnknown;
        long inventoryOpenSentAt;
    }

    private static final Map<UserConnection, State> STATES = Collections.synchronizedMap(new WeakHashMap<>());

    private VppCreative() {
    }

    private static State state(final UserConnection user) {
        return STATES.computeIfAbsent(user, u -> new State());
    }

    // ---- creative item list ----------------------------------------------------------

    /** Parses a CREATIVE_CONTENT payload (a copy - a parse error must never break the connection). */
    public static void readCreativeContent(final UserConnection user, final ByteBuf buf) {
        final ItemRewriter itemRewriter = user.get(ItemRewriter.class);
        if (itemRewriter == null) return;
        final State st = state(user);
        try {
            final int groups = BedrockTypes.UNSIGNED_VAR_INT.read(buf);
            for (int i = 0; i < groups; i++) {
                buf.readUnsignedByte(); // category
                BedrockTypes.STRING.read(buf); // name
                readItemInstance(buf); // icon
            }
            final int count = BedrockTypes.UNSIGNED_VAR_INT.read(buf);
            final List<CreativeEntry> parsed = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                final int netId = BedrockTypes.UNSIGNED_VAR_INT.read(buf);
                final BedrockItem item = readItemInstance(buf);
                BedrockTypes.UNSIGNED_VAR_INT.read(buf); // group index
                parsed.add(new CreativeEntry(netId, item));
            }
            synchronized (st) {
                st.entries.clear();
                st.entries.addAll(parsed);
                st.byJavaId = null;
            }
            ViaBedrock.getPlatform().getLogger().log(Level.INFO, "[VP+] creative inventory: " + parsed.size() + " items");
        } catch (Throwable e) {
            ViaBedrock.getPlatform().getLogger().log(Level.WARNING, "[VP+] could not read the creative item list", e);
        }
    }

    /**
     * Network item instance descriptor as used in CREATIVE_CONTENT. Unlike inventory items, an
     * air entry still carries count/aux/block/user data, so the generic item reader (which stops
     * at id 0) misaligns. User data (NBT, can place/break) isn't needed to match items and is skipped.
     */
    private static BedrockItem readItemInstance(final ByteBuf buf) {
        final int id = BedrockTypes.VAR_INT.read(buf);
        final int count = buf.readUnsignedShortLE();
        final int aux = BedrockTypes.UNSIGNED_VAR_INT.read(buf);
        final int blockRuntimeId = BedrockTypes.VAR_INT.read(buf);
        buf.skipBytes(BedrockTypes.UNSIGNED_VAR_INT.read(buf)); // user data
        if (id == 0) return BedrockItem.empty();
        final BedrockItem item = new BedrockItem(id, (short) aux, (byte) Math.max(1, Math.min(64, count)));
        item.setBlockRuntimeId(blockRuntimeId);
        return item;
    }

    private static CreativeEntry find(final UserConnection user, final State st, final Item javaItem) {
        synchronized (st) {
            if (st.byJavaId == null) {
                final ItemRewriter itemRewriter = user.get(ItemRewriter.class);
                st.byJavaId = new HashMap<>();
                for (CreativeEntry entry : st.entries) {
                    try {
                        final Item mapped = itemRewriter.javaItem(entry.item());
                        if (mapped != null && mapped.identifier() != 0) {
                            st.byJavaId.putIfAbsent(mapped.identifier(), entry); // first (base) variant wins
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            return st.byJavaId.get(javaItem.identifier());
        }
    }

    // ---- Java creative slot changes --------------------------------------------------

    /**
     * Handles a Java SET_CREATIVE_MODE_SLOT.
     *
     * @return false when it couldn't be handled (the caller then resyncs the client)
     */
    public static boolean handleSetSlot(final UserConnection user, final short javaSlot, final Item javaItem) {
        final InventoryTracker tracker = user.get(InventoryTracker.class);
        if (tracker == null) return false;
        final State st = state(user);
        try {
            final boolean empty = javaItem == null || javaItem.isEmpty();
            if (javaSlot < 0) { // dropped out of the creative screen
                if (empty) return true;
                final CreativeEntry entry = find(user, st, javaItem);
                if (entry == null) return unknownItem(st, javaItem);
                final String identifier = user.get(ItemRewriter.class).getItems().inverse().get(entry.item().identifier());
                if (identifier == null) return unknownItem(st, javaItem);
                final Request request = new Request(nextId(st));
                request.craftCreative(entry.netId());
                request.craftResults(identifier, entry.item().data(), amount(javaItem), entry.item().blockRuntimeId());
                request.drop(amount(javaItem), slotInfoCreated(request.id));
                send(user, List.of(request));
                return true;
            }
            final Slot slot = resolve(tracker, javaSlot);
            if (slot == null) return false;
            final BedrockItem current = slot.container().getItem(slot.index());

            if (empty) {
                if (current.isEmpty()) return true;
                // Usually the first half of a move inside the creative inventory: hold on to it
                // and only destroy it if nothing picks it back up shortly.
                flushLifted(user, st);
                final Lifted lifted = new Lifted(slot, current, System.currentTimeMillis());
                synchronized (st) {
                    st.lifted = lifted;
                }
                slot.container().setItem(slot.index(), BedrockItem.empty());
                user.getChannel().eventLoop().schedule(() -> {
                    synchronized (st) {
                        if (st.lifted != lifted) return;
                        st.lifted = null;
                    }
                    destroyLifted(user, st, lifted);
                }, LIFT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                return true;
            }

            final int count = amount(javaItem);
            Lifted lifted;
            synchronized (st) {
                lifted = st.lifted;
                if (lifted != null && System.currentTimeMillis() - lifted.at() > LIFT_TIMEOUT_MS) lifted = null;
            }
            final CreativeEntry entry = find(user, st, javaItem);
            final ItemRewriter itemRewriter = user.get(ItemRewriter.class);
            if (lifted != null && lifted.item().amount() == count
                    && itemRewriter.javaItem(lifted.item()).identifier() == javaItem.identifier()) {
                synchronized (st) {
                    st.lifted = null;
                }
                moveLifted(user, st, lifted, slot, current);
                return true;
            }
            if (entry == null) return unknownItem(st, javaItem);

            ViaBedrock.getPlatform().getLogger().log(Level.INFO, "[VP+] creative: java item " + javaItem.identifier() + " x" + count
                    + " -> creative #" + entry.netId() + " (bedrock id " + entry.item().identifier() + ") into " + slot.name() + " " + slot.index());
            // A fresh item from the creative menu, in the order real clients send it:
            // CraftCreative, CraftResultsDeprecated, (Destroy what's there), Place from the created output.
            final String identifier = itemRewriter.getItems().inverse().get(entry.item().identifier());
            if (identifier == null) return unknownItem(st, javaItem);
            final List<Request> requests = new ArrayList<>();
            final boolean sameItem = !current.isEmpty() && current.identifier() == entry.item().identifier() && current.data() == entry.item().data();
            int toCreate = count;
            int placeOnto = 0;
            if (sameItem) {
                if (count == current.amount()) return true; // nothing changed
                if (count < current.amount()) { // fewer: destroy the difference
                    final Request shrink = new Request(nextId(st));
                    shrink.destroy(current.amount() - count, slotInfo(slot, netId(current)));
                    requests.add(shrink);
                    toCreate = 0;
                } else { // more: create the difference onto the existing stack
                    toCreate = count - current.amount();
                    placeOnto = netId(current);
                }
            } else if (!current.isEmpty()) {
                // Bedrock refuses a Destroy inside a creative craft (CannotDestroyItem): clear the slot first.
                final Request clear = new Request(nextId(st));
                clear.destroy(current.amount(), slotInfo(slot, netId(current)));
                requests.add(clear);
            }
            if (toCreate > 0) {
                final Request create = new Request(nextId(st));
                create.craftCreative(entry.netId());
                create.craftResults(identifier, entry.item().data(), toCreate, entry.item().blockRuntimeId());
                create.transfer(PLACE, toCreate, slotInfoCreated(create.id), slotInfo(slot, placeOnto));
                requests.add(create);
            }

            final BedrockItem predicted = (BedrockItem) (sameItem ? current : entry.item()).copy();
            predicted.setAmount(count);
            if (!sameItem) predicted.setNetId(null);
            slot.container().setItem(slot.index(), predicted);
            synchronized (st) {
                for (Request r : requests) st.reverts.put(r.id, () -> slot.container().setItem(slot.index(), current));
            }
            send(user, requests);
            return true;
        } catch (Throwable e) {
            ViaBedrock.getPlatform().getLogger().log(Level.WARNING, "[VP+] creative slot change failed", e);
            return false;
        }
    }

    private static void moveLifted(final UserConnection user, final State st, final Lifted lifted, final Slot target, final BedrockItem current) {
        final Request request = new Request(nextId(st));
        final BedrockItem moved = (BedrockItem) lifted.item().copy();
        if (current.isEmpty()) {
            request.transfer(PLACE, lifted.item().amount(), slotInfo(lifted.slot(), netId(lifted.item())), slotInfo(target, 0));
        } else {
            // Dropped onto an occupied slot: Java swaps it into the cursor, which arrives as the
            // next "lifted" item - so swap on the server and track the other stack the same way.
            request.swap(slotInfo(lifted.slot(), netId(lifted.item())), slotInfo(target, netId(current)));
            final Lifted other = new Lifted(lifted.slot(), current, System.currentTimeMillis());
            synchronized (st) {
                st.lifted = other;
            }
            user.getChannel().eventLoop().schedule(() -> {
                synchronized (st) {
                    if (st.lifted != other) return;
                    st.lifted = null;
                }
                destroyLifted(user, st, other);
            }, LIFT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        }
        target.container().setItem(target.index(), moved);
        final Runnable revert = () -> {
            lifted.slot().container().setItem(lifted.slot().index(), lifted.item());
            target.container().setItem(target.index(), current);
        };
        synchronized (st) {
            st.reverts.put(request.id, revert);
        }
        send(user, List.of(request));
    }

    private static void flushLifted(final UserConnection user, final State st) {
        final Lifted pending;
        synchronized (st) {
            pending = st.lifted;
            st.lifted = null;
        }
        if (pending != null) destroyLifted(user, st, pending);
    }

    /** The lifted stack was deleted (creative trash / replaced): destroy it on the server. */
    private static void destroyLifted(final UserConnection user, final State st, final Lifted lifted) {
        try {
            final Request request = new Request(nextId(st));
            request.destroy(lifted.item().amount(), slotInfo(lifted.slot(), netId(lifted.item())));
            synchronized (st) {
                st.reverts.put(request.id, () -> lifted.slot().container().setItem(lifted.slot().index(), lifted.item()));
            }
            send(user, List.of(request));
        } catch (Throwable e) {
            ViaBedrock.getPlatform().getLogger().log(Level.WARNING, "[VP+] creative destroy failed", e);
        }
    }

    private static boolean unknownItem(final State st, final Item javaItem) {
        synchronized (st) {
            if (!st.warnedUnknown) {
                st.warnedUnknown = true;
                ViaBedrock.getPlatform().getLogger().log(Level.INFO, "[VP+] creative: no Bedrock creative entry for Java item id " + javaItem.identifier()
                        + " (further misses not logged)");
            }
        }
        return false;
    }

    // ---- regular inventory clicks (survival / containers) -----------------------------

    /** One slot changed by a click: before -> after. */
    public record SlotChange(Container container, int slot, BedrockItem from, BedrockItem to) {
    }

    /**
     * Sends the item stack request equivalent of a click that changed {@code changes} (already
     * computed by the click engine, not yet applied). {@code dropped} is what went into the world.
     *
     * @return false if a slot couldn't be named (caller falls back to the legacy transaction)
     */
    public static boolean sendClick(final UserConnection user, final List<SlotChange> changes, final BedrockItem dropped) {
        final InventoryTracker tracker = user.get(InventoryTracker.class);
        if (tracker == null) return false;
        final State st = state(user);
        final Request request = new Request(nextId(st));
        final Map<String, Integer> ids = new HashMap<>(); // current stack id per slot within this request

        record Part(Slot slot, BedrockItem from, BedrockItem to) {
        }
        final List<Part> parts = new ArrayList<>();
        for (SlotChange c : changes) {
            final Slot slot = nameSlot(user, tracker, c.container(), c.slot());
            if (slot == null) return false;
            parts.add(new Part(slot, c.from(), c.to()));
            ids.put(slot.name() + ":" + slot.index(), netId(c.from()));
        }
        final java.util.function.Function<Part, String> keyOf = p -> p.slot().name() + ":" + p.slot().index();

        // swaps: two slots that traded different items
        final List<Part> rest = new ArrayList<>(parts);
        for (int i = 0; i < rest.size(); i++) {
            final Part a = rest.get(i);
            if (a.from().isEmpty() || a.to().isEmpty() || same(a.from(), a.to())) continue;
            for (int j = i + 1; j < rest.size(); j++) {
                final Part b = rest.get(j);
                if (!b.from().isEmpty() && !b.to().isEmpty() && same(a.from(), b.to()) && same(b.from(), a.to())) {
                    request.swap(slotInfo(a.slot(), ids.get(keyOf.apply(a))), slotInfo(b.slot(), ids.get(keyOf.apply(b))));
                    rest.remove(j);
                    rest.remove(i);
                    i--;
                    break;
                }
            }
        }
        // transfers: slots that lost items feed slots that gained the same item
        final List<int[]> sources = new ArrayList<>(); // {partIndex, amountLeft}
        final List<int[]> sinks = new ArrayList<>();
        for (int i = 0; i < rest.size(); i++) {
            final Part p = rest.get(i);
            final int delta = p.to().amount() * (p.to().isEmpty() ? 0 : 1) - p.from().amount() * (p.from().isEmpty() ? 0 : 1);
            if (!p.from().isEmpty() && !p.to().isEmpty() && !same(p.from(), p.to())) return false; // unpaired item change
            if (delta < 0) sources.add(new int[]{i, -delta});
            else if (delta > 0) sinks.add(new int[]{i, delta});
        }
        for (int[] sink : sinks) {
            final Part dst = rest.get(sink[0]);
            final BedrockItem item = dst.to();
            for (int[] source : sources) {
                if (sink[1] == 0) break;
                if (source[1] == 0) continue;
                final Part src = rest.get(source[0]);
                if (!same(src.from(), item)) continue;
                final int n = Math.min(sink[1], source[1]);
                final String dstKey = keyOf.apply(dst);
                final String srcKey = keyOf.apply(src);
                request.transfer(dst.slot().name() == ContainerEnumName.CursorContainer ? TAKE : PLACE, n,
                        slotInfo(src.slot(), ids.get(srcKey)), slotInfo(dst.slot(), ids.get(dstKey)));
                if (ids.get(dstKey) == 0) ids.put(dstKey, request.id); // a new stack made in this request
                sink[1] -= n;
                source[1] -= n;
            }
            if (sink[1] != 0) return false; // gained items from nowhere
        }
        for (int[] source : sources) { // what is left went into the world
            if (source[1] == 0) continue;
            if (dropped == null || dropped.isEmpty()) return false;
            final Part src = rest.get(source[0]);
            request.drop(source[1], slotInfo(src.slot(), ids.get(keyOf.apply(src))));
        }
        if (request.actions.isEmpty()) return true;

        final boolean playerInventory = tracker.getCurrentContainer() == null;
        if (playerInventory) ensureInventoryOpen(user);
        synchronized (st) {
            st.reverts.put(request.id, () -> {
                for (SlotChange c : changes) c.container().setItem(c.slot(), c.from());
            });
        }
        send(user, List.of(request));
        return true;
    }

    private static boolean same(final BedrockItem a, final BedrockItem b) {
        return !a.isEmpty() && !b.isEmpty() && a.identifier() == b.identifier() && a.data() == b.data();
    }

    /** Bedrock container name + slot for a tracked container slot. */
    private static Slot nameSlot(final UserConnection user, final InventoryTracker tracker, final Container container, final int slot) {
        if (container == tracker.getInventoryContainer()) {
            return new Slot(container, slot, slot < 9 ? ContainerEnumName.HotbarContainer : ContainerEnumName.InventoryContainer);
        }
        if (container == tracker.getHudContainer()) {
            if (slot == 0) return new Slot(container, 0, ContainerEnumName.CursorContainer);
            if (slot >= 28 && slot <= 31) return new Slot(container, slot, ContainerEnumName.CraftingInputContainer);
            return null;
        }
        if (container == tracker.getArmorContainer()) return new Slot(container, slot, ContainerEnumName.ArmorContainer);
        if (container == tracker.getOffhandContainer()) return new Slot(container, 1, ContainerEnumName.OffhandContainer);
        if (container.type() == net.raphimc.viabedrock.protocol.data.enums.bedrock.generated.ContainerType.CONTAINER) {
            return new Slot(container, slot, chestName(user, container));
        }
        return null;
    }

    private static ContainerEnumName chestName(final UserConnection user, final Container container) {
        try {
            final net.raphimc.viabedrock.protocol.storage.ChunkTracker chunks = user.get(net.raphimc.viabedrock.protocol.storage.ChunkTracker.class);
            final net.raphimc.viabedrock.protocol.rewriter.BlockStateRewriter blocks = user.get(net.raphimc.viabedrock.protocol.rewriter.BlockStateRewriter.class);
            final String tag = String.valueOf(blocks.tag(chunks.getBlockState(container.position()))).toLowerCase(java.util.Locale.ROOT);
            if (tag.contains("barrel")) return ContainerEnumName.BarrelContainer;
            if (tag.contains("shulker")) return ContainerEnumName.ShulkerBoxContainer;
        } catch (Throwable ignored) {
        }
        return ContainerEnumName.LevelEntityContainer;
    }

    // ---- server answers -------------------------------------------------------------

    /** Applies an ITEM_STACK_RESPONSE: new stack ids/counts on success, undo the prediction on rejection. */
    public static void handleResponse(final UserConnection user, final ByteBuf buf) {
        final InventoryTracker tracker = user.get(InventoryTracker.class);
        if (tracker == null) return;
        final State st = state(user);
        boolean changed = false;
        try {
            final int responses = BedrockTypes.UNSIGNED_VAR_INT.read(buf);
            for (int i = 0; i < responses; i++) {
                final int result = buf.readUnsignedByte();
                final int requestId = BedrockTypes.VAR_INT.read(buf);
                final Runnable revert;
                synchronized (st) {
                    revert = st.reverts.remove(requestId);
                }
                final boolean hasContainers = buf.readBoolean();
                if (hasContainers) {
                    final int containers = BedrockTypes.UNSIGNED_VAR_INT.read(buf);
                    for (int c = 0; c < containers; c++) {
                        final FullContainerName name = BedrockTypes.FULL_CONTAINER_NAME.read(buf);
                        final int slots = BedrockTypes.UNSIGNED_VAR_INT.read(buf);
                        for (int s = 0; s < slots; s++) {
                            final int slot = buf.readUnsignedByte();
                            buf.readUnsignedByte(); // hotbar slot
                            final int count = buf.readUnsignedByte();
                            final int stackId = buf.readBoolean() ? BedrockTypes.VAR_INT.read(buf) : 0;
                            BedrockTypes.STRING.read(buf); // custom name
                            if (buf.readBoolean()) BedrockTypes.STRING.read(buf); // filtered custom name
                            BedrockTypes.VAR_INT.read(buf); // durability correction
                            if (result == 0) {
                                changed |= applySlot(tracker, name, slot, count, stackId);
                            }
                        }
                    }
                }
                if (result != 0) {
                    ViaBedrock.getPlatform().getLogger().log(Level.INFO, "[VP+] item request " + requestId + " rejected by the server (status " + result + ")");
                    if (revert != null) {
                        revert.run();
                        changed = true;
                    }
                }
            }
        } catch (Throwable e) {
            ViaBedrock.getPlatform().getLogger().log(Level.WARNING, "[VP+] could not read an item stack response", e);
        }
        if (changed) {
            PacketFactory.sendJavaContainerSetContent(user, tracker.getInventoryContainer());
        }
    }

    private static boolean applySlot(final InventoryTracker tracker, final FullContainerName name, final int slot, final int count, final int stackId) {
        final Container container;
        int index = slot;
        switch (name.name()) {
            case HotbarContainer, InventoryContainer, CombinedHotbarAndInventoryContainer -> container = tracker.getInventoryContainer();
            case CursorContainer -> {
                container = tracker.getHudContainer();
                index = 0;
            }
            case ArmorContainer -> container = tracker.getArmorContainer();
            case OffhandContainer -> {
                container = tracker.getOffhandContainer();
                index = 0;
            }
            case CraftingInputContainer -> container = tracker.getHudContainer();
            case LevelEntityContainer, BarrelContainer, ShulkerBoxContainer -> {
                container = tracker.getCurrentContainer();
                if (container == null) return false;
            }
            default -> {
                return false;
            }
        }
        if (index < 0 || index >= container.size()) return false;
        final BedrockItem item = container.getItem(index);
        if (count == 0) {
            if (item.isEmpty()) return false;
            container.setItem(index, BedrockItem.empty());
            return true;
        }
        if (item.isEmpty()) return false; // nothing predicted there; the server will send the slot itself
        final BedrockItem updated = (BedrockItem) item.copy();
        updated.setAmount(count);
        updated.setNetId(stackId == 0 ? null : stackId);
        container.setItem(index, updated);
        return true;
    }

    // ---- request building -----------------------------------------------------------

    private static final class Request {
        final int id;
        final List<java.util.function.Consumer<PacketWrapper>> actions = new ArrayList<>();

        Request(final int id) {
            this.id = id;
        }

        void craftCreative(final int creativeNetId) {
            this.actions.add(w -> {
                w.write(BedrockTypes.UNSIGNED_VAR_INT, CRAFT_CREATIVE_ID);
                w.write(Types.BYTE, (byte) CRAFT_CREATIVE_ENUM);
                w.write(BedrockTypes.UNSIGNED_VAR_INT, creativeNetId);
                w.write(Types.BYTE, (byte) 1); // number of requested crafts
            });
        }

        /** The item the craft produces, as a network item instance descriptor (no NBT). */
        void craftResults(final String identifier, final int aux, final int count, final int blockRuntimeId) {
            this.actions.add(w -> {
                w.write(BedrockTypes.UNSIGNED_VAR_INT, CRAFT_RESULTS_ID);
                w.write(Types.BYTE, (byte) CRAFT_RESULTS_ENUM);
                w.write(BedrockTypes.UNSIGNED_VAR_INT, 1); // one result item
                w.write(BedrockTypes.UNSIGNED_VAR_INT, 1); // descriptor type: item
                w.write(Types.BYTE, (byte) 1); // descriptor type again
                w.write(BedrockTypes.STRING, identifier);
                w.write(BedrockTypes.VAR_INT, aux); // damage / aux value
                w.write(BedrockTypes.SHORT_LE, (short) count);
                w.write(BedrockTypes.UNSIGNED_VAR_INT, blockRuntimeId);
                final boolean shield = "minecraft:shield".equals(identifier);
                w.write(BedrockTypes.UNSIGNED_VAR_INT, shield ? 18 : 10); // user data length
                w.write(BedrockTypes.SHORT_LE, (short) 0); // no NBT
                w.write(BedrockTypes.INT_LE, 0); // can place on
                w.write(BedrockTypes.INT_LE, 0); // can destroy
                if (shield) w.write(BedrockTypes.LONG_LE, 0L); // blocking ticks
                w.write(Types.BYTE, (byte) 1); // times crafted
            });
        }

        void transfer(final int type, final int count, final SlotInfo from, final SlotInfo to) {
            this.actions.add(w -> {
                header(w, type);
                w.write(Types.BYTE, (byte) count);
                from.write(w);
                to.write(w);
            });
        }

        void swap(final SlotInfo a, final SlotInfo b) {
            this.actions.add(w -> {
                header(w, SWAP);
                a.write(w);
                b.write(w);
            });
        }

        void drop(final int count, final SlotInfo from) {
            this.actions.add(w -> {
                header(w, DROP);
                w.write(Types.BYTE, (byte) count);
                from.write(w);
                w.write(Types.BOOLEAN, false); // randomly
            });
        }

        void destroy(final int count, final SlotInfo from) {
            this.actions.add(w -> {
                header(w, DESTROY);
                w.write(Types.BYTE, (byte) count);
                from.write(w);
            });
        }

        private static void header(final PacketWrapper w, final int type) {
            w.write(BedrockTypes.UNSIGNED_VAR_INT, type);
            w.write(Types.BYTE, (byte) type);
        }
    }

    private record SlotInfo(ContainerEnumName name, int slot, int stackId) {
        void write(final PacketWrapper w) {
            w.write(BedrockTypes.FULL_CONTAINER_NAME, new FullContainerName(this.name, null));
            w.write(Types.BYTE, (byte) this.slot);
            w.write(BedrockTypes.INT_LE, this.stackId); // int LE since protocol 2168 (was a varint)
        }
    }

    private static SlotInfo slotInfo(final Slot slot, final int stackId) {
        return new SlotInfo(slot.name(), slot.index(), stackId);
    }

    /** The item a CraftCreative in the same request produced (its stack id is that request's id). */
    private static SlotInfo slotInfoCreated(final int requestId) {
        return new SlotInfo(ContainerEnumName.CreatedOutputContainer, CREATED_OUTPUT_SLOT, requestId);
    }

    /** Bedrock only accepts creative crafts while the player's inventory screen is open on the server. */
    private static void ensureInventoryOpen(final UserConnection user) {
        final State st = state(user);
        final InventoryTracker tracker = user.get(InventoryTracker.class);
        if (tracker == null || tracker.isAnyScreenOpen()) return; // already open (or a chest is), nothing to do
        synchronized (st) {
            // One open request in flight at a time: a second ContainerOpen while the first is open
            // makes the bridge close every screen.
            if (System.currentTimeMillis() - st.inventoryOpenSentAt < 2000) return;
            st.inventoryOpenSentAt = System.currentTimeMillis();
        }
        final net.raphimc.viabedrock.protocol.storage.EntityTracker entityTracker = user.get(net.raphimc.viabedrock.protocol.storage.EntityTracker.class);
        if (entityTracker == null) return;
        final PacketWrapper interact = PacketWrapper.create(ServerboundBedrockPackets.INTERACT, user);
        interact.write(Types.UNSIGNED_BYTE, (short) net.raphimc.viabedrock.protocol.data.enums.bedrock.generated.InteractPacketPayload_Action.OpenInventory.getValue());
        interact.write(BedrockTypes.UNSIGNED_VAR_LONG, entityTracker.getClientPlayer().runtimeId());
        interact.write(BedrockTypes.OPTIONAL_POSITION_3F, null);
        interact.sendToServer(BedrockProtocol.class);
    }

    private static void send(final UserConnection user, final List<Request> requests) {
        if (Boolean.getBoolean("vpp.creativeOpenInventory") || OPEN_INVENTORY) ensureInventoryOpen(user);
        final PacketWrapper packet = PacketWrapper.create(ServerboundBedrockPackets.ITEM_STACK_REQUEST, user);
        packet.write(BedrockTypes.UNSIGNED_VAR_INT, requests.size());
        for (Request request : requests) {
            packet.write(BedrockTypes.VAR_INT, request.id); // request id
            packet.write(BedrockTypes.UNSIGNED_VAR_INT, request.actions.size());
            for (java.util.function.Consumer<PacketWrapper> action : request.actions) {
                action.accept(packet);
            }
            packet.write(BedrockTypes.UNSIGNED_VAR_INT, 0); // filter strings
            packet.write(BedrockTypes.INT_LE, -1); // text processing origin: none
        }
        packet.sendToServer(BedrockProtocol.class);
    }

    private static int nextId(final State st) {
        synchronized (st) {
            final int id = st.nextRequestId;
            st.nextRequestId -= 2; // Bedrock clients use odd negative ids
            if (st.nextRequestId < -100000) st.nextRequestId = -1;
            return id;
        }
    }

    private static int netId(final BedrockItem item) {
        return item.netId() == null ? 0 : item.netId();
    }

    private static int amount(final Item javaItem) {
        return Math.max(1, Math.min(64, javaItem.amount()));
    }

    /** Java player-inventory window slot -> tracked container slot + its Bedrock container name. */
    private static Slot resolve(final InventoryTracker tracker, final int javaSlot) {
        final Container inventory = tracker.getInventoryContainer();
        if (javaSlot >= 36 && javaSlot <= 44) return new Slot(inventory, javaSlot - 36, ContainerEnumName.HotbarContainer);
        if (javaSlot >= 9 && javaSlot <= 35) return new Slot(inventory, javaSlot, ContainerEnumName.InventoryContainer);
        if (javaSlot >= 5 && javaSlot <= 8) return new Slot(tracker.getArmorContainer(), javaSlot - 5, ContainerEnumName.ArmorContainer);
        return null; // crafting grid, result, offhand: not handled
    }

}
