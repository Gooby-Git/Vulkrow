package net.vulkanmod.vulkan.queue;

import dev.elemore.vulkrow.frame.clock.FrameClock;
import dev.elemore.vulkrow.frame.clock.Graveyard;
import net.vulkanmod.vulkan.device.DeviceManager;

/**
 * the game's {@link FrameClock} and {@link Graveyard}, backed by one timeline semaphore per {@link Queue}
 * (graphics, transfer, compute). Every submit on those queues signals its timeline with a serial from the clock.
 * Offline tests install a clock over a fake backend with {@link #setForTest}.
 */
public final class GpuClock {
    private GpuClock() {}

    private static FrameClock clock;
    private static Graveyard graveyard;

    public static synchronized FrameClock clock() {
        if (clock == null) install(new FrameClock(new dev.elemore.vulkrow.frame.clock.VkTimelines(DeviceManager.vkDevice, GpuClock::timelineOrZero)));
        return clock;
    }

    public static synchronized Graveyard graveyard() {
        if (graveyard == null) clock();
        return graveyard;
    }

    public static synchronized void setForTest(FrameClock c) {
        install(c);
    }

    private static void install(FrameClock c) {
        clock = c;
        graveyard = new Graveyard(c);
    }

    static Queue queue(int q) {
        return switch (q) {
            case FrameClock.GRAPHICS -> DeviceManager.getGraphicsQueue();
            case FrameClock.TRANSFER -> DeviceManager.getTransferQueue();
            default -> DeviceManager.getComputeQueue();
        };
    }

    private static long timelineOrZero(int q) {
        Queue queue = queue(q);
        return queue == null ? 0L : queue.timeline();
    }

    /** the timeline semaphore of clock queue {@code q} */
    public static long timeline(int q) {
        return queue(q).timeline();
    }
}
