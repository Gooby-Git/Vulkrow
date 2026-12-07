package dev.elemore.vulkrow.apiimpl;

import dev.elemore.vulkrow.api.FrameStage;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.device.DeviceManager;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;

import java.nio.LongBuffer;

import static org.lwjgl.vulkan.VK10.*;

/**
 * Vulkrow: {@code -Dvulkrow.profile=true}, first version of the Phase 2 frame profiler. Time is split at the
 * {@link FrameStage} points (the segment "A to B" is charged to B: everything drawn since the previous stage, plus B's
 * hooks). CPU: System.nanoTime at each point. GPU: a timestamp query written at each point into a per-frame-slot query
 * pool (vkCmdWriteTimestamp, bottom of pipe), read back without waiting when that slot's fence has signalled (two frames
 * later), so it never stalls. Every 5 s one line: {@code [vulkrow-profile] frames=N cpu ms/frame <stage>=x ... | gpu ...}.
 * Off: one static boolean test per stage point.
 */
public final class FrameProfiler {
    public static final boolean ON = Boolean.getBoolean("vulkrow.profile");
    /** extra text appended to each profile line (the pack path's per-pass GPU times), null = none */
    public static volatile java.util.function.Supplier<String> EXTRA;
    /** named sections appended to each profile line as {@code | name text}; the function gets the window's frame count and resets what it reads. */
    private static final java.util.concurrent.CopyOnWriteArrayList<Section> SECTIONS = new java.util.concurrent.CopyOnWriteArrayList<>();

    public record Section(String name, java.util.function.IntFunction<String> text) {}

    /** Adds a section once per name (same name replaces). Any thread. */
    public static void addSection(String name, java.util.function.IntFunction<String> text) {
        SECTIONS.removeIf(s -> s.name.equals(name));
        SECTIONS.add(new Section(name, text));
    }
    private static final FrameStage[] STAGES = FrameStage.values();
    private static final int N = STAGES.length;

    private static final long[] cpuNs = new long[N];
    private static final double[] gpuMs = new double[N];
    private static int prevStage = -1;
    private static long prevT, windowStart;
    private static int frames, gpuFrames;

    // GPU: N timestamps per frame slot; sized from the real frame count, re-made when it changes
    private static final dev.elemore.vulkrow.telemetry.SlotQueryPool Q = new dev.elemore.vulkrow.telemetry.SlotQueryPool(
            new dev.elemore.vulkrow.telemetry.SlotQueryPool.Backend() {
                @Override
                public long create(int queries) {
                    return createPool(queries);
                }

                @Override
                public void destroy(long pool) {
                    vkDestroyQueryPool(Vulkan.getVkDevice(), pool, null);
                }
            }, N);
    private static boolean gpuOk;
    private static double periodNs;
    private static int currentSlot = -1;

    private FrameProfiler() {
    }

    /** A stage point (render thread). */
    static void mark(FrameStage stage) {
        long now = System.nanoTime();
        int s = stage.ordinal();
        if (prevStage >= 0) cpuNs[s] += now - prevT;
        prevStage = stage == FrameStage.AFTER_PRESENT ? -1 : s;
        if (stage == FrameStage.AFTER_PRESENT) {
            frames++;
            maybeLog(now);
        } else if (gpuOk && currentSlot >= 0) {
            VkCommandBuffer cb = Renderer.recordingCommandBuffer("profiler timestamp");
            if (cb != null) {
                vkCmdWriteTimestamp(cb, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, Q.pool(), Q.first(currentSlot) + s);
                Q.mark(currentSlot, 1 << s);
            }
        }
        // the next segment starts AFTER the profiler's own work (timestamp write, logging), so no stage is charged
        // for the profiler.
        prevT = System.nanoTime();
    }

    /**
     * Frame start, right after vkBeginCommandBuffer and BEFORE the main pass begins (query resets are not allowed inside a
     * render pass). The slot's previous results are complete: its fence was waited in beginFrame. Reads them, then resets.
     */
    public static void frameStart(VkCommandBuffer cb, int frameSlot) {
        if (!ON) return;
        currentSlot = -1;
        gpuOk = Q.begin(frameSlot, Renderer.getFramesNum());
        if (!gpuOk) return;
        readSlot(frameSlot);
        vkCmdResetQueryPool(cb, Q.pool(), Q.first(frameSlot), N);
        Q.clear(frameSlot);
        currentSlot = frameSlot;
    }

