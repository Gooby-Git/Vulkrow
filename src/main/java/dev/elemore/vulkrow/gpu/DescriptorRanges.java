package dev.elemore.vulkrow.gpu;

import static org.lwjgl.vulkan.VK10.VK_WHOLE_SIZE;

/**
 * the one place a buffer descriptor's range is decided. A storage or uniform buffer bound with VK_WHOLE_SIZE
 * must not be larger than maxStorageBufferRange / maxUniformBufferRange (VUID-VkWriteDescriptorSet-descriptorType-00333,
 * -00332), else the write is invalid (lavapipe reports 128 MiB; RADV ~4 GiB, so nothing changes there).
 *
 * <p>{@link #whole} is for buffers Vulkrow itself sizes (the LOD arena is clamped to the limit at renderer setup): an
 * oversized one is a bug, counted in {@link #violations} and, when {@link #strict} (tests), thrown. The fallback in
 * release is the first {@code limit} bytes (shader reads past them are robust-access zeros), logged once.
 * {@link #clamp} is for sizes Vulkrow does not choose (a shader pack's own SSBO): the same clamp, never an error.
 */
public final class DescriptorRanges {
    /** Tests turn this on: an Vulkrow-sized buffer over the limit throws instead of being clamped. */
    public static volatile boolean strict = Boolean.getBoolean("vulkrow.strictDescriptorRanges");
    private static final java.util.concurrent.atomic.AtomicInteger violations = new java.util.concurrent.atomic.AtomicInteger();
    private static volatile String lastViolation;

    private DescriptorRanges() {}

    /** The range to write for a buffer of {@code size} bytes that Vulkrow sized itself. */
    public static long whole(String what, long size, long limit) {
        if (size <= limit)
            return VK_WHOLE_SIZE;
        violations.incrementAndGet();
        lastViolation = what + ": " + size + " B over the descriptor range limit " + limit + " B";
        if (strict)
            throw new IllegalStateException(lastViolation);
        return limit & ~3L;
    }

    /** The range to write for a buffer whose size a third party chose; returns whether it was cut in {@code cut[0]}. */
    public static long clamp(long size, long limit) {
        return size <= limit ? VK_WHOLE_SIZE : limit & ~3L;
    }

    /** An explicit (offset, range) window: the range must itself fit the limit. */
    public static long window(String what, long range, long limit) {
        if (range <= limit)
            return range;
        violations.incrementAndGet();
        lastViolation = what + ": window of " + range + " B over the descriptor range limit " + limit + " B";
        if (strict)
            throw new IllegalStateException(lastViolation);
        return limit & ~3L;
    }

    public static int violations() { return violations.get(); }

    public static String lastViolation() { return lastViolation; }

    public static void reset() {
        violations.set(0);
        lastViolation = null;
    }
}
