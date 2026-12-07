package net.vulkanmod.render.chunk;

import com.google.common.collect.Sets;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.SheetedDecalTextureGenerator;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderBuffers;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.resources.model.ModelBakery;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.BlockDestructionProgress;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import dev.elemore.vulkrow.chunk.ChunkDeferPolicy;
import dev.elemore.vulkrow.chunk.SyncWaitSet;
import dev.elemore.vulkrow.config.VulkrowOptions;
import net.vulkanmod.Initializer;
import net.vulkanmod.render.PipelineManager;
import net.vulkanmod.render.chunk.buffer.DrawBuffers;
import net.vulkanmod.render.chunk.buffer.UploadManager;
import net.vulkanmod.render.chunk.build.RenderRegionBuilder;
import net.vulkanmod.render.chunk.build.task.TaskDispatcher;
import net.vulkanmod.render.chunk.build.task.ChunkTask;
import net.vulkanmod.render.chunk.graph.SectionGraph;
import net.vulkanmod.render.profiling.BuildTimeProfiler;
import net.vulkanmod.render.profiling.Profiler;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.memory.buffer.Buffer;
import net.vulkanmod.vulkan.memory.buffer.IndexBuffer;
import net.vulkanmod.vulkan.memory.buffer.IndirectBuffer;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;

import java.util.*;

public class WorldRenderer {
    private static WorldRenderer INSTANCE;

    private final Minecraft minecraft;
    private ClientLevel level;
    private int renderDistance;
    private final RenderBuffers renderBuffers;

    private Vec3 cameraPos;
    private int lastCameraSectionX;
    private int lastCameraSectionY;
    private int lastCameraSectionZ;
    private float lastCameraX;
    private float lastCameraY;
    private float lastCameraZ;
    private float lastCamRotX;
    private float lastCamRotY;

    private SectionGrid sectionGrid;

    private SectionGraph sectionGraph;
    private boolean graphNeedsUpdate;
    /** perf/hitches (graph cache): a full (non translucent-resort) section upload may have changed connectivity. */
    private boolean graphStructureDirty = true;

    private final Set<BlockEntity> globalBlockEntities = Sets.newHashSet();

    private final TaskDispatcher taskDispatcher;

    private double xTransparentOld;
    private double yTransparentOld;
    private double zTransparentOld;

    IndirectBuffer[] indirectBuffers;

    /** the current grid's world terrain arena (null = per-area buffers), decided at allChanged */
    private net.vulkanmod.render.chunk.buffer.WorldArena worldArena;
    private final net.vulkanmod.render.chunk.buffer.TerrainCommandWriter worldWriter = new net.vulkanmod.render.chunk.buffer.TerrainCommandWriter();
    private String worldArenaDecision = "";

    public RenderRegionBuilder renderRegionCache;

    private final List<Runnable> onAllChangedCallbacks = new ObjectArrayList<>();

    private WorldRenderer(RenderBuffers renderBuffers) {
        this.minecraft = Minecraft.getInstance();
        this.renderBuffers = renderBuffers;
        this.renderRegionCache = new RenderRegionBuilder();
        this.taskDispatcher = new TaskDispatcher();
        ChunkTask.setTaskDispatcher(this.taskDispatcher);
        allocateIndirectBuffers(); // once; the slot count (Renderer.getFramesNum) never changes
        TerrainRenderType.updateMapping();
    }

    private void allocateIndirectBuffers() {
        if (this.indirectBuffers != null)
            Arrays.stream(this.indirectBuffers).forEach(Buffer::scheduleFree);

        this.indirectBuffers = new IndirectBuffer[Renderer.getFramesNum()];

        for (int i = 0; i < this.indirectBuffers.length; ++i) {
            this.indirectBuffers[i] = new IndirectBuffer(1000000, MemoryTypes.HOST_MEM);
        }
    }

    public static WorldRenderer init(RenderBuffers renderBuffers) {
        if (INSTANCE != null)
            return INSTANCE;
        INSTANCE = new WorldRenderer(renderBuffers);
        dev.elemore.vulkrow.anim.render.AnimRenderer.install(); // the block-animation overlay goes live
        dev.elemore.vulkrow.anim.inst.InstLayer.install(); // swinging chains / lanterns
        return INSTANCE;
    }

    public static WorldRenderer getInstance() {
        return INSTANCE;
    }

    public static ClientLevel getLevel() {
        return INSTANCE.level;
    }

    public static Vec3 getCameraPos() {
        return INSTANCE.cameraPos;
    }

    private void benchCallback() {
        BuildTimeProfiler.runBench(this.graphNeedsUpdate || !this.taskDispatcher.isIdle());
    }

    private int pruneTick;

    public void setupRenderer(Camera camera, Frustum frustum, boolean isCapturedFrustum, boolean spectator) {
        if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.enter(dev.elemore.vulkrow.diag.SlowFrames.Phase.SETUP_TERRAIN); // perf/frame-attrib
        Profiler profiler = Profiler.getMainProfiler();
        profiler.push("Setup_Renderer");
        if (this.mainCull != null && this.mainCull.retestPending()) { // as below, for the graph cull
            this.mainCull.disarm();
            if (!this.hizDropLogged) {
                this.hizDropLogged = true;
                Initializer.LOGGER.warn("Vulkrow: a GPU-cull Hi-Z retest was never run (no terrain layer after the opaque ones); dropped");
            }
        }
        // a Hi-Z retest the last frame never reached (no CUTOUT call and no later terrain layer) belongs to that frame
        if (this.terrainCull != null && this.terrainCull.retestPending()) {
            this.terrainCull.dropRetest();
            if (!this.hizDropLogged) {
                this.hizDropLogged = true;
                Initializer.LOGGER.warn("Vulkrow: a GPU-cull Hi-Z retest was never run (no terrain layer after the opaque ones); dropped");
            }
        }

        benchCallback();

        this.cameraPos = camera.getPosition();
        // prune chunk-status entries far outside the client chunk cache (radius renderDistance + 3) every 600 frames
        if (++this.pruneTick % 600 == 0 && ChunkStatusMap.INSTANCE != null) {
            ChunkStatusMap.INSTANCE.prune(net.minecraft.core.SectionPos.blockToSectionCoord(this.cameraPos.x),
                    net.minecraft.core.SectionPos.blockToSectionCoord(this.cameraPos.z), this.renderDistance + 8);
            this.resyncColumnReadiness(); // readiness flags follow events; this catches a missed one
        }
        if (this.minecraft.options.getEffectiveRenderDistance() != this.renderDistance) {
            this.allChanged();
        }

        this.level.getProfiler().push("camera");
        float cameraX = (float) cameraPos.x();
        float cameraY = (float) cameraPos.y();
        float cameraZ = (float) cameraPos.z();
        int sectionX = SectionPos.posToSectionCoord(cameraX);
        int sectionY = SectionPos.posToSectionCoord(cameraY);
        int sectionZ = SectionPos.posToSectionCoord(cameraZ);

        profiler.push("reposition");
        if (this.lastCameraSectionX != sectionX || this.lastCameraSectionY != sectionY || this.lastCameraSectionZ != sectionZ) {
            this.lastCameraSectionX = sectionX;
            this.lastCameraSectionY = sectionY;
            this.lastCameraSectionZ = sectionZ;
            if (dev.elemore.vulkrow.diag.FillProbe.ON) dev.elemore.vulkrow.diag.FillProbe.cameraSection(sectionX, sectionZ);
            this.sectionGrid.repositionCamera(cameraX, cameraZ);
        }
        profiler.pop();

        double entityDistanceScaling = this.minecraft.options.entityDistanceScaling().get();
        Entity.setViewScale(Mth.clamp((double) this.renderDistance / 8.0D, 1.0D, 2.5D) * entityDistanceScaling);

        this.level.getProfiler().popPush("cull");
        this.minecraft.getProfiler().popPush("culling");

        this.minecraft.getProfiler().popPush("update");

        // the distance rule's radius for this frame (16 x effective RD; fog-limited only without a pack and
        // with -Dvulkrow.cull.fogLimit; +inf with -Dvulkrow.cull.sectionShape=square). The fog of FOG_TERRAIN is set up by vanilla
        // right before setupRender. A change (fog end) means a new selection.
        float[] fogColour = com.mojang.blaze3d.systems.RenderSystem.getShaderFogColor();
        float cullRadius = dev.elemore.vulkrow.chunk.SectionDistance.radius(dev.elemore.vulkrow.chunk.SectionDistance.SHAPE, this.renderDistance,
                dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.packFrameActive(), dev.elemore.vulkrow.chunk.SectionDistance.FOG_LIMIT,
                com.mojang.blaze3d.systems.RenderSystem.getShaderFogEnd(), fogColour.length > 3 ? fogColour[3] : 1f);
        dev.elemore.vulkrow.chunk.SectionDistance.frameRadius = cullRadius;
        if (cullRadius != this.sectionGraph.cullRadius()) {
            this.sectionGraph.setCullRadius(cullRadius);
            this.graphNeedsUpdate = true;
        }

        boolean cameraMoved = false;
        float d_xRot = Math.abs(camera.getXRot() - this.lastCamRotX);
        float d_yRot = Math.abs(camera.getYRot() - this.lastCamRotY);
        cameraMoved |= d_xRot > 2.0f || d_yRot > 2.0f;

        cameraMoved |= cameraX != this.lastCameraX || cameraY != this.lastCameraY || cameraZ != this.lastCameraZ;
        this.graphNeedsUpdate |= cameraMoved;

        if (!isCapturedFrustum) {
            //Debug
//            this.graphNeedsUpdate = true;

            if (this.graphNeedsUpdate) {
                this.graphNeedsUpdate = false;
                this.lastCameraX = cameraX;
                this.lastCameraY = cameraY;
                this.lastCameraZ = cameraZ;
                this.lastCamRotX = camera.getXRot();
                this.lastCamRotY = camera.getYRot();

                if (dev.elemore.vulkrow.diag.SlowFrames.ON) {
                    dev.elemore.vulkrow.diag.SlowFrames.count(dev.elemore.vulkrow.diag.SlowFrames.Counter.GRAPH_UPDATES, 1);
                    dev.elemore.vulkrow.diag.SlowFrames.enter(dev.elemore.vulkrow.diag.SlowFrames.Phase.GRAPH_UPDATE);
                }
                // hitches2 (block 7 verify: the 100 ms refresh throttle lost up to 229 visible sections): with the graph
                // cache, ANY structural upload since the last walk forces a full walk, so a filter pass only ever runs
                // on an unchanged graph and equals a fresh full walk by construction.
                boolean refresh = !net.vulkanmod.render.chunk.graph.SectionGraph.cacheEnabled() || this.graphStructureDirty;
                this.graphStructureDirty = false;
                this.sectionGraph.update(camera, frustum, spectator, refresh);
                this.waitForImportantRebuilds(camera, frustum, spectator);
                if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.exit(dev.elemore.vulkrow.diag.SlowFrames.Phase.GRAPH_UPDATE);
            }
        }

        this.indirectBuffers[Renderer.getCurrentFrame()].reset();
        // block animations advance and write this frame's overlay (one plain field read while none is alive)
        if (dev.elemore.vulkrow.anim.render.AnimRenderer.live)
            dev.elemore.vulkrow.anim.render.AnimRenderer.frame();
        // permanent layer: settings / radius / parameter refresh (a few field reads when idle, no allocation)
        if (dev.elemore.vulkrow.anim.inst.InstLayer.armed)
            dev.elemore.vulkrow.anim.inst.InstLayer.frame(this.cameraPos.x, this.cameraPos.y, this.cameraPos.z);

        this.minecraft.getProfiler().pop();
        profiler.pop();
        if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.exit(dev.elemore.vulkrow.diag.SlowFrames.Phase.SETUP_TERRAIN);
    }

    private static final boolean DEFER_STATS = Boolean.getBoolean("vulkrow.deferStats");
    private long deferStatsLast;

    /**
     * Chunk build defer mode, ZERO_FRAMES half: the important rebuilds the graph update just queued finish before
     * this frame is drawn. The render thread waits (bounded by {@link ChunkDeferPolicy#ZERO_FRAME_BUDGET_NS}), uploads what
     * arrived, and reruns the graph update so a section that was empty and now has geometry is in this frame's draw queue.
     * ONE_FRAME waits in {@link #uploadSections()} at the start of the next frame instead.
     */
    private void waitForImportantRebuilds(Camera camera, Frustum frustum, boolean spectator) {
        if (VulkrowOptions.chunkBuildDeferMode() != VulkrowOptions.DeferMode.ZERO_FRAMES)
            return;
        SyncWaitSet set = this.sectionGraph.syncSet();
        if (set.pending() == 0)
            return;

        this.minecraft.getProfiler().push("defer_zero_frames");
        set.awaitAll(ChunkDeferPolicy.budgetNs(VulkrowOptions.DeferMode.ZERO_FRAMES));
        boolean arrived;
        try {
            arrived = this.taskDispatcher.updateSections(true); // perf/uploads: waiting for these sections: no budget
            if (arrived) sectionGen++;
            UploadManager.INSTANCE.submitUploads();
        } catch (Exception e) {
            Initializer.LOGGER.error(e.getMessage());
            allChanged();
            this.minecraft.getProfiler().pop();
            return;
        }
        if (arrived) {
            this.sectionGraph.setSyncAllowed(false);
            try {
                this.sectionGraph.update(camera, frustum, spectator);
            } finally {
                this.sectionGraph.setSyncAllowed(true);
            }
        }
        this.logDeferStats();
        this.minecraft.getProfiler().pop();
    }

    private void logDeferStats() {
        if (!DEFER_STATS)
            return;
        long now = System.currentTimeMillis();
        if (now - this.deferStatsLast > 5000 && this.sectionGraph != null) {
            this.deferStatsLast = now;
            Initializer.LOGGER.info("Vulkrow chunk defer: {}", this.sectionGraph.syncSet().stats());
        }
    }

    public void uploadSections() {
        this.taskDispatcher.adaptBuilders(); // perf/hitches: adaptive builder count from the backlog
        this.minecraft.getProfiler().push("upload");

        Profiler profiler = Profiler.getMainProfiler();
        profiler.push("Uploads");

        boolean waitedForSections = false;
        // ONE_FRAME: the rebuilds queued as important in the previous frame finish before this one is presented.
        if (this.sectionGraph != null) {
            SyncWaitSet set = this.sectionGraph.syncSet();
            VulkrowOptions.DeferMode mode = VulkrowOptions.chunkBuildDeferMode();
            if (mode == VulkrowOptions.DeferMode.ONE_FRAME && set.pending() > 0) {
                waitedForSections = true;
                set.awaitAll(ChunkDeferPolicy.budgetNs(mode));
                this.logDeferStats();
            } else {
                set.clear();
            }
        }

        try {
            if (waitedForSections ? this.taskDispatcher.updateSections(true) : this.taskDispatcher.updateSections()) {
                sectionGen++; // cached graph shadow cascades redraw when sections changed
                this.graphNeedsUpdate = true;
                if (this.taskDispatcher.takeStructuralUpload()) this.graphStructureDirty = true; // connectivity may have changed
            }
        } catch (Exception e) {
            Initializer.LOGGER.error(e.getMessage());
            allChanged();
        }

        profiler.pop();

        this.minecraft.getProfiler().pop();
        if (dev.elemore.vulkrow.diag.FillProbe.ON && this.sectionGraph != null)
            dev.elemore.vulkrow.diag.FillProbe.sample(this.sectionGraph.getProbeUnbuilt(), this.taskDispatcher.pendingTaskCount(),
                    this.taskDispatcher.pendingResultCount(), this.taskDispatcher.busyBuilders());
    }

    public boolean isSectionCompiled(BlockPos blockPos) {
        RenderSection renderSection = this.sectionGrid.getSectionAtBlockPos(blockPos);
        return renderSection != null && renderSection.isCompiled();
    }

    public void allChanged() {
        if (this.level != null) {
            this.level.clearTintCaches();
            dev.elemore.vulkrow.anim.inst.InstLayer.reset(); // the new grid's builds report again; models follow resource reloads

            this.renderRegionCache.clear();
            this.taskDispatcher.createThreads(Initializer.CONFIG.builderThreads);

            this.graphNeedsUpdate = true;

            this.renderDistance = this.minecraft.options.getEffectiveRenderDistance();
            this.retireWorldArena(); // first, so the old grid's areas only reset their parameters
            if (this.sectionGrid != null) {
                this.sectionGrid.freeAllBuffers();
            }
            this.worldArena = this.decideWorldArena();
            net.vulkanmod.render.chunk.buffer.WorldArena.setCurrent(this.worldArena); // the new grid's DrawBuffers capture it

            this.taskDispatcher.clearBatchQueue();
            synchronized (this.globalBlockEntities) {
                this.globalBlockEntities.clear();
            }

            this.sectionGrid = new SectionGrid(this.level, this.renderDistance);
            this.sectionGraph = new SectionGraph(this.level, this.sectionGrid, this.taskDispatcher);
            // GPU-cull metadata for the new grid while the world arena exists on an indirect tier (filled as sections build)
            if (this.worldArena != null && net.vulkanmod.vulkan.device.IndirectDrawCaps.cullTier() != net.vulkanmod.vulkan.device.IndirectDrawCaps.CullTier.CPU) {
                this.cullData = new net.vulkanmod.render.chunk.cull.SectionCullData(this.sectionGrid.gridWidth, this.sectionGrid.gridHeight, this.level.getMinSection());
                net.vulkanmod.render.chunk.cull.SectionCullData.setCurrent(this.cullData);
            }

            this.onAllChangedCallbacks.forEach(Runnable::run);

            Entity entity = this.minecraft.getCameraEntity();
            if (entity != null) {
                this.sectionGrid.repositionCamera(entity.getX(), entity.getZ());
            }

        }
    }

    /** bumped whenever section meshes were uploaded or the level changed (the graph cascades' caster generation) */
    public static volatile long sectionGen;

    public void setLevel(@Nullable ClientLevel level) {
        sectionGen++;
        this.lastCameraX = Float.MIN_VALUE;
        this.lastCameraY = Float.MIN_VALUE;
        this.lastCameraZ = Float.MIN_VALUE;
        this.lastCameraSectionX = Integer.MIN_VALUE;
        this.lastCameraSectionY = Integer.MIN_VALUE;
        this.lastCameraSectionZ = Integer.MIN_VALUE;

//        this.entityRenderDispatcher.setLevel(level);
        dev.elemore.vulkrow.anim.render.AnimRenderer.reset(); // no animation or hidden block survives a world change
        dev.elemore.vulkrow.anim.inst.InstLayer.reset();
        if (level == null) dev.elemore.vulkrow.gpu.game.GpuLifecycle.worldUnloaded(); // api 4: owner dies = Vulkrow frees
        this.level = level;
        ChunkStatusMap.createInstance(renderDistance);
        if (level != null) {
            dev.elemore.vulkrow.memory.MemoryGuard.worldStarted(); // growth rules warm up from here
            this.allChanged();
        } else {
            this.retireWorldArena();
            if (this.sectionGrid != null) {
                this.sectionGrid.freeAllBuffers();
                this.sectionGrid = null;
            }

            this.taskDispatcher.stopThreads();
            // compare across join/quit/rejoin; steady growth per world is a real leak
            Initializer.LOGGER.info("Vulkrow: world unloaded; live Vulkan objects: {}", net.vulkanmod.vulkan.memory.MemoryManager.liveSummary());
            if (dev.elemore.vulkrow.diag.ImageTrace.ON) Initializer.LOGGER.info("Vulkrow: world unloaded; {}", dev.elemore.vulkrow.diag.ImageTrace.report());
            dev.elemore.vulkrow.memory.MemoryGuard.worldUnloaded();
            dev.elemore.vulkrow.rt.game.RtFrameHooks.worldUnloaded(); // first statement is the RtSwitch.ON read
            // again once this frame slot's deferred frees have run (section buffers are scheduled, not yet freed, above)
            net.vulkanmod.vulkan.memory.MemoryManager.getInstance().addFrameOp(() -> Initializer.LOGGER.info(
                    "Vulkrow: world unloaded, after deferred frees: {}", net.vulkanmod.vulkan.memory.MemoryManager.liveSummary()));

            this.graphNeedsUpdate = true;
        }

    }

