package dev.elemore.vulkrow.lod;

import dev.elemore.vulkrow.lod.config.LodConfig;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.function.BooleanSupplier;

/**
 * Distant Terrain lifecycle. Owns the one question "is the feature running": it is not until
 * the renderer is built ({@link #BACKEND_BUILT}); it is also off while the Vista mod is installed (two writers
 * on one store would corrupt it) and while {@code lod.enabled} is false. Off means no thread, no GPU object and no hook:
 * nothing else in Vulkrow calls into this package yet except {@link #init()} (one log line) and the settings rows.
 */
public final class LodFeature {
    private static final Logger LOGGER = LogManager.getLogger("Vulkrow");

    /** the renderer is built (lod/render). The feature still needs {@code lod.enabled} (default off until passes). */
    public static final boolean BACKEND_BUILT = true;

    /** Client side only (set by {@link #init}): installs / removes the renderer's frame hooks when {@link #active()} changes. */
    private static volatile java.util.function.Consumer<Boolean> clientHooks;
    private static volatile Runnable packReload;
    /**
     * run when the feature turns on after init (a switch in game): starts the integrated server's half if the open
     * world was joined with it off (client: {@code LodHost.startIntegratedServerHalf}; tests: a counter).
     */
    static volatile Runnable serverHalf;
    private static volatile boolean initDone;

    /** Test seam: whether the Vista mod is loaded. */
    static BooleanSupplier vistaProbe = LodFeature::fabricHasVista;

    private static volatile String offReason = "Distant Terrain is not built yet";
    private static volatile boolean active;

    private LodFeature() {}

    /** Called once from the client initializer after the config is loaded. Never throws, creates nothing. */
    public static void init() {
        try {
            clientHooks = on -> {
                if (on) dev.elemore.vulkrow.lod.render.LodHost.install();
                else dev.elemore.vulkrow.lod.render.LodHost.uninstall();
            };
            // a running shader pack chose its LOD programs and macros (DISTANT_HORIZONS / VISTA) at load from
            // active(); a switch in game reloads it so they follow (a DH pack fogs with dhRenderDistance only with them)
            packReload = dev.elemore.vulkrow.lod.render.LodHost::reloadRunningPack;
            serverHalf = dev.elemore.vulkrow.lod.render.LodHost::startIntegratedServerHalf;
            refresh();
            LOGGER.info("Distant Terrain: {}", active ? "on" : "off (" + offReason + ")");
            initDone = true;
        } catch (Throwable t) {
            active = false;
            offReason = "init failed: " + t;
            LOGGER.warn("Distant Terrain: off (init failed: {})", t.toString());
        }
    }

    /** Recomputes {@link #active()} and {@link #offReason()} from the current settings. */
    public static void refresh() {
        String why;
        if (vistaPresent()) why = "the Vista mod is installed";
        else if (!LodConfig.INSTANCE.enabled) why = "turned off in the settings";
        else if (!BACKEND_BUILT) why = "Distant Terrain is not built yet";
        else why = null;
        offReason = why;
        boolean was = active;
        active = why == null;
        var hooks = clientHooks;
        if (hooks != null && (active != was || active)) {
            try {
                hooks.accept(active);
            } catch (Throwable t) {
                active = false;
                offReason = "renderer hooks failed: " + t;
                LOGGER.warn("Distant Terrain: off ({})", offReason);
            }
        }
        if (initDone && active != was) {
            // a switch in game logs the same line as init (scenes wait for "Distant Terrain: on" since launch)
            LOGGER.info("Distant Terrain: {} (switched in game)", active ? "on" : "off (" + offReason + ")");
        }
        var half = serverHalf;
        if (half != null && active && !was) {
            try {
                half.run();
            } catch (Throwable t) { // the renderer keeps waiting for a store; the next world join starts the half as before
                LOGGER.warn("Distant Terrain: could not start the server half in game: {}", t.toString());
            }
        }
        var reload = packReload;
        if (reload != null && active != was) {
            try {
                reload.run();
            } catch (Throwable t) { // the pack keeps its old LOD programs until the next reload; LODs themselves are unaffected
                LOGGER.warn("Distant Terrain: shader pack reload after the switch failed: {}", t.toString());
            }
        }
    }

    /** True when LOD threads and rendering may run. A plain volatile read. */
    public static boolean active() { return active; }

    /** Why the feature is not running (null when it is). */
    public static String offReason() { return offReason; }

    public static boolean vistaPresent() {
        try {
            return vistaProbe.getAsBoolean();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Lang key of the reason every settings row is greyed, or null when the rows can be edited. Vista wins over "not built yet". */
    public static String rowsReasonKey() {
        if (vistaPresent()) return "vulkrow.lod.reason.vista";
        if (!BACKEND_BUILT) return "vulkrow.lod.reason.notBuilt";
        return null;
    }

    private static boolean fabricHasVista() {
        return net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("vista");
    }

    public static boolean tempestInstalled() {
        try {
            return net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("tempest");
        } catch (Throwable t) {
            return false;
        }
    }
}
