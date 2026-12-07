package dev.elemore.vulkrow.debug;

/**
 * test-only entry points reached from the test harness's bridge ({@code Tools.invokeStatic}: static, no arguments,
 * result as text). Inert unless called: nothing here runs per frame on its own, and the epoch the subsystems compare
 * against never moves in play.
 *
 * <p>{@link #converge()} makes a still pose render its converged image after {@link #frames()} rendered frames instead of a
 * natural settle of seconds. It goes through the paths the game already uses for a camera cut / dimension change:
 * <ul>
 *   <li>temporal upscaler (FSR / bicubic) + velocity history: {@code TemporalFrame.invalidateHistory()} (the teleport /
 *       world-change entry point; no FsrAdapter or TemporalRuntime internals touched);</li>
 *   <li>every frame-graph history (No-RT {@code exposure}, {@code gi}, {@code world.hdr@prev} users, SSR's history read):
 *       {@code GraphExecutor.dropAllHistories()} = one frame with {@code historyValid() == false}, the first-frame-after-build
 *       behaviour: auto exposure snaps to its metered target (exposure_adapt.comp), gi.filter restarts from this frame's
 *       filtered trace, ssr.trace skips last frame's picture;</li>
 *   <li>CPU easings restart at their target, as on a dimension change: the eased eye sky light of the atmosphere (graph and
 *       api-4 paths, AtmosFrame), the eased weather / eye brightness of water (WaterFrame), the snowy ease (NavRuntime),
 *       the 250 ms look-input refresh (LookPasses: refreshed on the next frame).</li>
 * </ul>
 * Not reset (and why): Hi-Z pass 1 (a stale pyramid only moves sections to pass 2's retest: the image is identical), Distant
 * Terrain crossfades (spatial dither, no time state), the coloured light volume flood (light_flood.comp, one Jacobi step per
 * frame; a light change needs up to {@value #FLOOD_STEPS} steps: covered by {@link #frames()}), Minecraft's own lightmap
 * flicker / sky colour (game-time driven, frozen by the scene's {@code tick freeze} / time set), shader-pack histories
 * (colortex history buffers and frameCounter accumulation belong to the pack: packs keep frame-count settles).
 */
public final class VulkrowTestHooks {
    /** light_flood.comp: one propagation step per frame, Minecraft block light reaches 15 blocks */
    public static final int FLOOD_STEPS = 15;
    /** K: rendered frames after {@link #converge()} for a still pose (flood + one frame of slack; >= the GI bounce loop's 1/255) */
    public static final int CONVERGE_FRAMES = FLOOD_STEPS + 1;

    private static volatile long epoch;
    private static volatile boolean memNow;

    private VulkrowTestHooks() {
    }

    /** the converge epoch: subsystems with eased state keep the value they last saw and restart their easing when it moved */
    public static long epoch() {
        return epoch;
    }

    /**
     * Drops every temporal history and restarts every easing at its target (see the class comment). Any thread: the epoch
     * and the graph drop are read once per frame by the render thread; the temporal reset is posted to the render thread
     * (Minecraft's task queue runs before the next frame) so it can never land between a frame's reset read and its
     * {@code frameDone()}. Returns {@code "ok k=<frames> ..."}; the test harness's {@code converge} step then waits that many frames.
     */
    public static String converge() {
        epoch++;
        dev.elemore.vulkrow.frame.vk.GraphExecutor.dropAllHistories();
        Runnable temporal = dev.elemore.vulkrow.temporal.TemporalFrame::invalidateHistory;
        boolean posted = false;
        try {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            if (mc != null) {
                mc.execute(temporal);
                posted = true;
            }
        } catch (Throwable ignored) { // offline harnesses: no game
        }
        if (!posted) temporal.run();
        return "ok k=" + frames() + " epoch=" + epoch + " reset=fsr,velocity,graph-histories,exposure,gi,ssr,eye-sky,water-ease,snowy,look";
    }

    /** K for the current settings: {@link #CONVERGE_FRAMES}, or a whole jitter cycle when a temporal upscaler jitters */
    public static int frames() {
        int k = CONVERGE_FRAMES;
        if (dev.elemore.vulkrow.temporal.TemporalFrame.ACTIVE && dev.elemore.vulkrow.temporal.TemporalFrame.JITTER_ON
                && !dev.elemore.vulkrow.frame.Rw.HOLD)
            k = Math.max(k, dev.elemore.vulkrow.temporal.TemporalFrame.phaseCount + 1);
        return k;
    }

    /** {@link #frames()} as text */
    public static String convergeFrames() {
        return Integer.toString(frames());
    }

