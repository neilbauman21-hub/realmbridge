package dev.neilb.realmbridge;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.function.Consumer;

/**
 * Manages the headless ViaProxy bridge. Fully self-bootstrapping: downloads
 * the patched ViaProxy + ViaProxyPlus plugin from the RealmBridge release if
 * missing, preseeds config, and injects the mod's Microsoft sign-in as the
 * ViaProxy account (no ViaProxy GUI, ever).
 */
public final class ViaProxyRunner {

    public static final String BIND = "127.0.0.1:25568";
    private static final String RELEASE_BASE = "https://github.com/neilbauman21-hub/realmbridge/releases/latest/download/";
    private static final String BEDROCK_ACCOUNT_TYPE = "net.raphimc.viaproxy.saves.impl.accounts.BedrockAccount";
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private final Path installDir = Path.of(System.getProperty("user.home"), ".bedrock-realm-bridge");
    private volatile Process process;
    private volatile String currentTarget;

    public boolean isRunning() {
        final Process p = this.process;
        return p != null && p.isAlive();
    }

    /** Persist the realm-name filter for the ViaProxyPlus auto-refresh plugin. */
    public void setRealmFilter(final String realmName) throws IOException {
        final Path filter = this.installDir.resolve("plugins").resolve("ViaProxyPlus").resolve("realm.txt");
        Files.createDirectories(filter.getParent());
        Files.writeString(filter, realmName, StandardCharsets.UTF_8);
    }

    /** Downloads the bridge components from the RealmBridge release if missing. */
    public void ensureInstalled(final Consumer<String> status) throws Exception {
        Files.createDirectories(this.installDir.resolve("plugins"));
        final Path jar = this.installDir.resolve("ViaProxy.jar");
        if (!Files.exists(jar)) {
            status.accept("Downloading bridge (~45 MB, one time)...");
            this.download(RELEASE_BASE + "ViaProxy-patched.jar", jar);
        }
        final Path plugin = this.installDir.resolve("plugins").resolve("ViaProxyPlus.jar");
        if (!Files.exists(plugin)) {
            status.accept("Downloading bridge plugin...");
            this.download(RELEASE_BASE + "ViaProxyPlus.jar", plugin);
        }
        BridgeVersion.refresh(jar);
        final Path vbConfig = this.installDir.resolve("viabedrock.yml");
        if (!Files.exists(vbConfig)) {
            Files.writeString(vbConfig, "enable-experimental-features: true\n", StandardCharsets.UTF_8);
        }
    }

    /**
     * Writes the mod's current sign-in into ViaProxy's account store, replacing
     * any older Bedrock account, so the bridge always authenticates with the
     * freshest tokens. Returns the 0-based account index
     * (ViaProxy's --minecraft-account-index is 0-indexed).
     */
    public int ensureAccount(final JsonObject serializedAuth) throws IOException {
        if (serializedAuth == null) {
            throw new IllegalStateException("Not signed in");
        }
        final Path savesFile = this.installDir.resolve("saves.json");
        final JsonObject root = Files.exists(savesFile)
                ? GSON.fromJson(Files.readString(savesFile, StandardCharsets.UTF_8), JsonObject.class)
                : new JsonObject();
        final JsonArray accounts = root.has("accountsV4") ? root.getAsJsonArray("accountsV4") : new JsonArray();
        final JsonObject entry = serializedAuth.deepCopy();
        entry.addProperty("accountType", BEDROCK_ACCOUNT_TYPE);

        int index = -1;
        for (int i = 0; i < accounts.size(); i++) {
            final JsonObject account = accounts.get(i).getAsJsonObject();
            if (BEDROCK_ACCOUNT_TYPE.equals(account.has("accountType") ? account.get("accountType").getAsString() : "")) {
                index = i;
                break;
            }
        }
        if (index >= 0) {
            accounts.set(index, entry);
        } else {
            accounts.add(entry);
            index = accounts.size() - 1;
        }
        root.add("accountsV4", accounts);
        if (Files.exists(savesFile)) {
            Files.copy(savesFile, savesFile.resolveSibling("saves.json.bak"), StandardCopyOption.REPLACE_EXISTING);
        }
        Files.writeString(savesFile, GSON.toJson(root), StandardCharsets.UTF_8);
        return index;
    }

