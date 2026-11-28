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
