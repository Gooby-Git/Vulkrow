package dev.elemore.vulkrow.apiimpl;

import dev.elemore.vulkrow.api.FrameStage;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.shader.PipelineState;

/**
 * Vulkrow internal: the "leave the state as you found it" rule for frame hooks. Captured into static fields before
 * each hook (no allocation), compared after: bound framebuffer, blend enable, depth test / write / func, cull, colour mask.
 * Under -ea a difference is an AssertionError; otherwise it is logged once per hook class and stage, naming the fields that
 * differ with their before / after values (the old single line for the whole session named neither),
 * and the state restored (the bound framebuffer is only reported: a hook that leaves another one bound must fix itself).
 * a framebuffer left unbound by an armed graph slot's lazy entry is not a change ({@link #framebufferKept}).
 */
final class StateGuard {
    private static Object framebuffer;
    private static boolean blend, depthTest, depthMask, cull;
    private static int depthFun, colorMask;
    /** hook class + stage already logged (only touched on a mismatch: no allocation on the normal path); capped */
    private static final java.util.Set<String> warned = new java.util.HashSet<>();
    static final int MAX_WARNED = 16;
    static boolean assertionsOn;

    static {
        boolean a = false;
        assert a = true;
        assertionsOn = a;
    }

    private StateGuard() {
    }

    static void capture() {
        Renderer r = Renderer.getInstance();
        framebuffer = r != null ? r.getBoundFramebuffer() : null;
        blend = PipelineState.blendInfo.enabled;
        depthTest = VRenderSystem.depthTest;
        depthMask = VRenderSystem.depthMask;
        depthFun = VRenderSystem.depthFun;
        cull = VRenderSystem.cull;
        colorMask = VRenderSystem.colorMask;
    }

    static void verifyAndRestore(Object hook, FrameStage stage) {
        Renderer r = Renderer.getInstance();
        Object fb = r != null ? r.getBoundFramebuffer() : null;
        if (framebufferKept(framebuffer, fb, net.vulkanmod.vulkan.texture.VulkanImage.suspendedFramebuffer())) fb = framebuffer;
        boolean same = fb == framebuffer && blend == PipelineState.blendInfo.enabled && depthTest == VRenderSystem.depthTest
                && depthMask == VRenderSystem.depthMask && depthFun == VRenderSystem.depthFun && cull == VRenderSystem.cull
                && colorMask == VRenderSystem.colorMask;
        if (same) return;
        String diff = diff(framebuffer, fb, blend, PipelineState.blendInfo.enabled, depthTest, VRenderSystem.depthTest, depthMask, VRenderSystem.depthMask,
                depthFun, VRenderSystem.depthFun, cull, VRenderSystem.cull, colorMask, VRenderSystem.colorMask);
        String what = "frame hook " + hook.getClass().getName() + " at " + stage + " changed the render state and did not restore it: " + diff;
        String key = hook.getClass().getName() + "@" + stage;
        if (warned.size() < MAX_WARNED && warned.add(key))
            net.vulkanmod.Initializer.LOGGER.error("Vulkrow: {} (restored; logged once per hook and stage)", what);
        PipelineState.blendInfo.enabled = blend;
        VRenderSystem.depthTest = depthTest;
        VRenderSystem.depthMask = depthMask;
        VRenderSystem.depthFun = depthFun;
        VRenderSystem.cull = cull;
        VRenderSystem.colorMask = colorMask;
        if (assertionsOn) throw new AssertionError("Vulkrow: " + what);
    }

    /**
     * the bound framebuffer counts as kept when it did not change, or when the only change is the armed graph
     * slot's lazy entry (MainSlots.lazyEnter, enterPasses): an Vulkrow subscriber of the run ended the
     * bound scope and left it SUSPENDED ({@code suspended}, VulkanImage), and the run's end resumes exactly that one
     * (VulkanImage.resumeSuspended) before any later draw; a later subscriber that joins main (binds it again) is the same.
     * Before and after are each that suspended framebuffer or none. Pure (StateGuardTest).
     */
    static boolean framebufferKept(Object before, Object after, Object suspended) {
        if (before == after) return true;
        return suspended != null && (before == suspended || before == null) && (after == suspended || after == null);
    }

    /** "field before->after" for every field that differs (pure: StateGuardTest) */
    static String diff(Object fb0, Object fb1, boolean blend0, boolean blend1, boolean depthTest0, boolean depthTest1, boolean depthMask0, boolean depthMask1,
                       int depthFun0, int depthFun1, boolean cull0, boolean cull1, int colorMask0, int colorMask1) {
        StringBuilder b = new StringBuilder();
        if (fb0 != fb1) b.append("framebuffer ").append(name(fb0)).append("->").append(name(fb1)).append(" (not restored); ");
        if (blend0 != blend1) b.append("blend ").append(blend0).append("->").append(blend1).append("; ");
        if (depthTest0 != depthTest1) b.append("depthTest ").append(depthTest0).append("->").append(depthTest1).append("; ");
        if (depthMask0 != depthMask1) b.append("depthMask ").append(depthMask0).append("->").append(depthMask1).append("; ");
        if (depthFun0 != depthFun1) b.append("depthFun ").append(depthFun0).append("->").append(depthFun1).append("; ");
        if (cull0 != cull1) b.append("cull ").append(cull0).append("->").append(cull1).append("; ");
        if (colorMask0 != colorMask1) b.append("colorMask 0x").append(Integer.toHexString(colorMask0)).append("->0x").append(Integer.toHexString(colorMask1)).append("; ");
        return b.length() == 0 ? "(no field differs)" : b.substring(0, b.length() - 2);
    }

    private static String name(Object o) {
        return o == null ? "none" : o.getClass().getSimpleName() + "@" + Integer.toHexString(System.identityHashCode(o));
    }
}
