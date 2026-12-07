package net.vulkanmod.render;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.RenderType;
import net.vulkanmod.render.chunk.build.thread.ThreadBuilderPack;
import net.vulkanmod.render.shader.ShaderLoadUtil;
import net.vulkanmod.render.vertex.CustomVertexFormat;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.Pipeline;

import java.util.function.Function;

public abstract class PipelineManager {
    public static VertexFormat terrainVertexFormat;

    public static void setTerrainVertexFormat(VertexFormat format) {
        terrainVertexFormat = format;
    }

    static GraphicsPipeline
            terrainShader, terrainShaderEarlyZ,
            fastBlitPipeline, cloudsPipeline;
    /** world-arena terrain (firstInstance = section offset from a frame origin, terrain_world.vsh); null when the vertex format is not the compressed one */
    static GraphicsPipeline terrainWorldShader, terrainWorldShaderEarlyZ;

    private static Function<TerrainRenderType, GraphicsPipeline> shaderGetter;

    public static void init() {
        // Vulkrow: FULL pack mode meshes 36-byte sections from the start; switchTerrainFormat changes it at runtime
        setTerrainVertexFormat(dev.elemore.vulkrow.shaderpack.runtime.PackStartup.FULL
                ? CustomVertexFormat.PACK_WIDE_TERRAIN : CustomVertexFormat.COMPRESSED_TERRAIN);
        createBasicPipelines();
        setDefaultShader();
        ThreadBuilderPack.defaultTerrainBuilderConstructor();
    }

    /**
     * the terrain pipelines for {@code format}'s stride. Render thread, chunk builders
     * stopped. The new basic set is built first (a failure leaves the old format and pipelines in place and throws);
     * then every terrain pipeline of the old format (basic, world-arena, sprite variant, G-buffer variants)
     * is freed after the frames in flight (Pipeline.scheduleCleanUp: a recorded frame may still bind it) and the
     * lazily built variants are rebuilt on first use. The default getter reads the fields, so it follows; blit and
     * clouds do not depend on the terrain format and stay.
     *
     * @return the number of old pipelines scheduled for destruction
     */
    public static int switchTerrainFormat(VertexFormat format) {
        if (format == terrainVertexFormat)
            return 0;
        VertexFormat old = terrainVertexFormat;
        GraphicsPipeline nShader, nEarlyZ, nWorld = null, nWorldEarlyZ = null;
        setTerrainVertexFormat(format);
        java.util.List<GraphicsPipeline> made = new java.util.ArrayList<>();
        try {
            made.add(nEarlyZ = createPipeline("terrain_early_z", format));
            made.add(nShader = createPipeline("terrain", format));
            if (format == CustomVertexFormat.COMPRESSED_TERRAIN) {
                made.add(nWorldEarlyZ = createPipeline("terrain_world_early_z", format));
                made.add(nWorld = createPipeline("terrain_world", format));
            }
        } catch (RuntimeException e) {
            setTerrainVertexFormat(old);
            made.forEach(GraphicsPipeline::cleanUp); // never bound
            throw e;
        }
        java.util.List<GraphicsPipeline> retired = new java.util.ArrayList<>();
        for (GraphicsPipeline p : new GraphicsPipeline[]{terrainShader, terrainShaderEarlyZ, terrainWorldShader, terrainWorldShaderEarlyZ,
                terrainVoxel, terrainWorldVoxel, terrainGb, terrainGbVoxel, terrainGbTrans, terrainWorldGb, terrainWorldGbVoxel, terrainWorldGbTrans})
            if (p != null)
                retired.add(p);
        terrainShader = nShader;
        terrainShaderEarlyZ = nEarlyZ;
        terrainWorldShader = nWorld;
        terrainWorldShaderEarlyZ = nWorldEarlyZ;
        terrainVoxel = terrainWorldVoxel = null;
        terrainGb = terrainGbVoxel = terrainGbTrans = terrainWorldGb = terrainWorldGbVoxel = terrainWorldGbTrans = null;
        spriteFrame = gbufferFrame = false;
        retired.forEach(GraphicsPipeline::scheduleCleanUp);
        return retired.size();
    }

    /** live terrain pipelines (basic + world + built variants), for the switch log line and memStats */
    public static int terrainPipelineCount() {
        int n = 0;
        for (GraphicsPipeline p : new GraphicsPipeline[]{terrainShader, terrainShaderEarlyZ, terrainWorldShader, terrainWorldShaderEarlyZ,
                terrainVoxel, terrainWorldVoxel, terrainGb, terrainGbVoxel, terrainGbTrans, terrainWorldGb, terrainWorldGbVoxel, terrainWorldGbTrans})
            if (p != null)
                n++;
        return n;
    }

