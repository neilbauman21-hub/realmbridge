package dev.neilb.realmbridge;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.raphimc.minecraftauth.extra.realms.model.RealmsJoinInformation;
import net.raphimc.minecraftauth.extra.realms.model.RealmsServer;

import java.util.function.Consumer;

/**
 * The join sequence, shared by the screen and the chat commands.
 *
 * A realm that was asleep answers the Realms API before its host has registered
 * with the NetherNet signaling service, and connecting in that window fails with
 * SIGNAL_CONNECT_ERROR. So the address is polled until it settles, and a failed
 * connection is retried automatically a couple of times.
 */
public final class JoinFlow {

    private static final int MAX_ATTEMPTS = 2;
    private static final long RETRY_BACKOFF_MS = 15_000;
    private static final long RETRY_WINDOW_MS = 120_000;

    private static volatile RealmsServer realm;
    private static volatile Screen parentScreen;
    private static volatile long attemptedAt;
    private static volatile int attempt;

    private JoinFlow() {
    }

    public static void start(final RealmBridgeCore core, final RealmsServer target,
                             final Screen parent, final Consumer<String> status) {
        realm = target;
        parentScreen = parent;
        attempt = 1;
        run(core, status);
    }

    private static void run(final RealmBridgeCore core, final Consumer<String> status) {
        final RealmsServer target = realm;
        core.async(() -> {
            core.runner().ensureInstalled(status);
            final String realmVersion = target.getActiveVersionOr(null);
            if (BridgeVersion.needsNewerBridge(realmVersion, BridgeVersion.current())) {
                status.accept("Realm runs Bedrock " + realmVersion + ", updating the bridge...");
                final String now = core.runner().updateBridge(status);
                if (BridgeVersion.needsNewerBridge(realmVersion, now)) {
                    throw new IllegalStateException("this realm runs Bedrock " + realmVersion
                            + " but the newest bridge only speaks " + now + " - a RealmBridge update is needed");
                }
            }
            status.accept("Waking '" + target.getName() + "'"
                    + (attempt > 1 ? " (attempt " + attempt + ")" : "") + "...");
            final RealmsJoinInformation join = awaitStableJoin(core, target, status);
            // after the Realms calls, so the bridge gets the just-refreshed tokens
            final int accountIndex = core.runner().ensureAccount(core.auth().serialized());
            core.runner().setRealmFilter(target.getName());
            status.accept("Starting bridge...");
            core.runner().start(join.getAddress(),
                    RealmsJoinInformation.PROTOCOL_NETHERNET_JSONRPC.equals(join.getNetworkProtocol()), accountIndex);
            attemptedAt = System.currentTimeMillis();

            final Minecraft minecraft = Minecraft.getInstance();
            minecraft.execute(() -> ConnectScreen.startConnecting(
                    parentScreen, minecraft,
                    ServerAddress.parseString(ViaProxyRunner.BIND),
                    new ServerData(target.getName() + " (Bedrock)", ViaProxyRunner.BIND, ServerData.Type.OTHER),
                    false, null));
        }, e -> status.accept(isNetworkError(e)
                ? "Can't reach Minecraft's servers - check your wifi and try again."
                : "Failed: " + rootMessage(e)));
    }

    /** Polls the Realms API until the session address stops changing. */
    private static RealmsJoinInformation awaitStableJoin(final RealmBridgeCore core, final RealmsServer target,
                                                        final Consumer<String> status) throws Exception {
        RealmsJoinInformation join = withNetRetry(() -> core.realms().joinWorld(target), status);
        for (int poll = 0; poll < 6; poll++) {
            Thread.sleep(2500);
            final RealmsJoinInformation next = withNetRetry(() -> core.realms().joinWorld(target), status);
            if (next.getAddress().equals(join.getAddress())) {
                return next; // the realm session has settled
            }
            join = next;
            status.accept("Waiting for the realm to finish starting...");
        }
        return join;
    }

    private static final long[] NET_BACKOFF_MS = {2000, 4000, 8000};

    /** Runs a network call, riding out short wifi drops instead of failing the join. */
    static <T> T withNetRetry(final java.util.concurrent.Callable<T> call, final Consumer<String> status) throws Exception {
        for (int tryNo = 0; ; tryNo++) {
            try {
                return call.call();
            } catch (Exception e) {
                if (!isNetworkError(e) || tryNo >= NET_BACKOFF_MS.length) throw e;
                RealmBridgeCore.LOGGER.warn("Network error ({}), retrying in {} ms", rootMessage(e), NET_BACKOFF_MS[tryNo]);
                status.accept("Connection is slow, retrying (" + (tryNo + 2) + "/" + (NET_BACKOFF_MS.length + 1) + ")...");
                Thread.sleep(NET_BACKOFF_MS[tryNo]);
            }
        }
    }

    static boolean isNetworkError(Throwable e) {
        for (; e != null; e = e.getCause()) {
            if (e instanceof java.net.http.HttpTimeoutException || e instanceof java.net.ConnectException
                    || e instanceof java.net.UnknownHostException || e instanceof java.net.SocketTimeoutException
                    || e instanceof java.net.NoRouteToHostException || e instanceof java.nio.channels.UnresolvedAddressException
                    || (e instanceof java.io.IOException && String.valueOf(e.getMessage()).contains("Connection reset"))) {
                return true;
            }
        }
        return false;
    }

    /** Called when a disconnect screen appears; retries a failed realm connection. */
    public static boolean retryIfOurs(final RealmBridgeCore core) {
        if (realm == null || attempt >= MAX_ATTEMPTS) return false;
        if (System.currentTimeMillis() - attemptedAt > RETRY_WINDOW_MS) return false;
        attempt++;
        RealmBridgeCore.LOGGER.info("Realm connection failed, retrying ({}/{}) after a short wait",
                attempt, MAX_ATTEMPTS);
        core.async(() -> {
            // Back off: hammering a realm that just refused us makes it refuse harder.
            Thread.sleep(RETRY_BACKOFF_MS);
            run(core, message -> RealmBridgeCore.LOGGER.info("[RealmBridge] {}", message));
        }, e -> RealmBridgeCore.LOGGER.warn("Retry failed", e));
        return true;
    }

    /** Stops the retry logic from firing for unrelated disconnects. */
    public static void clear() {
        realm = null;
    }

    private static String rootMessage(Throwable e) {
        while (e.getCause() != null) e = e.getCause();
        final String message = e.getMessage();
        return message == null ? e.getClass().getSimpleName() : message;
    }

}
