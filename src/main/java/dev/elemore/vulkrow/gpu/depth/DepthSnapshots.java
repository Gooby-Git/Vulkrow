package dev.elemore.vulkrow.gpu.depth;

import dev.elemore.vulkrow.api.VulkrowTargets;
import dev.elemore.vulkrow.api.RenderTargetHandle;
import dev.elemore.vulkrow.gpu.GpuCore;

/**
 * the world depth's snapshots, ONE image per snapshot kind and at most ONE copy
 * per kind per frame, shared by every reader. Replaces the private copies of the No-RT tier: ShadowPass.depth0 / depth1,
 * LightFrame.own0 / own1 (made when the shadow pass did not copy) and LookPasses.depthCopy (mist). Before: up to five D32F
 * images at render size (about 15 MB each at 1440p) and, with shadows off and light on, a second copy of the same depth
 * at the same stage. After: three images, one copy per kind and frame ({@link #copies} counts them).
 * <p>
 * Readers hold a reference ({@link #acquire} / {@link #release}); the images are freed with the last reader. Callers record
 * {@link #take} outside the main pass (inside {@code GpuCore.runOutsideMainPass}), the same rule as {@code mainDepthCopy}.
 * Render thread only. {@code -Dvulkrow.rw.depthsnap=legacy}: every reader keeps its own image and copy (the oracle).
 */
public final class DepthSnapshots {
    private DepthSnapshots() {}

    public static final boolean ON = DepthContract.flag("depthsnap");

    /** the world stages a snapshot is taken at */
    public enum Kind {
        /** AFTER_OPAQUE_TERRAIN: shadow apply, light apply (was ShadowPass.depth0 / LightFrame.own0) */
        TERRAIN("depth after terrain"),
        /** AFTER_ENTITIES: shadow apply, light apply (was ShadowPass.depth1 / LightFrame.own1) */
        ENTITIES("depth after entities"),
        /** WORLD_END: mist (was LookPasses.depthCopy) */
        WORLD_END("depth at world end"),
        /** AFTER_TRANSLUCENT: the temporal Voxel-Aware reactive mask (was TemporalRuntime.phaseDepth) */
        TRANSLUCENT("depth after translucent"),
        /** right before the pre-hand depth clear: motion vectors and the upscaler (was TemporalRuntime.sceneDepth) */
        BEFORE_HAND("depth before hand clear");

        final String label;

        Kind(String label) {
            this.label = label;
        }
    }

    static final String OWNER = "vulkrow:depth-snapshots";
    private static final RenderTargetHandle[] handles = new RenderTargetHandle[Kind.values().length];
    private static final long[] takenFrame = initTaken();
    private static GpuCore core;
    private static int refs;
    /** copies recorded since start (the perf counter: at most one per kind per frame) */
    public static long copies;

    private static long[] initTaken() {
        long[] t = new long[Kind.values().length];
        java.util.Arrays.fill(t, -1);
        return t;
    }

    /** a reader starts using snapshots; the images are made lazily on the first {@link #take} or {@link #handle} */
    public static void acquire() {
        refs++;
    }

    /** a reader stops; the last one frees the images */
    public static void release() {
        if (refs > 0 && --refs == 0) free();
    }

    /** the stable image of {@code k} (created outside the main pass on first use; null when the core refused it) */
    public static RenderTargetHandle handle(Kind k) {
        GpuCore c = GpuCore.get();
        if (c != core) {
            free();
            core = c;
        }
        RenderTargetHandle h = handles[k.ordinal()];
        if (h != null && !h.alive()) {
            // freed under its readers (GpuCore.freeAll after a failing hook): readers cache the handle, so a silent
            // re-create would leave them sampling the dead one. Reset and fail this caller; the readers die and rebuild
            // (their own dead handle fails checkAlive too), the next handle() makes fresh images.
            java.util.Arrays.fill(handles, null);
            java.util.Arrays.fill(takenFrame, -1);
            throw new IllegalStateException("depth snapshots were freed under their readers (GpuCore.freeAll); readers rebuild");
        }
        if (h == null && core != null) {
            RenderTargetHandle[] made = new RenderTargetHandle[1];
            core.runOutsideMainPass(() -> made[0] = core.createTarget(OWNER, "world " + k.label, VulkrowTargets.Format.DEPTH32F, 0, 0, 1));
            h = handles[k.ordinal()] = made[0];
            if (h == null) throw new IllegalStateException("depth snapshot refused: " + core.lastRefusal());
        }
        return h;
    }

    /** the snapshot of {@code k} for {@code frame}: copied now unless already copied this frame. Outside the main pass. */
    public static RenderTargetHandle take(Kind k, long frame) {
        RenderTargetHandle h = handle(k);
        if (takenFrame[k.ordinal()] != frame) {
            core.mainDepthCopy(h);
            takenFrame[k.ordinal()] = frame;
            copies++;
        }
        return h;
    }

    /** the snapshot of {@code k} if it was taken in {@code frame}, else null */
    public static RenderTargetHandle taken(Kind k, long frame) {
        return takenFrame[k.ordinal()] == frame ? handles[k.ordinal()] : null;
    }

    /**
     * world unload, before GpuCore.freeAll (DeferredRuntime.worldUnloaded). The images go now, the reference count
     * stays: a reader that lives across worlds (TemporalRuntime: take / taken per frame, no cached handle) gets fresh images in
     * the next world. Before, freeAll freed them under that reader and the next world's first handle() threw ("freed under
     * their readers"), switching the reader that asked (the look passes) off.
     */
    public static void worldUnloaded() {
        free();
    }

    private static void free() {
        if (core != null) core.freeOwner(OWNER);
        java.util.Arrays.fill(handles, null);
        java.util.Arrays.fill(takenFrame, -1);
        core = null;
    }
}
