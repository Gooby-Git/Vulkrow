package dev.elemore.vulkrow.shaderpack.runtime;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pack mode decisions (runtime). FULL mode needs the 36-byte section vertex format: {@link #FULL} is the
 * format the sections are meshed in NOW. It starts from {@link #decideFull} (properties + vulkrow.json) and changes at
 * runtime through dev.elemore.vulkrow.render.TerrainFormatSwitch when a pack goes on / off, the mode switch
 * ({@code vulkrow.pack.mode}) changes or the tier changes ({@link #wantFull}). Without a pack nothing here changes anything:
 * the format stays the 16-byte compressed one and the mesher never touches the pack classes.
 */
public final class PackStartup {

    /**
     * not with the Look RAY_TRACED: RT reads the 16-byte terrain arena in place as its
     * BLAS input, and the pack path stays off then anyway.
     */
    public static volatile boolean FULL = decideFull(System.getProperty(PackSwitches.ENABLED), System.getProperty(PackSwitches.MODE),
            configWantsPack(), rayTracedLook());

    /**
     * {@code vulkrow.pack.mode} set at runtime: "post" or "full" override the
     * {@code -Dvulkrow.pack.mode} property, "auto" (or never set) leaves it to the property and the Iris rule.
     */
    public static volatile String modeOverride;

    /**
     * the format a running session wants: {@code packRunning} = the pack path is on and its pack loaded. As
     * {@link #decideFull} (the RT look never, {@code -Dvulkrow.pack.enabled=true} alone stays post for debug launches), with
     * the runtime mode winning over the property.
     */
    public static boolean wantFull(String enabledProp, String modeProp, String modeOverride, boolean packRunning, boolean rayTraced) {
        String mode = "post".equals(modeOverride) || "full".equals(modeOverride) ? modeOverride : modeProp;
        return packRunning && decideFull(enabledProp, mode, true, rayTraced);
    }

    /** {@link #wantFull} for the running game */
    public static boolean wantFullNow(boolean packRunning) {
        return wantFull(System.getProperty(PackSwitches.ENABLED), System.getProperty(PackSwitches.MODE), modeOverride, packRunning, rayTracedLook());
    }

    /**
     * FULL is how Iris runs a pack (the pack's own shadow and gbuffers programs draw the world); post mode (the
     * pack's deferred/composite/final over Vulkrow's raster picture) leaves Complementary with "barely any effects": no
     * terrain lighting, no shadows, no materials. So a pack chosen in Vulkrow's options (vulkrow.json at level GLSL) starts
     * FULL. {@code -Dvulkrow.pack.mode=post} keeps the old post-only path; {@code -Dvulkrow.pack.enabled=true} without a mode
     * stays post as before (debug launches). A pack switched on later in the session goes FULL too ({@link #wantFull}).
     */
    public static boolean decideFull(String enabledProp, String modeProp, boolean configPack, boolean rayTraced) {
        if (rayTraced)
            return false;
        if ("post".equals(modeProp))
            return false;
        if (isOn(enabledProp))
            return "full".equals(modeProp);
        return configPack && (modeProp == null || "full".equals(modeProp));
    }

    /** post mode's flat-material clears describe Navidson's colortex4/6 only */
    public static boolean navidsonLayout(String packName) {
        return packName != null && packName.toLowerCase(java.util.Locale.ROOT).startsWith("navidson");
    }

    private static boolean rayTracedLook() {
        try {
            return dev.elemore.vulkrow.rt.game.RtSwitch.lookRayTraced();
        } catch (Throwable t) { // offline tools: no game config
            return false;
        }
    }

    private static boolean configWantsPack() {
        try {
            return dev.elemore.vulkrow.shaderpack.ui.PackSelection.startupWantedFromGame();
        } catch (Throwable t) {
            return false;
        }
    }

    private PackStartup() {}

    static boolean isOn(String v) {
        return "true".equals(v) || "on".equals(v) || "1".equals(v);
    }

    /**
     * mc_Entity.x per block STATE for the mesher: the pack's id maps once the pack has loaded (PackRuntimeImpl), null
     * before that (sections meshed before the load carry -1 and are rebuilt once the ids exist). Keyed by
     * block state with Iris' property filters (PackIdMaps.block(name, prop)); was by registry name only.
     */
    public static volatile PackIdMaps blockIds;
    private static final Map<Object, Integer> CACHE = new ConcurrentHashMap<>();
    private static volatile PackIdMaps cacheFor;

    /**
     * block id for a block state object (cached per state; {@code name} supplies the registry id and {@code prop} a
     * property's value by name, null when the block has none, on a miss). MC-side callers use PackBlockStates.id.
     */
    public static int blockId(Object state, java.util.function.Supplier<String> name,
                              java.util.function.Function<String, String> prop) {
        return blockId(state, name, prop, null);
    }

    /** with {@code inTag} (block tag membership, "ns:path" lower case) for block.properties %tag entries */
    public static int blockId(Object state, java.util.function.Supplier<String> name,
                              java.util.function.Function<String, String> prop, java.util.function.Predicate<String> inTag) {
        PackIdMaps ids = blockIds;
        if (ids == null)
            return -1;
        if (cacheFor != ids) {
            CACHE.clear();
            cacheFor = ids;
        }
        Integer v = CACHE.get(state);
        if (v == null) {
            v = ids.block(name.get(), prop, inTag);
            CACHE.put(state, v);
        }
        return v;
    }
}
