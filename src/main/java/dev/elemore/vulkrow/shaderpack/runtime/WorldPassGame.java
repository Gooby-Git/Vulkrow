// the per-draw texture matrix follows Iris (LGPL-3.0-only) pipeline/transform/transformer/VanillaTransformer iris_TextureMat,
// located through Vitrail-Shaders (LGPL-3.0-only) NOTICE (glsl/GlslTranslator.java entry); behaviour matched, no code copied (see NOTICE).
package dev.elemore.vulkrow.shaderpack.runtime;

import net.vulkanmod.gl.VkGlFramebuffer;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.framebuffer.Framebuffer;
import net.vulkanmod.vulkan.framebuffer.RenderPass;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;

/**
 * Vulkrow's side of {@link WorldPass} in game: the pass switch (same order and state invalidation as
 * VulkanImage.endPassRunResume / PassResume) and the per-draw inputs (VRenderSystem matrices, the texture bound to
 * sampler 0, DrawIds). Render thread only. Nothing here has run in the game yet: expected, unverified.
 */
final class WorldPassGame implements WorldPass.Host, WorldPass.DrawSource {

    private final VulkrowVkBackend gpu;
    private RenderPass pass;
    private Framebuffer fb;
    private VkGlFramebuffer glFb;

    WorldPassGame(VulkrowVkBackend gpu) {
        this.gpu = gpu;
    }

    // ---- Host
    @Override
    public boolean vulkrowPassBound() {
        return Renderer.getInstance().getBoundRenderPass() != null;
    }

    @Override
    public void endVulkrowPass() {
        Renderer r = Renderer.getInstance();
        pass = r.getBoundRenderPass();
        fb = r.getBoundFramebuffer();
        glFb = VkGlFramebuffer.getBoundFramebuffer();
        r.endRenderPass();
        // int-2b: pack pipelines (depth bias / line width static) are bound until leave(): a GL polygon offset or line
        // width meanwhile is deferred to Vulkrow's next bind instead of landing between a pack bind and its draw
        r.invalidateBoundState();
    }

    @Override
    public void resumeVulkrowPass() {
        Renderer r = Renderer.getInstance();
        if (glFb == null && fb instanceof net.vulkanmod.vulkan.framebuffer.SceneTarget)
            r.getMainPass().rebindMainTarget();          // LOAD pass (the CLEAR pass is frame-start only)
        else if (fb != null) {
            r.beginRendering(pass, fb);
            VkGlFramebuffer.restoreBinding(glFb);
        }
        pass = null;
        fb = null;
        glFb = null;
    }

    @Override
    public void invalidateBoundState() {
        Renderer.getInstance().invalidateBoundState();
    }

    @Override
    public void reapplyDynamicState() {
        // int-2b: viewport/scissor only (dynamic in every pipeline). Depth bias / line width are NOT set
        // eagerly: invalidateBoundState marked them stale and Vulkrow's next bind sets the ones its pipeline declares
        // (setting line width here while a GUI pipeline is bound was the title-screen VUID-08608 of int-2).
        if (Renderer.getInstance().getBoundRenderPass() != null)
            dev.elemore.vulkrow.glshim.GlState.reapplyViewportAndScissor();
    }

    // ---- DrawSource
    @Override
    public void modelView(double[] out) {
        read(VRenderSystem.modelViewMatrix.buffer, out);
    }

    @Override
    public void projection(double[] out) {
        read(VRenderSystem.projectionMatrix.buffer, out);
    }

    private static void read(ByteBuffer b, double[] out) {
        ByteBuffer f = b.duplicate().order(ByteOrder.nativeOrder());
        for (int i = 0; i < 16; i++)
            out[i] = f.getFloat(i * 4);
    }

    @Override
    public Object texture() {
        return VTextureSelector.getBoundTexture(0);
    }

    @Override
    public long textureKey(Object tex) {
        return ((VulkanImage) tex).getImageView();
    }

    @Override
    public int importTexture(Object tex) {
        return gpu.importImage(tex, "draw texture");
    }

