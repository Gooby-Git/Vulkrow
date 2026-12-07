package dev.elemore.vulkrow.frame.vk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;

import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;

import static dev.elemore.vulkrow.frame.vk.NavDevice.check;
import static org.lwjgl.vulkan.VK10.*;

/**
 * the one GPU timestamp service. Named scopes are registered once
 * ({@link #scope}, at build time); each frame slot owns a range of ONE query pool. Per frame:
 * {@link #beginFrame} reads the slot's previous results without waiting (the caller guarantees that slot's earlier
 * submission finished: the frame clock's RING contract) and resets the range in the command buffer; {@link #begin} /
 * {@link #end} write the two timestamps of a scope and time it on the CPU too. A scope that did not record this frame
 * (a skipped pass) reports nothing: results are read WITH_AVAILABILITY and an unwritten pair is left at its last value.
 * Nothing here allocates per frame (one native result buffer, sized at (re)build).
 */
public final class TimestampService implements AutoCloseable {
    private final NavDevice dev;
    private final int ring;
    private final List<String> names = new ArrayList<>();
    private int capacity;
    private long pool;
    private LongBuffer results;
    private boolean[] slotWritten;
    private long[] gpuNs = new long[0], cpuNs = new long[0], cpuStart = new long[0];
    private boolean dirty = true;
    private int slot = -1;
    private VkCommandBuffer cb;
    private final long validMask;
    public final boolean enabled;

    public TimestampService(NavDevice dev, int ring) {
        this(dev, ring, true);
    }

    /** {@code gpu = false}: CPU scope times only (no query pool; benchmarks that record without submitting) */
    public TimestampService(NavDevice dev, int ring, boolean gpu) {
        this.dev = dev;
        this.ring = Math.max(1, ring);
        this.enabled = gpu && dev.timestamps;
        this.validMask = dev.timestampValidBits >= 64 ? -1L : (1L << dev.timestampValidBits) - 1;
        this.slotWritten = new boolean[this.ring];
    }

    /** the id of scope {@code name} (registered once; ids are stable for the service's life) */
    public int scope(String name) {
        int i = names.indexOf(name);
        if (i >= 0) return i;
        names.add(name);
        if (names.size() > capacity) dirty = true;
        return names.size() - 1;
    }

    public String name(int id) {
        return names.get(id);
    }

    public int scopes() {
        return names.size();
    }

    /** frame start for {@code frameSlot} (its previous submission is done): collect, then reset its query range */
    public void beginFrame(VkCommandBuffer cb, int frameSlot) {
        this.cb = cb;
        slot = Math.floorMod(frameSlot, ring);
        if (dirty) grow();
        if (!enabled) return;
        if (slotWritten[slot]) collect(slot);
        vkCmdResetQueryPool(cb, pool, slot * capacity * 2, capacity * 2);
        slotWritten[slot] = true;
    }

    public void begin(int id) {
        cpuStart[id] = System.nanoTime();
        if (enabled) write(cb, base() + 2 * id);
    }

    public void end(int id) {
        if (enabled) write(cb, base() + 2 * id + 1);
        cpuNs[id] = System.nanoTime() - cpuStart[id];
    }

    private int base() {
        return slot * capacity * 2;
    }

    private void write(VkCommandBuffer cb, int q) {
        VK13.vkCmdWriteTimestamp2(cb, VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, pool, q); // sync2: baseline
    }

    /** GPU ns of scope {@code id} in the last completed frame that recorded it (-1 unknown) */
    public long gpuNanos(int id) {
        return id < gpuNs.length ? gpuNs[id] : -1;
    }

    /** CPU ns spent recording scope {@code id} in the last frame that recorded it */
    public long cpuNanos(int id) {
        return id < cpuNs.length ? cpuNs[id] : -1;
    }

    /** offline harnesses: {@code frameSlot}'s submission has been waited for, read it now */
    public void collectNow(int frameSlot) {
        int s = Math.floorMod(frameSlot, ring);
        if (enabled && !dirty && slotWritten[s]) collect(s);
    }

    private void collect(int s) {
        int n = names.size();
        if (n == 0) return;
        results.clear();
        // WITH_AVAILABILITY: each query is (value, available); NOT_READY when any is unavailable (a skipped scope) is fine
        vkGetQueryPoolResults(dev.device, pool, s * capacity * 2, n * 2, results, 16, VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WITH_AVAILABILITY_BIT);
        for (int i = 0; i < n; i++) {
            long b = results.get(4 * i), ba = results.get(4 * i + 1), e = results.get(4 * i + 2), ea = results.get(4 * i + 3);
            if (ba != 0 && ea != 0) gpuNs[i] = deltaNs(b, e, validMask, dev.timestampPeriodNs);
        }
    }

    /** ns between two raw timestamps of {@code validMask} bits (a counter wrap between them is handled) */
    public static long deltaNs(long begin, long end, long validMask, double periodNs) {
        long d = (end - begin) & validMask;
        return (long) (d * periodNs);
    }

    private void grow() {
        int cap = Math.max(16, Integer.highestOneBit(Math.max(1, names.size()) * 2 - 1));
        if (pool != 0) {
            long old = pool;
            VkDevice d = dev.device;
            dev.deferFree(() -> vkDestroyQueryPool(d, old, null));
            pool = 0;
        }
        if (results != null) MemoryUtil.memFree(results);
        results = null;
        if (enabled) try (MemoryStack s = MemoryStack.stackPush()) {
            var p = s.mallocLong(1);
            check(vkCreateQueryPool(dev.device, VkQueryPoolCreateInfo.calloc(s).sType$Default().queryType(VK_QUERY_TYPE_TIMESTAMP)
                    .queryCount(cap * 2 * ring), null, p), "timestamp pool");
            pool = p.get(0);
        }
        capacity = cap;
        if (enabled) results = MemoryUtil.memAllocLong(cap * 4);
        java.util.Arrays.fill(slotWritten, false);
        long[] g = new long[cap], c = new long[cap];
        java.util.Arrays.fill(g, -1);
        java.util.Arrays.fill(c, -1);
        System.arraycopy(gpuNs, 0, g, 0, Math.min(gpuNs.length, cap));
        System.arraycopy(cpuNs, 0, c, 0, Math.min(cpuNs.length, cap));
        gpuNs = g;
        cpuNs = c;
        cpuStart = new long[cap];
        dirty = false;
    }

    @Override
    public void close() {
        if (pool != 0) {
            long old = pool;
            VkDevice d = dev.device;
            dev.deferFree(() -> vkDestroyQueryPool(d, old, null));
            pool = 0;
        }
        if (results != null) MemoryUtil.memFree(results);
        results = null;
    }
}
