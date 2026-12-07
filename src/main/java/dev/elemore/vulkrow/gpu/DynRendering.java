package dev.elemore.vulkrow.gpu;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import static org.lwjgl.vulkan.VK10.*;

/**
 * the one way Vulkrow opens a rendering scope and describes the attachments a graphics pipeline is built for.
 * No VkRenderPass / VkFramebuffer exists anywhere any more: every recorder (VulkanMod's main pass,
 * api 4, the No-RT shadow raster, the shader-pack backend, the nav graph) begins dynamic rendering here and every pipeline
 * chains {@link #pipeline}. One rule for stencil, applied on both sides so scopes and pipelines always agree: a depth
 * format with a stencil aspect (D24S8, D32F_S8) is ALSO the stencil attachment (same view, the depth attachment's load and
 * store ops: the pack and nav render passes loaded / stored stencil with depth, VulkanMod's did not care; nothing tests
 * stencil), any other depth format has no stencil attachment.
 * <p>
 * Dynamic rendering is core from Vulkan 1.3 and part of the 1.4 baseline. On a device created below 1.3
 * the KHR entry points are used; the device enables VK_KHR_dynamic_rendering (NavDeviceFeatures).
 * Nothing here is a fallback: a device without dynamic rendering cannot run Vulkrow.
 */
public final class DynRendering {
    private DynRendering() {}

    /** formats whose depth image also carries stencil (the stencil attachment of a scope is then the same view) */
    public static boolean hasStencil(int depthFormat) {
        return switch (depthFormat) {
            case VK_FORMAT_D24_UNORM_S8_UINT, VK_FORMAT_D32_SFLOAT_S8_UINT, VK_FORMAT_D16_UNORM_S8_UINT, VK_FORMAT_S8_UINT -> true;
            default -> false;
        };
    }

    public static void begin(VkCommandBuffer cb, VkRenderingInfo info) {
        if (cb.getCapabilities().vkCmdBeginRendering != 0L) VK13.vkCmdBeginRendering(cb, info);
        else KHRDynamicRendering.vkCmdBeginRenderingKHR(cb, info);
    }

    public static void end(VkCommandBuffer cb) {
        if (cb.getCapabilities().vkCmdEndRendering != 0L) VK13.vkCmdEndRendering(cb);
        else KHRDynamicRendering.vkCmdEndRenderingKHR(cb);
    }

    /** {@code n} zeroed colour attachment infos (fill with {@link #color}) */
    public static VkRenderingAttachmentInfo.Buffer colors(MemoryStack s, int n) {
        VkRenderingAttachmentInfo.Buffer b = VkRenderingAttachmentInfo.calloc(n, s);
        for (int i = 0; i < n; i++) b.get(i).sType$Default();
        return b;
    }

    /** one colour attachment: float clear colour (used only when {@code loadOp} is CLEAR) */
    public static void color(VkRenderingAttachmentInfo a, long view, int layout, int loadOp, int storeOp, float r, float g, float b, float al) {
        a.sType$Default().imageView(view).imageLayout(layout).resolveMode(0).loadOp(loadOp).storeOp(storeOp);
        a.clearValue().color().float32(0, r).float32(1, g).float32(2, b).float32(3, al);
    }

    /** one colour attachment cleared to all-zero bits (integer formats: the G-buffer's invalid texel) */
    public static void colorZero(VkRenderingAttachmentInfo a, long view, int layout, int loadOp, int storeOp) {
        a.sType$Default().imageView(view).imageLayout(layout).resolveMode(0).loadOp(loadOp).storeOp(storeOp);
        a.clearValue().color().uint32(0, 0).uint32(1, 0).uint32(2, 0).uint32(3, 0);
    }

    public static VkRenderingAttachmentInfo depth(MemoryStack s, long view, int layout, int loadOp, int storeOp, float clearDepth) {
        VkRenderingAttachmentInfo a = VkRenderingAttachmentInfo.calloc(s).sType$Default().imageView(view).imageLayout(layout).resolveMode(0)
                .loadOp(loadOp).storeOp(storeOp);
        a.clearValue().depthStencil().depth(clearDepth).stencil(0);
        return a;
    }

