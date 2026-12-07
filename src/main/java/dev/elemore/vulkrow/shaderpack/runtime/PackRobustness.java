package dev.elemore.vulkrow.shaderpack.runtime;

import dev.elemore.vulkrow.vk.DeviceProfile;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkPipelineRobustnessCreateInfoEXT;

import static org.lwjgl.vulkan.EXTPipelineRobustness.*;

/**
 * robust buffer / image access for SHADER PACK pipelines only (per pipeline, VK_EXT_pipeline_robustness = Vulkan 1.4 core,
 * with VK_EXT_robustness2's tight bounds where supported), so a pack's out-of-bounds SSBO / UBO / vertex / image access returns zero
 * or is dropped instead of reading or corrupting other GPU memory (a corrupted indirect buffer or descriptor is a GPU hang that
 * resets the whole card on RDNA4 + this kernel). Vulkrow's own pipelines keep the device default (no cost on terrain).
 * what the device offers and what is enabled is {@link DeviceProfile#packRobustness()} (switch
 * {@code -Dvulkrow.pack.robustness=off}); this class only builds the per-pipeline create info.
 */
public final class PackRobustness {
    private PackRobustness() {}

    /** a pack pipeline: the VkPipelineRobustnessCreateInfo to chain in front of {@code next}, or {@code next} when off */
    public static long pipelineInfo(MemoryStack s, DeviceProfile.PackRobust c, long next) {
        if (!c.pipelineRobustness())
            return next;
        int buf = c.buffer2() ? VK_PIPELINE_ROBUSTNESS_BUFFER_BEHAVIOR_ROBUST_BUFFER_ACCESS_2_EXT
                : c.buffer1() ? VK_PIPELINE_ROBUSTNESS_BUFFER_BEHAVIOR_ROBUST_BUFFER_ACCESS_EXT : VK_PIPELINE_ROBUSTNESS_BUFFER_BEHAVIOR_DEVICE_DEFAULT_EXT;
        int img = c.image2() ? VK_PIPELINE_ROBUSTNESS_IMAGE_BEHAVIOR_ROBUST_IMAGE_ACCESS_2_EXT : VK_PIPELINE_ROBUSTNESS_IMAGE_BEHAVIOR_DEVICE_DEFAULT_EXT;
        return VkPipelineRobustnessCreateInfoEXT.calloc(s).sType$Default().storageBuffers(buf).uniformBuffers(buf).vertexInputs(buf)
                .images(img).pNext(next).address();
    }
}
