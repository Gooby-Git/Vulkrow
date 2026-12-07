package net.vulkanmod.vulkan.framebuffer;

import dev.elemore.vulkrow.gpu.DynRendering;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkPipelineRenderingCreateInfo;

import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;

/**
 * the attachment shape a VulkanMod graphics pipeline is built for and a rendering scope opens (colour formats
 * by location, depth format; 0 = none). Interned, so identity equals value: PipelineState keys pipelines by this instead
 * of a RenderPass object, and every scope with the same formats (main, aux, a GL framebuffer of the scene format, the
 * G-buffer phases' own shape) shares one pipeline per state. Under render passes the main and aux passes were two
 * identities and built the same pipeline twice.
 */
public final class AttachmentFormats {
    private static final ConcurrentHashMap<String, AttachmentFormats> INTERN = new ConcurrentHashMap<>();

    private final int[] colors;
    private final int depth;

    private AttachmentFormats(int[] colors, int depth) {
        this.colors = colors;
        this.depth = depth;
    }

    /** {@code colors}: formats by fragment location (null or empty = no colour); {@code depth} 0 = none */
    public static AttachmentFormats of(int[] colors, int depth) {
        int[] c = colors == null ? new int[0] : colors.clone();
        return INTERN.computeIfAbsent(Arrays.toString(c) + "|" + depth, k -> new AttachmentFormats(c, depth));
    }

    public int colorCount() {
        return colors.length;
    }

    /** colour format at location {@code i} */
    public int color(int i) {
        return colors[i];
    }

    /** location 0's format, 0 when there is no colour */
    public int firstColor() {
        return colors.length == 0 ? 0 : colors[0];
    }

    public int depth() {
        return depth;
    }

    /** the pipeline-side description (DynRendering's stencil rule included) */
    public VkPipelineRenderingCreateInfo pipelineInfo(MemoryStack s) {
        return DynRendering.pipeline(s, colors, depth);
    }

    @Override
    public String toString() {
        return "AttachmentFormats" + Arrays.toString(colors) + "/" + depth;
    }
}