    /** Launches ViaProxy cli (blocking until the port is up; call off-thread). */
    public synchronized void start(final String netherNetAddress, final boolean jsonRpc, final int accountIndex) throws Exception {
        if (this.isRunning() && netherNetAddress.equals(this.currentTarget)) {
            // Already bridging this exact realm session: reuse it. Respawning would
            // abandon the established signaling session, and the realm host starts
            // refusing connections (CONNECTERROR) when those pile up.
            RealmBridgeCore.LOGGER.info("Reusing the running bridge for {}", netherNetAddress);
            return;
        }
        if (this.isRunning()) {
            this.stop(); // different realm session - restart cleanly
            Thread.sleep(1000); // let it close its signaling session
        }
        // A bridge from a previous game session may still hold the port with a
        // dead realm target; it would make us report ready while joins time out.
        try (Socket probe = new Socket()) {
            probe.connect(new InetSocketAddress("127.0.0.1", 25568), 300);
            RealmBridgeCore.LOGGER.warn("Stale bridge holding {} - terminating it", BIND);
            killPortListeners();
            Thread.sleep(500);
        } catch (IOException ignored) {
            // port free - the normal case
        }
        final String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Files.createDirectories(this.installDir.resolve("logs"));
        final ProcessBuilder builder = new ProcessBuilder(
                javaBin, "-jar", this.installDir.resolve("ViaProxy.jar").toString(), "cli",
                "--bind-address", BIND,
                "--backend-address", (jsonRpc ? "nethernet-xbox-json-rpc://" : "nethernet-xbox://") + netherNetAddress,
                "--backend-version", "Bedrock " + BridgeVersion.current(),
                "--auth-method", "ACCOUNT",
                "--minecraft-account-index", String.valueOf(accountIndex));
        builder.directory(this.installDir.toFile());
        builder.redirectOutput(this.installDir.resolve("logs").resolve("realmbridge-viaproxy.log").toFile());
        builder.redirectErrorStream(true);
        this.process = builder.start();
        this.currentTarget = netherNetAddress;

        final long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            if (!this.process.isAlive()) {
                throw new IllegalStateException("ViaProxy exited with code " + this.process.exitValue()
                        + " (see logs/realmbridge-viaproxy.log)");
            }
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", 25568), 500);
                return;
            } catch (IOException ignored) {
                Thread.sleep(500);
            }
        }
        this.stop();
        throw new IllegalStateException("ViaProxy did not open " + BIND + " within 60s");
    }

    /**
     * Terminates processes *listening* on the bridge port. Only listeners are
     * considered: the game client also holds a socket to this port while it is
     * connected, and killing that kills Minecraft itself. Our own process is
     * skipped as a second safety net.
     */
    private static void killPortListeners() {
        if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
            return; // lsof is unix-only; a stale bridge is reported instead
        }
        try {
            final Process lsof = new ProcessBuilder("sh", "-c", "lsof -ti tcp:25568 -sTCP:LISTEN").start();
            final String output = new String(lsof.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            lsof.waitFor();
            final long ownPid = ProcessHandle.current().pid();
            for (final String token : output.split("\\s+")) {
                if (token.isBlank()) continue;
                final long pid;
                try {
                    pid = Long.parseLong(token.trim());
                } catch (NumberFormatException ignored) {
                    continue;
                }
                if (pid == ownPid) continue; // never the game
                ProcessHandle.of(pid).ifPresent(handle -> {
                    RealmBridgeCore.LOGGER.info("Terminating stale bridge process {}", pid);
                    handle.destroyForcibly();
                });
            }
        } catch (Exception e) {
            RealmBridgeCore.LOGGER.warn("Could not clean up the stale bridge", e);
        }
    }

    public synchronized void stop() {
        final Process p = this.process;
        if (p != null) {
            p.destroy(); // SIGTERM: lets it close the signaling session cleanly
            this.process = null;
            this.currentTarget = null;
        }
    }

    /**
     * Fetches the newest bridge from the latest RealmBridge release and swaps it
     * in only if it speaks a newer Bedrock version (never downgrades). The old jar
     * is kept as ViaProxy.jar.prev. Returns the version now installed.
     */
    public synchronized String updateBridge(final Consumer<String> status) throws Exception {
        final Path jar = this.installDir.resolve("ViaProxy.jar");
        final Path candidate = this.installDir.resolve("ViaProxy.jar.update");
        status.accept("Downloading a newer bridge...");
        this.download(RELEASE_BASE + "ViaProxy-patched.jar", candidate);
        final String offered = BridgeVersion.read(candidate);
        if (offered == null || !BridgeVersion.needsNewerBridge(offered, BridgeVersion.current())) {
            Files.deleteIfExists(candidate);
            return BridgeVersion.current(); // the release isn't newer than what we have
        }
        this.stop();
        if (Files.exists(jar)) {
            Files.move(jar, this.installDir.resolve("ViaProxy.jar.prev"), StandardCopyOption.REPLACE_EXISTING);
        }
        Files.move(candidate, jar, StandardCopyOption.REPLACE_EXISTING);
        final Path plugin = this.installDir.resolve("plugins").resolve("ViaProxyPlus.jar");
        this.download(RELEASE_BASE + "ViaProxyPlus.jar", plugin);
        return BridgeVersion.refresh(jar);
    }

    private void download(final String url, final Path target) throws Exception {
        final HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.ALWAYS).build();
        final HttpResponse<InputStream> response = client.send(
                HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            throw new IOException("Download failed (" + response.statusCode() + "): " + url);
        }
        final Path tmp = target.resolveSibling(target.getFileName() + ".part");
        try (InputStream in = response.body()) {
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
        }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
    }

}