    /**
     * The scope info over {@code w x h}. {@code colors} / {@code depth} may be null; {@code depthFormat} decides the stencil
     * attachment (see the class rule).
     */
    public static VkRenderingInfo info(MemoryStack s, int w, int h, VkRenderingAttachmentInfo.Buffer colors, VkRenderingAttachmentInfo depth, int depthFormat) {
        VkRenderingInfo ri = VkRenderingInfo.calloc(s).sType$Default().layerCount(1).viewMask(0);
        ri.renderArea().offset().set(0, 0);
        ri.renderArea().extent().set(w, h);
        if (colors != null) ri.pColorAttachments(colors);
        if (depth != null) {
            ri.pDepthAttachment(depth);
            if (hasStencil(depthFormat))
                ri.pStencilAttachment(VkRenderingAttachmentInfo.calloc(s).sType$Default().imageView(depth.imageView()).imageLayout(depth.imageLayout())
                        .resolveMode(0).loadOp(depth.loadOp()).storeOp(depth.storeOp())); // clear value: zero = stencil 0
        }
        return ri;
    }

    /**
     * The common shape: at most one colour (view 0 = none) and one depth (view 0 = none), begun. Viewport and scissor are
     * the caller's.
     */
    public static void beginSimple(VkCommandBuffer cb, int w, int h, long colorView, int colorLayout, int colorLoad, float[] clearRgba,
                                   long depthView, int depthFormat, int depthLayout, int depthLoad, float clearDepth) {
        try (MemoryStack s = MemoryStack.stackPush()) {
            VkRenderingAttachmentInfo.Buffer c = null;
            if (colorView != 0L) {
                c = colors(s, 1);
                float[] k = clearRgba != null ? clearRgba : new float[4];
                color(c.get(0), colorView, colorLayout, colorLoad, VK_ATTACHMENT_STORE_OP_STORE, k[0], k[1], k[2], k[3]);
            }
            VkRenderingAttachmentInfo d = depthView != 0L ? depth(s, depthView, depthLayout, depthLoad, VK_ATTACHMENT_STORE_OP_STORE, clearDepth) : null;
            begin(cb, info(s, w, h, c, d, depthFormat));
        }
    }

    /**
     * What a graphics pipeline chains instead of naming a render pass: its colour formats (index = fragment location) and
     * depth format (0 = none). The stencil format follows the class rule.
     */
    public static VkPipelineRenderingCreateInfo pipeline(MemoryStack s, int[] colorFormats, int depthFormat) {
        VkPipelineRenderingCreateInfo r = VkPipelineRenderingCreateInfo.calloc(s).sType$Default().viewMask(0);
        if (colorFormats != null && colorFormats.length > 0) r.pColorAttachmentFormats(s.ints(colorFormats));
        r.depthAttachmentFormat(depthFormat);
        r.stencilAttachmentFormat(hasStencil(depthFormat) ? depthFormat : VK_FORMAT_UNDEFINED);
        return r;
    }

    /** the device extension a pre-1.3 device enables for dynamic rendering (headless harness devices) */
    public static final String EXTENSION = KHRDynamicRendering.VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME;

    /** the dynamicRendering feature struct in front of {@code next}, for a device create chain (address) */
    public static long featureChain(MemoryStack s, long next) {
        return VkPhysicalDeviceDynamicRenderingFeatures.calloc(s).sType$Default().dynamicRendering(true).pNext(next).address();
    }

    /** {@link #pipeline} for at most one colour format (0 = none) */
    public static VkPipelineRenderingCreateInfo pipeline(MemoryStack s, int colorFormat, int depthFormat) {
        return pipeline(s, colorFormat != 0 ? new int[]{colorFormat} : null, depthFormat);
    }
}
