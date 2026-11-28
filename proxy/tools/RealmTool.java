import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.lenni0451.commons.httpclient.HttpClient;
import net.raphimc.minecraftauth.MinecraftAuth;
import net.raphimc.minecraftauth.bedrock.BedrockAuthManager;
import net.raphimc.minecraftauth.extra.realms.model.RealmsJoinInformation;
import net.raphimc.minecraftauth.extra.realms.model.RealmsServer;
import net.raphimc.minecraftauth.extra.realms.service.impl.BedrockRealmsService;
import net.raphimc.minecraftauth.msa.service.impl.DeviceCodeMsaAuthService;
import net.raphimc.minecraftauth.xbl.model.XblXstsToken;

import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Headless Bedrock Realms helper sharing one sign-in between the RealmBridge mod
 * and the ViaProxy bridge.
 *
 *   java -cp ViaProxy.jar:out RealmTool [status|accept-latest|accept CODE|wake NAME]
 *
 * Tries every cached sign-in first (mod, ViaProxy) and only falls back to a
 * device-code login when none of them can still refresh. Whatever works is
 * written back to both stores.
 */
public final class RealmTool {

    private static final String VERSION = "1.26.60";
    private static final String REALMS = "https://pocket.realms.minecraft.net";
    private static final String BEDROCK_ACCOUNT = "net.raphimc.viaproxy.saves.impl.accounts.BedrockAccount";
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();
    private static final PrintStream OUT = new PrintStream(System.out, true, StandardCharsets.UTF_8);

    private static final Path HOME = Path.of(System.getProperty("user.home"));
    private static final Path MOD_AUTH = HOME.resolve("Library/Application Support/minecraft/config/realmbridge/auth.json");
    private static final Path VIAPROXY_SAVES = HOME.resolve(".bedrock-realm-bridge/saves.json");

    public static void main(final String[] args) throws Exception {
        final HttpClient http = MinecraftAuth.createHttpClient("RealmBridge");
        final BedrockAuthManager auth = signIn(http);
        persist(auth);

        final BedrockRealmsService realms = new BedrockRealmsService(http, VERSION, auth.getRealmsXstsToken());
        final String mode = args.length > 0 ? args[0] : "status";

        if (mode.equals("accept") && args.length > 1) {
            final RealmsServer joined = realms.acceptInvite(args[1]);
            OUT.println("Accepted invite code -> '" + joined.getName() + "'");
        }
        final JsonArray pending = pendingInvites(auth.getRealmsXstsToken().getUpToDate());
        OUT.println("Pending invites: " + pending.size());
        for (final JsonElement invite : pending) {
            final JsonObject i = invite.getAsJsonObject();
            OUT.println("  - " + str(i, "worldName") + " from " + str(i, "worldOwnerName") + " (id " + str(i, "invitationId") + ", " + str(i, "date") + ")");
        }
        if (mode.equals("accept-latest") && pending.size() > 0) {
            JsonObject newest = null;
            for (final JsonElement invite : pending) {
                final JsonObject i = invite.getAsJsonObject();
                if (newest == null || num(i, "date") > num(newest, "date")) newest = i;
            }
            final int code = put(auth.getRealmsXstsToken().getUpToDate(), "/invites/accept/" + str(newest, "invitationId"));
            OUT.println("Accept '" + str(newest, "worldName") + "' -> HTTP " + code);
        }

        final List<RealmsServer> worlds = realms.getWorlds();
        OUT.println("Realms: " + worlds.size());
        for (final RealmsServer w : worlds) {
            OUT.println("  - " + w.getName() + " | id " + w.getId() + " | " + w.getState() + " | version " + w.getActiveVersionOr("?")
                    + " | compatible " + w.isCompatible() + (w.isExpired() ? " | EXPIRED" : ""));
        }

        if (mode.equals("wake") && args.length > 1) {
            final String needle = String.join(" ", List.of(args).subList(1, args.length)).toLowerCase();
            for (final RealmsServer w : worlds) {
                if (w.getName() != null && w.getName().toLowerCase().contains(needle)) {
                    final RealmsJoinInformation join = realms.joinWorld(w);
                    OUT.println("Woke '" + w.getName() + "' -> " + join.getNetworkProtocol() + " " + join.getAddress());
                }
            }
        }
    }

