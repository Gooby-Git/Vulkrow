package net.vulkanmod.vulkan.queue;

import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkQueue;

import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.lwjgl.vulkan.KHRSwapchain.vkAcquireNextImageKHR;
import static org.lwjgl.vulkan.KHRSwapchain.vkQueuePresentKHR;
import static org.lwjgl.vulkan.VK10.vkDeviceWaitIdle;

/**
 * host-side external synchronisation of VkQueue and VkSwapchainKHR (Vulkan spec "Threading behavior";
 * vk.xml marks vkQueueSubmit/vkQueuePresentKHR/vkQueueWaitIdle queue, vkAcquireNextImageKHR swapchain and
 * VkPresentInfoKHR.pSwapchains externsync).
 * <p>
 * ONE lock per VkQueue HANDLE, not per {@link Queue} object: every Queue takes queue index 0 of its family, so when the
 * device has fewer families than roles (lavapipe: one family, queueCount 1; RADV: transfer falls back to the compute
 * family; single-family Intel) graphics / transfer / compute / present are the SAME VkQueue. Before this class each Queue
 * object synchronized on itself, so an upload submit (TransferQueue monitor) and the FG presenter's present (graphics +
 * present monitors) used one VkQueue at once: the in-game "THREADING ERROR ... vkQueueSubmit / vkQueuePresentKHR".
 * <p>
 * Lock order (no cycles): {@link #SWAPCHAIN} before any queue lock; a thread holding a queue lock never takes
 * {@link #SWAPCHAIN} and takes no second queue lock, except {@link #deviceWaitIdle}, which takes every queue lock in
 * registration order and never the swapchain lock. Pure LWJGL (no Minecraft classes): the offline repro runs this code.
 */
public final class QueueLocks {
    private QueueLocks() {}

    /** guards the (one) game swapchain: acquire, present, recreate */
    public static final Object SWAPCHAIN = new Object();

    private static final Map<Long, Object> BY_HANDLE = new HashMap<>();
    private static final List<Object> ORDER = new ArrayList<>();

    /** longest time a present held the queue + swapchain locks (ns) and how many presents held them over 1 ms */
    public static volatile long presentHoldMaxNs, presentHoldsOver1ms;
    /** render thread: longest wait for the graphics queue lock at the frame submit (ns) and waits over 1 ms */
    public static volatile long submitWaitMaxNs, submitWaitsOver1ms;

    /** the lock of VkQueue {@code handle} (created on first use; Queue objects aliasing one VkQueue get the same object) */
    public static synchronized Object of(long handle) {
        return BY_HANDLE.computeIfAbsent(handle, h -> {
            Object o = new Object() {
                @Override
                public String toString() {
                    return "VkQueue lock 0x" + Long.toHexString(h);
                }
            };
            ORDER.add(o);
            return o;
        });
    }

    public static Object of(VkQueue queue) {
        return of(queue.address());
    }

    /** device destroyed: forget the handles (a new device may reuse them) */
    public static synchronized void reset() {
        BY_HANDLE.clear();
        ORDER.clear();
    }

    /** vkQueuePresentKHR with the swapchain lock and the queue's lock held for the call only (looks the lock up: not per frame) */
    public static int present(VkQueue queue, VkPresentInfoKHR info) {
        return present(of(queue), queue, info);
    }

    /** the same with the queue's lock already resolved ({@link Queue#lock()}): allocation free, for per-frame presents */
    public static int present(Object q, VkQueue queue, VkPresentInfoKHR info) {
        synchronized (SWAPCHAIN) {
            synchronized (q) {
                long t0 = System.nanoTime();
                int r = vkQueuePresentKHR(queue, info);
                long held = System.nanoTime() - t0;
                if (held > presentHoldMaxNs) presentHoldMaxNs = held;
                if (held > 1_000_000L) presentHoldsOver1ms++;
                return r;
            }
        }
    }

    /** one acquire attempt's timeout: the longest the presenter can wait for {@link #SWAPCHAIN} behind an acquire */
    static final long ACQUIRE_SLICE_NS = 2_000_000L;
    private static volatile boolean loggedLongAcquire;

    /**
     * vkAcquireNextImageKHR under the swapchain lock (never a queue lock), in slices of {@link #ACQUIRE_SLICE_NS}: the lock is
     * released between attempts, so an acquire that waits for an image never blocks the FG presenter's present (which may be
     * exactly what frees the image: an acquired image the presenter's room accounting missed would otherwise deadlock, and a
     * FIFO acquire would hold the presenter for up to a vblank). Same result as one call with {@code timeout} (VK_TIMEOUT only
     * once the caller's total timeout passed; UINT64_MAX (-1L) waits forever).
     */
    public static int acquire(VkDevice device, long swapchain, long timeout, long semaphore, long fence, IntBuffer pImageIndex) {
        if (timeout == 0L) {
            synchronized (SWAPCHAIN) {
                return vkAcquireNextImageKHR(device, swapchain, 0L, semaphore, fence, pImageIndex);
            }
        }
        long start = System.nanoTime();
        while (true) {
            long slice = ACQUIRE_SLICE_NS;
            if (timeout != -1L) {
                long left = timeout - (System.nanoTime() - start);
                if (left <= 0L) return org.lwjgl.vulkan.VK10.VK_TIMEOUT;
                slice = Math.min(slice, left);
            }
            int r;
            synchronized (SWAPCHAIN) {
                r = vkAcquireNextImageKHR(device, swapchain, slice, semaphore, fence, pImageIndex);
            }
            if (r != org.lwjgl.vulkan.VK10.VK_TIMEOUT && r != org.lwjgl.vulkan.VK10.VK_NOT_READY) return r;
            if (!loggedLongAcquire && System.nanoTime() - start > 2_000_000_000L) {
                loggedLongAcquire = true;
                System.err.println("Vulkrow: vkAcquireNextImageKHR has waited over 2 s for a swapchain image (still waiting; logged once)");
            }
            Thread.onSpinWait();
        }
    }

    /** render thread, called first thing inside the frame submit's lock with the time taken just before it */
    public static void noteSubmitWait(long t0) {
        long w = System.nanoTime() - t0;
        if (w > submitWaitMaxNs) submitWaitMaxNs = w;
        if (w > 1_000_000L) submitWaitsOver1ms++;
    }

    /** vkDeviceWaitIdle: the spec requires host access to ALL queues of the device to be externally synchronized */
    public static void deviceWaitIdle(VkDevice device) {
        Object[] locks;
        synchronized (QueueLocks.class) {
            locks = ORDER.toArray();
        }
        waitIdleHolding(device, locks, 0);
    }

    private static void waitIdleHolding(VkDevice device, Object[] locks, int i) {
        if (i == locks.length) {
            vkDeviceWaitIdle(device);
            return;
        }
        synchronized (locks[i]) {
            waitIdleHolding(device, locks, i + 1);
        }
    }

    /** one line for the FG log: what the locks cost the render thread */
    public static String statLine() {
        return String.format("queue lock: present held max %.2f ms (%d over 1 ms), frame submit waited max %.2f ms (%d over 1 ms)",
                presentHoldMaxNs / 1e6, presentHoldsOver1ms, submitWaitMaxNs / 1e6, submitWaitsOver1ms);
    }
}