    @Override
    public boolean drawFog(float[] out) { // Iris's dynamic fog uniforms read RenderSystem at the program bind
        float[] c = com.mojang.blaze3d.systems.RenderSystem.getShaderFogColor();
        out[0] = c[0];
        out[1] = c[1];
        out[2] = c[2];
        out[3] = c[3];
        out[4] = com.mojang.blaze3d.systems.RenderSystem.getShaderFogStart();
        out[5] = com.mojang.blaze3d.systems.RenderSystem.getShaderFogEnd();
        return true;
    }

    @Override
    public void ids(Map<String, double[]> out) {
        // a run of a recorded buffer carries Iris's per-vertex values; any other draw gets Iris's uniform
        // fallback (CommonUniforms): entityId = the captured entity now, blockEntityId / currentRenderedItemId -1, entityColor 0
        boolean run = DrawIds.runSet;
        out.get("entityId")[0] = run ? DrawIds.runEntity : DrawIds.entity;
        out.get("blockEntityId")[0] = run ? DrawIds.runBlockEntity : -1;
        out.get("currentRenderedItemId")[0] = run ? DrawIds.runItem : -1;
        double[] c = out.get("entityColor");
        for (int i = 0; i < 4; i++)
            c[i] = run ? DrawIds.runColor[i] : 0;
        double[] moon = out.get("moon");
        if (moon != null)
            moon[0] = isMoon(VTextureSelector.getBoundTexture(0)) ? 1 : 0;
        double[] as = out.get("atlasSize"), ts = out.get("gtextureSize"); // (Iris CommonUniforms)
        if (as != null && ts != null) {
            Object b = VTextureSelector.getBoundTexture(0);
            net.vulkanmod.vulkan.texture.VulkanImage img = b instanceof net.vulkanmod.vulkan.texture.VulkanImage v ? v : null;
            ts[0] = img != null ? img.width : 0;
            ts[1] = img != null ? img.height : 0;
            boolean atlas = img != null && img == GameInputs.blockAtlas();
            as[0] = atlas ? img.width : 0;
            as[1] = atlas ? img.height : 0;
        }
        double[] cs = out.get(WorldPass.CUSTOM_SKY); // End sky = CUSTOM_SKY (Iris: no levelFogColor before it)
        if (cs != null) {
            var lvl = net.minecraft.client.Minecraft.getInstance().level;
            cs[0] = lvl != null && lvl.effects().skyType() != net.minecraft.client.renderer.DimensionSpecialEffects.SkyType.NORMAL ? 1 : 0;
        }
        double[] lw = out.get(WorldPass.LINE_WIDTH); // Iris iris_LineWidth (new lines)
        if (lw != null)
            lw[0] = com.mojang.blaze3d.systems.RenderSystem.getShaderLineWidth();
        double[] tm = out.get(WorldPass.TEXTURE_MATRIX0); // Iris iris_TextureMat = RenderSystem's texture matrix
        if (tm != null) {
            com.mojang.blaze3d.systems.RenderSystem.getTextureMatrix().get(TEX_MAT);
            for (int i = 0; i < 16; i++)
                tm[i] = TEX_MAT[i];
        }
        double[] ga = out.get("glintAlpha"); // (Iris VanillaTransformer isGlint)
        if (ga != null)
            ga[0] = com.mojang.blaze3d.systems.RenderSystem.getShaderGlintAlpha();
        double[] sc = out.get("shaderColor"); // stars (brightness) vs the void disc (0, 0, 0, 1)
        if (sc != null) {
            float[] col = com.mojang.blaze3d.systems.RenderSystem.getShaderColor();
            for (int i = 0; i < 4; i++)
                sc[i] = col[i];
        }
    }

    private static final float[] TEX_MAT = new float[16]; // render thread scratch

    private static final net.minecraft.resources.ResourceLocation MOON =
            net.minecraft.resources.ResourceLocation.withDefaultNamespace("textures/environment/moon_phases.png");

    /** the bound texture is vanilla's moon (Iris draws it with renderStage MOON, the sun with SUN) */
    private static boolean isMoon(Object bound) {
        if (bound == null)
            return false;
        var t = net.minecraft.client.Minecraft.getInstance().getTextureManager().getTexture(MOON, null);
        if (t == null)
            return false;
        var g = net.vulkanmod.gl.VkGlTexture.getTexture(t.getId());
        return g != null && g.getVulkanImage() == bound;
    }
}