    private void retireWorldArena() {
        if (this.worldArena != null) {
            this.worldArena.retireAll();
            this.worldArena = null;
        }
        net.vulkanmod.render.chunk.buffer.WorldArena.setCurrent(null);
        // the cull's metadata belongs to the grid; its GPU side goes once the frames that used it are done
        this.cullData = null;
        net.vulkanmod.render.chunk.cull.SectionCullData.setCurrent(null);
        var tc = this.terrainCull;
        this.terrainCull = null;
        this.cullPreparedSerial = Long.MIN_VALUE;
        this.hizPrevValid = false;
        if (tc != null)
            net.vulkanmod.vulkan.memory.MemoryManager.getInstance().addFrameOp(tc::destroyNow);
        retireMainCull();
        retireShadowCull();
        retirePackCull();
    }

    // ---- (L5b): GPU culling of the opaque world-arena layers -------------------------------------------------

    private net.vulkanmod.render.chunk.cull.SectionCullData cullData;
    private net.vulkanmod.render.chunk.cull.TerrainCull terrainCull;
    private boolean terrainCullFailed;
    private static org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties cullMemProps;
    private final net.vulkanmod.render.chunk.buffer.TerrainCommandWriter[] cullWriters = {
            new net.vulkanmod.render.chunk.buffer.TerrainCommandWriter(), new net.vulkanmod.render.chunk.buffer.TerrainCommandWriter(),
            new net.vulkanmod.render.chunk.buffer.TerrainCommandWriter()};
    private final net.vulkanmod.render.chunk.cull.TerrainCull.Frame cullFrame = new net.vulkanmod.render.chunk.cull.TerrainCull.Frame();
    private final float[] cullKeyMvp = new float[16];
    private long cullPreparedSerial = Long.MIN_VALUE;
    private double cullKeyX, cullKeyY, cullKeyZ;
    private int cullKeyTech;
    private boolean cullPrepared;
    private int cullDrawsLast;

    /** the GPU culling techniques the options ask for this frame (0 = CPU path); facing needs back-face culling on */
    static int cullTechniques() {
        var c = Initializer.CONFIG;
        int t = (c.cullGpuFrustum ? net.vulkanmod.render.chunk.cull.TerrainCull.T_FRUSTUM : 0)
                | (c.cullGpuHorizon ? net.vulkanmod.render.chunk.cull.TerrainCull.T_HORIZON : 0)
                | (c.cullGpuScreenSize ? net.vulkanmod.render.chunk.cull.TerrainCull.T_SCREEN : 0)
                | (c.cullGpuFacing && c.backFaceCulling ? net.vulkanmod.render.chunk.cull.TerrainCull.T_FACING : 0);
        t |= c.cullGpuHiZ ? net.vulkanmod.render.chunk.cull.TerrainCull.T_HIZ : 0;
        if (!dev.elemore.vulkrow.perf.PerfSwitches.cullGpuOn) { cullPackMargin = 0f; return 0; } // A/B master switch
        if (t != 0 && dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.active()) { // vertex displacement is not in the boxes
            var d = packCull(t, true);
            t = d.techniques();
            cullPackMargin = d.margin();
        } else cullPackMargin = 0f;
        if (hizConventionMismatch()) t &= ~net.vulkanmod.render.chunk.cull.TerrainCull.T_HIZ; // the pyramid's MIN/MAX is the launch's
        return t;
    }

    /** the box margin (blocks) the last {@link #cullTechniques} chose; the cull frames carry it */
    static float cullPackMargin;
    private static String cullPackWhy = "";

    /**
     * PackCullPolicy for the running pack. Post mode (Vulkrow's terrain shaders) may cull as without a pack behind
     * -Dvulkrow.cull.pack=on; FULL mode classifies the pack's displacement from its option values (PackCullPolicy.packBound,
     * ) and still stays on the CPU path in game: no FULL consumer applies the pack's TAA-jitter pixel margin
     * yet (pixelMarginWired = false). Logs each new decision once.
     */
    static net.vulkanmod.render.chunk.cull.PackCullPolicy.Decision packCull(int requested, boolean log) {
        var d = net.vulkanmod.render.chunk.cull.PackCullPolicy.decide(requested, dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.active(),
                dev.elemore.vulkrow.shaderpack.runtime.PackStartup.FULL, net.vulkanmod.render.chunk.cull.PackCullPolicy.optIn(),
                net.vulkanmod.render.chunk.cull.PackCullPolicy.marginProp(), net.vulkanmod.render.chunk.cull.PackCullPolicy.packBound, false);
        if (log && !d.why().equals(cullPackWhy)) { // the opaque decision only (the translucent query asks another set)
            cullPackWhy = d.why();
            Initializer.LOGGER.info("Vulkrow: GPU cull with a shader pack: {} (techniques {}, margin {})", d.why(), d.techniques(), d.margin());
        }
        return d;
    }

    // ---- (L5c): two-pass Hi-Z occlusion + translucent Hi-Z ----------------------------------------------------

    /** Vulkrow's depth convention: standard (0 near, 1 far; projections are built zZeroToOne, Matrix4fM). Q9/Q10 flips it here. */
    /** the terrain cull + Hi-Z (MIN pyramid, HZ_REVERSED) follow the world depth convention (the GPU cull is off with a pack, the only standard world phase on a reversed launch) */
    static final boolean REVERSED_Z = dev.elemore.vulkrow.gpu.depth.DepthContract.REVERSED;
    /** the frame whose depth the pyramid holds: its MVP, camera and depth size (pass 1 of the next frame tests against it) */
    private final float[] hizPrevMvp = new float[16];
    private double hizPrevX, hizPrevY, hizPrevZ;
    private int hizPrevW, hizPrevH;
    private boolean hizPrevValid;
    private final net.vulkanmod.render.chunk.buffer.TerrainCommandWriter cullTransWriter = new net.vulkanmod.render.chunk.buffer.TerrainCommandWriter();
    private int hizRetestCallsLast, hizTransCallsLast;
    private boolean hizTransLast, cullTransFailed, hizDropLogged;
    /** frames whose pass 1 skipped the previous pyramid because of a camera cut (HiZCut), since the world loaded */
    private long hizCuts;
    /** the framebuffer pass 1 was recorded for (its flagged commands are drawn into that one only) */
    private Object cullRecFb;

    interface BuiltThen {
        void run(boolean built);
    }

    /** the translucent layer through the GPU cull (frustum / screen size as on, Hi-Z against this frame's depth) */
    static boolean cullTranslucent() {
        var c = Initializer.CONFIG;
        return c.cullGpuHiZTranslucent && dev.elemore.vulkrow.perf.PerfSwitches.cullGpuOn
                && !dev.elemore.vulkrow.frame.Rw.CULL // the graph cull is opaque only (translucent: a later slice; CPU path)
                && (!dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.active() // post mode only (margin 0), behind the opt-in
                    || packCull(net.vulkanmod.render.chunk.cull.TerrainCull.T_HIZ, false).techniques() != 0)
                && !hizConventionMismatch();
    }

    /**
     * a reversed launch whose world phase is standard this frame without a pack (a foreign shader vetoed
     * reversed Z, DepthPhase.foreignVeto): the Hi-Z pyramid / occlusion test are built for the launch convention, so Hi-Z
     * stays off (frustum, horizon, screen size and facing are convention-free).
     */
    static boolean hizConventionMismatch() {
        return REVERSED_Z && !dev.elemore.vulkrow.gpu.depth.DepthPhase.worldReversed;
    }

    /** the frame now holds depth for Hi-Z in the main scene target (the frame's world viewport is the whole target) */
    private static net.vulkanmod.vulkan.framebuffer.SceneTarget hizTarget() {
        var fb = Renderer.getInstance().getBoundFramebuffer();
        return fb instanceof net.vulkanmod.vulkan.framebuffer.SceneTarget st ? st : null;
    }

    /**
     * inside an endPassRunResume break: the depth of {@code st} readable by compute, the pyramid built, {@code then}
     * recorded, the depth back in its attachment layout (the resume's pass begin finds it there). Remembers this frame as
     * the pyramid's frame for the next pass 1.
     */
    private void hizBuildInBreak(net.vulkanmod.render.chunk.cull.TerrainCull tc, net.vulkanmod.vulkan.framebuffer.SceneTarget st, long serial,
                                 double camX, double camY, double camZ, float[] mvp, BuiltThen then) {
        org.lwjgl.vulkan.VkCommandBuffer cmd = Renderer.getCommandBuffer();
        var depth = st.getDepthAttachment();
        int old = depth.getCurrentLayout();
        boolean general = old == org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL; // a feedback pass keeps it GENERAL
        int read = general ? old : org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL;
        int compute = org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, fragTests = org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                | org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
        boolean built = false;
        try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
            net.vulkanmod.vulkan.texture.VulkanImage.transitionLayout(stack, cmd, depth, old, read, net.vulkanmod.vulkan.texture.VulkanImage.stagesOfLayout(old),
                    net.vulkanmod.vulkan.texture.VulkanImage.writeAccessOfLayout(old), compute, org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_READ_BIT);
            try {
                built = tc.buildPyramid(cmd, Renderer.getCurrentFrame(), serial, depth, depth.getId(), depth.format, read, depth.width, depth.height);
                then.run(built);
            } finally {
                net.vulkanmod.vulkan.texture.VulkanImage.transitionLayout(stack, cmd, depth, read, old, compute, 0, fragTests,
                        org.lwjgl.vulkan.VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | org.lwjgl.vulkan.VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
            }
        }
        if (!built) { // the pyramid does not hold this depth (descriptor sets of this frame describe another view / size)
            this.hizPrevValid = false;
            return;
        }
        System.arraycopy(mvp, 0, this.hizPrevMvp, 0, 16); // the MVP the depth was drawn with (review)
        this.hizPrevX = camX; this.hizPrevY = camY; this.hizPrevZ = camZ;
        this.hizPrevW = depth.width; this.hizPrevH = depth.height;
        this.hizPrevValid = true;
    }

    /**
     * the terrain Hi-Z pyramid built THIS frame (the last build: after the opaque terrain's pass 1 at the retest, or
     * after both opaque passes + entities when the translucent Hi-Z cull ran), or null (GPU cull off / not built this frame /
     * no world arena). Contract in {@link net.vulkanmod.render.chunk.cull.HiZPyramid.View}. Render thread.
     */
    public static net.vulkanmod.render.chunk.cull.HiZPyramid.View terrainHiZ() {
        WorldRenderer wr = INSTANCE;
        var tc = wr == null ? null : wr.terrainCull;
        if (tc == null || !wr.hizPrevValid) return null;
        var h = tc.hiz();
        if (h.builtSerial != net.vulkanmod.vulkan.texture.VulkanImage.frameSerial()) return null;
        return new net.vulkanmod.render.chunk.cull.HiZPyramid.View(h.image(), h.fullView(), h.sampler(), h.width0(), h.height0(), h.levels(),
                h.sourceWidth(), h.sourceHeight(), h.reversed(), h.builtSerial, wr.hizPrevMvp.clone(), wr.hizPrevX, wr.hizPrevY, wr.hizPrevZ);
    }

    /** pass 1's Hi-Z inputs of the frame (prev pyramid's MVP, camera shift, sizes); false = no main scene target here */
    private boolean hizFrame(net.vulkanmod.render.chunk.cull.TerrainCull.Frame f, double camX, double camY, double camZ) {
        var st = hizTarget();
        if (st == null || st.getDepthAttachment() == null) return false;
        var depth = st.getDepthAttachment();
        if (depth.width != st.getWidth() || depth.height != st.getHeight())
            return false; // the screen mapping (viewport = target size) must address the depth's pixels
        f.depthW = depth.width;
        f.depthH = depth.height;
        f.prevValid = this.hizPrevValid && this.hizPrevW == depth.width && this.hizPrevH == depth.height;
        System.arraycopy(this.hizPrevMvp, 0, f.prevMvp, 0, 16);
        f.prevShiftX = (float) (camX - this.hizPrevX);
        f.prevShiftY = (float) (camY - this.hizPrevY);
        f.prevShiftZ = (float) (camZ - this.hizPrevZ);
        // after a camera cut (teleport, big turn, zoom) pass 1 is conservative: no stale-pyramid test this frame
        if (f.prevValid && net.vulkanmod.render.chunk.cull.HiZCut.pass1Cut(this.hizPrevMvp, f.mvp, f.prevShiftX, f.prevShiftY, f.prevShiftZ)) { // + the shared camera cut
            f.prevValid = false;
            this.hizCuts++;
        }
        return true;
    }

    /**
     * after the last opaque layer (end of the CUTOUT call): pyramid of the depth pass 1 drew, the retest of what pass 1
     * culled only by the previous frame's Hi-Z, then pass 2 of every opaque layer (its own render state, as its call set it up).
     */
    private void afterOpaqueLayers(double callX, double callY, double callZ, boolean build) {
        var tc = this.terrainCull;
        var wa = this.worldArena;
        if (tc == null || wa == null || !tc.retestPending())
            return;
        // review: the flagged commands were written for pass 1's camera, origin, MVP and framebuffer: drawn with those
        // (a different framebuffer bound now = another view: they cannot be drawn into it, dropped with a warning)
        if (Renderer.getInstance().getBoundFramebuffer() != this.cullRecFb) {
            tc.dropRetest();
            if (!this.hizDropLogged) {
                this.hizDropLogged = true;
                Initializer.LOGGER.warn("Vulkrow: GPU-cull Hi-Z retest reached on another framebuffer than pass 1; dropped");
            }
            return;
        }
        final double camX = this.cullKeyX, camY = this.cullKeyY, camZ = this.cullKeyZ;
        // the flagged commands are drawn in every case: without a pyramid of this record's depth the retest keeps all of them
        var st = build && camX == callX && camY == callY && camZ == callZ ? hizTarget() : null;
        long serial = net.vulkanmod.vulkan.texture.VulkanImage.frameSerial();
        boolean[] ok = {false};
        long mvpPtr = VRenderSystem.getMVP().ptr;
        float[] callMvp = new float[16];
        boolean mvpSwap = false;
        for (int i = 0; i < 16; i++) {
            callMvp[i] = org.lwjgl.system.MemoryUtil.memGetFloat(mvpPtr + i * 4L);
            mvpSwap |= callMvp[i] != this.cullKeyMvp[i];
        }
        var stBuild = mvpSwap ? null : st; // a different MVP: this depth is not pass 1's view
        try {
            // the Hi-Z build + retest in the AFTER_OPAQUE_LAYERS graph slot (legacy: its own break)
            dev.elemore.vulkrow.render.MainSlots.run(dev.elemore.vulkrow.frame.MainGraph.Slot.AFTER_OPAQUE_LAYERS, () -> {
                if (stBuild != null) {
                    try {
                        hizBuildInBreak(tc, stBuild, serial, camX, camY, camZ, this.cullKeyMvp,
                                built -> ok[0] = tc.recordRetest(Renderer.getCommandBuffer(), Renderer.getCurrentFrame(), serial, built));
                        return;
                    } catch (RuntimeException e) { // the pyramid could not be built: the retest keeps every flagged command
                        Initializer.LOGGER.warn("Vulkrow: Hi-Z pyramid failed, the GPU cull's Hi-Z retest keeps everything: {}", e.toString());
                        this.hizPrevValid = false;
                    }
                }
                if (tc.retestPending())
                    ok[0] = tc.recordRetest(Renderer.getCommandBuffer(), Renderer.getCurrentFrame(), serial, false);
            });
            if (!ok[0])
                return;
            if (mvpSwap) for (int i = 0; i < 16; i++) org.lwjgl.system.MemoryUtil.memPutFloat(mvpPtr + i * 4L, this.cullKeyMvp[i]);
            try {
                drawPass2(tc, wa, camX, camY, camZ);
            } finally {
                if (mvpSwap) for (int i = 0; i < 16; i++) org.lwjgl.system.MemoryUtil.memPutFloat(mvpPtr + i * 4L, callMvp[i]);
            }
        } catch (RuntimeException e) { // review: never into the game; the CPU path draws from the next frame on
            this.terrainCullFailed = true;
            Initializer.LOGGER.warn("Vulkrow: GPU-cull Hi-Z retest / pass 2 failed, CPU path draws from now on: {}", e.toString());
        }
    }

    private void drawPass2(net.vulkanmod.render.chunk.cull.TerrainCull tc, net.vulkanmod.render.chunk.buffer.WorldArena wa, double camX, double camY, double camZ) {
        int calls = 0;
        for (TerrainRenderType t : new TerrainRenderType[]{TerrainRenderType.SOLID, TerrainRenderType.CUTOUT_MIPPED, TerrainRenderType.CUTOUT}) {
            Set<TerrainRenderType> allowed = TerrainRenderType.drawnLayers(); // SOLID too in the pack format
            var w = this.cullWriters[t.ordinal()];
            if (!allowed.contains(t) || w.draws() == 0)
                continue;
            RenderType rt = t == TerrainRenderType.CUTOUT_MIPPED ? RenderType.cutoutMipped() : t == TerrainRenderType.CUTOUT ? RenderType.cutout() : RenderType.solid();
            rt.setupRenderState();
            try {
                GraphicsPipeline pipeline = PipelineManager.getTerrainWorldShader(t);
                Renderer renderer = Renderer.getInstance();
                renderer.bindGraphicsPipeline(pipeline);
                VTextureSelector.bindShaderTextures(pipeline);
                t.setCutoutUniform();
                calls += drawCulledLayer(wa, t, pipeline, camX, camY, camZ, w, (cmd, d) -> tc.drawRetest(cmd, t.ordinal(), d, w));
            } finally {
                rt.clearRenderState();
            }
        }
        this.hizRetestCallsLast = calls;
    }

    interface CullDraw {
        int draw(org.lwjgl.vulkan.VkCommandBuffer cmd, int d);
    }

