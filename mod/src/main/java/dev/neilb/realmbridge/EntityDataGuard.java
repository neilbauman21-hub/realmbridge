package dev.neilb.realmbridge;

import net.minecraft.network.syncher.SyncedDataHolder;
import net.minecraft.network.syncher.SynchedEntityData;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Drops entity data values the client can't apply (see SynchedEntityDataMixin). */
public final class EntityDataGuard {

    private static final Set<String> REPORTED = ConcurrentHashMap.newKeySet();

    private EntityDataGuard() {
    }

    public static List<SynchedEntityData.DataValue<?>> filter(final SyncedDataHolder entity,
                                                             final SynchedEntityData.DataItem<?>[] items,
                                                             final List<SynchedEntityData.DataValue<?>> values) {
        try {
            List<SynchedEntityData.DataValue<?>> kept = null;
            for (int i = 0; i < values.size(); i++) {
                final SynchedEntityData.DataValue<?> value = values.get(i);
                final int id = value.id();
                final SynchedEntityData.DataItem<?> item = id >= 0 && id < items.length ? items[id] : null;
                final boolean ok = item != null && Objects.equals(value.serializer(), item.getAccessor().serializer());
                if (!ok) {
                    if (kept == null) kept = new ArrayList<>(values.subList(0, i));
                    final String who = entity == null ? "?" : entity.getClass().getSimpleName();
                    if (REPORTED.add(who + "#" + id)) {
                        RealmBridgeCore.LOGGER.warn("Skipped entity data field {} on {} with the wrong type (server sent {}) instead of disconnecting",
                                id, who, value.value() == null ? "null" : value.value().getClass().getSimpleName());
                    }
                } else if (kept != null) {
                    kept.add(value);
                }
            }
            return kept == null ? values : kept;
        } catch (Throwable t) {
            return values; // never make things worse than vanilla
        }
    }

}
