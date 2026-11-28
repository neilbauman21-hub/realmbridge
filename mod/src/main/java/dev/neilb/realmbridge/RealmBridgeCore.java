package dev.neilb.realmbridge;

import net.raphimc.minecraftauth.extra.realms.service.impl.BedrockRealmsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** Shared services: auth, bridge process, background worker. */
public final class RealmBridgeCore {

    public static final Logger LOGGER = LoggerFactory.getLogger("realmbridge");

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "RealmBridge-Worker");
        t.setDaemon(true);
        return t;
    });
    private final BridgeAuth auth = new BridgeAuth();
    private final ViaProxyRunner runner = new ViaProxyRunner();

    {
        Runtime.getRuntime().addShutdownHook(new Thread(this.runner::stop, "RealmBridge-Shutdown"));
    }

    public BridgeAuth auth() {
        return this.auth;
    }

    public ViaProxyRunner runner() {
        return this.runner;
    }

    /** Receives device codes when a (re-)sign-in is needed; the open screen swaps in its own. */
    private volatile java.util.function.Consumer<net.raphimc.minecraftauth.msa.model.MsaDeviceCode> deviceCodeHandler =
            code -> LOGGER.info("Sign in at {} with code {}", code.getVerificationUri(), code.getUserCode());

    public void setDeviceCodeHandler(final java.util.function.Consumer<net.raphimc.minecraftauth.msa.model.MsaDeviceCode> handler) {
        this.deviceCodeHandler = handler;
    }

    /** Realms service; runs the device-code flow if not signed in or expired (call off-thread). */
    public BedrockRealmsService realms() throws Exception {
        return this.auth.realmsService(code -> this.deviceCodeHandler.accept(code));
    }

    /** A realm invite waiting on this account (sent to the gamertag or via a link). */
    public record PendingInvite(String id, String worldName, String owner, long date) {
    }

    private static final String REALMS_API = "https://pocket.realms.minecraft.net";

    /** Pending realm invites, newest first. MinecraftAuth doesn't wrap this endpoint. */
    public java.util.List<PendingInvite> pendingInvites() throws Exception {
        final java.net.http.HttpResponse<String> response = this.realmsRequest("/invites/pending",
                java.net.http.HttpRequest.newBuilder().GET());
        if (response.statusCode() != 200) {
            LOGGER.warn("Pending invites: HTTP {}", response.statusCode());
            return java.util.List.of();
        }
        final com.google.gson.JsonObject body = new com.google.gson.Gson().fromJson(response.body(), com.google.gson.JsonObject.class);
        final java.util.List<PendingInvite> invites = new java.util.ArrayList<>();
        if (body != null && body.has("invites")) {
            for (final com.google.gson.JsonElement element : body.getAsJsonArray("invites")) {
                final com.google.gson.JsonObject invite = element.getAsJsonObject();
                invites.add(new PendingInvite(text(invite, "invitationId"), text(invite, "worldName"),
                        text(invite, "worldOwnerName"), invite.has("date") ? invite.get("date").getAsLong() : 0));
            }
        }
        invites.sort((a, b) -> Long.compare(b.date(), a.date()));
        return invites;
    }

    public void acceptPendingInvite(final PendingInvite invite) throws Exception {
        final java.net.http.HttpResponse<String> response = this.realmsRequest("/invites/accept/" + invite.id(),
                java.net.http.HttpRequest.newBuilder().PUT(java.net.http.HttpRequest.BodyPublishers.noBody()));
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException("accepting the invite failed (HTTP " + response.statusCode() + ")");
        }
    }

    private java.net.http.HttpResponse<String> realmsRequest(final String path, final java.net.http.HttpRequest.Builder builder) throws Exception {
        final net.raphimc.minecraftauth.xbl.model.XblXstsToken token = this.auth.realmsToken(code -> this.deviceCodeHandler.accept(code));
        return java.net.http.HttpClient.newHttpClient().send(builder
                .uri(java.net.URI.create(REALMS_API + path))
                .header("Authorization", token.getAuthorizationHeader())
                .header("Client-Version", BridgeVersion.current())
                .header("User-Agent", "MCPE/UWP")
                .header("Accept", "application/json")
                .build(), java.net.http.HttpResponse.BodyHandlers.ofString());
    }

    private static String text(final com.google.gson.JsonObject o, final String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "?";
    }

    public void async(final ThrowingRunnable task, final Consumer<Throwable> onError) {
        this.worker.submit(() -> {
            try {
                task.run();
            } catch (Throwable e) {
                LOGGER.error("RealmBridge task failed", e);
                onError.accept(e);
            }
        });
    }

    @FunctionalInterface
    public interface ThrowingRunnable {
        void run() throws Exception;
    }

}