    /** the bound world pipeline's push constant (frame origin), UBOs, quad indices, then per writer draw its vertex page and {@code draw} */
    private int drawCulledLayer(net.vulkanmod.render.chunk.buffer.WorldArena wa, TerrainRenderType t, GraphicsPipeline pipeline, double camX, double camY, double camZ,
                                net.vulkanmod.render.chunk.buffer.TerrainCommandWriter w, CullDraw draw) {
        int ox = Mth.floor(camX) >> 4, oz = Mth.floor(camZ) >> 4;
        int oy = Mth.clamp(Mth.floor(camY) >> 4, this.level.getMinSection(), this.level.getMaxSection() - 1);
        Renderer renderer = Renderer.getInstance();
        org.lwjgl.vulkan.VkCommandBuffer cmd = Renderer.getCommandBuffer();
        try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
            java.nio.ByteBuffer pc = stack.malloc(12);
            pc.putFloat(0, (float) ((ox << 4) + DrawBuffers.POS_OFFSET - camX));
            pc.putFloat(4, (float) ((oy << 4) + DrawBuffers.POS_OFFSET - camY));
            pc.putFloat(8, (float) ((oz << 4) + DrawBuffers.POS_OFFSET - camZ));
            org.lwjgl.vulkan.VK10.vkCmdPushConstants(cmd, pipeline.getLayout(), org.lwjgl.vulkan.VK10.VK_SHADER_STAGE_VERTEX_BIT, 0, pc);
        }
        renderer.uploadAndBindUBOs(pipeline);
        IndexBuffer quads = Renderer.getDrawer().getQuadsIndexBuffer().getIndexBuffer();
        Renderer.getDrawer().bindIndexBuffer(cmd, quads, quads.indexType.value);
        var vpool = wa.vertexPool(t.ordinal());
        var ipool = wa.indexPool();
        long boundVertex = 0;
        int boundIndexKey = net.vulkanmod.render.chunk.buffer.TerrainCommandWriter.QUADS;
        int calls = 0;
        try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
            long pBuf = stack.nmalloc(8, 8), pOff = stack.ncalloc(8, 1, 8);
            for (int d = 0, n = w.draws(); d < n; d++) {
                long vb = wa.bufferId(vpool, w.drawVertexPage(d));
                int key = w.drawIndexKey(d);
                long ibuf = key == net.vulkanmod.render.chunk.buffer.TerrainCommandWriter.QUADS ? quads.getId() : wa.bufferId(ipool, key);
                if (vb == 0 || ibuf == 0)
                    continue; // a page id without a page: cannot happen (TerrainCommandWriter counts orphans first)
                if (vb != boundVertex) {
                    org.lwjgl.system.MemoryUtil.memPutLong(pBuf, vb);
                    org.lwjgl.vulkan.VK10.nvkCmdBindVertexBuffers(cmd, 0, 1, pBuf, pOff);
                    boundVertex = vb;
                }
                if (key != boundIndexKey) {
                    if (key == net.vulkanmod.render.chunk.buffer.TerrainCommandWriter.QUADS)
                        Renderer.getDrawer().bindIndexBuffer(cmd, quads, quads.indexType.value);
                    else // sorted translucent indices are always 16-bit
                        org.lwjgl.vulkan.VK10.vkCmdBindIndexBuffer(cmd, ibuf, 0, org.lwjgl.vulkan.VK10.VK_INDEX_TYPE_UINT16);
                    boundIndexKey = key;
                }
                calls += draw.draw(cmd, d);
            }
        }
        return calls;
    }

    /**
     * the translucent layer through the GPU cull: written in the CPU path's order (areas and sections back to front)
     * with cull words, then in one pass break: the pyramid of the depth NOW (what the translucent draw is depth-tested
     * against: opaque terrain of both passes, entities), the translucent cull. False = the CPU path draws it.
     */
    private boolean drawTranslucentCulled(net.vulkanmod.render.chunk.buffer.WorldArena wa, TerrainRenderType t, GraphicsPipeline pipeline,
                                          double camX, double camY, double camZ) {
        var tc = this.terrainCullFailed || this.cullTransFailed ? null : terrainCull();
        var st = hizTarget();
        if (tc == null || st == null || st.getDepthAttachment() == null
                || st.getDepthAttachment().width != st.getWidth() || st.getDepthAttachment().height != st.getHeight())
            return false;
        int ox = Mth.floor(camX) >> 4, oz = Mth.floor(camZ) >> 4;
        int oy = Mth.clamp(Mth.floor(camY) >> 4, this.level.getMinSection(), this.level.getMaxSection() - 1);
        var w = this.cullTransWriter;
        w.beginCull(true, ox, oy, oz, net.vulkanmod.vulkan.device.DeviceManager.deviceProperties.limits().maxDrawIndirectCount());
        for (Iterator<ChunkArea> it = this.sectionGraph.getChunkAreaQueue().iterator(true); it.hasNext(); ) {
            ChunkArea chunkArea = it.next();
            if (chunkArea.sectionQueue.size() > 0 && chunkArea.drawBuffers.hasWorldLayer(t))
                chunkArea.drawBuffers.writeWorldCommandsCull(this.cameraPos, chunkArea.sectionQueue, t, w, false);
        }
        w.finish();
        this.worldDrawsLast = w.draws();
        this.worldCommandsLast = w.totalCommands();
        if (w.draws() == 0)
            return true;
        var f = new net.vulkanmod.render.chunk.cull.TerrainCull.Frame();
        long mvpPtr = VRenderSystem.getMVP().ptr;
        for (int i = 0; i < 16; i++) f.mvp[i] = org.lwjgl.system.MemoryUtil.memGetFloat(mvpPtr + i * 4L);
        f.originRelX = (float) ((ox << 4) - camX);
        f.originRelY = (float) ((oy << 4) - camY);
        f.originRelZ = (float) ((oz << 4) - camZ);
        int cx = Mth.floor(camX) >> 4, cy = Mth.floor(camY) >> 4, cz = Mth.floor(camZ) >> 4;
        f.camSecX = cx; f.camSecY = cy; f.camSecZ = cz;
        f.camFracX = (float) (camX - (cx << 4));
        f.camFracY = (float) (camY - (cy << 4));
        f.camFracZ = (float) (camZ - (cz << 4));
        f.displacementMargin = cullPackMargin; // (0 without a pack and in post mode)
        f.depthW = st.getDepthAttachment().width;
        f.depthH = st.getDepthAttachment().height;
        f.vpX = 0; f.vpY = 0; f.vpW = f.depthW; f.vpH = f.depthH; // the scene target's world viewport = its depth image
        var c = Initializer.CONFIG;
        f.techniques = (c.cullGpuFrustum ? net.vulkanmod.render.chunk.cull.TerrainCull.T_FRUSTUM : 0)
                | (c.cullGpuScreenSize ? net.vulkanmod.render.chunk.cull.TerrainCull.T_SCREEN : 0) | net.vulkanmod.render.chunk.cull.TerrainCull.T_HIZ;
        long serial = net.vulkanmod.vulkan.texture.VulkanImage.frameSerial();
        boolean[] ok = {false};
        var data = this.cullData;
        net.vulkanmod.vulkan.texture.VulkanImage.endPassRunResume(() -> {
            try {
                hizBuildInBreak(tc, st, serial, camX, camY, camZ, f.mvp,
                        built -> ok[0] = tc.recordTranslucent(Renderer.getCommandBuffer(), Renderer.getCurrentFrame(), serial, f, data, w, built));
            } catch (RuntimeException e) { // never worse than the CPU path: the translucent GPU cull stays off, the opaque one is unaffected
                this.cullTransFailed = true;
                this.hizPrevValid = false;
                Initializer.LOGGER.warn("Vulkrow: GPU translucent cull failed, the CPU path draws translucent terrain from now on: {}", e.toString());
            }
        });
        this.hizTransLast = ok[0];
        if (!ok[0])
            return false;
        this.hizTransCallsLast = drawCulledLayer(wa, t, pipeline, camX, camY, camZ, w, (cmd, d) -> tc.drawTranslucent(cmd, d, w));
        return true;
    }

    private net.vulkanmod.render.chunk.cull.TerrainCull terrainCull() {
        if (this.terrainCull == null && !this.terrainCullFailed) {
            try {
                net.vulkanmod.render.chunk.cull.TerrainCull.EXTERNAL = dev.elemore.vulkrow.memory.MemoryGuard::addExternal;
                if (cullMemProps == null) {
                    cullMemProps = org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties.malloc(); // once per process, never freed
                    org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceMemoryProperties(net.vulkanmod.vulkan.device.DeviceManager.physicalDevice, cullMemProps);
                }
                this.terrainCull = new net.vulkanmod.render.chunk.cull.TerrainCull(net.vulkanmod.vulkan.device.DeviceManager.vkDevice, cullMemProps,
                        Renderer.getFramesNum(), net.vulkanmod.vulkan.device.IndirectDrawCaps.cullTier() == net.vulkanmod.vulkan.device.IndirectDrawCaps.CullTier.COUNT,
                        r -> net.vulkanmod.vulkan.memory.MemoryManager.getInstance().addFrameOp(r),
                        net.vulkanmod.vulkan.device.IndirectDrawCaps.hiZPath() == net.vulkanmod.vulkan.device.IndirectDrawCaps.HiZPath.MINMAX, REVERSED_Z);
                this.hizPrevValid = false;
                Initializer.LOGGER.info("Vulkrow: GPU terrain cull ready ({})", net.vulkanmod.vulkan.device.IndirectDrawCaps.report());
            } catch (RuntimeException e) { // never worse than the CPU path: log once, keep drawing without it
                this.terrainCullFailed = true;
                Initializer.LOGGER.warn("Vulkrow: GPU terrain cull unavailable, CPU path draws: {}", e.toString());
            }
        }
        return this.terrainCull;
    }

    /**
     * one opaque layer through the GPU cull. Once per frame (frame serial, camera, MVP and techniques unchanged)
     * all three opaque layers' commands are written with cull words and the cull is recorded outside the render pass
     * (VulkanImage.endPassRunResume); each layer then draws its pages from the cull's output. False = draw the layer
     * through the CPU path (cull not available or not recorded).
     */
    private boolean drawWorldLayerCulled(net.vulkanmod.render.chunk.buffer.WorldArena wa, TerrainRenderType t, GraphicsPipeline pipeline,
                                         double camX, double camY, double camZ, int tech) {
        var tc = this.terrainCullFailed ? null : terrainCull();
        if (tc == null)
            return false;
        int ox = Mth.floor(camX) >> 4, oz = Mth.floor(camZ) >> 4;
        int oy = Mth.clamp(Mth.floor(camY) >> 4, this.level.getMinSection(), this.level.getMaxSection() - 1);
        long serial = net.vulkanmod.vulkan.texture.VulkanImage.frameSerial();
        long mvpPtr = VRenderSystem.getMVP().ptr;
        boolean same = this.cullPreparedSerial == serial && this.cullKeyX == camX && this.cullKeyY == camY && this.cullKeyZ == camZ && this.cullKeyTech == tech;
        for (int i = 0; i < 16 && same; i++) same = this.cullKeyMvp[i] == org.lwjgl.system.MemoryUtil.memGetFloat(mvpPtr + i * 4L);
        if (!same && tc.retestPending()) {
            // a second record in one frame (camera / MVP / serial changed between opaque layers) while the first one's
            // Hi-Z flags were never retested: draw all of them now (keep-all retest), then restore this layer's state
            this.afterOpaqueLayers(camX, camY, camZ, false);
            RenderType rt = t == TerrainRenderType.CUTOUT_MIPPED ? RenderType.cutoutMipped() : t == TerrainRenderType.CUTOUT ? RenderType.cutout() : RenderType.solid();
            rt.setupRenderState();
            Renderer.getInstance().bindGraphicsPipeline(pipeline);
            VTextureSelector.bindShaderTextures(pipeline);
            t.setCutoutUniform();
        }
        if (!same) {
            int maxDraws = net.vulkanmod.vulkan.device.DeviceManager.deviceProperties.limits().maxDrawIndirectCount();
            boolean allFacings = (tech & net.vulkanmod.render.chunk.cull.TerrainCull.T_FACING) != 0;
            for (int l = 0; l < this.cullWriters.length; l++) {
                var w = this.cullWriters[l];
                TerrainRenderType lt = TerrainRenderType.VALUES[l];
                w.beginCull(ox, oy, oz, maxDraws);
                for (Iterator<ChunkArea> it = this.sectionGraph.getChunkAreaQueue().iterator(false); it.hasNext(); ) {
                    ChunkArea chunkArea = it.next();
                    if (chunkArea.sectionQueue.size() > 0 && chunkArea.drawBuffers.hasWorldLayer(lt))
                        chunkArea.drawBuffers.writeWorldCommandsCull(this.cameraPos, chunkArea.sectionQueue, lt, w, allFacings);
                }
                w.finish();
            }
            var f = this.cullFrame;
            for (int i = 0; i < 16; i++) f.mvp[i] = this.cullKeyMvp[i] = org.lwjgl.system.MemoryUtil.memGetFloat(mvpPtr + i * 4L);
            f.originRelX = (float) ((ox << 4) - camX);
            f.originRelY = (float) ((oy << 4) - camY);
            f.originRelZ = (float) ((oz << 4) - camZ);
            int cx = Mth.floor(camX) >> 4, cy = Mth.floor(camY) >> 4, cz = Mth.floor(camZ) >> 4;
            f.camSecX = cx; f.camSecY = cy; f.camSecZ = cz;
            f.camFracX = (float) (camX - (cx << 4));
            f.camFracY = (float) (camY - (cy << 4));
            f.camFracZ = (float) (camZ - (cz << 4));
            f.displacementMargin = cullPackMargin; // (0 without a pack and in post mode)
            // screen size: the main scene target only (its world viewport is the whole target); elsewhere the test is off
            var fb = Renderer.getInstance().getBoundFramebuffer();
            int techFrame = tech;
            if (fb instanceof net.vulkanmod.vulkan.framebuffer.SceneTarget) {
                f.vpX = 0; f.vpY = 0; f.vpW = fb.getWidth(); f.vpH = fb.getHeight();
            } else techFrame &= ~net.vulkanmod.render.chunk.cull.TerrainCull.T_SCREEN;
            // Hi-Z only against the main scene depth (the pass-2 retest at the end of the opaque layers builds from it)
            if ((techFrame & net.vulkanmod.render.chunk.cull.TerrainCull.T_HIZ) != 0 && !hizFrame(f, camX, camY, camZ))
                techFrame &= ~net.vulkanmod.render.chunk.cull.TerrainCull.T_HIZ;
            f.techniques = techFrame;
            boolean[] ok = {false};
            var data = this.cullData;
            if (techFrame != 0) // pass 1 of the GPU cull in the BEFORE_TERRAIN graph slot (legacy: its own break)
                dev.elemore.vulkrow.render.MainSlots.run(dev.elemore.vulkrow.frame.MainGraph.Slot.BEFORE_TERRAIN, () -> {
                    try {
                        ok[0] = tc.record(Renderer.getCommandBuffer(), Renderer.getCurrentFrame(), serial, f, data, this.cullWriters);
                    } catch (RuntimeException e) { // e.g. device memory for the cull buffers: never worse than the CPU path
                        this.terrainCullFailed = true;
                        Initializer.LOGGER.warn("Vulkrow: GPU terrain cull failed, CPU path draws from now on: {}", e.toString());
                    }
                });
            this.cullPrepared = ok[0];
            this.cullPreparedSerial = serial;
            this.cullKeyX = camX; this.cullKeyY = camY; this.cullKeyZ = camZ;
            this.cullRecFb = Renderer.getInstance().getBoundFramebuffer();
            this.cullKeyTech = tech;
        }
        if (!this.cullPrepared)
            return false;

        int layer = t.ordinal();
        var w = this.cullWriters[layer];
        int draws = w.draws();
        this.worldDrawsLast = draws;
        this.worldCommandsLast = w.totalCommands();
        if (draws == 0)
            return true;
        Renderer renderer = Renderer.getInstance();
        org.lwjgl.vulkan.VkCommandBuffer cmd = Renderer.getCommandBuffer();
        try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
            java.nio.ByteBuffer pc = stack.malloc(12);
            pc.putFloat(0, (float) ((ox << 4) + DrawBuffers.POS_OFFSET - camX));
            pc.putFloat(4, (float) ((oy << 4) + DrawBuffers.POS_OFFSET - camY));
            pc.putFloat(8, (float) ((oz << 4) + DrawBuffers.POS_OFFSET - camZ));
            org.lwjgl.vulkan.VK10.vkCmdPushConstants(cmd, pipeline.getLayout(), org.lwjgl.vulkan.VK10.VK_SHADER_STAGE_VERTEX_BIT, 0, pc);
        }
        renderer.uploadAndBindUBOs(pipeline);
        IndexBuffer quads = Renderer.getDrawer().getQuadsIndexBuffer().getIndexBuffer();
        Renderer.getDrawer().bindIndexBuffer(cmd, quads, quads.indexType.value); // opaque layers draw with the quad indices only
        var vpool = wa.vertexPool(layer);
        long boundVertex = 0;
        int calls = 0;
        try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
            long pBuf = stack.nmalloc(8, 8), pOff = stack.ncalloc(8, 1, 8);
            for (int d = 0; d < draws; d++) {
                long vb = wa.bufferId(vpool, w.drawVertexPage(d));
                if (vb == 0 || w.drawIndexKey(d) != net.vulkanmod.render.chunk.buffer.TerrainCommandWriter.QUADS)
                    continue; // cannot happen for opaque layers (no sorted indices; TerrainCommandWriter counts orphans first)
                if (vb != boundVertex) {
                    org.lwjgl.system.MemoryUtil.memPutLong(pBuf, vb);
                    org.lwjgl.vulkan.VK10.nvkCmdBindVertexBuffers(cmd, 0, 1, pBuf, pOff);
                    boundVertex = vb;
                }
                calls += tc.drawCulled(cmd, layer, d, w);
            }
        }
        this.cullDrawsLast = calls;
        return true;
    }

    // ---- the GPU section cull on the frame graph (-Dvulkrow.rw.cull=graph, default legacy) ------------

    private dev.elemore.vulkrow.cull.MainCull mainCull;
    private boolean mainCullFailed, mainCullDrawn, mainCullCpuLogged;
    /** this frame's technique selection (MainCull.select) and the last Hi-Z-off reason logged */
    private final dev.elemore.vulkrow.cull.MainCull.Select mainCullSel = new dev.elemore.vulkrow.cull.MainCull.Select();
    private String mainCullHizWhy;
    /** the frame whose pass 1 ran (VulkanImage.frameSerial), its camera, MVP, origin and the framebuffer it drew into */
    private long mainCullSerial = Long.MIN_VALUE;
    private final float[] mainCullMvp = new float[16];
    private double mainCullX, mainCullY, mainCullZ;
    private Object mainCullFb;

    private dev.elemore.vulkrow.cull.MainCull mainCull() {
        if (this.mainCull == null && !this.mainCullFailed) {
            try {
                net.vulkanmod.render.chunk.cull.TerrainCull.EXTERNAL = dev.elemore.vulkrow.memory.MemoryGuard::addExternal;
                if (cullMemProps == null) {
                    cullMemProps = org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties.malloc(); // once per process, never freed
                    org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceMemoryProperties(net.vulkanmod.vulkan.device.DeviceManager.physicalDevice, cullMemProps);
                }
                this.mainCull = new dev.elemore.vulkrow.cull.MainCull(net.vulkanmod.vulkan.device.DeviceManager.vkDevice, cullMemProps, Renderer.getFramesNum(),
                        net.vulkanmod.vulkan.device.IndirectDrawCaps.hiZPath() == net.vulkanmod.vulkan.device.IndirectDrawCaps.HiZPath.MINMAX, REVERSED_Z,
                        net.vulkanmod.vulkan.device.DeviceManager.drawIndirectCountEnabled,
                        r -> net.vulkanmod.vulkan.memory.MemoryManager.getInstance().addFrameOp(r));
                Initializer.LOGGER.info("Vulkrow: GPU terrain cull on the frame graph ready (rw cull=graph: cull.p1 at BEFORE_TERRAIN, cull.hiz + cull.p2 at AFTER_OPAQUE_LAYERS, {} draws; {})",
                        this.mainCull.countDraws ? "count" : "fixed-count", net.vulkanmod.vulkan.device.IndirectDrawCaps.report());
            } catch (RuntimeException e) { // never worse than the CPU path
                this.mainCullFailed = true;
                Initializer.LOGGER.warn("Vulkrow: GPU terrain cull unavailable (rw cull=graph), CPU path draws: {}", e.toString());
            }
        }
        return this.mainCull;
    }

    /** the main cull's GPU side goes once the frames that used it are done (world change, arena retired) */
    private void retireMainCull() {
        var mc = this.mainCull;
        this.mainCull = null;
        this.mainCullSerial = Long.MIN_VALUE;
        this.mainCullDrawn = false;
        if (mc == null) return;
        if (Renderer.getInstance().getMainPass() instanceof net.vulkanmod.vulkan.pass.DefaultMainPass dmp && dmp.graphFrame() != null && dmp.graphFrame().cullOwner() == mc)
            dmp.graphFrame().cullOwner(null); // the next plan has no cull passes of this instance
        net.vulkanmod.vulkan.memory.MemoryManager.getInstance().addFrameOp(mc::close);
    }

    /** review: the graph cull stops for good: no owner on the main frame (the next plan has no cull passes), CPU path */
    private void failMainCull(String why) {
        this.mainCullFailed = true;
        this.mainCullDrawn = false;
        var mc = this.mainCull;
        if (mc != null) mc.disarm();
        if (Renderer.getInstance().getMainPass() instanceof net.vulkanmod.vulkan.pass.DefaultMainPass dmp && dmp.graphFrame() != null && dmp.graphFrame().cullOwner() == mc)
            dmp.graphFrame().cullOwner(null);
        Initializer.LOGGER.warn("Vulkrow: GPU-cull graph failed ({}), CPU path draws from now on", why);
    }

    private boolean graphCullCpu(dev.elemore.vulkrow.cull.MainCull mc, String why) {
        mc.statCpu++;
        if (!this.mainCullCpuLogged) {
            this.mainCullCpuLogged = true;
            Initializer.LOGGER.info("Vulkrow: GPU cull (rw cull=graph) not on the graph this frame ({}): CPU path draws it (logged once)", why);
        }
        return false;
    }

    /**
     * one opaque layer through the graph cull. At the frame's first opaque layer: the three opaque layers'
     * commands written with cull words, records + commands filled (MainCull.fill), the view set, the passes armed, then
     * BEFORE_TERRAIN entered (the executor steps cull.p1) and pass 1 drawn from out1 in the resumed scope. False = the CPU path
     * draws this layer (no graph frame, the plan has no cull passes yet, a pack, capacity, another camera or framebuffer).
     */
    private boolean drawWorldLayerGraph(net.vulkanmod.render.chunk.buffer.WorldArena wa, TerrainRenderType t, GraphicsPipeline pipeline,
                                        double camX, double camY, double camZ, int tech) {
        var mc = this.mainCullFailed ? null : mainCull();
        if (mc == null)
            return false;
        if (mc.ownerFailed) { // MainFrame dropped it (its declarations or bind threw): never re-installed
            failMainCull("the frame graph removed the cull owner");
            return false;
        }
        var mf = dev.elemore.vulkrow.render.MainSlots.graphFrame();
        if (mf == null)
            return graphCullCpu(mc, "legacy frame");
        if (mf.cullOwner() != mc) mf.cullOwner(mc); // from the next plan on
        dev.elemore.vulkrow.render.MainSlots.want(dev.elemore.vulkrow.frame.MainGraph.Slot.BEFORE_TERRAIN);
        dev.elemore.vulkrow.render.MainSlots.want(dev.elemore.vulkrow.frame.MainGraph.Slot.AFTER_OPAQUE_LAYERS);
        long serial = net.vulkanmod.vulkan.texture.VulkanImage.frameSerial();
        long mvpPtr = VRenderSystem.getMVP().ptr;
        if (this.mainCullSerial != serial) { // the frame's first opaque layer: pass 1
            this.mainCullSerial = serial;
            this.mainCullDrawn = false;
            // slice 5: a pack in POST mode draws the world with Vulkrow's own terrain shaders into Vulkrow's depth: the MAIN view as without a
            // pack (cullTechniques applied PackCullPolicy: the opt-in, margin 0, Hi-Z off on a convention mismatch). FULL-mode terrain
            // never reaches this path (renderSectionLayer returns; the pack's batches go through recordPackCull).
            if (dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.active() && (dev.elemore.vulkrow.shaderpack.runtime.PackStartup.FULL || cullPackMargin != 0f))
                return graphCullCpu(mc, "a FULL-mode shader pack is active (its terrain: the pack cull)");
            if (!mf.cullPlanned())
                return graphCullCpu(mc, "the plan has no cull passes yet");
            if (!mf.slotAhead(dev.elemore.vulkrow.frame.MainGraph.Slot.BEFORE_TERRAIN) || !mf.slotAhead(dev.elemore.vulkrow.frame.MainGraph.Slot.AFTER_OPAQUE_LAYERS))
                return graphCullCpu(mc, "the cull slots are not ahead in this frame");
            // the selection lives in MainCull.select (cullSlotsReplay's twin runs the same method). Hi-Z only when pass 1
            // draws into the plan's world depth (its pyramid is built from that import); screen size on the main scene target at its
            // own size (the legacy rule: a render scale outside the plan draws the world into the smaller legacy image set);
            // facing as the options ask; the horizon on a CPU-built table (MainCull.setView)
            var st = hizTarget();
            var sd = st == null ? null : st.getDepthAttachment();
            var dr = mc.depthResource();
            var sel = dev.elemore.vulkrow.cull.MainCull.select(this.mainCullSel, tech, st != null, st == null ? 0 : st.getWidth(), st == null ? 0 : st.getHeight(),
                    sd == null ? 0L : sd.getId(), sd == null ? 0 : sd.width, sd == null ? 0 : sd.height, dr, dr == null ? null : mf.executor().image(dr),
                    hizConventionMismatch());
            int vt = sel.techniques;
            boolean hiz = (vt & dev.elemore.vulkrow.cull.CullView.T_HIZ) != 0;
            mc.noteHizOff(sel.hizOff);
            if (sel.hizOff != null && !sel.hizOff.equals(this.mainCullHizWhy)) {
                this.mainCullHizWhy = sel.hizOff;
                Initializer.LOGGER.info("Vulkrow: GPU cull (rw cull=graph) Hi-Z off: {} (logged once per reason)", sel.hizOff);
            }
            if (vt == 0)
                return graphCullCpu(mc, "no technique this frame");
            boolean allFacings = (vt & dev.elemore.vulkrow.cull.CullView.T_FACING) != 0; // the GPU culls back-facing buckets: write them all
            int ox = Mth.floor(camX) >> 4, oz = Mth.floor(camZ) >> 4;
            int oy = Mth.clamp(Mth.floor(camY) >> 4, this.level.getMinSection(), this.level.getMaxSection() - 1);
            int maxDraws = net.vulkanmod.vulkan.device.DeviceManager.deviceProperties.limits().maxDrawIndirectCount();
            for (int l = 0; l < this.cullWriters.length; l++) {
                var w = this.cullWriters[l];
                TerrainRenderType lt = TerrainRenderType.VALUES[l];
                w.beginCull(ox, oy, oz, maxDraws);
                for (Iterator<ChunkArea> it = this.sectionGraph.getChunkAreaQueue().iterator(false); it.hasNext(); ) {
                    ChunkArea chunkArea = it.next();
                    if (chunkArea.sectionQueue.size() > 0 && chunkArea.drawBuffers.hasWorldLayer(lt))
                        chunkArea.drawBuffers.writeWorldCommandsCull(this.cameraPos, chunkArea.sectionQueue, lt, w, allFacings);
                }
                w.finish();
            }
            int filled;
            try {
                filled = mc.fill(this.cullWriters, this.cullData, ox, oy, oz);
            } catch (RuntimeException | OutOfMemoryError e) { // review: never into the game
                failMainCull("records: " + e);
                return false;
            }
            if (filled < 0)
                return graphCullCpu(mc, "more commands than the cull's capacity (grows for the next frame)");
            for (int i = 0; i < 16; i++) this.mainCullMvp[i] = org.lwjgl.system.MemoryUtil.memGetFloat(mvpPtr + i * 4L);
            mc.setView(this.mainCullMvp, camX, camY, camZ, dev.elemore.vulkrow.gpu.depth.DepthPhase.worldReversed, vt, sel.vpW, sel.vpH,
                    net.vulkanmod.render.chunk.cull.HiZCut::pass1Cut);
            try {
                mc.arm(serial);
            } catch (RuntimeException e) { // review: a refused frame (segments / capacity) never reaches the game
                failMainCull("arm: " + e);
                return false;
            }
            if (!hiz) mf.skip(1L << dev.elemore.vulkrow.frame.MainGraph.CULL_RETEST_GROUP); // frustum only: no pyramid, no retest
            try {
                if (!dev.elemore.vulkrow.render.MainSlots.enterPasses(dev.elemore.vulkrow.frame.MainGraph.Slot.BEFORE_TERRAIN)) {
                    mc.disarm();
                    return graphCullCpu(mc, "BEFORE_TERRAIN could not be entered");
                }
            } catch (RuntimeException e) {
                failMainCull("pass 1: " + e);
                return false;
            }
            // rule: the framebuffer bound AFTER the slot returned (the scope was resumed) is the one pass 1 draws into
            this.mainCullFb = Renderer.getInstance().getBoundFramebuffer();
            this.mainCullX = camX; this.mainCullY = camY; this.mainCullZ = camZ;
            this.mainCullDrawn = true; // graphics state survives the slot (compute bind point only), as for the legacy pass 1
        }
        if (!this.mainCullDrawn)
            return false;
        // the out1 commands were written for pass 1's camera, MVP and framebuffer: another one draws this layer on the CPU path
        boolean same = camX == this.mainCullX && camY == this.mainCullY && camZ == this.mainCullZ && Renderer.getInstance().getBoundFramebuffer() == this.mainCullFb;
        for (int i = 0; i < 16 && same; i++) same = this.mainCullMvp[i] == org.lwjgl.system.MemoryUtil.memGetFloat(mvpPtr + i * 4L);
        if (!same)
            return false;
        int layer = t.ordinal();
        var w = this.cullWriters[layer];
        this.worldDrawsLast = w.draws();
        this.worldCommandsLast = w.totalCommands();
        if (w.draws() > 0)
            this.cullDrawsLast = drawCulledLayer(wa, t, pipeline, camX, camY, camZ, w, (cmd, d) -> mc.draw(cmd, dev.elemore.vulkrow.cull.MainCull.P1, layer, w, d));
        return true;
    }

    /**
     * after the last opaque layer: AFTER_OPAQUE_LAYERS entered (cull.hiz from the world depth the pass-1
     * draws wrote, cull.p2 retests the flagged records), pass 2 drawn from out2 with pass 1's camera and MVP. When the slot cannot
     * be entered every command is drawn again (KEEP_ALL: same depth and colour, never a missing pixel); on another framebuffer
     * than pass 1's the retest is dropped with the legacy warning.
     */
    private void afterOpaqueGraph(double callX, double callY, double callZ) {
        var mc = this.mainCull;
        var wa = this.worldArena;
        if (mc == null || wa == null || !mc.retestPending() || this.mainCullSerial != net.vulkanmod.vulkan.texture.VulkanImage.frameSerial())
            return;
        this.mainCullDrawn = false; // review: a later opaque call this frame draws on the CPU path (out1 alone lacks pass 2)
        if (Renderer.getInstance().getBoundFramebuffer() != this.mainCullFb) {
            mc.disarm();
            var mf = dev.elemore.vulkrow.render.MainSlots.graphFrame();
            if (mf != null) mf.skip(1L << dev.elemore.vulkrow.frame.MainGraph.CULL_RETEST_GROUP);
            if (!this.hizDropLogged) {
                this.hizDropLogged = true;
                Initializer.LOGGER.warn("Vulkrow: GPU-cull Hi-Z retest reached on another framebuffer than pass 1; dropped");
            }
            return;
        }
        long mvpPtr = VRenderSystem.getMVP().ptr;
        float[] callMvp = new float[16];
        boolean mvpSwap = false;
        for (int i = 0; i < 16; i++) {
            callMvp[i] = org.lwjgl.system.MemoryUtil.memGetFloat(mvpPtr + i * 4L);
            mvpSwap |= callMvp[i] != this.mainCullMvp[i];
        }
        // review (legacy afterOpaqueLayers rule): another camera or MVP since pass 1 means the depth may hold another view's
        // terrain (CPU-path layers): no pyramid from it, every command drawn again with pass 1's camera
        boolean sameView = !mvpSwap && callX == this.mainCullX && callY == this.mainCullY && callZ == this.mainCullZ;
        var mf0 = dev.elemore.vulkrow.render.MainSlots.graphFrame();
        boolean entered = false;
        if (!sameView) {
            if (mf0 != null) mf0.skip(1L << dev.elemore.vulkrow.frame.MainGraph.CULL_RETEST_GROUP);
        } else try {
            entered = mf0 != null && mf0.slotAhead(dev.elemore.vulkrow.frame.MainGraph.Slot.AFTER_OPAQUE_LAYERS)
                    && dev.elemore.vulkrow.render.MainSlots.enterPasses(dev.elemore.vulkrow.frame.MainGraph.Slot.AFTER_OPAQUE_LAYERS);
        } catch (RuntimeException e) {
            entered = false;
            failMainCull("retest: " + e + "; every command drawn again this frame");
        }
        int src = entered ? dev.elemore.vulkrow.cull.MainCull.P2 : dev.elemore.vulkrow.cull.MainCull.KEEP_ALL;
        if (mvpSwap) for (int i = 0; i < 16; i++) org.lwjgl.system.MemoryUtil.memPutFloat(mvpPtr + i * 4L, this.mainCullMvp[i]);
        int calls = 0;
        try {
            for (TerrainRenderType t : new TerrainRenderType[]{TerrainRenderType.SOLID, TerrainRenderType.CUTOUT_MIPPED, TerrainRenderType.CUTOUT}) {
                var w = this.cullWriters[t.ordinal()];
                if (!TerrainRenderType.drawnLayers().contains(t) || w.draws() == 0)
                    continue;
                RenderType rt = t == TerrainRenderType.CUTOUT_MIPPED ? RenderType.cutoutMipped() : t == TerrainRenderType.CUTOUT ? RenderType.cutout() : RenderType.solid();
                rt.setupRenderState();
                try {
                    GraphicsPipeline pipeline = PipelineManager.getTerrainWorldShader(t);
                    Renderer.getInstance().bindGraphicsPipeline(pipeline);
                    VTextureSelector.bindShaderTextures(pipeline);
                    t.setCutoutUniform();
                    int layer = t.ordinal();
                    calls += drawCulledLayer(wa, t, pipeline, this.mainCullX, this.mainCullY, this.mainCullZ, w, (cmd, d) -> mc.draw(cmd, src, layer, w, d));
                } finally {
                    rt.clearRenderState();
                }
            }
        } finally {
            if (mvpSwap) for (int i = 0; i < 16; i++) org.lwjgl.system.MemoryUtil.memPutFloat(mvpPtr + i * 4L, callMvp[i]);
        }
        this.hizRetestCallsLast = calls;
        if (entered) mc.retested();
        else mc.keptAll();
    }

    /**
     * world-arena terrain for the next grid when the switch is on AND the device draws terrain indirectly with
     * firstInstance (tier INDIRECT; T-C devices keep the per-area direct draws; the user's indirectDraw option is not
     * consulted: the explicit switch wins and the path is valid on the tier) AND ray tracing is not running AND not pack FULL mode AND the default compressed-vertex terrain
     * program draws (no pack FULL mode, no foreign terrain shader) AND every section offset fits terrain_world.vsh's
     * 8 signed bits (render distance <= 126, world height <= 127 sections). Logged when the decision changes.
     */
    private net.vulkanmod.render.chunk.buffer.WorldArena decideWorldArena() {
        if (!dev.elemore.vulkrow.shaderpack.runtime.PackStartup.FULL) net.vulkanmod.render.chunk.buffer.DrawBuffers.packBoxes = false; // no pack terrain, no box scan
        String why;
        if (!dev.elemore.vulkrow.perf.PerfSwitches.terrainMdiOn) why = null;
        else if (dev.elemore.vulkrow.perf.PerfSwitches.terrainMdiVeto(dev.elemore.vulkrow.rt.game.RtSwitch.ON) != null) // RT reads per-area buffers (wires the arena)
            why = dev.elemore.vulkrow.perf.PerfSwitches.terrainMdiVeto(dev.elemore.vulkrow.rt.game.RtSwitch.ON);
        else if (net.vulkanmod.vulkan.device.IndirectDrawCaps.tier() != net.vulkanmod.vulkan.device.IndirectDrawCaps.TerrainTier.INDIRECT)
            why = "device draws terrain directly (" + net.vulkanmod.vulkan.device.IndirectDrawCaps.report() + ")";
        else if (!Initializer.CONFIG.indirectDraw) // the Indirect Draw row off means direct per-area draws, as it says
            why = "the Indirect Draw option is off";
        else if (dev.elemore.vulkrow.shaderpack.runtime.PackStartup.FULL) // collectPackTerrain reads per-area buffers (re-decided at the remesh after a format switch)
            why = "pack FULL mode draws terrain from the per-area buffers";
        else if (!PipelineManager.terrainWorldAvailable()) why = "terrain_world pipelines unavailable (non-compressed vertex format or another terrain shader)";
        else if (this.level.getSectionsCount() > 127 || this.renderDistance > 126)
            why = "section offsets exceed 8 bits (height " + this.level.getSectionsCount() + " sections, render distance " + this.renderDistance + ")";
        else why = "";
        String line = why == null ? "" : why.isEmpty() ? "on: one vertex bind + multi-draw-indirect per page and layer"
                : "off (switch on, but " + why + "): per-area draws";
        if (!line.equals(this.worldArenaDecision)) {
            this.worldArenaDecision = line;
            if (!line.isEmpty()) Initializer.LOGGER.info("Vulkrow: terrain mdi {}", line);
        }
        if (why == null || !why.isEmpty()) return null;
        return net.vulkanmod.render.chunk.buffer.WorldArena.forGame(net.vulkanmod.render.chunk.buffer.WorldArenaGameOps.INSTANCE,
                TerrainRenderType.VALUES.length, DrawBuffers.VERTEX_SIZE);
    }

    /** memStats / F3 line of the world arena, or null when the per-area path draws */
    public String worldArenaStats() {
        var w = this.worldArena;
        String s = w == null ? null : w.stats() + ", last layer draws " + this.worldDrawsLast + ", commands " + this.worldCommandsLast
                + (this.worldWriter.outOfRange + this.worldWriter.orphans > 0 ? ", skipped " + this.worldWriter.outOfRange + "/" + this.worldWriter.orphans : "");
        var tc = this.terrainCull;
        if (s != null && tc != null && this.cullPrepared && cullTechniques() != 0) // GPU cull of the last frame (kept = read back two frames later, COUNT tier)
            s += ", gpu cull tech " + this.cullKeyTech + " " + (tc.compact() ? "count" : "fixed") + ": " + tc.segments() + " segments, " + this.cullDrawsLast
                    + " indirect calls (last layer), candidates " + tc.commands()
                    + (tc.keptLast() >= 0 ? ", kept " + tc.keptLast() + "/" + tc.candidatesLast() : "")
                    // Hi-Z path, commands pass 1 culled only by Hi-Z and how many of them the retest drew (disocclusions)
                    + ((this.cullKeyTech & net.vulkanmod.render.chunk.cull.TerrainCull.T_HIZ) != 0 ? ", hiz " + (tc.hiz().minmax() ? "minmax" : "shader")
                    + (tc.hizFlaggedLast() >= 0 ? " culled " + (tc.hizFlaggedLast() - tc.hizRetestKeptLast()) + " retest drew " + tc.hizRetestKeptLast() : "")
                    + (tc.retestPyramidOk ? "" : " (retest kept all)") + ", pass-2 calls " + this.hizRetestCallsLast + ", cuts " + this.hizCuts : "");
        var mc = this.mainCull; // the graph cull in the legacy grammar + cuts
        if (s != null && mc != null && dev.elemore.vulkrow.frame.Rw.CULL && mc.statArmed > 0)
            s += ", " + mc.statsLine() + ", pass-2 calls " + this.hizRetestCallsLast + ", graph frames " + mc.statArmed + " retests " + mc.statRetested
                    + " keep-all " + mc.statKeepAll + " cpu " + mc.statCpu + " grown " + mc.statGrow + " cap " + mc.capacity()
                    + (mc.statHizOff > 0 ? " hiz-off " + mc.statHizOff + " (" + mc.hizOffLast() + ")" : ""); // frames Hi-Z was asked for but not possible
        if (s != null && tc != null && cullTranslucent())
            s += ", translucent gpu cull " + (this.hizTransLast ? this.hizTransCallsLast + " calls, candidates " + tc.translucentCommands() : "off this frame (CPU path)");
        if (s != null && this.shadowCommandsLast > 0) // No-RT shadow casters of the last shadow frame
            s += ", shadow casters " + this.shadowCommandsLast + " commands, " + (this.shadowGpuLast ? "cascade gpu cull" : "no cascade cull") // graph: the same words + the line below
                    + " " + this.shadowCallsLast + " calls";
        var shc = this.shadowCull;
        if (s != null && shc != null && dev.elemore.vulkrow.frame.Rw.CULL && shc.statFrames > 0) s += ", " + shc.statsLine();
        if (s != null && mc != null && dev.elemore.vulkrow.frame.Rw.CULL && mc.statHorizon > 0) s += ", horizon tables " + mc.statHorizon + " last " + mc.horizonNanosLast / 1000 + " us";
        return s;
    }

    private int worldDrawsLast, worldCommandsLast;

    /**
     * one layer from the world arena. Same visible areas, sections, order and facing masks as the per-area loop
     * (TerrainCommandWriter documents the order rule), but the pipeline (terrain_world), UBOs, push constant (frame
     * origin) and quad index buffer are bound ONCE, then per draw (one per vertex page, or per page run when the layer
     * blends) a vertex bind, a command copy into the frame's indirect buffer and one vkCmdDrawIndexedIndirect.
     */
    private void drawWorldLayer(net.vulkanmod.render.chunk.buffer.WorldArena wa, TerrainRenderType t, GraphicsPipeline pipeline,
                                double camX, double camY, double camZ, int currentFrame) {
        if (this.cullData != null && t.ordinal() < net.vulkanmod.render.chunk.cull.SectionCullData.OPAQUE_LAYERS) {
            int tech = cullTechniques();
            if (dev.elemore.vulkrow.frame.Rw.CULL) { // the section cull on the frame graph (else the CPU path below)
                if (tech != 0 && this.drawWorldLayerGraph(wa, t, pipeline, camX, camY, camZ, tech))
                    return;
            } else if (tech != 0 && this.drawWorldLayerCulled(wa, t, pipeline, camX, camY, camZ, tech))
                return;
        }
        if (this.cullData != null && t == TerrainRenderType.TRANSLUCENT && cullTranslucent()
                && this.drawTranslucentCulled(wa, t, pipeline, camX, camY, camZ))
            return;
        var w = this.worldWriter;
        boolean isTranslucent = t == TerrainRenderType.TRANSLUCENT;
        int ox = Mth.floor(camX) >> 4, oz = Mth.floor(camZ) >> 4;
        int oy = Mth.clamp(Mth.floor(camY) >> 4, this.level.getMinSection(), this.level.getMaxSection() - 1);
        w.begin(isTranslucent || t == TerrainRenderType.TRIPWIRE, ox, oy, oz,
                net.vulkanmod.vulkan.device.DeviceManager.deviceProperties.limits().maxDrawIndirectCount());
        for (Iterator<ChunkArea> iterator = this.sectionGraph.getChunkAreaQueue().iterator(isTranslucent); iterator.hasNext(); ) {
            ChunkArea chunkArea = iterator.next();
            if (chunkArea.sectionQueue.size() > 0 && chunkArea.drawBuffers.hasWorldLayer(t)) // = the per-area getAreaBuffer(t) != null skip
                chunkArea.drawBuffers.writeWorldCommands(this.cameraPos, chunkArea.sectionQueue, t, w);
        }
        w.finish();
        int draws = w.draws();
        this.worldDrawsLast = draws;
        this.worldCommandsLast = w.totalCommands();
        if (draws == 0)
            return;

        Renderer renderer = Renderer.getInstance();
        org.lwjgl.vulkan.VkCommandBuffer cmd = Renderer.getCommandBuffer();
        try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
            java.nio.ByteBuffer pc = stack.malloc(12); // = DrawBuffers.updateChunkAreaOrigin with the frame origin as the "area"
            pc.putFloat(0, (float) ((ox << 4) + DrawBuffers.POS_OFFSET - camX));
            pc.putFloat(4, (float) ((oy << 4) + DrawBuffers.POS_OFFSET - camY));
            pc.putFloat(8, (float) ((oz << 4) + DrawBuffers.POS_OFFSET - camZ));
            org.lwjgl.vulkan.VK10.vkCmdPushConstants(cmd, pipeline.getLayout(), org.lwjgl.vulkan.VK10.VK_SHADER_STAGE_VERTEX_BIT, 0, pc);
        }
        renderer.uploadAndBindUBOs(pipeline);

        IndirectBuffer ib = this.indirectBuffers[currentFrame];
        final int stride = net.vulkanmod.render.chunk.buffer.TerrainCommandWriter.STRIDE;
        // all of the layer's commands written once, in place, into the frame's mapped indirect buffer
        long mapped = ib.reserveMapped(w.totalCommands() * stride);
        long base = ib.getOffset();
        if (mapped != 0) w.copyTo(mapped);
        IndexBuffer quads = Renderer.getDrawer().getQuadsIndexBuffer().getIndexBuffer();
        var vpool = wa.vertexPool(t.ordinal());
        var ipool = wa.indexPool();
        long boundVertex = 0;
        int boundIndexKey = net.vulkanmod.render.chunk.buffer.TerrainCommandWriter.QUADS; // bound at layer start
        try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
            long pBuf = stack.nmalloc(8, 8), pOff = stack.ncalloc(8, 1, 8);
            for (int d = 0; d < draws; d++) {
                long vb = wa.bufferId(vpool, w.drawVertexPage(d));
                int key = w.drawIndexKey(d);
                long ibuf = key == net.vulkanmod.render.chunk.buffer.TerrainCommandWriter.QUADS ? quads.getId() : wa.bufferId(ipool, key);
                if (vb == 0 || ibuf == 0)
                    continue; // a page id without a page: cannot happen (TerrainCommandWriter counts orphans first)
                if (vb != boundVertex) {
                    org.lwjgl.system.MemoryUtil.memPutLong(pBuf, vb);
                    org.lwjgl.vulkan.VK10.nvkCmdBindVertexBuffers(cmd, 0, 1, pBuf, pOff);
                    boundVertex = vb;
                }
                if (key != boundIndexKey) {
                    if (key == net.vulkanmod.render.chunk.buffer.TerrainCommandWriter.QUADS)
                        Renderer.getDrawer().bindIndexBuffer(cmd, quads, quads.indexType.value);
                    else // sorted translucent indices are always 16-bit
                        org.lwjgl.vulkan.VK10.vkCmdBindIndexBuffer(cmd, ibuf, 0, org.lwjgl.vulkan.VK10.VK_INDEX_TYPE_UINT16);
                    boundIndexKey = key;
                }
                int n = w.drawCount(d);
                long off;
                if (mapped != 0) {
                    off = base + (long) w.drawFirst(d) * stride;
                } else { // indirect buffer not host-mapped: copy this draw's commands through the staging path
                    ib.recordCopyCmd(org.lwjgl.system.MemoryUtil.memByteBuffer(w.drawCommands(d), n * stride));
                    off = ib.getOffset();
                }
                org.lwjgl.vulkan.VK10.vkCmdDrawIndexedIndirect(cmd, ib.getId(), off, n, stride);
            }
        }
    }

    public void addOnAllChangedCallback(Runnable runnable) {
        this.onAllChangedCallbacks.add(runnable);
    }

    public void clearOnAllChangedCallbacks() {
        this.onAllChangedCallbacks.clear();
    }

    /** Diagnostic: {@code -Dvulkrow.fogTrace=true} logs the fog inputs terrain is drawn with, once a second per layer. */
    private static final boolean FOG_TRACE = Boolean.getBoolean("vulkrow.fogTrace");
    private long fogTraceLast;

    private void traceFog(RenderType renderType, double camX, double camY, double camZ) {
        long now = System.currentTimeMillis();
        if (now - this.fogTraceLast < 1000 || renderType != RenderType.solid())
            return;
        this.fogTraceLast = now;
        var cam = this.minecraft.gameRenderer.getMainCamera();
        var fc = VRenderSystem.getShaderFogColor();
        Initializer.LOGGER.info("[vulkrow-fog] cam=({}, {}, {}) fluid={} start={} end={} shape={} fogColor=({}, {}, {}, {})",
                String.format("%.2f", camX), String.format("%.2f", camY), String.format("%.2f", camZ), cam.getFluidInCamera(),
                com.mojang.blaze3d.systems.RenderSystem.getShaderFogStart(), com.mojang.blaze3d.systems.RenderSystem.getShaderFogEnd(),
                com.mojang.blaze3d.systems.RenderSystem.getShaderFogShape(), fc.getFloat(0), fc.getFloat(4), fc.getFloat(8), fc.getFloat(12));
    }

    private static final boolean DEBUG_TERRAIN_NO_CULL = Boolean.getBoolean("vulkrow.debug.terrainNoCull");

    // ------------------------------------------------------------------------------------------------ Vulkrow

    /** true while the FULL pack path draws terrain this frame: the raster terrain layers are skipped */
    public static volatile boolean packTerrainActive;

    private int[][] packShadowIdx = new int[0][];
    private int[] packShadowCount = new int[0];
    private static final int[] ALL_FACINGS = new int[512];
    static {
        Arrays.fill(ALL_FACINGS, -1);
    }
    private final int[] packMask = new int[512];
    private final int[] packLightMask = new int[512], packOtherMask = new int[512];
    private final int[] packIdx = new int[512];
    private final RenderSection[] packSecs = new RenderSection[512]; // the section of packIdx[j] (pack cull records)
    public int packShadowSections, packShadowDraws, packMainDraws;
    /** sections of the last pack shadow list that hold block entities (shadow casters, render thread) */
    private final java.util.ArrayList<RenderSection> packShadowBeSections = new java.util.ArrayList<>();

    /**
     * the block entities the pack's shadow pass draws (Iris: the shadow render lists' block entities, no frustum
     * test of their own): those of the last shadow section list, then the global ones.
     */
    public void forEachPackShadowBlockEntity(java.util.function.Consumer<BlockEntity> out) {
        for (int i = 0; i < packShadowBeSections.size(); i++) {
            var cs = packShadowBeSections.get(i).getCompiledSection();
            if (cs != null)
                for (BlockEntity be : cs.getBlockEntities())
                    out.accept(be);
        }
        synchronized (this.globalBlockEntities) {
            for (BlockEntity be : this.globalBlockEntities)
                out.accept(be);
        }
    }

    /** the pack shadow pass's section test as Iris makes it (set per frame by the pack runtime); null = shadow box */
    public static volatile dev.elemore.vulkrow.shaderpack.runtime.ShadowCull packShadowCull;

    static String packClass(TerrainRenderType t) {
        return switch (t) {
            case SOLID -> "terrain_solid";
            case CUTOUT_MIPPED -> "terrain_cutout_mipped";
            case CUTOUT -> "terrain_cutout";
            case TRANSLUCENT, TRIPWIRE -> "terrain_translucent"; // tripwire: drawn in the translucent phase (gbuffers_water)
        };
    }

    /**
     * FULL pack mode: the terrain as executor batches over Vulkrow's own buffers. Main passes: the raster path's
     * visible chunk areas and section queues with its facing masks (same visibility, same commands). Shadow pass
     * ({@code shadowView} != null): every built section {@link #packShadowCull} keeps (Iris' shadow culling), or
     * without one every section within the shadow camera's ortho box (half extent {@code shadowDistance}), light-facing buckets. Commands go into this frame's indirect
     * buffer; no raster draw happens. Render thread, inside a frame.
     */
    public void collectPackTerrain(java.util.List<dev.elemore.vulkrow.shaderpack.runtime.PackFrameInputs.Geometry> out,
                                   double camX, double camY, double camZ, double[] shadowView, double shadowDistance) {
        collectPackTerrain(out, camX, camY, camZ, shadowView, null, shadowDistance);
    }

    /** {@code shadowProj} (ortho, may be null = the 0.05..256 slab) gives the shadow depth range to cull by */
    public void collectPackTerrain(java.util.List<dev.elemore.vulkrow.shaderpack.runtime.PackFrameInputs.Geometry> out,
                                   double camX, double camY, double camZ, double[] shadowView, double[] shadowProj, double shadowDistance) {
        if (this.sectionGraph == null || this.indirectBuffers == null)
            return;
        IndirectBuffer ib = this.indirectBuffers[Renderer.getCurrentFrame()];
        IndexBuffer quads = Renderer.getDrawer().getQuadsIndexBuffer().getIndexBuffer();
        Vec3 cam = new Vec3(camX, camY, camZ);
        Set<TerrainRenderType> allowed = TerrainRenderType.drawnLayers();
        packMainDraws = 0;
        // the main view's opaque layers also go to the pack cull (recordPackCull swaps them after its dispatch)
        this.packCullBatches = 0;
        this.packCullList = null;
        this.packCullDecision = packCullDecide();
        net.vulkanmod.render.chunk.buffer.DrawBuffers.packBoxes = this.packCullDecision != null; // review: scan only while the pack cull can run
        dev.elemore.vulkrow.cull.PackCull pcull = this.packCullDecision == null ? null : packCull();
        if (pcull != null) {
            pcull.begin();
            this.packCullList = out;
        }
        for (TerrainRenderType t : TerrainRenderType.VALUES) {
            if (!allowed.contains(t))
                continue;
            boolean translucent = t == TerrainRenderType.TRANSLUCENT;
            boolean cullLayer = pcull != null && t.ordinal() < net.vulkanmod.render.chunk.cull.SectionCullData.OPAQUE_LAYERS && !this.packCullFailed;
            for (Iterator<ChunkArea> it = this.sectionGraph.getChunkAreaQueue().iterator(translucent); it.hasNext(); ) {
                ChunkArea area = it.next();
                DrawBuffers db = area.drawBuffers;
                var queue = area.sectionQueue;
                if (db.getAreaBuffer(t) == null || queue.size() == 0)
                    continue;
                int n = 0;
                for (var s = queue.iterator(translucent); s.hasNext() && n < packIdx.length; ) {
                    RenderSection section = s.next();
                    packIdx[n] = section.inAreaIndex;
                    packMask[n] = db.facingMask(cam, section, translucent);
                    if (cullLayer) packSecs[n] = section;
                    n++;
                }
                if (cullLayer && !this.packCullFailed)
                    packAddCull(out, ib, quads, db, t, packClass(t), n, packIdx, packMask, packSecs, pcull, camX, camY, camZ);
                else
                    packAdd(out, ib, quads, db, t, packClass(t), n, packIdx, packMask, camX, camY, camZ);
            }
        }
        if (shadowView != null && this.sectionGrid != null) {
            int areas = this.sectionGrid.getChunkAreaManager().size;
            if (packShadowIdx.length != areas) {
                packShadowIdx = new int[areas][512];
                packShadowCount = new int[areas];
            }
            Arrays.fill(packShadowCount, 0);
            packShadowSections = 0;
            double lim = shadowDistance + 13.9; // section half-diagonal
            // view-space depth slab of the shadow ortho projection (GL clip z -1..1): Iris' camera spans -156..100.05
            double zLo = -256, zHi = 0;
            if (shadowProj != null && shadowProj[10] != 0) {
                double a = (-1 - shadowProj[14]) / shadowProj[10], b = (1 - shadowProj[14]) / shadowProj[10];
                zLo = Math.min(a, b);
                zHi = Math.max(a, b);
            }
            dev.elemore.vulkrow.shaderpack.runtime.ShadowCull cull = packShadowCull;
            packShadowBeSections.clear();
            // shadow casters = the near terrain's distance rule (cylinder R = 16 x RD: a pack
            // forces the fog limit off) and the shadow culler; columns that are not render-ready hold no mesh
            float cylR = this.sectionGraph.cullRadius();
            dev.elemore.vulkrow.chunk.SectionDistance.Cam cyl = this.packShadowCam.set(camX, camY, camZ);
            for (RenderSection s : this.sectionGrid.sections) {
                ChunkArea a = s == null ? null : s.getChunkArea();
                if (a == null || a.index >= areas)
                    continue;
                if (!s.columnReady || !cyl.inRange(s.xOffset, s.yOffset, s.zOffset, cylR))
                    continue;
                double cx = s.xOffset + 8 - camX, cy = s.yOffset + 8 - camY, cz = s.zOffset + 8 - camZ;
                if (cull != null) {
                    if (!cull.keepSection(cx, cy, cz))
                        continue;
                } else {
                    double vx = shadowView[0] * cx + shadowView[4] * cy + shadowView[8] * cz + shadowView[12];
                    double vy = shadowView[1] * cx + shadowView[5] * cy + shadowView[9] * cz + shadowView[13];
                    double vz = shadowView[2] * cx + shadowView[6] * cy + shadowView[10] * cz + shadowView[14];
                    if (Math.abs(vx) > lim || Math.abs(vy) > lim || vz > zHi + 13.9 || vz < zLo - 13.9)
                        continue;
                }
                int c = packShadowCount[a.index];
                if (c < 512) {
                    packShadowIdx[a.index][c] = s.inAreaIndex;
                    packShadowCount[a.index] = c + 1;
                    packShadowSections++;
                    var cs = s.getCompiledSection();
                    if (cs != null && !cs.getBlockEntities().isEmpty())
                        packShadowBeSections.add(s);
                }
            }
            packShadowDraws = 0;
            // C: only the facing buckets the light can see (+ UNDEFINED), see ShadowPlanner; SOLID only,
            // the cutout layers cast from every facing as under Iris (ShadowPlanner.layerMask)
            double[] light = dev.elemore.vulkrow.shaderpack.runtime.ShadowPlanner.lightDir(shadowView);
            java.util.Arrays.fill(packLightMask, dev.elemore.vulkrow.shaderpack.runtime.ShadowPlanner.layerMask(true, light));
            java.util.Arrays.fill(packOtherMask, dev.elemore.vulkrow.shaderpack.runtime.ShadowPlanner.layerMask(false, light));
            for (int i = 0; i < areas; i++) {
                if (packShadowCount[i] == 0)
                    continue;
                ChunkArea a = this.sectionGrid.getChunkAreaManager().getChunkArea(i);
                if (a == null)
                    continue;
                for (TerrainRenderType t : TerrainRenderType.VALUES)
                    if (allowed.contains(t) && a.drawBuffers.getAreaBuffer(t) != null)
                        packShadowDraws += packAdd(out, ib, quads, a.drawBuffers, t, "shadow:" + packClass(t), packShadowCount[i],
                                packShadowIdx[i], t == TerrainRenderType.SOLID ? packLightMask : packOtherMask, camX, camY, camZ);
            }
        }
        // animated blocks as executor batches (gbuffers + shadow pass), block pack id in the vertex
        if (dev.elemore.vulkrow.anim.render.AnimRenderer.drawPending)
            dev.elemore.vulkrow.anim.render.AnimRenderer.collectPack(out, ib, camX, camY, camZ, shadowView != null);
        // indirect copies go into the upload service's transfer batch, submitted before the frame (which waits it)
    }

    // ------------------------------------------------------------------------------------------------ Vulkrow

    private int[][][] shadowIdx = new int[0][][];
    private int[][] shadowCount = new int[0][];

    /** one shadow cascade's sections of one chunk area (in-area indices) */
    public interface ShadowAreaSink {
        void area(int cascade, DrawBuffers drawBuffers, int count, int[] inAreaIndices);
    }

    /**
     * every section of the grid whose 16^3 box touches a cascade's light box
     * (ShadowMath.touches on its camera-relative centre; casters behind the camera included), handed to {@code sink} per
     * cascade and chunk area. Per-area buffers only: returns -1 with the world arena (terrain.mdi), else the sections handed
     * over (all cascades). Render thread.
     */
    public int forShadowSections(float[][] cascades, int cascadeCount, double camX, double camY, double camZ, ShadowAreaSink sink) {
        if (this.worldArena != null) return -1;
        if (this.sectionGrid == null) return 0;
        var cam = this.sectionGrid.getChunkAreaManager();
        int areas = cam.size;
        if (shadowCount.length != cascadeCount || (cascadeCount > 0 && shadowCount[0].length != areas)) {
            shadowIdx = new int[cascadeCount][areas][512];
            shadowCount = new int[cascadeCount][areas];
        }
        for (int[] c : shadowCount) Arrays.fill(c, 0);
        int total = 0;
        for (RenderSection s : this.sectionGrid.sections) {
            ChunkArea a = s == null ? null : s.getChunkArea();
            if (a == null || a.index >= areas) continue;
            double cx = s.xOffset + 8 - camX, cy = s.yOffset + 8 - camY, cz = s.zOffset + 8 - camZ;
            for (int c = 0; c < cascadeCount; c++) {
                if (!dev.elemore.vulkrow.deferred.ShadowMath.touches(cascades[c], cx, cy, cz, 8, 8, 8)) continue;
                int n = shadowCount[c][a.index];
                if (n < 512) {
                    shadowIdx[c][a.index][n] = s.inAreaIndex;
                    shadowCount[c][a.index] = n + 1;
                    total++;
                }
            }
        }
        for (int c = 0; c < cascadeCount; c++)
            for (int i = 0; i < areas; i++) {
                if (shadowCount[c][i] == 0) continue;
                ChunkArea a = cam.getChunkArea(i);
                if (a != null) sink.area(c, a.drawBuffers, shadowCount[c][i], shadowIdx[c][i]);
            }
        return total;
    }

    /** what {@link #drawShadowWorld} needs from the caster renderer (deferred.ShadowFrame) */
    public interface ShadowWorldSink {
        /** cascade {@code c}'s pass begins (called once per cascade, in order, every cascade; the sink clears it) */
        void cascade(int c);

        /**
         * bind the caster pipeline of layer {@code t} for cascade {@code c} with push constants (the cascade's matrix, model
         * offset {@code ox, oy, oz} = frame origin + POS_OFFSET - camera); false = skip the layer
         */
        boolean layer(int c, TerrainRenderType t, float ox, float oy, float oz);

        /** how many near cascades (0 .. n - 1) get a coloured translucent pass (0 = none: nothing is collected) */
        default int translucentCascades() {
            return 0;
        }

        /** bind the translucent caster pipeline for cascade {@code c} with its push constants; false = skip */
        default boolean translucentLayer(int c, float ox, float oy, float oz) {
            return false;
        }
    }

    // translucent terrain commands of the last drawShadowWorld, drawn per near cascade by drawShadowTranslucent
    private final net.vulkanmod.render.chunk.buffer.TerrainCommandWriter translucentWriter = new net.vulkanmod.render.chunk.buffer.TerrainCommandWriter();
    private RenderSection[][] shadowTSecs = new RenderSection[0][];
    private int[] shadowTSecCount = new int[0];
    private boolean translucentReady, translucentCopied;
    private float translucentPx, translucentPy, translucentPz;
    private long[] translucentOffsets = new long[64];
    public int shadowTranslucentCallsLast;

    private final net.vulkanmod.render.chunk.buffer.TerrainCommandWriter[] shadowWriters = {
            new net.vulkanmod.render.chunk.buffer.TerrainCommandWriter(), new net.vulkanmod.render.chunk.buffer.TerrainCommandWriter(),
            new net.vulkanmod.render.chunk.buffer.TerrainCommandWriter()};
    private RenderSection[][] shadowSecs = new RenderSection[0][];
    private int[] shadowSecCount = new int[0];
    private final net.vulkanmod.render.chunk.cull.TerrainCull.Frame shadowFrame = new net.vulkanmod.render.chunk.cull.TerrainCull.Frame();
    private long[] shadowCpuOffsets = new long[64];
    /** stats (F3 / shadow log): the last world-arena shadow frame used the per-cascade GPU cull; commands written; indirect calls */
    public boolean shadowGpuLast;
    public int shadowCommandsLast, shadowCallsLast;

    /**
     * the No-RT shadow casters from the world arena, the
     * legacy recorder's one call: {@link #cullShadow} (CPU collection + the per-cascade GPU cull, compute) then, per cascade,
     * {@code sink.cascade(c)} (the sink begins and clears that cascade's pass) and {@link #drawShadowCascade}. Same command
     * stream as before the split. {@code cmd} is outside any render pass on entry. Returns the sections written,
     * or -1 when the per-area path draws (no world arena: the caller uses {@link #forShadowSections}). Render thread.
     */
    public int drawShadowWorld(org.lwjgl.vulkan.VkCommandBuffer cmd, float[][] cascades, int cascadeCount, double camX, double camY, double camZ,
                               int lightMask, ShadowWorldSink sink) {
        int total = cullShadow(cmd, cascades, cascadeCount, camX, camY, camZ, lightMask, sink);
        if (total < 0) return -1;
        for (int c = 0; c < cascadeCount; c++) {
            sink.cascade(c);
            drawShadowCascade(cmd, c, sink);
        }
        return total;
    }

    // what cullShadow hands to drawShadowCascade, valid only in the frame of that cull (shadowDrawSerial: a draw in a
    // later frame without a fresh cull records nothing instead of last frame's commands)
    private boolean shadowDrawReady, shadowDrawGpu;
    private long shadowDrawSerial = -1;
    private int shadowDrawCascades;
    private IndirectBuffer shadowDrawIb;
    private net.vulkanmod.render.chunk.cull.TerrainCull shadowDrawTc;
    private dev.elemore.vulkrow.cull.ShadowCull shadowDrawSc;

    // ---- a shader pack's FULL-mode main view on the section cull (-Dvulkrow.rw.cull=graph, default legacy) ----

    /**
     * the slice-5 pack cull is NOT wired. Its candidates are the SectionGraph's
     * per-area queues (CPU frustum + BFS occlusion + facing mask), and frustum + screen size on them under the pack's jitter margin
     * cull nothing by construction (in game `kept 542/542`), so it only cost a dispatch, a barrier and host staging per frame.
     * {@code -Dvulkrow.cull.pack=on} under {@code -Dvulkrow.rw.cull=graph} therefore no longer swaps the pack's batches; the pack terrain
     * keeps the CPU selection. PackCull and packCullReplay stay as the base for the pack Hi-Z work (a pass split in
     * the pack executors), which turns this on again.
     */
    public static final boolean PACK_CULL_WIRED = false;
    static final String PACK_CULL_OFF = "off: its candidates are already CPU-culled (SectionGraph frustum + occlusion + facing), so frustum + screen size"
            + " under the pack's margins culls nothing; the pack keeps the CPU selection until pack Hi-Z";

    private dev.elemore.vulkrow.cull.PackCull packCull;
    private boolean packCullFailed;
    /** this frame's collected batches: geometry index in the collect list -> PackCull batch (render thread) */
    private int[] packCullGeo = new int[256], packCullBatch = new int[256];
    private int packCullBatches;
    private java.util.List<dev.elemore.vulkrow.shaderpack.runtime.PackFrameInputs.Geometry> packCullList;
    private net.vulkanmod.render.chunk.cull.PackCullPolicy.Decision packCullDecision;
    private String packCullWhy = "";
    private final int[] packCmdSec = new int[512 * net.vulkanmod.render.chunk.cull.QuadFacing.COUNT]; // packIdx.length sections x every bucket
    private final int[] packSecX = new int[512], packSecY = new int[512], packSecZ = new int[512], packSecBox = new int[512];
    private final float[] packCullMvp = new float[16];
    /** frames whose batches were swapped onto the cull outputs / frames that kept every command (no record, failure) */
    public long packCullSwapped, packCullKept, packCullNoShadowList;

    /**
     * the pack cull's decision for this frame: PackCullPolicy with the pixel margin WIRED (section_cull.comp widens its
     * frustum and screen tests by CullView.marginPx), so a FULL pack the policy can bound gets frustum + screen size on boxes + its
     * displacement margin. Null = no GPU cull for the pack's terrain this frame (CPU path as before).
     */
    private net.vulkanmod.render.chunk.cull.PackCullPolicy.Decision packCullDecide() {
        if (!dev.elemore.vulkrow.frame.Rw.CULL || !dev.elemore.vulkrow.perf.PerfSwitches.cullGpuOn || this.packCullFailed
                || !dev.elemore.vulkrow.shaderpack.runtime.PackStartup.FULL)
            return null;
        if (!PACK_CULL_WIRED) { // the wiring is off; PackCull + packCullReplay stay for the pack Hi-Z work
            if (!PACK_CULL_OFF.equals(this.packCullWhy)) {
                this.packCullWhy = PACK_CULL_OFF;
                Initializer.LOGGER.info("Vulkrow: pack terrain GPU cull (rw cull=graph): {}", PACK_CULL_OFF);
            }
            return null;
        }
        var c = Initializer.CONFIG;
        int req = (c.cullGpuFrustum ? net.vulkanmod.render.chunk.cull.TerrainCull.T_FRUSTUM : 0)
                | (c.cullGpuScreenSize ? net.vulkanmod.render.chunk.cull.TerrainCull.T_SCREEN : 0);
        var d = net.vulkanmod.render.chunk.cull.PackCullPolicy.decide(req, dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.active(), true,
                net.vulkanmod.render.chunk.cull.PackCullPolicy.optIn(), net.vulkanmod.render.chunk.cull.PackCullPolicy.marginProp(),
                net.vulkanmod.render.chunk.cull.PackCullPolicy.packBound, true);
        if (!d.why().equals(this.packCullWhy)) {
            this.packCullWhy = d.why();
            Initializer.LOGGER.info("Vulkrow: pack terrain GPU cull (rw cull=graph): {}", d.why());
        }
        return d.techniques() == 0 ? null : d;
    }

    private dev.elemore.vulkrow.cull.PackCull packCull() {
        if (this.packCull == null && !this.packCullFailed) {
            try {
                if (cullMemProps == null) {
                    cullMemProps = org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties.malloc(); // once per process, never freed
                    org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceMemoryProperties(net.vulkanmod.vulkan.device.DeviceManager.physicalDevice, cullMemProps);
                }
                this.packCull = new dev.elemore.vulkrow.cull.PackCull(net.vulkanmod.vulkan.device.DeviceManager.vkDevice, cullMemProps, Renderer.getFramesNum(),
                        r -> net.vulkanmod.vulkan.memory.MemoryManager.getInstance().addFrameOp(r));
                Initializer.LOGGER.info("Vulkrow: pack terrain GPU cull on the section cull ready (rw cull=graph, fixed-count draws)");
            } catch (RuntimeException e) { // never worse than without the cull
                this.packCullFailed = true;
                Initializer.LOGGER.warn("Vulkrow: pack terrain GPU cull unavailable (rw cull=graph), the pack draws without it: {}", e.toString());
            }
        }
        return this.packCull;
    }

    private void failPackCull(String why) {
        this.packCullFailed = true;
        this.packCullBatches = 0;
        this.packCullList = null;
        retirePackCull();
        Initializer.LOGGER.warn("Vulkrow: pack terrain GPU cull failed (rw cull=graph), the pack draws without it from now on: {}", why);
    }

    private void retirePackCull() {
        var pc = this.packCull;
        this.packCull = null;
        this.packCullBatches = 0;
        this.packCullList = null;
        if (pc != null) net.vulkanmod.vulkan.memory.MemoryManager.getInstance().addFrameOp(pc::close);
    }

    /**
     * as {@link #packAdd} (the same commands into this frame's
     * indirect buffer, the same Geometry: the legacy draw stays the fallback) and the commands + their records into the pack
     * cull's staging. {@code secs[j]} = the section of {@code idx[j]}.
     */
    private int packAddCull(java.util.List<dev.elemore.vulkrow.shaderpack.runtime.PackFrameInputs.Geometry> out, IndirectBuffer ib,
                            IndexBuffer quads, DrawBuffers db, TerrainRenderType t, String cls, int n, int[] idx, int[] mask, RenderSection[] secs,
                            dev.elemore.vulkrow.cull.PackCull pc, double camX, double camY, double camZ) {
        int count = db.writePackCommands(n, idx, mask, t, this.packCmdSec);
        if (count == 0)
            return 0;
        for (int j = 0; j < n; j++) {
            RenderSection rs = secs[j];
            this.packSecX[j] = rs.xOffset >> 4;
            this.packSecY[j] = rs.yOffset >> 4;
            this.packSecZ[j] = rs.zOffset >> 4;
            this.packSecBox[j] = db.packBox(idx[j], t);
        }
        int at = out.size();
        int added = packAddWritten(out, ib, quads, db, t, cls, count, camX, camY, camZ);
        int b;
        try {
            b = pc.add(DrawBuffers.packCommandPtr(), DrawBuffers.packCommandStride(), count, this.packCmdSec, this.packSecX, this.packSecY, this.packSecZ, this.packSecBox);
        } catch (RuntimeException | OutOfMemoryError e) {
            failPackCull("staging: " + e);
            return added;
        }
        if (b >= 0 && out.size() == at + 1) {
            if (this.packCullBatches == this.packCullGeo.length) {
                this.packCullGeo = Arrays.copyOf(this.packCullGeo, this.packCullBatches * 2);
                this.packCullBatch = Arrays.copyOf(this.packCullBatch, this.packCullBatches * 2);
            }
            this.packCullGeo[this.packCullBatches] = at;
            this.packCullBatch[this.packCullBatches++] = b;
        }
        return added;
    }

    /**
     * records the pack cull of
     * the batches {@link #collectPackTerrain} collected into {@code geo} and, only when that worked, points each batch's Geometry at
     * its range of the cull's output (fixed count: the kept commands in order, then zero commands). {@code mvp} = the pack's
     * unjittered gbuffer projection x model-view (camera-relative, column-major), {@code vpW x vpH} = the pack's view size.
     * Anything else (no batches, a refusal, an exception): the Geometry keeps the indirect buffer's commands (every one drawn).
     */
    public void recordPackCull(java.util.List<dev.elemore.vulkrow.shaderpack.runtime.PackFrameInputs.Geometry> geo, double[] mvp,
                               double camX, double camY, double camZ, int vpW, int vpH, boolean shadowPassRuns) {
        var pc = this.packCull;
        var d = this.packCullDecision;
        int nb = this.packCullBatches;
        this.packCullBatches = 0;
        boolean same = this.packCullList == geo;
        this.packCullList = null;
        if (pc == null || d == null || nb == 0 || !same || mvp == null || mvp.length < 16) {
            if (nb > 0) this.packCullKept++;
            return;
        }
        // review: a shadow pass that finds no shadow: geometry draws the main-view terrain batches (FrameExecutor.batchesFor):
        // frustum-culled main batches would lose casters outside the camera, so the main batches stay uncut on such frames
        if (shadowPassRuns) {
            boolean own = false;
            for (int i = 0, n = geo.size(); i < n && !own; i++) own = geo.get(i).geometryClass().startsWith("shadow:");
            if (!own) {
                this.packCullKept++;
                this.packCullNoShadowList++;
                return;
            }
        }
        // review: the list must still hold the batches collected (same entries, same commands), else keep every command
        for (int i = 0; i < nb; i++) {
            int gi = this.packCullGeo[i];
            if (gi >= geo.size() || geo.get(gi).indirect() == null || geo.get(gi).indirect().drawCount() != pc.batchCount(this.packCullBatch[i])) {
                this.packCullKept++;
                return;
            }
        }
        org.lwjgl.vulkan.VkCommandBuffer cb = Renderer.getCommandBuffer();
        if (cb == null) {
            this.packCullKept++;
            return;
        }
        for (int i = 0; i < 16; i++) this.packCullMvp[i] = (float) mvp[i];
        int vt = ((d.techniques() & net.vulkanmod.render.chunk.cull.TerrainCull.T_FRUSTUM) != 0 ? dev.elemore.vulkrow.cull.CullView.T_FRUSTUM : 0)
                | ((d.techniques() & net.vulkanmod.render.chunk.cull.TerrainCull.T_SCREEN) != 0 ? dev.elemore.vulkrow.cull.CullView.T_SCREEN : 0);
        boolean ok;
        try {
            ok = pc.record(cb, Renderer.getCurrentFrame(), net.vulkanmod.vulkan.texture.VulkanImage.frameSerial(), this.packCullMvp,
                    camX, camY, camZ, vpW, vpH, vt, d.margin(), d.pixelMargin());
        } catch (RuntimeException | OutOfMemoryError e) {
            failPackCull("record: " + e);
            return;
        }
        if (!ok) {
            this.packCullKept++;
            return;
        }
        long buf = pc.out1Buffer();
        for (int i = 0; i < nb; i++) {
            int gi = this.packCullGeo[i], b = this.packCullBatch[i];
            var g = geo.get(gi);
            var ind = g.indirect();
            geo.set(gi, new dev.elemore.vulkrow.shaderpack.runtime.PackFrameInputs.Geometry(g.geometryClass(), g.layout(), g.vertices(), g.quads(), g.origin(),
                    new dev.elemore.vulkrow.shaderpack.runtime.PackFrameInputs.Indirect(ind.vertexBuffer(), ind.indexBuffer(), ind.indexType(), buf,
                            pc.batchOffset(b), pc.batchCount(b), dev.elemore.vulkrow.cull.SectionRecords.CMD_BYTES), g.uniforms()));
        }
        this.packCullSwapped++;
    }

    /** the memStats words of the pack cull (null when it never ran) */
    public String packCullLine() {
        var pc = this.packCull;
        if (pc == null || pc.statFrames == 0) return null;
        return pc.statsLine() + " swapped " + this.packCullSwapped + " kept-all " + this.packCullKept + " (no shadow list " + this.packCullNoShadowList + ")";
    }

    // ---- the shadow cascades on the section cull (-Dvulkrow.rw.cull=graph, default legacy) ----------------

    private dev.elemore.vulkrow.cull.ShadowCull shadowCull;
    private boolean shadowCullFailed;

    private dev.elemore.vulkrow.cull.ShadowCull shadowCull() {
        if (this.shadowCull == null && !this.shadowCullFailed) {
            try {
                if (cullMemProps == null) {
                    cullMemProps = org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties.malloc(); // once per process, never freed
                    org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceMemoryProperties(net.vulkanmod.vulkan.device.DeviceManager.physicalDevice, cullMemProps);
                }
                this.shadowCull = new dev.elemore.vulkrow.cull.ShadowCull(net.vulkanmod.vulkan.device.DeviceManager.vkDevice, cullMemProps, Renderer.getFramesNum(),
                        net.vulkanmod.vulkan.device.DeviceManager.drawIndirectCountEnabled, r -> net.vulkanmod.vulkan.memory.MemoryManager.getInstance().addFrameOp(r));
                Initializer.LOGGER.info("Vulkrow: GPU shadow cascade cull on the section cull ready (rw cull=graph, {} draws)",
                        this.shadowCull.countDraws ? "count" : "fixed-count");
            } catch (RuntimeException e) { // never worse than without the cull
                this.shadowCullFailed = true;
                Initializer.LOGGER.warn("Vulkrow: GPU shadow cascade cull unavailable (rw cull=graph), shadows draw without it: {}", e.toString());
            }
        }
        return this.shadowCull;
    }

    private void failShadowCull(String why) {
        this.shadowCullFailed = true;
        retireShadowCull();
        Initializer.LOGGER.warn("Vulkrow: GPU shadow cascade cull failed (rw cull=graph), shadows draw without it from now on: {}", why);
    }

    /** the shadow cull's GPU side goes once the frames that used it are done (world change, failure) */
    private void retireShadowCull() {
        var sc = this.shadowCull;
        this.shadowCull = null;
        this.shadowDrawSc = null;
        if (sc != null) net.vulkanmod.vulkan.memory.MemoryManager.getInstance().addFrameOp(sc::close);
    }
    private float shadowDrawPx, shadowDrawPy, shadowDrawPz;

    /**
     * the CPU keeps every built section whose 16^3 box touches ANY
     * cascade (ShadowMath.touches, casters behind the camera included) and writes the light-facing buckets ({@code lightMask})
     * of the opaque layers once; TerrainCull.recordShadow then tests every command's TIGHT geometry box against each cascade's
     * light box on the GPU and compacts one command list per cascade (COMPUTE work with its own barriers: {@code cmd} must be
     * outside any rendering scope: a graph compute pass body, or before the rasters). Without the GPU cull (CPU cull tier, a
     * cull failure) every cascade draws the whole written list (conservative: rasterisation clips). Also collects the
     * translucent casters of {@code sink.translucentCascades()} near cascades for {@link #drawShadowTranslucent}. Returns the
     * sections written (0: nothing to draw, every cascade still needs its clear), or -1 without a world arena. Render thread.
     */
    public int cullShadow(org.lwjgl.vulkan.VkCommandBuffer cmd, float[][] cascades, int cascadeCount, double camX, double camY, double camZ,
                          int lightMask, ShadowWorldSink sink) {
        this.shadowDrawReady = false; // drawShadowCascade draws nothing until this cull completes
        this.translucentReady = false; // stale after an early return
        var wa = this.worldArena;
        if (wa == null) return -1;
        this.shadowGpuLast = false;
        this.shadowCommandsLast = this.shadowCallsLast = 0;
        if (this.sectionGrid == null || cascadeCount <= 0) return 0; // drawShadowWorld still opens (clears) every cascade
        var cam = this.sectionGrid.getChunkAreaManager();
        int areas = cam.size;
        if (this.shadowSecs.length != areas) {
            this.shadowSecs = new RenderSection[areas][512];
            this.shadowSecCount = new int[areas];
        }
        if (this.shadowTSecs.length != areas) {
            this.shadowTSecs = new RenderSection[areas][512];
            this.shadowTSecCount = new int[areas];
        }
        Arrays.fill(this.shadowSecCount, 0);
        Arrays.fill(this.shadowTSecCount, 0);
        final int tCascades = Math.min(sink.translucentCascades(), cascadeCount);
        this.translucentReady = this.translucentCopied = false;
        this.shadowTranslucentCallsLast = 0;
        int total = 0;
        for (RenderSection s : this.sectionGrid.sections) {
            ChunkArea a = s == null ? null : s.getChunkArea();
            if (a == null || a.index >= areas) continue;
            double cx = s.xOffset + 8 - camX, cy = s.yOffset + 8 - camY, cz = s.zOffset + 8 - camZ;
            boolean any = false;
            for (int c = 0; c < cascadeCount && !any; c++) any = dev.elemore.vulkrow.deferred.ShadowMath.touches(cascades[c], cx, cy, cz, 8, 8, 8);
            boolean anyT = false;
            for (int c = 0; c < tCascades && !anyT; c++) anyT = dev.elemore.vulkrow.deferred.ShadowMath.touches(cascades[c], cx, cy, cz, 8, 8, 8);
            if (anyT) {
                int nt = this.shadowTSecCount[a.index];
                if (nt < 512) {
                    this.shadowTSecs[a.index][nt] = s;
                    this.shadowTSecCount[a.index] = nt + 1;
                }
            }
            if (!any) continue;
            int n = this.shadowSecCount[a.index];
            if (n < 512) {
                this.shadowSecs[a.index][n] = s;
                this.shadowSecCount[a.index] = n + 1;
                total++;
            }
        }
        int ox = Mth.floor(camX) >> 4, oz = Mth.floor(camZ) >> 4;
        int oy = Mth.clamp(Mth.floor(camY) >> 4, this.level.getMinSection(), this.level.getMaxSection() - 1);
        int maxDraws = net.vulkanmod.vulkan.device.DeviceManager.deviceProperties.limits().maxDrawIndirectCount();
        Set<TerrainRenderType> allowed = TerrainRenderType.drawnLayers();
        for (int l = 0; l < this.shadowWriters.length; l++) {
            var w = this.shadowWriters[l];
            TerrainRenderType t = TerrainRenderType.VALUES[l];
            w.beginCull(ox, oy, oz, maxDraws);
            if (allowed.contains(t))
                for (int i = 0; i < areas; i++) {
                    if (this.shadowSecCount[i] == 0) continue;
                    ChunkArea a = cam.getChunkArea(i);
                    if (a != null && a.drawBuffers.hasWorldLayer(t))
                        a.drawBuffers.writeWorldShadowCull(this.shadowSecs[i], this.shadowSecCount[i], t, w, lightMask);
                }
            w.finish();
            this.shadowCommandsLast += w.totalCommands();
        }
        if (tCascades > 0 && allowed.contains(TerrainRenderType.TRANSLUCENT)) { // the translucent layer, always the CPU path
            var tw = this.translucentWriter;
            tw.beginCull(ox, oy, oz, maxDraws);
            for (int i = 0; i < areas; i++) {
                if (this.shadowTSecCount[i] == 0) continue;
                ChunkArea a = cam.getChunkArea(i);
                if (a != null && a.drawBuffers.hasWorldLayer(TerrainRenderType.TRANSLUCENT))
                    a.drawBuffers.writeWorldShadowCull(this.shadowTSecs[i], this.shadowTSecCount[i], TerrainRenderType.TRANSLUCENT, tw, lightMask);
            }
            tw.finish();
            this.translucentReady = tw.draws() > 0;
            this.translucentPx = (float) ((ox << 4) + DrawBuffers.POS_OFFSET - camX);
            this.translucentPy = (float) ((oy << 4) + DrawBuffers.POS_OFFSET - camY);
            this.translucentPz = (float) ((oz << 4) + DrawBuffers.POS_OFFSET - camZ);
        }
        for (RenderSection[] row : this.shadowTSecs) Arrays.fill(row, null);
        for (RenderSection[] row : this.shadowSecs) Arrays.fill(row, null); // no references kept past the frame
        // the per-cascade GPU cull (outside the render pass)
        boolean gpuTier = this.cullData != null && !this.terrainCullFailed && dev.elemore.vulkrow.perf.PerfSwitches.cullGpuOn
                && net.vulkanmod.vulkan.device.IndirectDrawCaps.cullTier() != net.vulkanmod.vulkan.device.IndirectDrawCaps.CullTier.CPU;
        boolean rwCull = dev.elemore.vulkrow.frame.Rw.CULL;
        var tc = gpuTier && !rwCull ? terrainCull() : null; // under the flag the legacy shadow cull never runs (oracle only)
        boolean gpu = false, graph = false;
        // the section cull's SHADOW views replace TerrainCull.recordShadow (the legacy cull stays
        // the oracle, shadowCullReplay); a refusal or failure draws every written command into every cascade (CPU path)
        var sc = rwCull && gpuTier && cascadeCount <= dev.elemore.vulkrow.cull.ShadowCull.VIEWS ? shadowCull() : null;
        if (sc != null && this.shadowCommandsLast > 0) {
            try {
                graph = sc.record(cmd, Renderer.getCurrentFrame(), net.vulkanmod.vulkan.texture.VulkanImage.frameSerial(), cascades, cascadeCount,
                        camX, camY, camZ, ox, oy, oz, this.cullData, this.shadowWriters);
            } catch (RuntimeException | OutOfMemoryError e) { // never into the game: CPU path from now on
                failShadowCull(e.toString());
            }
        }
        if (tc != null && this.shadowCommandsLast > 0) {
            var f = this.shadowFrame;
            f.originRelX = (float) ((ox << 4) - camX);
            f.originRelY = (float) ((oy << 4) - camY);
            f.originRelZ = (float) ((oz << 4) - camZ);
            f.techniques = net.vulkanmod.render.chunk.cull.TerrainCull.T_FRUSTUM;
            try {
                gpu = tc.recordShadow(cmd, Renderer.getCurrentFrame(), net.vulkanmod.vulkan.texture.VulkanImage.frameSerial(), f, cascades,
                        Math.min(cascadeCount, net.vulkanmod.render.chunk.cull.TerrainCull.MAX_VIEWS), this.cullData, this.shadowWriters);
            } catch (RuntimeException e) { // never worse than without the cull: every cascade draws the written list
                this.terrainCullFailed = true;
                Initializer.LOGGER.warn("Vulkrow: GPU shadow cascade cull failed, shadows draw without it from now on: {}", e.toString());
            }
        }
        this.shadowGpuLast = gpu || graph;
        IndirectBuffer ib = gpu || graph ? null : this.frameIndirectBuffer();
        if (!gpu && !graph && ib != null) { // CPU fallback: each draw's commands copied once, drawn into every cascade
            int k = 0;
            for (var w : this.shadowWriters) k += w.draws();
            if (this.shadowCpuOffsets.length < k) this.shadowCpuOffsets = new long[k * 2];
            k = 0;
            for (var w : this.shadowWriters)
                for (int d = 0; d < w.draws(); d++) {
                    ib.recordCopyCmd(org.lwjgl.system.MemoryUtil.memByteBuffer(w.drawCommands(d), w.drawCount(d) * net.vulkanmod.render.chunk.buffer.TerrainCommandWriter.STRIDE));
                    this.shadowCpuOffsets[k++] = ib.getOffset();
                }
        }
        this.shadowDrawPx = (float) ((ox << 4) + DrawBuffers.POS_OFFSET - camX);
        this.shadowDrawPy = (float) ((oy << 4) + DrawBuffers.POS_OFFSET - camY);
        this.shadowDrawPz = (float) ((oz << 4) + DrawBuffers.POS_OFFSET - camZ);
        this.shadowDrawGpu = gpu;
        this.shadowDrawSc = graph ? sc : null;
        this.shadowDrawIb = ib;
        this.shadowDrawTc = tc;
        this.shadowDrawCascades = cascadeCount;
        this.shadowDrawSerial = net.vulkanmod.vulkan.texture.VulkanImage.frameSerial();
        this.shadowDrawReady = true;
        return total;
    }

    /**
     * the draws of cascade {@code c} from the last {@link #cullShadow} (one vkCmdDrawIndexedIndirectCount per
     * segment and page with the GPU cull, else the written list), inside the cascade's open depth scope (the caller began it:
     * {@code sink.cascade(c)} on the legacy path, the graph raster on the frame-graph path). {@code sink.layer} binds the caster
     * pipeline per layer. Returns the indirect calls (also added to {@link #shadowCallsLast}). Render thread.
     */
    public int drawShadowCascade(org.lwjgl.vulkan.VkCommandBuffer cmd, int c, ShadowWorldSink sink) {
        var wa = this.worldArena;
        if (!this.shadowDrawReady || wa == null || c < 0 || c >= this.shadowDrawCascades
                || this.shadowDrawSerial != net.vulkanmod.vulkan.texture.VulkanImage.frameSerial()) return 0;
        boolean gpu = this.shadowDrawGpu;
        if (c >= net.vulkanmod.render.chunk.cull.TerrainCull.MAX_VIEWS && gpu) return 0; // cannot happen (CASCADES = 4)
        var tc = this.shadowDrawTc;
        var sc = this.shadowDrawSc; // the graph cull's per-cascade lists
        IndirectBuffer ib = this.shadowDrawIb;
        IndexBuffer quads = Renderer.getDrawer().getQuadsIndexBuffer().getIndexBuffer();
        final int stride = net.vulkanmod.render.chunk.buffer.TerrainCommandWriter.STRIDE;
        int calls = 0;
        try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
            long pBuf = stack.nmalloc(8, 8), pOff = stack.ncalloc(8, 1, 8);
            int k = 0;
            for (int l = 0; l < this.shadowWriters.length; l++) {
                var w = this.shadowWriters[l];
                int draws = w.draws();
                if (draws == 0 || !sink.layer(c, TerrainRenderType.VALUES[l], this.shadowDrawPx, this.shadowDrawPy, this.shadowDrawPz)) {
                    k += draws;
                    continue;
                }
                org.lwjgl.vulkan.VK10.vkCmdBindIndexBuffer(cmd, quads.getId(), 0, quads.indexType.value); // opaque layers: quad indices only
                var vpool = wa.vertexPool(l);
                long boundVertex = 0;
                for (int d = 0; d < draws; d++, k++) {
                    long vb = wa.bufferId(vpool, w.drawVertexPage(d));
                    if (vb == 0 || w.drawIndexKey(d) != net.vulkanmod.render.chunk.buffer.TerrainCommandWriter.QUADS) continue;
                    if (vb != boundVertex) {
                        org.lwjgl.system.MemoryUtil.memPutLong(pBuf, vb);
                        org.lwjgl.vulkan.VK10.nvkCmdBindVertexBuffers(cmd, 0, 1, pBuf, pOff);
                        boundVertex = vb;
                    }
                    if (sc != null) calls += sc.draw(cmd, c, l, w, d);
                    else if (gpu) calls += tc.drawShadow(cmd, c, l, d, w);
                    else if (ib != null) {
                        org.lwjgl.vulkan.VK10.vkCmdDrawIndexedIndirect(cmd, ib.getId(), this.shadowCpuOffsets[k], w.drawCount(d), stride);
                        calls++;
                    }
                }
            }
        }
        this.shadowCallsLast += calls;
        return calls;
    }

    /**
     * draws the translucent terrain collected by the last {@link #cullShadow} (or {@link #drawShadowWorld}) into near cascade {@code c} (the sink
     * has begun that cascade's translucent pass). Translucent sections hold sorted index ranges; a shadow does not need the order,
     * so every command draws with the shared quad index buffer from index 0 (the vertices of a section are consecutive quads:
     * base vertex = its start) and the index count of the whole section. Returns the indirect calls. Render thread.
     */
    public int drawShadowTranslucent(org.lwjgl.vulkan.VkCommandBuffer cmd, int c, ShadowWorldSink sink) {
        var wa = this.worldArena;
        var w = this.translucentWriter;
        IndirectBuffer ib = this.frameIndirectBuffer();
        if (!this.translucentReady || wa == null || ib == null || w.draws() == 0) return 0;
        final int stride = net.vulkanmod.render.chunk.buffer.TerrainCommandWriter.STRIDE, nd = w.draws();
        if (!this.translucentCopied) {
            this.translucentCopied = true;
            if (this.translucentOffsets.length < nd) this.translucentOffsets = new long[nd * 2];
            for (int d = 0; d < nd; d++) {
                long p = w.drawCommands(d);
                for (int i = 0; i < w.drawCount(d); i++) org.lwjgl.system.MemoryUtil.memPutInt(p + (long) i * stride + 8, 0); // firstIndex 0: quad indices
                ib.recordCopyCmd(org.lwjgl.system.MemoryUtil.memByteBuffer(p, w.drawCount(d) * stride));
                this.translucentOffsets[d] = ib.getOffset();
            }
        }
        if (!sink.translucentLayer(c, this.translucentPx, this.translucentPy, this.translucentPz)) return 0;
        IndexBuffer quads = Renderer.getDrawer().getQuadsIndexBuffer().getIndexBuffer();
        org.lwjgl.vulkan.VK10.vkCmdBindIndexBuffer(cmd, quads.getId(), 0, quads.indexType.value);
        var vpool = wa.vertexPool(TerrainRenderType.TRANSLUCENT.ordinal());
        int calls = 0;
        try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
            long pBuf = stack.nmalloc(8, 8), pOff = stack.ncalloc(8, 1, 8);
            long bound = 0;
            for (int d = 0; d < nd; d++) {
                long vb = wa.bufferId(vpool, w.drawVertexPage(d));
                if (vb == 0) continue;
                if (vb != bound) {
                    org.lwjgl.system.MemoryUtil.memPutLong(pBuf, vb);
                    org.lwjgl.vulkan.VK10.nvkCmdBindVertexBuffers(cmd, 0, 1, pBuf, pOff);
                    bound = vb;
                }
                org.lwjgl.vulkan.VK10.vkCmdDrawIndexedIndirect(cmd, ib.getId(), this.translucentOffsets[d], w.drawCount(d), stride);
                calls++;
            }
        }
        this.shadowTranslucentCallsLast += calls;
        return calls;
    }

    /** this frame's indirect command buffer (the terrain's; commands are appended) */
    public IndirectBuffer frameIndirectBuffer() {
        return this.indirectBuffers == null ? null : this.indirectBuffers[Renderer.getCurrentFrame()];
    }

    private int packAdd(java.util.List<dev.elemore.vulkrow.shaderpack.runtime.PackFrameInputs.Geometry> out, IndirectBuffer ib,
                        IndexBuffer quads, DrawBuffers db, TerrainRenderType t, String cls, int n, int[] idx, int[] mask,
                        double camX, double camY, double camZ) {
        int count = db.writePackCommands(n, idx, mask, t);
        if (count == 0)
            return 0;
        return packAddWritten(out, ib, quads, db, t, cls, count, camX, camY, camZ);
    }

    /** {@link #packAdd} after the commands were written (shared with packAddCull) */
    private int packAddWritten(java.util.List<dev.elemore.vulkrow.shaderpack.runtime.PackFrameInputs.Geometry> out, IndirectBuffer ib,
                               IndexBuffer quads, DrawBuffers db, TerrainRenderType t, String cls, int count, double camX, double camY, double camZ) {
        int stride = DrawBuffers.packCommandStride();
        ib.recordCopyCmd(org.lwjgl.system.MemoryUtil.memByteBuffer(DrawBuffers.packCommandPtr(), count * stride));
        boolean translucent = t == TerrainRenderType.TRANSLUCENT;
        long indexBuffer = translucent && db.getIndexBuffer() != null ? db.getIndexBuffer().getId() : quads.getId();
        int indexType = translucent && db.getIndexBuffer() != null ? org.lwjgl.vulkan.VK10.VK_INDEX_TYPE_UINT16 : quads.indexType.value;
        var o = db.origin();
        out.add(new dev.elemore.vulkrow.shaderpack.runtime.PackFrameInputs.Geometry(cls, "wide-terrain", null, 0,
                new double[]{o.x - camX, o.y - camY, o.z - camZ},
                new dev.elemore.vulkrow.shaderpack.runtime.PackFrameInputs.Indirect(db.getAreaBuffer(t).getId(), indexBuffer, indexType,
                        ib.getId(), ib.getOffset(), count, stride)));
        if (!cls.startsWith("shadow:"))
            packMainDraws += count;
        return count;
    }

    public void renderSectionLayer(RenderType renderType, double camX, double camY, double camZ, Matrix4f modelView, Matrix4f projection) {
        if (Renderer.recordingCommandBuffer("renderSectionLayer") == null) // rc3r2: no frame recording
            return;
        // Vulkrow: the FULL pack path drew the terrain this frame (raster sections skipped; the pack output and
        // depth were copied into the scene target before entities)
        if (packTerrainActive && TerrainRenderType.get(renderType) != null) {
            // Vulkrow: the world pass runs deferred + translucent terrain at vanilla's translucent layer (Iris' beginTranslucents)
            if (renderType == RenderType.translucent()) {
                // the pack draws the sections' translucent index buffers (collectPackTerrain), so they need the
                // camera resort too; returning before it froze the build-time quad order (honey/slime inner cube hidden
                // behind the shell, stained glass behind stained glass) for the whole session
                this.sortTranslucentSections(camX, camY, camZ);
                dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.onTranslucentTerrain();
            }
            return;
        }
        if (dev.elemore.vulkrow.diag.SlowFrames.ON) { // perf/frame-attrib
            dev.elemore.vulkrow.diag.SlowFrames.count(dev.elemore.vulkrow.diag.SlowFrames.Counter.LAYERS, 1);
            dev.elemore.vulkrow.diag.SlowFrames.enter(dev.elemore.vulkrow.diag.SlowFrames.Phase.TERRAIN_DRAW);
        }
        TerrainRenderType terrainRenderType = TerrainRenderType.get(renderType);
        renderType.setupRenderState();
        if (terrainRenderType == TerrainRenderType.SOLID) dev.elemore.vulkrow.apiimpl.Sections.captureFog(); // api 4: VulkrowApi.fogState()
        // experiment: -Dvulkrow.debug.terrainNoCull=true draws terrain without GPU back-face culling (pair it with
        // vulkrow.json "backFaceCulling": false for the per-facing CPU buckets). If the powder-snow column then looks like the
        // OpenGL reference, OpenGL is showing the column's own faces from inside.
        if (DEBUG_TERRAIN_NO_CULL)
            net.vulkanmod.vulkan.VRenderSystem.disableCull();
        if (FOG_TRACE)
            traceFog(renderType, camX, camY, camZ);

        this.sortTranslucentSections(camX, camY, camZ);

        this.minecraft.getProfiler().push("filterempty");
        this.minecraft.getProfiler().popPush(() -> "render_" + renderType);

        final boolean isTranslucent = terrainRenderType == TerrainRenderType.TRANSLUCENT;
        final boolean indirectDraw = net.vulkanmod.vulkan.device.IndirectDrawCaps.useTerrainIndirect(); // option AND device tier (firstInstance)

        VRenderSystem.applyMVP(modelView, projection);
        VRenderSystem.setPrimitiveTopologyGL(GL11.GL_TRIANGLES);
        // safety net: the CUTOUT call did not run after pass 1 (a mod skipped it): the Hi-Z flagged commands are drawn
        // now, all of them (the depth here holds entities, which the opaque terrain was never tested against)
        if (terrainRenderType != null && terrainRenderType.ordinal() > TerrainRenderType.CUTOUT.ordinal() && this.terrainCull != null
                && this.worldArena != null && this.terrainCull.retestPending()) {
            this.afterOpaqueLayers(camX, camY, camZ, false);
            renderType.setupRenderState();
        }
        if (terrainRenderType != null && terrainRenderType.ordinal() > TerrainRenderType.CUTOUT.ordinal() && this.mainCull != null
                && this.mainCull.retestPending()) { // the same safety net for the graph cull
            this.afterOpaqueGraph(camX, camY, camZ);
            renderType.setupRenderState();
        }

        Renderer renderer = Renderer.getInstance();
        if (dev.elemore.vulkrow.deferred.DeferredRuntime.active()) // the No-RT G-buffer phase of this layer (one volatile read when off)
            dev.elemore.vulkrow.deferred.DeferredRuntime.beforeLayer(terrainRenderType);
        var worldArena = this.worldArena; // world-arena terrain (null = per-area buffers)
        GraphicsPipeline pipeline = worldArena != null ? PipelineManager.getTerrainWorldShader(terrainRenderType) : PipelineManager.getTerrainShader(terrainRenderType);
        renderer.bindGraphicsPipeline(pipeline);

        VTextureSelector.bindShaderTextures(pipeline);

        IndexBuffer indexBuffer = Renderer.getDrawer().getQuadsIndexBuffer().getIndexBuffer();
        Renderer.getDrawer().bindIndexBuffer(Renderer.getCommandBuffer(), indexBuffer, indexBuffer.indexType.value);

        int currentFrame = Renderer.getCurrentFrame();
        Set<TerrainRenderType> allowedRenderTypes = TerrainRenderType.drawnLayers();
        if (allowedRenderTypes.contains(terrainRenderType)) {
            terrainRenderType.setCutoutUniform();

            if (worldArena != null)
                this.drawWorldLayer(worldArena, terrainRenderType, pipeline, camX, camY, camZ, currentFrame);
            else for (Iterator<ChunkArea> iterator = this.sectionGraph.getChunkAreaQueue().iterator(isTranslucent); iterator.hasNext(); ) {
                ChunkArea chunkArea = iterator.next();
                var queue = chunkArea.sectionQueue;
                DrawBuffers drawBuffers = chunkArea.drawBuffers;

                // Upstream VulkanMod 5a80b35 (1.21.11 port, WorldRenderer hunk): the base also uploaded and bound the
                // UBOs here, for every area and layer, drawn or not; each call writes the pipeline's UBOs into the frame
                // uniform ring and binds a descriptor set. Only areas that draw need it (the call below).
                if (drawBuffers.getAreaBuffer(terrainRenderType) != null && queue.size() > 0) {

                    drawBuffers.bindBuffers(Renderer.getCommandBuffer(), pipeline, terrainRenderType, camX, camY, camZ);
                    renderer.uploadAndBindUBOs(pipeline);

                    if (indirectDraw)
                        drawBuffers.buildDrawBatchesIndirect(cameraPos, indirectBuffers[currentFrame], queue, terrainRenderType);
                    else
                        drawBuffers.buildDrawBatchesDirect(cameraPos, queue, terrainRenderType);
                }
            }
            // animated blocks of this layer, drawn with the same terrain program right after the static terrain
            if (dev.elemore.vulkrow.anim.render.AnimRenderer.drawPending)
                dev.elemore.vulkrow.anim.render.AnimRenderer.drawLayer(terrainRenderType, camX, camY, camZ);
            // swinging chains / lanterns of this layer (instanced, visible sections only)
            if (dev.elemore.vulkrow.anim.inst.InstLayer.live)
                dev.elemore.vulkrow.anim.inst.InstLayer.drawLayer(terrainRenderType, camX, camY, camZ);
        }

        //Need to reset push constants in case the pipeline will still be used for rendering
        if (!indirectDraw && worldArena == null) {
            VRenderSystem.setModelOffset(0, 0, 0);
            renderer.pushConstants(pipeline);
        }

        this.minecraft.getProfiler().pop();
        renderType.clearRenderState();
        // the last opaque layer's call (CUTOUT, made whether or not uniqueOpaqueLayer draws it): Hi-Z retest + pass 2
        if (terrainRenderType == TerrainRenderType.CUTOUT && worldArena != null && this.terrainCull != null)
            this.afterOpaqueLayers(camX, camY, camZ, true);
        if (terrainRenderType == TerrainRenderType.CUTOUT && worldArena != null && this.mainCull != null)
            this.afterOpaqueGraph(camX, camY, camZ);
        if (dev.elemore.vulkrow.deferred.DeferredRuntime.active())
            dev.elemore.vulkrow.deferred.DeferredRuntime.afterLayer(terrainRenderType);
        if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.exit(dev.elemore.vulkrow.diag.SlowFrames.Phase.TERRAIN_DRAW);
    }

    private void sortTranslucentSections(double camX, double camY, double camZ) {
        this.minecraft.getProfiler().push("translucent_sort");
        if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.enter(dev.elemore.vulkrow.diag.SlowFrames.Phase.SORT); // perf/frame-attrib
        double d0 = camX - this.xTransparentOld;
        double d1 = camY - this.yTransparentOld;
        double d2 = camZ - this.zTransparentOld;
//        if (d0 * d0 + d1 * d1 + d2 * d2 > 1.0D) {
        if (d0 * d0 + d1 * d1 + d2 * d2 > 2.0D) {
            this.xTransparentOld = camX;
            this.yTransparentOld = camY;
            this.zTransparentOld = camZ;
            int j = 0;

            Iterator<RenderSection> iterator = this.sectionGraph.getSectionQueue().iterator(false);

            // Upstream VulkanMod 45b97c3 ("Mitigate translucency sorting issue"): the base counted every visited section,
            // empty air included, so only the nearest 15 sections of any kind were resorted and translucent sections a
            // few sections away (water seen from above, glass) kept a stale order. Upstream counts non-empty sections up
            // to 200; Vulkrow follows vanilla 1.21.1 (LevelRenderer.renderSectionLayer): count only the sections that got a
            // sort task, at most 15, nearest first.
            while (iterator.hasNext() && j < 15) {
                RenderSection section = iterator.next();

                if (section.resortTransparency(this.taskDispatcher))
                    ++j;
            }
            if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.count(dev.elemore.vulkrow.diag.SlowFrames.Counter.SORTED, j);
        }

        if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.exit(dev.elemore.vulkrow.diag.SlowFrames.Phase.SORT);
        this.minecraft.getProfiler().pop();
    }

    public void renderBlockEntities(PoseStack poseStack, double camX, double camY, double camZ,
                                    Long2ObjectMap<SortedSet<BlockDestructionProgress>> destructionProgress, float gameTime) {
        Profiler profiler = Profiler.getMainProfiler();
        profiler.pop();
        profiler.push("Block-entities");
        if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.enter(dev.elemore.vulkrow.diag.SlowFrames.Phase.BLOCK_ENTITIES); // perf/frame-attrib
        try {
            renderBlockEntities0(poseStack, camX, camY, camZ, destructionProgress, gameTime);
        } finally {
            if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.exit(dev.elemore.vulkrow.diag.SlowFrames.Phase.BLOCK_ENTITIES);
        }
    }

    private void renderBlockEntities0(PoseStack poseStack, double camX, double camY, double camZ,
                                      Long2ObjectMap<SortedSet<BlockDestructionProgress>> destructionProgress, float gameTime) {
        MultiBufferSource bufferSource = this.renderBuffers.bufferSource();

        for (RenderSection renderSection : this.sectionGraph.getBlockEntitiesSections()) {
            List<BlockEntity> list = renderSection.getCompiledSection().getBlockEntities();
            if (!list.isEmpty()) {
                for (BlockEntity blockEntity : list) {
                    BlockPos blockPos = blockEntity.getBlockPos();
                    MultiBufferSource bufferSource1 = bufferSource;
                    poseStack.pushPose();
                    poseStack.translate((double) blockPos.getX() - camX, (double) blockPos.getY() - camY, (double) blockPos.getZ() - camZ);
                    SortedSet<BlockDestructionProgress> sortedset = destructionProgress.get(blockPos.asLong());
                    if (sortedset != null && !sortedset.isEmpty()) {
                        int j1 = sortedset.last().getProgress();
                        if (j1 >= 0) {
                            PoseStack.Pose pose = poseStack.last();
                            VertexConsumer vertexconsumer = new SheetedDecalTextureGenerator(this.renderBuffers.crumblingBufferSource().getBuffer(ModelBakery.DESTROY_TYPES.get(j1)), pose, 1.0f);
                            bufferSource1 = (renderType) -> {
                                VertexConsumer vertexConsumer2 = bufferSource.getBuffer(renderType);
                                return renderType.affectsCrumbling() ? VertexMultiConsumer.create(vertexconsumer, vertexConsumer2) : vertexConsumer2;
                            };
                        }
                    }

                    this.minecraft.getBlockEntityRenderDispatcher().render(blockEntity, gameTime, poseStack, bufferSource1);
                    if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.count(dev.elemore.vulkrow.diag.SlowFrames.Counter.BLOCK_ENTITIES, 1);
                    poseStack.popPose();
                }
            }
        }
    }

    /** Chunk (x, z) turned render-ready (ChunkStatusMap): one graph update, only if sections are parked waiting for it. */
    public void chunkBecameRenderReady(int chunkX, int chunkZ) {
        if (this.sectionGraph != null && this.sectionGraph.waiting().chunkReady(net.minecraft.world.level.ChunkPos.asLong(chunkX, chunkZ)))
            this.graphNeedsUpdate = true;
        // the column's sections may be drawn (and built) again; the walk's reach changes
        if (this.setColumnReady(chunkX, chunkZ, true) > 0) {
            this.graphNeedsUpdate = true;
            this.graphStructureDirty = true;
        }
    }

    /**
     * chunk (x, z) is no longer render-ready (it or a neighbour lost data or light, usually an
     * unload at the edge of the server's tracking circle). Its meshes go now instead of staying drawn until the grid moves.
     */
    public void chunkLostRenderReady(int chunkX, int chunkZ) {
        if (this.setColumnReady(chunkX, chunkZ, false) > 0) {
            this.graphNeedsUpdate = true;
            this.graphStructureDirty = true;
            sectionGen++; // cached shadow cascades redraw
        }
    }

    /** Sections of the grid column (x, z), if the grid holds that column: readiness flag set; dropped meshes on a loss. */
    private int setColumnReady(int chunkX, int chunkZ, boolean ready) {
        SectionGrid grid = this.sectionGrid;
        if (grid == null || grid.sections == null)
            return 0;
        int n = 0;
        for (int j = 0; ; j++) {
            RenderSection s = grid.getSectionAtSectionPos(chunkX, j, chunkZ);
            if (s == null)
                return n;
            if ((s.xOffset >> 4) != chunkX || (s.zOffset >> 4) != chunkZ)
                return n; // the slot holds another column: outside the grid (setOrigin reads the map when it moves in)
            if (s.columnReady == ready)
                continue;
            n++;
            if (ready)
                s.columnReady = true;
            else if (s.dropMesh())
                droppedForReadiness++;
        }
    }

    /** the pack shadow loop's camera for the distance rule (render thread) */
    private final dev.elemore.vulkrow.chunk.SectionDistance.Cam packShadowCam = new dev.elemore.vulkrow.chunk.SectionDistance.Cam();

    /** meshes dropped because their column lost readiness (memStats); resync corrections (should stay 0). */
    public static long droppedForReadiness, readinessResyncs;

    /**
     * memStats / probe line: the last update's selection counters, the far-fog probe (columns at the camera's
     * height that are ready and inside the rule, digest 7.1: 505 expected at RD 12 mid-chunk) and the readiness counters.
     * the test harness: Tools.invokeStatic net.vulkanmod.render.chunk.WorldRenderer.sectionProbe.
     */
    public String sectionSelectionLine() {
        SectionGraph g = this.sectionGraph;
        if (g == null) return "section selection: no graph";
        return "section selection: " + g.selectionStats() + "; " + g.columnProbe() + "; dropped for readiness " + droppedForReadiness
                + ", readiness resyncs " + readinessResyncs + ", effective RD " + this.renderDistance;
    }

    /** static entry for scripted probes (no args). */
    public static String sectionProbe() {
        WorldRenderer wr = INSTANCE;
        return wr == null ? "section selection: no world renderer" : wr.sectionSelectionLine();
    }

    /** safety net: re-read every grid column's readiness (every 600 frames with the chunk-status prune). */
    private void resyncColumnReadiness() {
        ChunkStatusMap map = ChunkStatusMap.INSTANCE;
        SectionGrid grid = this.sectionGrid;
        if (map == null || grid == null || grid.sections == null)
            return;
        for (RenderSection s : grid.sections) {
            if (s == null || s.yOffset != this.level.getMinBuildHeight())
                continue; // one section per column
            boolean ready = map.chunkRenderReady(s.xOffset >> 4, s.zOffset >> 4);
            if (ready != s.columnReady && this.setColumnReady(s.xOffset >> 4, s.zOffset >> 4, ready) > 0) {
                readinessResyncs++;
                this.graphNeedsUpdate = true;
                this.graphStructureDirty = true;
            }
        }
    }

    /** The refused-rebuild bookkeeping of the current section graph, or null before the first allChanged. */
    public static dev.elemore.vulkrow.chunk.RebuildWaiting rebuildWaiting() {
        WorldRenderer wr = INSTANCE;
        return wr != null && wr.sectionGraph != null ? wr.sectionGraph.waiting() : null;
    }

    public void scheduleGraphUpdate() {
        this.graphNeedsUpdate = true;
    }

    /**
     * Truthful "everything in view is built": no graph update pending, no build task queued or running,
     * no compile result waiting for upload, and no reachable section that can be built but has no compiled result.
     */
    public boolean hasRenderedAllSections() {
        if (this.sectionGraph == null || this.graphNeedsUpdate || !this.taskDispatcher.isIdle())
            return false;
        int unbuilt = this.sectionGraph.getUnbuiltSections();
        if (unbuilt < 0) { // the last walk ran while builders were busy and did not count; walk again now
            this.graphNeedsUpdate = true;
            return false;
        }
        return unbuilt == 0;
    }

    public boolean graphNeedsUpdate() {
        return this.graphNeedsUpdate;
    }

    public int getVisibleSectionsCount() {
        return this.sectionGraph.getSectionQueue().size();
    }

    public void setSectionDirty(int x, int y, int z, boolean flag) {
        // hitches4: count only. Block 8: timing each call (tens of thousands per frame: every set block and each
        // section of a loaded chunk with its neighbours) made the tool's own exit() show up in 98 slow-frame samples.
        if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.count(dev.elemore.vulkrow.diag.SlowFrames.Counter.DIRTY_MARKS, 1);
        this.sectionGrid.setDirty(x, y, z, flag);

        this.renderRegionCache.remove(x, z);
    }

    /**
     * remesh one section because a block animation hid or showed a block in it. Marked as a player change and as an
     * animation remesh: SectionGraph queues it as an important rebuild in every defer mode (ChunkDeferPolicy exemption), so
     * neither the rebuild budget nor ALWAYS mode delays the hand-over between the overlay and the static mesh.
     */
    public void animRemesh(int x, int y, int z) {
        if (this.sectionGrid != null)
            this.sectionGrid.setDirtyAnim(x, y, z);
    }

    /**
     * the permanent animation layer changed a section's mask: an ORDINARY rebuild (not important: the old mesh and
     * its instance list stay consistent until it lands, so no frame waits for it and the rebuild budget applies)
     */
    public void animRemeshLazy(int x, int y, int z) {
        if (this.sectionGrid != null)
            this.sectionGrid.setDirty(x, y, z, false);
    }

    /** the permanent animation layer was switched on in a running world: every section rebuilds (old meshes stay until then) */
    public void animRemeshAll() {
        if (this.sectionGrid == null)
            return;
        for (RenderSection s : this.sectionGrid.sections)
            if (s != null)
                s.setDirty(false);
    }

    /**
     * LevelRenderer.setSectionDirtyWithNeighbors as one call: the same 27 sections marked
     * and the same 9 region-cache columns dropped as 27 {@link #setSectionDirty} calls (each dropped once, not 3 times).
     */
    public void setSectionDirtyWithNeighbors(int x, int y, int z) {
        if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.count(dev.elemore.vulkrow.diag.SlowFrames.Counter.DIRTY_MARKS, 27);
        this.sectionGrid.setDirtyNeighbours(x, y, z);
        for (int dz = -1; dz <= 1; dz++)
            for (int dx = -1; dx <= 1; dx++)
                this.renderRegionCache.remove(x + dx, z + dz);
    }

    public SectionGrid getSectionGrid() {
        return this.sectionGrid;
    }

    public ChunkAreaManager getChunkAreaManager() {
        return this.sectionGrid != null ? this.sectionGrid.chunkAreaManager : null; // no NPE between worlds
    }

    public TaskDispatcher getTaskDispatcher() {
        return taskDispatcher;
    }

    public short getLastFrame() {
        return this.sectionGraph.getLastFrame();
    }

    public int getRenderDistance() {
        return this.renderDistance;
    }

    public String getChunkStatistics() {
        return this.sectionGraph.getStatistics();
    }

    public void cleanUp() {
        if (indirectBuffers != null)
            Arrays.stream(indirectBuffers).forEach(Buffer::scheduleFree);
        this.retireWorldArena();
        this.worldWriter.free();
        for (var cw : this.cullWriters) cw.free();
        this.cullTransWriter.free();
        this.translucentWriter.free();
        for (var sw : this.shadowWriters) sw.free();
    }

}