    /** Vulkan.cleanUp (device idle): the timestamp pool was never destroyed (leaked at vkDestroyDevice) */
    public static void shutdown() {
        Q.destroy();
        currentSlot = -1;
        gpuOk = false;
    }

    /** a timestamp pool of {@code queries} queries, or 0 (no timestamps) */
    private static long createPool(int queries) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            periodNs = DeviceManager.deviceProperties.limits().timestampPeriod();
            VkQueryPoolCreateInfo ci = VkQueryPoolCreateInfo.calloc(stack).sType$Default()
                    .queryType(VK_QUERY_TYPE_TIMESTAMP).queryCount(queries);
            LongBuffer p = stack.mallocLong(1);
            if (periodNs <= 0 || vkCreateQueryPool(Vulkan.getVkDevice(), ci, null, p) != VK_SUCCESS) {
                Initializer.LOGGER.info("Vulkrow profile: no GPU timestamps on this device; CPU times only");
                return 0L;
            }
            Initializer.LOGGER.info("Vulkrow profile: CPU + GPU stage times every 5 s (timestampPeriod {} ns, {} frame slots)", periodNs, queries / N);
            return p.get(0);
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static void readSlot(int slot) {
        int mask = Q.written(slot);
        if (mask == 0) return;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer res = stack.mallocLong(N * 2);
            int r = vkGetQueryPoolResults(Vulkan.getVkDevice(), Q.pool(), Q.first(slot), N, res, 16,
                    VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WITH_AVAILABILITY_BIT);
            if (r != VK_SUCCESS && r != VK_NOT_READY) return;
            long prev = -1;
            for (int s = 0; s < N; s++) {
                if ((mask & (1 << s)) == 0 || res.get(s * 2 + 1) == 0) continue;
                long t = res.get(s * 2);
                if (prev >= 0 && t >= prev) gpuMs[s] += (t - prev) * periodNs / 1e6;
                prev = t;
            }
            gpuFrames++;
        }
    }

    private static void maybeLog(long now) {
        if (windowStart == 0) windowStart = now;
        if (now - windowStart < 5_000_000_000L || frames == 0) return;
        StringBuilder sb = new StringBuilder("[vulkrow-profile] frames=").append(frames).append(" cpu ms/frame");
        for (int s = 0; s < N; s++) if (cpuNs[s] > 0) sb.append(' ').append(STAGES[s]).append('=').append(String.format("%.3f", cpuNs[s] / 1e6 / frames));
        if (gpuOk && gpuFrames > 0) {
            sb.append(" | gpu ms/frame");
            for (int s = 0; s < N; s++) if (gpuMs[s] > 0) sb.append(' ').append(STAGES[s]).append('=').append(String.format("%.3f", gpuMs[s] / gpuFrames));
        }
        java.util.function.Supplier<String> extra = EXTRA;
        if (extra != null) sb.append(" | ").append(extra.get());
        dev.elemore.vulkrow.gpu.GpuCore core = dev.elemore.vulkrow.gpu.GpuCore.orNull(); // api 4.1: per-owner GPU passes
        if (core != null) {
            String owners = core.profileLine();
            if (!owners.isEmpty()) sb.append(" | api4 ").append(owners);
            String calls = core.callLine(frames); // api 4 calls per frame by owner
            if (!calls.isEmpty()) sb.append(" | api4calls/frame ").append(calls);
        }
        String passes = FrameCounters.takePasses(frames);
        if (!passes.isEmpty()) sb.append(" | passes/frame ").append(passes);
        for (Section sec : SECTIONS) {
            String t = sec.text.apply(frames);
            if (t != null && !t.isEmpty()) sb.append(" | ").append(sec.name).append(' ').append(t);
        }
        Initializer.LOGGER.info(sb.toString());
        java.util.Arrays.fill(cpuNs, 0);
        java.util.Arrays.fill(gpuMs, 0);
        frames = gpuFrames = 0;
        windowStart = now;
    }
}
