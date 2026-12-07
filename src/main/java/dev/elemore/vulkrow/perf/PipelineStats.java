package dev.elemore.vulkrow.perf;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * where Vulkan pipelines get created. A pipeline created while a frame command buffer is recording stalls the
 * frame by the driver's compile time (tens of ms on a cold cache for a terrain or entity state first seen in play); one
 * created by the pre-warm worker, or taken from its results, does not. Every {@code vkCreate*Pipelines} site reports here.
 * <ul>
 *   <li>{@link #inFrame}: created by a normal (non pre-warm) call while {@link #RECORDING} says a frame is recording.</li>
 *   <li>{@link #created}: every normal call, in a frame or not (load time, device init).</li>
 *   <li>{@link #prewarmed}: created by the pre-warm worker; {@link #prewarmHits}: a bind found its pipeline ready.</li>
 * </ul>
 * The render thread also reports normal creations to {@code SlowFrames} (counter {@code pipelines}, {@code pipelineUs}), so a
 * slow frame names the stall; the counts below are always on (a few atomic adds per CREATION, never per bind).
 */
public final class PipelineStats {
    public enum Kind { GRAPHICS, COMPUTE }

    /** is a frame command buffer recording right now; Renderer.initRenderer installs the renderer's own check (harnesses and tests: never) */
    public static volatile BooleanSupplier RECORDING = () -> false;

    private static final AtomicLong created = new AtomicLong(), inFrame = new AtomicLong(), inFrameNs = new AtomicLong(),
            createdNs = new AtomicLong(), prewarmed = new AtomicLong(), prewarmedNs = new AtomicLong(), prewarmHits = new AtomicLong(),
            prewarmFailed = new AtomicLong(), afterLoad = new AtomicLong(), afterLoadNs = new AtomicLong();
    /**
     * gate metric: set at the first frame with a world shown and no loading screen ({@link #worldFrame}); creations in a
     * recording frame from then on are the hitches the pipeline service and pre-warm must remove (target 0 on a warm run)
     */
    private static volatile boolean loaded;

    private PipelineStats() {}

    /** A normal (render path or load time) creation that took {@code ns}. Any thread. */
    public static void created(Kind kind, long ns) {
        created(kind, ns, null);
    }

    /** per creator (class.method that asked for the pipeline) of the creations after the loading screen */
    public static final class Creator {
        public final AtomicLong count = new AtomicLong(), ns = new AtomicLong();
        /** what the last one was (the service's key; null for a legacy creation) */
        public volatile String last;
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, Creator> AFTER_LOAD_BY = new java.util.concurrent.ConcurrentHashMap<>();

    /** frames skipped when naming a creator: the counting / service / Blaze3D-api plumbing between the creator and the driver */
    private static boolean plumbing(String cls) {
        return cls.startsWith("dev.elemore.vulkrow.perf.PipelineStats") || cls.startsWith("dev.elemore.vulkrow.gpu.pipe.") || cls.startsWith("java.")
                || cls.startsWith("jdk.") || cls.equals("dev.elemore.vulkrow.gpu.VkGpuDevice") || cls.startsWith("dev.elemore.vulkrow.gpu.VkGpuDevice$")
                || cls.startsWith("dev.elemore.vulkrow.gpu.game.VulkrowGpuDevice");
    }

    /** the creator of the creation being counted on this thread: "SimpleClass.method" of the first frame outside the plumbing */
    static String creator() {
        return StackWalker.getInstance().walk(fs -> fs.filter(f -> !plumbing(f.getClassName())).findFirst()
                .map(f -> f.getClassName().substring(f.getClassName().lastIndexOf('.') + 1) + "." + f.getMethodName()).orElse("?"));
    }

    /** {@code what}: names the pipeline (a service key), evaluated only for a creation after the loading screen */
    public static void created(Kind kind, long ns, java.util.function.Supplier<String> what) {
        created.incrementAndGet();
        createdNs.addAndGet(ns);
        if (kind == Kind.GRAPHICS || kind == Kind.COMPUTE) {
            if (RECORDING.getAsBoolean()) {
                inFrame.incrementAndGet();
                inFrameNs.addAndGet(ns);
                if (loaded) {
                    afterLoad.incrementAndGet();
                    afterLoadNs.addAndGet(ns);
                    Creator c = AFTER_LOAD_BY.computeIfAbsent(creator(), x -> new Creator());
                    c.count.incrementAndGet();
                    c.ns.addAndGet(ns);
                    if (what != null) c.last = what.get();
                }
            }
        }
        // render thread only (SlowFrames ignores other threads, and outside a frame, i.e. whenever -Dvulkrow.slowFrames is off); attributes the stall to the frame
        dev.elemore.vulkrow.diag.SlowFrames.count(dev.elemore.vulkrow.diag.SlowFrames.Counter.PIPELINES, 1);
        dev.elemore.vulkrow.diag.SlowFrames.count(dev.elemore.vulkrow.diag.SlowFrames.Counter.PIPELINE_US, (int) Math.min(Integer.MAX_VALUE, ns / 1000));
    }

    /** The pre-warm worker created one (never counted as in-frame, whichever thread or time). */
    public static void createdPrewarm(long ns) {
        prewarmed.incrementAndGet();
        prewarmedNs.addAndGet(ns);
    }

    /** A bind found its pipeline already created by the pre-warm worker. */
    public static void prewarmHit() {
        prewarmHits.incrementAndGet();
    }

    public static void prewarmFailed() {
        prewarmFailed.incrementAndGet();
    }

    public static long inFrame() { return inFrame.get(); }
    public static long created() { return created.get(); }
    public static long prewarmed() { return prewarmed.get(); }
    public static long prewarmFailedCount() { return prewarmFailed.get(); }
    public static long prewarmHits() { return prewarmHits.get(); }
    public static long afterLoad() { return afterLoad.get(); }

    /** after-load creations per creator (a copy) */
    public static java.util.Map<String, Creator> afterLoadByCreator() {
        return new java.util.TreeMap<>(AFTER_LOAD_BY);
    }

    /** "; by creator: A.m 3 (12 ms, last: <key>), ..." (most first, at most 8), empty when none */
    public static String creatorLine() {
        if (AFTER_LOAD_BY.isEmpty()) return "";
        StringBuilder b = new StringBuilder("; by creator:");
        AFTER_LOAD_BY.entrySet().stream().sorted((x, y) -> Long.compare(y.getValue().count.get(), x.getValue().count.get())).limit(8).forEach(e -> {
            String last = e.getValue().last;
            b.append(' ').append(e.getKey()).append(' ').append(e.getValue().count.get()).append(" (").append(e.getValue().ns.get() / 1_000_000).append(" ms")
                    .append(last == null ? "" : ", last: " + (last.length() > 160 ? last.substring(0, 160) + "..." : last)).append("),");
        });
        b.setLength(b.length() - 1);
        return b.toString();
    }

    /** render thread, every frame: {@code inWorld} = a level is shown and no loading screen is up; the first such frame marks "loaded" */
    public static void worldFrame(boolean inWorld) {
        if (inWorld && !loaded) loaded = true;
    }

    /** one line for the memStats block */
    public static String line() {
        return "pipelines: created " + created.get() + " (" + (createdNs.get() / 1_000_000) + " ms), in recording frames " + inFrame.get()
                + " (" + (inFrameNs.get() / 1_000_000) + " ms), pre-warmed " + prewarmed.get() + " (" + (prewarmedNs.get() / 1_000_000)
                + " ms, " + prewarmFailed.get() + " failed), pre-warm hits at bind " + prewarmHits.get()
                + ", after the loading screen in recording frames " + afterLoad.get() + " (" + (afterLoadNs.get() / 1_000_000) + " ms; 0 expected on a warm run)"
                + creatorLine();
    }

    /** the -Dvulkrow.profile section (cumulative): creations, in frame, after the loading screen, pre-warm */
    public static String compact() {
        return "created " + created.get() + " inFrame " + inFrame.get() + " afterLoad " + afterLoad.get() + " (" + afterLoadNs.get() / 1_000_000
                + " ms) prewarm " + prewarmed.get() + " (" + prewarmedNs.get() / 1_000_000 + " ms) prewarmHits " + prewarmHits.get();
    }

    /** tests */
    public static void reset() {
        created.set(0); inFrame.set(0); inFrameNs.set(0); createdNs.set(0); prewarmed.set(0); prewarmedNs.set(0); prewarmHits.set(0); prewarmFailed.set(0); afterLoad.set(0); afterLoadNs.set(0); loaded = false; AFTER_LOAD_BY.clear();
    }
}
