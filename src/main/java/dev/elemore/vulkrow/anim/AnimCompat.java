// SPDX-License-Identifier: LGPL-3.0-only
package dev.elemore.vulkrow.anim;

import dev.elemore.vulkrow.config.VulkrowOptions;
import net.fabricmc.loader.api.FabricLoader;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * decisions about other pack mods that draw the same blocks. Pure functions first (tested without the game), the
 * loader / file lookups last.
 */
public final class AnimCompat {
    private AnimCompat() {}

    public static final String IMMERSIVE_WINDS_ID = "immersivewind";
    private static final Pattern SWAY = Pattern.compile("\"enableSwayingLanterns\"\\s*:\\s*true");

    /**
     * enhancedblockentities draws chest lids (through LidBlockEntity.getOpenNess, i.e. the ChestLidController the chest hook
     * eases, so the hook works with it), and shulker lids and bells from its own override at BlockEntityRenderDispatcher.render
     * (the renderer-side hooks never run, so they are skipped).
     */
    /** lang key of the note the Animations tab shows when another mod takes over, or null. FWA wins over EBE. */
    public static String noteKey(boolean fwaLoaded, boolean ebeLoaded) {
        if (fwaLoaded) return "vulkrow.anim.note.fwa";
        if (ebeLoaded) return "vulkrow.anim.note.ebe";
        return null;
    }

    public static boolean ebeBypasses(AnimKind kind) {
        return kind == AnimKind.SHULKER || kind == AnimKind.BELL;
    }

    /** immersive winds' config text: are its swaying lanterns (a block entity renderer for vanilla lanterns) enabled? */
    public static boolean swayingLanternsOn(String json) {
        return json != null && SWAY.matcher(json).find();
    }

    /** Our lantern layer would draw every hanging lantern a second time. */
    public static boolean yieldLantern(boolean immersiveWindsLoaded, boolean swayingOn) {
        return immersiveWindsLoaded && swayingOn;
    }

    private static volatile Boolean lanternYield;

    /** True when lanterns must stay with immersive winds. Read once per resource reload ({@link #reset}). */
    public static boolean lanternYields() {
        Boolean v = lanternYield;
        if (v == null) {
            boolean on = false;
            try {
                if (FabricLoader.getInstance().isModLoaded(IMMERSIVE_WINDS_ID)) {
                    Path f = FabricLoader.getInstance().getConfigDir().resolve("immersivewind.json");
                    on = yieldLantern(true, Files.isRegularFile(f) && swayingLanternsOn(Files.readString(f)));
                    if (on) VulkrowOptions.LOGGER.info("immersive winds swaying lanterns are on: Vulkrow's lantern animation stays off for those blocks.");
                }
            } catch (Throwable t) { on = false; }
            lanternYield = v = on;
        }
        return v;
    }

    public static void reset() { lanternYield = null; }
}