    public static void setDefaultShader() {
        setShaderGetter(
                renderType -> renderType == TerrainRenderType.TRANSLUCENT ? (gbufferFrame ? terrainGbTrans : terrainShaderEarlyZ)
                        : gbufferFrame ? (spriteFrame ? terrainGbVoxel : terrainGb) : (spriteFrame ? terrainVoxel : terrainShader));
        defaultGetter = true;
    }

    /** the define of the voxel-reactive terrain variant (terrain.vsh / terrain_world.vsh / terrain.fsh) */
    public static final String VOXEL_SPRITES_DEFINE = "VULKROW_VOXEL_SPRITES";
    /** voxel-reactive variants of terrain / terrain_world (same json, same names); built the first frame they are wanted */
    static GraphicsPipeline terrainVoxel, terrainWorldVoxel;
    private static boolean voxelFailed;
    /** this world frame draws opaque terrain with the sprite-marker variant */
    private static boolean spriteFrame;

    /**
     * , once per world frame (TemporalRuntime, render thread, before terrain): {@code want} = Voxel-Aware reactive mask with a
     * temporal upscaler and the velocity pass this frame. Opaque terrain then draws with the variant that writes the animated-sprite
     * marker into the colour alpha. Returns whether it does: not with another terrain program (mod / pack getter), not without the
     * compressed vertex, not after a failed build (logged once). Default path: nothing is built, the getter is unchanged.
     */
    public static boolean beginSpriteFrame(boolean want) {
        spriteFrame = false;
        if (!want || !defaultGetter || voxelFailed || terrainVertexFormat != CustomVertexFormat.COMPRESSED_TERRAIN)
            return false;
        if (terrainVoxel == null) {
            try {
                terrainVoxel = createPipeline("terrain", terrainVertexFormat, VOXEL_SPRITES_DEFINE);
                if (terrainWorldShader != null)
                    terrainWorldVoxel = createPipeline("terrain_world", terrainVertexFormat, VOXEL_SPRITES_DEFINE);
                net.vulkanmod.Initializer.LOGGER.info("Vulkrow: voxel reactive mask: sprite-marker terrain variant built (terrain{})",
                        terrainWorldVoxel != null ? " + terrain_world" : "");
            } catch (RuntimeException e) {
                voxelFailed = true;
                if (terrainVoxel != null) terrainVoxel.cleanUp();
                terrainVoxel = terrainWorldVoxel = null;
                net.vulkanmod.Initializer.LOGGER.warn("Vulkrow: voxel reactive mask: sprite-marker terrain variant failed ({}); no sprite class this session", e.toString());
                return false;
            }
        }
        spriteFrame = true;
        return true;
    }

    /** the No-RT G-buffer defines (terrain.vsh/.fsh, terrain_early_z.fsh) */
    public static final String GBUFFER_DEFINE = "VULKROW_GBUFFER", GBUFFER_TRANSLUCENT_DEFINE = "VULKROW_GBUFFER_TRANSLUCENT";
    /** the compact layout (include/gbuffer.glsl second half, nav.gbuffer.GBufferCompact) instead of the wide one */
    public static final String GBUFFER_COMPACT_DEFINE = dev.elemore.vulkrow.nav.gbuffer.GBufferCompact.DEFINE;
    /** No-RT G-buffer variants (opaque, opaque + sprite marker, translucent front surface; world-arena twins). Built the first frame they are wanted. */
    static GraphicsPipeline terrainGb, terrainGbVoxel, terrainGbTrans, terrainWorldGb, terrainWorldGbVoxel, terrainWorldGbTrans;
    private static boolean gbufferFailed;
    /** the layout the built variants write (fixed for the session: DeferredRuntime.COMPACT) */
    private static boolean gbufferCompact;
    /** this world frame draws terrain with the G-buffer variants */
    private static boolean gbufferFrame;

