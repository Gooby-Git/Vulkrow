package dev.elemore.vulkrow.shaderpack.runtime;

import com.mojang.blaze3d.vertex.VertexFormat;
import dev.elemore.vulkrow.debug.DebugSwitches;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.PipelineState;

import java.util.HashSet;
import java.util.Set;

/**
 * Game-side glue for {@link Substitution} (observe) and the world pass ({@link WorldPass}). Loaded only
 * once {@link Substitution#HOOK} is non-zero: with the pack off the renderer pays one volatile read per bind and one
 * per draw and never touches this class.
 */
public final class SubstitutionHook {

    private SubstitutionHook() {}

    private static volatile Set<String> rasterMods = Set.of();
    private static volatile String rasterModsSource = "";
    /** the live world pass (render thread), null outside a world-pass frame */
    static volatile WorldPass active;

    static Set<String> rasterMods() {
        String src = DebugSwitches.getOr(PackSwitches.RASTER_MODS, "");
        if (!src.equals(rasterModsSource)) {
            Set<String> s = new HashSet<>();
            for (String m : src.split(","))
                if (!m.isBlank())
                    s.add(m.trim());
            rasterMods = s;
            rasterModsSource = src;
        }
        return rasterMods;
    }

    public static void observe(String shader, VertexFormat format) {
        Substitution.observe(shader, format == null ? null : format.getElementAttributeNames(),
                dev.elemore.vulkrow.apiimpl.FrameHooks.context().inWorld(), rasterMods());
    }

    /** Renderer.bindGraphicsPipeline: true = the pack pipeline is bound instead (the caller skips the vanilla bind) */
    public static boolean bind(GraphicsPipeline pipeline) {
        int h = Substitution.HOOK;
        if ((h & Substitution.OBS) != 0)
            observe(pipeline.name, pipeline.getVertexFormat());
        WorldPass w = active;
        if (w == null || !net.vulkanmod.vulkan.Renderer.isRecording())
            return false;
        try {
            VertexFormat f = pipeline.getVertexFormat();
            PipelineState.BlendInfo b = PipelineState.blendInfo;
            // rain/snow use the particle shader: inside renderSnowAndRain the class is weather (separate decision key)
            boolean weather = DrawIds.weather;
            return w.onBind(weather ? WEATHER_KEYS.computeIfAbsent(pipeline, k -> new Object()) : pipeline,
                    weather ? "vulkrow:weather" : pipeline.name, f == null ? null : f.getElementAttributeNames(), VRenderSystem.topology,
                    VRenderSystem.depthTest, VRenderSystem.depthMask, VRenderSystem.cull, b.enabled, b.srcRgbFactor, b.dstRgbFactor,
                    b.srcAlphaFactor, b.dstAlphaFactor, dev.elemore.vulkrow.apiimpl.FrameHooks.context().inWorld(), drawState(b));
        } catch (RuntimeException e) { // never into vanilla rendering: the world pass turns itself off, this draw is raster
            w.failNow("bind " + pipeline.name + ": " + e);
            return false;
        }
    }

    /** the distinct draw states seen (a handful in vanilla): no allocation per bind once they exist */
    private static WorldPass.DrawState[] states = {WorldPass.DrawState.DEFAULT};

    /**
     * the rest of the bound GL state (VRenderSystem keeps glDepthFunc as the GL enum, before
     * Vulkrow's reversed-Z mirror; the pack's depth is standard Z, so the GL function applies as is).
     */
    static WorldPass.DrawState drawState(PipelineState.BlendInfo b) {
        int f = VRenderSystem.depthFun, m = VRenderSystem.colorMask, op = b.blendOp;
        float c = VRenderSystem.polygonOffsetConstant(), sl = VRenderSystem.polygonOffsetSlope();
        WorldPass.DrawState[] a = states;
        for (WorldPass.DrawState d : a)
            if (d.glDepthFunc() == f && d.colorMask() == m && d.biasConstant() == c && d.biasSlope() == sl && d.blendOp() == op)
                return d;
        WorldPass.DrawState d = new WorldPass.DrawState(f, m, c, sl, op);
        if (a.length < 64) { // render thread only
            a = java.util.Arrays.copyOf(a, a.length + 1);
            a[a.length - 1] = d;
            states = a;
        }
        return d;
    }

    private static final java.util.Map<Object, Object> WEATHER_KEYS = new java.util.IdentityHashMap<>();

    /**
     * BufferUploader.drawWithShader, before the shader is applied: true = skip this draw (the world pass is
     * drawing shadow casters and this shader has no shadow class; drawn raster it would land in the scene).
     */
    public static boolean drop(net.minecraft.client.renderer.ShaderInstance shader, VertexFormat format, VertexFormat.Mode mode) {
        WorldPass w = active;
        if (w == null || w.sub() != WorldPass.Sub.SHADOW)
            return false;
        try {
            return w.drops(shader, shader.getName(), format == null ? null : format.getElementAttributeNames(),
                    mode == VertexFormat.Mode.QUADS || mode == VertexFormat.Mode.TRIANGLES);
        } catch (RuntimeException e) {
            w.failNow("shadow caster " + shader.getName() + ": " + e);
            return true;
        }
    }

    /**
     * Renderer.uploadAndBindUBOs: true = a substituted draw follows and its descriptor sets are bound (skip the vanilla
     * ones). On a failure the world pass turns off and the vanilla pipeline is bound again, so the draw stays raster.
     */
    public static boolean beforeDraw(net.vulkanmod.vulkan.shader.Pipeline pipeline) {
        WorldPass w = active;
        if (w == null)
            return false;
        try {
            return w.beforeDraw();
        } catch (RuntimeException e) {
            w.failNow("draw: " + e);
            if (pipeline instanceof GraphicsPipeline gp)
                net.vulkanmod.vulkan.Renderer.getInstance().bindGraphicsPipeline(gp); // now raster (the world pass failed)
            return false;
        }
    }

    /**
     * DefaultMainPass.end with the world pass still live (WorldRenderEvents.END did not run): close its attachments,
     * mark it failed (PackRuntimeImpl turns it off for the session at the next world frame) and take the hook bit down.
     */
    public static void frameEnded() {
        WorldPass w = active;
        if (w == null)
            return;
        try {
            w.closeForForeign();
        } finally {
            w.failNow("the frame ended inside the world pass (WorldRenderEvents.END did not run)");
            active = null;
            Substitution.setBit(Substitution.WORLD, false);
        }
    }

    /**
     * true while the live world pass holds the recording state (its attachments are open, or it ended Vulkrow's
     * pass and would resume it on a foreign close). Pure (closes nothing). The world SUBSTITUTION bit stays set for the
     * whole frame; only this state forbids an in-stream copy (VulkrowGpuDevice.inFrameCopyPossible).
     */
    public static boolean worldPassHoldsRecording() {
        WorldPass w = active;
        return w != null && w.holdsRecording();
    }

    /** a render pass begin/end or an out-of-pass recording of Vulkrow's: close the world pass's attachments first */
    public static void closeForForeign() {
        WorldPass w = active;
        if (w != null)
            w.closeForForeign();
    }
}
