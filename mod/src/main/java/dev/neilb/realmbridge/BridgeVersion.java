package dev.neilb.realmbridge;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Opcodes;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipFile;

/**
 * The Bedrock version the installed bridge speaks.
 *
 * Hardcoding it is what broke RealmBridge before: Realms auto-update, the
 * constant went stale, and every Realms call and connection failed. Instead
 * the version is read out of the installed ViaProxy jar (ViaBedrock's
 * ProtocolConstants.BEDROCK_VERSION_NAME) whenever the jar changes.
 */
public final class BridgeVersion {

    /** Used only until a bridge is installed. */
    public static final String FALLBACK = "1.26.60";

    private static volatile String current = FALLBACK;
    private static volatile long readFromModified = -1;

    private BridgeVersion() {
    }

    public static String current() {
        return current;
    }

    /** Re-reads the version if the jar changed since the last read. */
    public static String refresh(final Path viaProxyJar) {
        try {
            if (!Files.exists(viaProxyJar)) return current;
            final long modified = Files.getLastModifiedTime(viaProxyJar).toMillis();
            if (modified == readFromModified) return current;
            final String version = read(viaProxyJar);
            if (version != null) {
                current = version;
                readFromModified = modified;
                RealmBridgeCore.LOGGER.info("Bridge speaks Bedrock {}", version);
            }
        } catch (Exception e) {
            RealmBridgeCore.LOGGER.warn("Could not read the bridge's Bedrock version, assuming {}", current, e);
        }
        return current;
    }

    /** Reads BEDROCK_VERSION_NAME from a ViaProxy jar, or null if it isn't there. */
    public static String read(final Path viaProxyJar) throws Exception {
        try (ZipFile zip = new ZipFile(viaProxyJar.toFile())) {
            final var entry = zip.getEntry("net/raphimc/viabedrock/protocol/data/ProtocolConstants.class");
            if (entry == null) return null;
            final String[] found = {null};
            new ClassReader(zip.getInputStream(entry).readAllBytes()).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public FieldVisitor visitField(final int access, final String name, final String descriptor,
                                               final String signature, final Object value) {
                    if ("BEDROCK_VERSION_NAME".equals(name) && value instanceof String version) {
                        found[0] = version;
                    }
                    return null;
                }
            }, ClassReader.SKIP_CODE);
            return found[0];
        }
    }

    /**
     * True if {@code realm} needs a newer bridge than {@code bridge}. Hotfixes
     * (1.26.61, 1.26.62) share the protocol of their x0 release, so the last
     * component is compared in steps of ten.
     */
    public static boolean needsNewerBridge(final String realm, final String bridge) {
        final int[] r = parse(realm);
        final int[] b = parse(bridge);
        if (r == null || b == null) return false;
        for (int i = 0; i < 3; i++) {
            if (r[i] != b[i]) return r[i] > b[i];
        }
        return false;
    }

    private static int[] parse(final String version) {
        if (version == null) return null;
        final String[] parts = version.trim().split("\\.");
        if (parts.length < 3) return null;
        try {
            return new int[]{Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2].replaceAll("\\D.*", "")) / 10};
        } catch (NumberFormatException e) {
            return null;
        }
    }

}
