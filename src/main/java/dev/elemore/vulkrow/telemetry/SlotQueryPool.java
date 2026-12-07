package dev.elemore.vulkrow.telemetry;

/**
 * the frame-slot bookkeeping of a timestamp query pool, {@code perSlot} queries per frame slot (Telemetry
 * GPU time, -Dvulkrow.profile stages). Pure Java around a {@link Backend} so the slot rules are tested headless
 * ({@code frameSlotsTest}).
 */
public final class SlotQueryPool {
    /** the Vulkan side: create / destroy a timestamp pool */
    public interface Backend {
        /** a timestamp pool of {@code queries} queries, or 0 when there is none (no timestamps on this device) */
        long create(int queries);

        void destroy(long pool);
    }

    private final Backend vk;
    private final int perSlot;
    private long pool;
    private boolean tried;
    private int slots;
    private int[] written;

    public SlotQueryPool(Backend vk, int perSlot) {
        this.vk = vk;
        this.perSlot = perSlot;
    }

    /**
     * Frame start (the slot's last frame finished): sizes the pool for {@code frames} slots on first use (the
     * slot count is FrameClock.RING for the session; a latency change never resizes it). False: no timing this frame (no
     * timestamps on the device, or {@code slot} lies beyond the pool).
     */
    public boolean begin(int slot, int frames) {
        if (!tried) {
            tried = true;
            slots = Math.max(1, frames);
            written = new int[slots];
            pool = vk.create(slots * perSlot);
        }
        return pool != 0L && slot >= 0 && slot < slots;
    }

    public long pool() { return pool; }

    public int slots() { return slots; }

    public int first(int slot) { return slot * perSlot; }

    public int written(int slot) { return written[slot]; }

    public void clear(int slot) { written[slot] = 0; }

    public void mark(int slot, int bits) { written[slot] |= bits; }

    /** Vulkan.cleanUp (device idle). */
    public void destroy() {
        if (pool != 0L) vk.destroy(pool);
        pool = 0L;
        tried = false;
        slots = 0;
        written = null;
    }
}
