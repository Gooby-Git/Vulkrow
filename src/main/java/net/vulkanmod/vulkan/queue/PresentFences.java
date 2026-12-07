package net.vulkanmod.vulkan.queue;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFenceCreateInfo;

import java.nio.LongBuffer;
import java.util.function.BooleanSupplier;

import static org.lwjgl.vulkan.KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR;
import static org.lwjgl.vulkan.KHRSwapchain.VK_SUBOPTIMAL_KHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * the pool of present fences (VK_EXT_swapchain_maintenance1 VkSwapchainPresentFenceInfoEXT), with one owner per
 * fence at any time. The pre-fix pool (Renderer) put a fence on its "pending" list when it was HANDED OUT and
 * polled that list (vkGetFenceStatus, vkResetFences) on the render thread while the FG presenter thread was passing the
 * same fence to vkQueuePresentKHR: the RADV in-game "THREADING ERROR ... VkFence simultaneously used ... vkGetFenceStatus /
 * vkResetFences and ... vkQueuePresentKHR", and on a resize a fence that signalled while its present call was still running
 * was reset and handed to the next present ("pFences[0] ... is already in use by another submission").
 * <p>
 * States: FREE (unsignalled, nobody uses it) -> {@link #reserve} -> RESERVED (only the presenting thread may touch it: it
 * passes it to vkQueuePresentKHR) -> {@link #presented} -> IN_FLIGHT (the pool polls it: signalled -> reset -> FREE).
 * A RESERVED fence that never reached vkQueuePresentKHR goes back with {@link #dropped} (it was never submitted, so it is
 * still unsignalled). A present that returned an error other than SUBOPTIMAL / OUT_OF_DATE may never signal its fence: that
 * fence goes to LIMBO, no longer gates anything after the next {@link #queueIdle}, is polled like IN_FLIGHT and is reused only
 * once it signalled (else destroyed at shutdown). Every fence call happens under this object's monitor, which is a leaf lock
 * (no other lock is taken inside it; callers may hold {@link QueueLocks#SWAPCHAIN}, never the reverse).
 * <p>
 * Pure LWJGL (no Minecraft classes) behind {@link FenceOps}: the offline model and the lavapipe repro run this exact code.
 */
public final class PresentFences {
    /** the four fence calls the pool makes (Vulkan in game; a checking fake in the offline model) */
    public interface FenceOps {
        long create();

        /** vkGetFenceStatus == VK_SUCCESS */
        boolean signalled(long fence);

        void reset(long fence);

        void destroy(long fence);
    }

    public static FenceOps vk(VkDevice device) {
        return new FenceOps() {
            @Override
            public long create() {
                try (MemoryStack s = MemoryStack.stackPush()) {
                    LongBuffer p = s.mallocLong(1);
                    int r = vkCreateFence(device, VkFenceCreateInfo.calloc(s).sType$Default(), null, p);
                    if (r != VK_SUCCESS) throw new RuntimeException("present fence: vkCreateFence " + r);
                    return p.get(0);
                }
            }

            @Override
            public boolean signalled(long fence) {
                return vkGetFenceStatus(device, fence) == VK_SUCCESS;
            }

            @Override
            public void reset(long fence) {
                vkResetFences(device, fence);
            }

            @Override
            public void destroy(long fence) {
                vkDestroyFence(device, fence, null);
            }
        };
    }

    static final byte RESERVED = 1, IN_FLIGHT = 2, LIMBO = 3, LIMBO_GATING = 4;

    private final FenceOps ops;
    private long[] free = new long[8];
    private int freeN;
    private long[] seqs = new long[8], fences = new long[8];
    private byte[] states = new byte[8];
    private int n;
    private long seq;
    private boolean loggedGrowth;
    /** fences created, presents whose fence went to limbo, reserved fences given back unpresented */
    public long statCreated, statLimbo, statDropped;

    public PresentFences(FenceOps ops) {
        this.ops = ops;
    }

    /** a fence for one present: nobody else touches it until {@link #presented} or {@link #dropped}; any thread */
    public synchronized long reserve() {
        poll();
        long f;
        if (freeN > 0) f = free[--freeN];
        else {
            f = ops.create();
            statCreated++;
        }
        if (n == seqs.length) {
            seqs = java.util.Arrays.copyOf(seqs, n * 2);
            fences = java.util.Arrays.copyOf(fences, n * 2);
            states = java.util.Arrays.copyOf(states, n * 2);
            if (!loggedGrowth && n >= 32) {
                loggedGrowth = true;
                System.err.println("Vulkrow: " + n + " present fences outstanding (presents not finishing?); logged once");
            }
        }
        seqs[n] = ++seq;
        fences[n] = f;
        states[n] = RESERVED;
        n++;
        return f;
    }

    /** the presenting thread, after vkQueuePresentKHR returned {@code result} with this fence: the pool owns it again */
    public synchronized void presented(long fence, int result) {
        if (fence == 0L) return;
        int i = find(fence, RESERVED);
        if (i < 0) return;
        boolean signals = result == VK_SUCCESS || result == VK_SUBOPTIMAL_KHR || result == VK_ERROR_OUT_OF_DATE_KHR;
        states[i] = signals ? IN_FLIGHT : LIMBO_GATING;
        if (!signals) statLimbo++;
    }

    /** a reserved fence that never reached vkQueuePresentKHR (the present was skipped): free again, unsignalled */
    public synchronized void dropped(long fence) {
        if (fence == 0L) return;
        int i = find(fence, RESERVED);
        if (i < 0) return;
        removeAt(i);
        pushFree(fence);
        statDropped++;
    }

    /** signalled IN_FLIGHT / LIMBO fences: reset and free. RESERVED ones are never touched (their present may be running) */
    public synchronized void poll() {
        for (int i = 0; i < n; ) {
            if (states[i] != RESERVED && ops.signalled(fences[i])) {
                long f = fences[i];
                ops.reset(f);
                removeAt(i);
                pushFree(f);
            } else i++;
        }
    }

    /** the last present reserved so far (0 = none) */
    public synchronized long lastSeq() {
        return seq;
    }

    /** true once every present reserved up to {@code s} finished (signalled), was dropped, or failed and a queue idle passed */
    public synchronized boolean done(long s) {
        poll();
        for (int i = 0; i < n; i++)
            if (seqs[i] <= s && states[i] != LIMBO) return false;
        return true;
    }

    /** the gate "every present so far finished" (Graveyard.retireAfterPresent) */
    public BooleanSupplier gateForLast() {
        long s = lastSeq();
        return () -> done(s);
    }

    /** the device was waited idle (swapchain recreate): presents that failed with an error stop gating (they may never signal) */
    public synchronized void queueIdle() {
        for (int i = 0; i < n; i++) if (states[i] == LIMBO_GATING) states[i] = LIMBO;
    }

    /** fences not free (reserved, in flight, limbo) */
    public synchronized int outstanding() {
        return n;
    }

    public synchronized int reservedCount() {
        int c = 0;
        for (int i = 0; i < n; i++) if (states[i] == RESERVED) c++;
        return c;
    }

    /** shutdown, device idle and no presenter thread left: every fence */
    public synchronized void destroyAll() {
        for (int i = 0; i < n; i++) ops.destroy(fences[i]);
        for (int i = 0; i < freeN; i++) ops.destroy(free[i]);
        n = 0;
        freeN = 0;
    }

    private int find(long fence, byte state) {
        for (int i = 0; i < n; i++) if (fences[i] == fence && states[i] == state) return i;
        return -1;
    }

    private void removeAt(int i) { // keeps seq order (n is small)
        System.arraycopy(seqs, i + 1, seqs, i, n - i - 1);
        System.arraycopy(fences, i + 1, fences, i, n - i - 1);
        System.arraycopy(states, i + 1, states, i, n - i - 1);
        n--;
    }

    private void pushFree(long f) {
        if (freeN == free.length) free = java.util.Arrays.copyOf(free, freeN * 2);
        free[freeN++] = f;
    }
}
