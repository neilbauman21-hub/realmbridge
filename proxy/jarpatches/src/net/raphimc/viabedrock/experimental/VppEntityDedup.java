package net.raphimc.viabedrock.experimental;

import com.viaversion.viaversion.api.minecraft.entitydata.EntityData;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;

/**
 * ViaProxyPlus: Bedrock servers resend unchanged actor data constantly (measured: 96% of
 * ~3300 entity data packets/s were byte-identical repeats). Each one costs the Java client a
 * main-thread update, so drop fields whose value is what the client already has.
 */
public final class VppEntityDedup {

    private static final Map<Object, Map<Integer, Object>> SENT = Collections.synchronizedMap(new WeakHashMap<>());

    private VppEntityDedup() {
    }

    /** Remembers what was sent to the client for this entity (spawn paths). */
    public static void record(final Object entity, final List<EntityData> data) {
        final Map<Integer, Object> sent = SENT.computeIfAbsent(entity, e -> new HashMap<>());
        synchronized (sent) {
            for (EntityData d : data) {
                sent.put(d.id(), comparable(d));
            }
        }
    }

    /** Returns only the fields that changed since the last send, and records them. */
    public static List<EntityData> changed(final Object entity, final List<EntityData> data) {
        final Map<Integer, Object> sent = SENT.computeIfAbsent(entity, e -> new HashMap<>());
        final List<EntityData> out = new ArrayList<>(data.size());
        synchronized (sent) {
            for (EntityData d : data) {
                final Object value = comparable(d);
                final Object previous = sent.get(d.id());
                if (previous != null && value != null && previous.equals(value)) continue;
                sent.put(d.id(), value);
                out.add(d);
            }
        }
        return out;
    }

    // Only types with real value equality are compared; anything else always counts as changed.
    private static Object comparable(final EntityData d) {
        final Object v = d.getValue();
        if (v == null || v instanceof Number || v instanceof Boolean || v instanceof String || v instanceof Enum<?>
                || v instanceof java.util.Optional<?> || v instanceof java.util.UUID || v instanceof com.viaversion.viaversion.api.minecraft.BlockPosition) {
            return List.of(Objects.toString(d.dataType()), Objects.requireNonNullElse(v, "null"));
        }
        return null;
    }

}