    private static BedrockAuthManager signIn(final HttpClient http) throws Exception {
        for (final Candidate candidate : cachedSignIns()) {
            try {
                final BedrockAuthManager auth = BedrockAuthManager.fromJson(http, VERSION, candidate.json());
                auth.getRealmsXstsToken().getUpToDate();
                OUT.println("Cached sign-in still works: " + candidate.source());
                return auth;
            } catch (Exception e) {
                OUT.println("Cached sign-in dead (" + candidate.source() + "): " + e.getMessage());
            }
        }
        OUT.println("No cached sign-in survived - fresh sign-in needed.");
        final java.util.function.Consumer<net.raphimc.minecraftauth.msa.model.MsaDeviceCode> showCode = code -> {
            OUT.println();
            OUT.println(">>> Open " + code.getVerificationUri() + " and enter code " + code.getUserCode());
            OUT.println(">>> (or open " + code.getDirectVerificationUri() + ")");
        };
        return BedrockAuthManager.create(http, VERSION).login(DeviceCodeMsaAuthService::new, showCode);
    }

    private record Candidate(String source, JsonObject json) {
    }

    private static List<Candidate> cachedSignIns() {
        final List<Candidate> found = new ArrayList<>();
        try {
            if (Files.exists(MOD_AUTH)) {
                found.add(new Candidate("mod auth.json", GSON.fromJson(Files.readString(MOD_AUTH), JsonObject.class)));
            }
        } catch (Exception ignored) {
        }
        try {
            if (Files.exists(VIAPROXY_SAVES)) {
                final JsonObject saves = GSON.fromJson(Files.readString(VIAPROXY_SAVES), JsonObject.class);
                for (final JsonElement e : saves.getAsJsonArray("accountsV4")) {
                    final JsonObject account = e.getAsJsonObject();
                    if (account.has("accountType") && BEDROCK_ACCOUNT.equals(account.get("accountType").getAsString())) {
                        found.add(new Candidate("ViaProxy saves.json", account));
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return found;
    }

    /** Writes the working sign-in to the mod and to ViaProxy (backing both up first). */
    private static void persist(final BedrockAuthManager auth) throws Exception {
        final JsonObject json = BedrockAuthManager.toJson(auth);

        Files.createDirectories(MOD_AUTH.getParent());
        if (Files.exists(MOD_AUTH)) Files.copy(MOD_AUTH, MOD_AUTH.resolveSibling("auth.json.bak"), StandardCopyOption.REPLACE_EXISTING);
        Files.writeString(MOD_AUTH, GSON.toJson(json));

        final JsonObject saves = Files.exists(VIAPROXY_SAVES)
                ? GSON.fromJson(Files.readString(VIAPROXY_SAVES), JsonObject.class) : new JsonObject();
        if (Files.exists(VIAPROXY_SAVES)) Files.copy(VIAPROXY_SAVES, VIAPROXY_SAVES.resolveSibling("saves.json.bak"), StandardCopyOption.REPLACE_EXISTING);
        final JsonArray accounts = saves.has("accountsV4") ? saves.getAsJsonArray("accountsV4") : new JsonArray();
        final JsonObject entry = json.deepCopy();
        entry.addProperty("accountType", BEDROCK_ACCOUNT);
        int index = -1;
        for (int i = 0; i < accounts.size(); i++) {
            final JsonObject a = accounts.get(i).getAsJsonObject();
            if (a.has("accountType") && BEDROCK_ACCOUNT.equals(a.get("accountType").getAsString())) { index = i; break; }
        }
        if (index >= 0) accounts.set(index, entry); else accounts.add(entry);
        saves.add("accountsV4", accounts);
        Files.writeString(VIAPROXY_SAVES, GSON.toJson(saves));
        OUT.println("Sign-in saved for the mod and the bridge.");
    }

    private static JsonArray pendingInvites(final XblXstsToken token) throws Exception {
        final HttpResponse<String> r = send(token, HttpRequest.newBuilder(URI.create(REALMS + "/invites/pending")).GET());
        if (r.statusCode() != 200) {
            OUT.println("(pending invites: HTTP " + r.statusCode() + " " + r.body().substring(0, Math.min(200, r.body().length())) + ")");
            return new JsonArray();
        }
        final JsonObject body = GSON.fromJson(r.body(), JsonObject.class);
        return body != null && body.has("invites") ? body.getAsJsonArray("invites") : new JsonArray();
    }

    private static int put(final XblXstsToken token, final String path) throws Exception {
        return send(token, HttpRequest.newBuilder(URI.create(REALMS + path)).PUT(HttpRequest.BodyPublishers.noBody())).statusCode();
    }

    private static HttpResponse<String> send(final XblXstsToken token, final HttpRequest.Builder request) throws Exception {
        return java.net.http.HttpClient.newHttpClient().send(request
                .header("Authorization", token.getAuthorizationHeader())
                .header("Client-Version", VERSION)
                .header("User-Agent", "MCPE/UWP")
                .header("Accept", "application/json")
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String str(final JsonObject o, final String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "?";
    }

    private static long num(final JsonObject o, final String key) {
        try { return o.get(key).getAsLong(); } catch (Exception e) { return 0; }
    }

}