    /**
     * The {@code -Dvulkrow.memStats} block on the next frame instead of at the 30 s cadence (cull scenes wait for it). Returns
     * "ok" or "off: ..." when memStats is not on in this launch.
     */
    public static String memNow() {
        if (!dev.elemore.vulkrow.diag.MemStats.ON) return "off: launch without -Dvulkrow.memStats=true";
        memNow = true;
        return "ok";
    }

    /** MemStats, render thread: true once after {@link #memNow()} */
    public static boolean takeMemNow() {
        if (!memNow) return false;
        memNow = false;
        return true;
    }

    // ---- several scenes in one launch without option leaks --------------------------------------------------

    private static volatile java.util.Map<String, Object> optBase;
    private static volatile java.util.Map<String, String> swBase;
    private static volatile Boolean hideGuiBase;

    /**
     * the test harness's {@code restore_options} step (several scenes in ONE launch). The first call in a JVM records the launch
     * baseline (every {@code VulkrowOptions} row, every registered {@code VulkrowDebug} switch, Minecraft's hideGui) and changes
     * nothing; every later call puts back each value that differs from that baseline (options through {@code Opt.apply},
     * the options screen path; switches through {@code DebugSwitches.set}), so the next scene starts from the clone's own
     * vulkrow.json / options / JVM flags as if it were the first in the launch. Runs on the client thread (blocks up to 30 s).
     * Returns {@code "ok marked <n>"} or {@code "ok restored <k>: id=value ..."}; failures per key are listed, not thrown.
     */
    public static String restoreOptions() {
        net.minecraft.client.Minecraft mc;
        try {
            mc = net.minecraft.client.Minecraft.getInstance();
        } catch (Throwable t) {
            mc = null;
        }
        if (mc == null) return "off: no game";
        if (mc.isSameThread()) return restoreOptionsOnClient(mc);
        final net.minecraft.client.Minecraft m = mc;
        try {
            return mc.submit(() -> restoreOptionsOnClient(m)).get(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            return "error: " + e;
        }
    }

    private static java.util.Map<String, Object> optionValues() {
        java.util.Map<String, Object> out = new java.util.TreeMap<>();
        for (dev.elemore.vulkrow.config.VulkrowOptions.Opt<?> o : dev.elemore.vulkrow.config.VulkrowOptions.all()) {
            try {
                out.put(o.id, o.get());
            } catch (RuntimeException ignored) { // an option whose getter needs state that is not up: not restorable
            }
        }
        return out;
    }

    private static java.util.Map<String, String> switchValues() {
        dev.elemore.vulkrow.api.VulkrowDebug.list();   // registers every switch family
        java.util.Map<String, String> out = new java.util.TreeMap<>();
        for (String k : DebugSwitches.switches().keySet()) out.put(k, DebugSwitches.getOr(k, ""));
        return out;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static String restoreOptionsOnClient(net.minecraft.client.Minecraft mc) {
        if (optBase == null) {
            optBase = optionValues();
            swBase = switchValues();
            hideGuiBase = mc.options.hideGui;
            return "ok marked " + optBase.size() + " options, " + swBase.size() + " switches, hideGui=" + hideGuiBase;
        }
        StringBuilder sb = new StringBuilder();
        int k = 0;
        for (String id : changedKeys(optBase, optionValues())) {
            dev.elemore.vulkrow.config.VulkrowOptions.Opt o = dev.elemore.vulkrow.config.VulkrowOptions.byId(id);
            try {
                o.apply(optBase.get(id));
                sb.append(' ').append(id).append('=').append(optBase.get(id));
                k++;
            } catch (RuntimeException e) {
                sb.append(' ').append(id).append(":failed(").append(e).append(')');
            }
        }
        for (String key : changedKeys(swBase, switchValues())) {
            try {
                String r = DebugSwitches.set(key, swBase.get(key));
                sb.append(' ').append(key).append('=').append(swBase.get(key)).append(r.equals("ok") ? "" : "(" + r + ")");
                k++;
            } catch (RuntimeException e) {   // a published read-only value (its validator refuses set): not an option
            }
        }
        if (hideGuiBase != null && mc.options.hideGui != hideGuiBase) {
            mc.options.hideGui = hideGuiBase;
            sb.append(" hideGui=").append(hideGuiBase);
            k++;
        }
        return "ok restored " + k + ":" + sb;
    }

    /** keys of {@code base} whose value in {@code now} differs (a key missing from {@code now} is not restorable: skipped) */
    public static java.util.List<String> changedKeys(java.util.Map<String, ?> base, java.util.Map<String, ?> now) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (var e : base.entrySet())
            if (now.containsKey(e.getKey()) && !java.util.Objects.equals(e.getValue(), now.get(e.getKey()))) out.add(e.getKey());
        return out;
    }
}