    /**
     * , once per world frame before terrain (DeferredRuntime): {@code want} = the No-RT tier runs its G-buffer this frame.
     * Same rules as {@link #beginSpriteFrame}: only with the default terrain getter and the compressed vertex, nothing built
     * on the default path, a failed build is logged once and the tier draws without a G-buffer for the session.
     * {@code compact}: the variants write the compact layout; a change rebuilds them (never inside a frame).
     */
    public static boolean beginGBufferFrame(boolean want, boolean compact) {
        gbufferFrame = false;
        if (!want || !defaultGetter || gbufferFailed || terrainVertexFormat != CustomVertexFormat.COMPRESSED_TERRAIN)
            return false;
        if (terrainGb != null && gbufferCompact != compact) { // frames in flight may still use the old variants: deferred frees
            for (GraphicsPipeline old : new GraphicsPipeline[]{terrainGb, terrainGbVoxel, terrainGbTrans, terrainWorldGb, terrainWorldGbVoxel, terrainWorldGbTrans})
                if (old != null) net.vulkanmod.vulkan.memory.MemoryManager.getInstance().addFrameOp(old::cleanUp);
            terrainGb = terrainGbVoxel = terrainGbTrans = terrainWorldGb = terrainWorldGbVoxel = terrainWorldGbTrans = null;
        }
        if (terrainGb == null) {
            try {
                String gb = compact ? GBUFFER_DEFINE + "\n#define " + GBUFFER_COMPACT_DEFINE : GBUFFER_DEFINE;
                String both = gb + "\n#define " + VOXEL_SPRITES_DEFINE;
                String trans = gb + "\n#define " + GBUFFER_TRANSLUCENT_DEFINE;
                gbufferCompact = compact;
                terrainGb = createGBufferPipeline("terrain", gb, false);
                terrainGbVoxel = createGBufferPipeline("terrain", both, false);
                terrainGbTrans = createGBufferPipeline("terrain_early_z", trans, true);
                if (terrainWorldShader != null) {
                    terrainWorldGb = createGBufferPipeline("terrain_world", gb, false);
                    terrainWorldGbVoxel = createGBufferPipeline("terrain_world", both, false);
                    terrainWorldGbTrans = createGBufferPipeline("terrain_world_early_z", trans, true);
                }
                net.vulkanmod.Initializer.LOGGER.info("Vulkrow: No-RT G-buffer terrain variants built ({} pipelines, {} layout)", terrainWorldGb != null ? 6 : 3,
                        compact ? "compact 16 B/px" : "wide 24 B/px");
            } catch (RuntimeException e) {
                gbufferFailed = true;
                destroyGBufferPipelines();
                net.vulkanmod.Initializer.LOGGER.warn("Vulkrow: No-RT G-buffer terrain variants failed ({}); the No-RT tier draws without a G-buffer this session", e.toString());
                return false;
            }
        }
        gbufferFrame = true;
        return true;
    }

    /** world end (or any exit from the world phase) */
    public static void endGBufferFrame() {
        gbufferFrame = false;
    }

    public static boolean gbufferFrame() {
        return gbufferFrame;
    }

    private static void destroyGBufferPipelines() {
        for (GraphicsPipeline p : new GraphicsPipeline[]{terrainGb, terrainGbVoxel, terrainGbTrans, terrainWorldGb, terrainWorldGbVoxel, terrainWorldGbTrans})
            if (p != null) p.cleanUp();
        terrainGb = terrainGbVoxel = terrainGbTrans = terrainWorldGb = terrainWorldGbVoxel = terrainWorldGbTrans = null;
        gbufferFrame = false;
    }

    /**
     * {@code configName}'s json with the material samplers appended (opaque: Sampler3 cell map, Sampler5 _s, Sampler6 _n
     * = bindings 4, 5, 6; translucent: Sampler3 cell map, Sampler4 material table = 4, 5); the same shader files with
     * {@code defines}. The pipeline binds the material textures itself (Pipeline.materialSamplers).
     */
    private static GraphicsPipeline createGBufferPipeline(String configName, String defines, boolean translucent) {
        Pipeline.Builder pipelineBuilder = new Pipeline.Builder(terrainVertexFormat, configName);
        JsonObject config = ShaderLoadUtil.getJsonConfig("basic", configName).deepCopy();
        com.google.gson.JsonArray samplers = config.getAsJsonArray("samplers");
        for (String n : translucent ? new String[]{"Sampler3", "Sampler4"} : new String[]{"Sampler3", "Sampler5", "Sampler6"}) {
            JsonObject o = new JsonObject();
            o.addProperty("name", n);
            samplers.add(o);
        }
        pipelineBuilder.parseBindings(config);
        ShaderLoadUtil.loadShaders(pipelineBuilder, config, configName, "basic", defines);
        GraphicsPipeline p = pipelineBuilder.createGraphicsPipeline();
        p.materialSamplers = translucent ? Pipeline.MATERIAL_TRANSLUCENT : Pipeline.MATERIAL_OPAQUE;
        return p;
    }

