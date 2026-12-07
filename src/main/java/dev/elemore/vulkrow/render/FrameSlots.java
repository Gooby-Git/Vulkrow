package dev.elemore.vulkrow.render;

/**
 * Frames in flight. {@code frameQueueSize} (2..5) is the frame clock's LATENCY limit, applied at any frame with
 * no device idle (dev.elemore.vulkrow.frame.clock.FrameClock). Every per-frame copy exists {@link #MAX} = FrameClock.RING
 * times for the whole session and is indexed by {@code Renderer.getCurrentFrame()} (the clock's slot), so nothing resizes
 * when the player changes the setting. api 4 ({@code VulkrowBuffers.framesInFlight / frameSlot}) reports {@link #API_SLOTS}
 * slots and the real slot: a slot is reused only after the frame that last used it finished.
 */
public final class FrameSlots {
    private FrameSlots() {}

    /** the frame queue size range (VulkrowOptions FRAME_QUEUE_SIZE) */
    public static final int MIN = 2, MAX = dev.elemore.vulkrow.frame.clock.FrameClock.RING;

    /** api 4 slot count (framesInFlight) for the whole session */
    public static final int API_SLOTS = MAX;

    public static int clamp(int frames) {
        return Math.max(MIN, Math.min(MAX, frames));
    }

}
