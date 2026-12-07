package dev.elemore.vulkrow.shaderpack.runtime;

import dev.elemore.vulkrow.frame.MainGraph.Slot;

/**
 * where the shader-pack executor's out-of-pass segments record. Part {@code pack} (graph): in the frame
 * graph's slot of the world stage that runs them ({@code render.MainSlots.run}, inside the open segment, NOT as the slot's EXTENSION
 * pass: a segment may leave the pack's world pass bound; the foreign scope is resumed only when nothing is bound). Legacy (the oracle): the scope
 * break of before ({@code VulkanImage.endPassRunResume}, always resumed). The recording itself (lc.segment, the world pass,
 * the pack's own scopes and image layouts) is unchanged; the pack world pass stays an adapter.
 */
final class PackSlots {
    private PackSlots() {
    }

    static void run(Slot slot, Runnable work) {
        if (dev.elemore.vulkrow.frame.Rw.PACK) dev.elemore.vulkrow.render.MainSlots.run(slot, work, false); // the world pass may stay bound: never an ext@ host
        else net.vulkanmod.vulkan.texture.VulkanImage.endPassRunResume(work);
    }
}