    /** world end (or any exit from the world phase): back to the default terrain pipelines */
    public static void endSpriteFrame() {
        spriteFrame = false;
    }

    /** the sprite-marker variant draws this frame */
    public static boolean spriteFrame() {
        return spriteFrame;
    }

    private static void createBasicPipelines() {
        terrainShaderEarlyZ = createPipeline("terrain_early_z" /* lower-case: ResourceLocation rejects "Z" (boot ERROR "Invalid path in mod resource-pack vulkrow") */, terrainVertexFormat);
        terrainShader = createPipeline("terrain", terrainVertexFormat);
        fastBlitPipeline = createPipeline("blit", CustomVertexFormat.NONE);
        cloudsPipeline = createPipeline("clouds", DefaultVertexFormat.POSITION_COLOR);
        if (terrainVertexFormat == CustomVertexFormat.COMPRESSED_TERRAIN) { // terrain_world.vsh reads the compressed vertex only
            terrainWorldShaderEarlyZ = createPipeline("terrain_world_early_z", terrainVertexFormat);
            terrainWorldShader = createPipeline("terrain_world", terrainVertexFormat);
        }
    }

    private static GraphicsPipeline createPipeline(String configName, VertexFormat vertexFormat) {
        return createPipeline(configName, vertexFormat, null);
    }

    private static GraphicsPipeline createPipeline(String configName, VertexFormat vertexFormat, String define) {
        Pipeline.Builder pipelineBuilder = new Pipeline.Builder(vertexFormat, configName);

        JsonObject config = ShaderLoadUtil.getJsonConfig("basic", configName);
        pipelineBuilder.parseBindings(config);

        ShaderLoadUtil.loadShaders(pipelineBuilder, config, configName, "basic", define);

        return pipelineBuilder.createGraphicsPipeline();
    }

    public static GraphicsPipeline getTerrainShader(TerrainRenderType renderType) {
        return shaderGetter.apply(renderType);
    }

    public static void setShaderGetter(Function<TerrainRenderType, GraphicsPipeline> consumer) {
        shaderGetter = consumer;
        defaultGetter = false; // another terrain program (a mod or pack path): world-arena drawing stays off
    }

    /** the world-arena terrain pipeline of a layer (translucent: early-Z variant, as {@link #setDefaultShader}); null if unavailable */
    public static GraphicsPipeline getTerrainWorldShader(TerrainRenderType renderType) {
        return renderType == TerrainRenderType.TRANSLUCENT ? (gbufferFrame && terrainWorldGbTrans != null ? terrainWorldGbTrans : terrainWorldShaderEarlyZ)
                : gbufferFrame && terrainWorldGb != null ? (spriteFrame ? terrainWorldGbVoxel : terrainWorldGb)
                : (spriteFrame && terrainWorldVoxel != null ? terrainWorldVoxel : terrainWorldShader);
    }

    /** world-arena terrain can draw (compressed vertex format, pipelines built, default terrain shaders) */
    public static boolean terrainWorldAvailable() {
        return terrainWorldShader != null && terrainWorldShaderEarlyZ != null && defaultGetter;
    }

    private static boolean defaultGetter;

    public static GraphicsPipeline getTerrainDirectShader(RenderType renderType) {
        return terrainShader;
    }

    public static GraphicsPipeline getTerrainIndirectShader(RenderType renderType) {
        return terrainShaderEarlyZ;
    }

    public static GraphicsPipeline getFastBlitPipeline() {
        return fastBlitPipeline;
    }

    public static GraphicsPipeline getCloudsPipeline() {
        return cloudsPipeline;
    }

    public static void destroyPipelines() {
        terrainShaderEarlyZ.cleanUp();
        terrainShader.cleanUp();
        fastBlitPipeline.cleanUp();
        cloudsPipeline.cleanUp();
        if (terrainWorldShader != null) terrainWorldShader.cleanUp();
        if (terrainVoxel != null) terrainVoxel.cleanUp();
        if (terrainWorldVoxel != null) terrainWorldVoxel.cleanUp();
        terrainVoxel = terrainWorldVoxel = null;
        spriteFrame = false;
        if (terrainWorldShaderEarlyZ != null) terrainWorldShaderEarlyZ.cleanUp();
        destroyGBufferPipelines();
        terrainWorldShader = terrainWorldShaderEarlyZ = null;
    }
}
