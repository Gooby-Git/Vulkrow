package net.vulkanmod.render.chunk.build.task;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.chunk.VisGraph;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import net.vulkanmod.Initializer;
import net.vulkanmod.render.chunk.RenderSection;
import net.vulkanmod.render.chunk.WorldRenderer;
import net.vulkanmod.render.chunk.build.renderer.BlockRenderer;
import net.vulkanmod.render.chunk.build.renderer.FluidRenderer;
import net.vulkanmod.render.chunk.build.RenderRegion;
import net.vulkanmod.render.chunk.build.UploadBuffer;
import net.vulkanmod.render.chunk.build.thread.BuilderResources;
import net.vulkanmod.render.chunk.build.thread.ThreadBuilderPack;
import net.vulkanmod.render.chunk.cull.QuadFacing;
import net.vulkanmod.render.vertex.TerrainBuilder;
import net.vulkanmod.render.vertex.TerrainRenderType;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3f;

public class BuildTask extends ChunkTask {
    @Nullable
    protected RenderRegion region;

    public BuildTask(RenderSection renderSection, RenderRegion renderRegion, boolean highPriority) {
        super(renderSection);
        this.region = renderRegion;
        this.highPriority = highPriority;
    }

    public String name() {
        return "rend_chk_rebuild";
    }

    public Result runTask(BuilderResources builderResources) {
        long startTime = System.nanoTime();

        if (this.cancelled.get()) {
            return Result.CANCELLED;
        }

        Vec3 vec3 = WorldRenderer.getCameraPos();
        float x = (float) vec3.x;
        float y = (float) vec3.y;
        float z = (float) vec3.z;
        CompileResult compileResult = this.compile(x, y, z, builderResources);

        CompiledSection compiledSection = new CompiledSection();
        compiledSection.blockEntities.addAll(compileResult.blockEntities);
        compiledSection.transparencyState = compileResult.transparencyState;
        compiledSection.isCompletelyEmpty = compileResult.renderedLayers.isEmpty();
        compileResult.compiledSection = compiledSection;

        if (this.cancelled.get()) {
            compileResult.renderedLayers.values().forEach(UploadBuffer::release);
            return Result.CANCELLED;
        }

        taskDispatcher.scheduleSectionUpdate(compileResult);

        float buildTime = (System.nanoTime() - startTime) * 0.000001f;
        if (BENCH) {
            builderResources.updateBuildStats((int) buildTime);
        }

        return Result.SUCCESSFUL;
    }

    private CompileResult compile(float camX, float camY, float camZ, BuilderResources builderResources) {
        CompileResult compileResult = new CompileResult(this.section, true, this.originX, this.originY, this.originZ);

        BlockPos startBlockPos = new BlockPos(section.xOffset(), section.yOffset(), section.zOffset()).immutable();
        VisGraph visGraph = new VisGraph();

        if (this.region == null) {
            compileResult.visibilitySet = visGraph.resolve();
            return compileResult;
        }

        Vector3f pos = new Vector3f();
        ThreadBuilderPack bufferBuilders = builderResources.builderPack;
        setupBufferBuilders(bufferBuilders);

        this.region.loadBlockStates(builderResources.regionBlocks);
        this.region.initTintCache(builderResources.tintCache);

        builderResources.update(this.region, this.section);

        BlockRenderer blockRenderer = builderResources.blockRenderer;

        FluidRenderer fluidRenderer = builderResources.fluidRenderer;

        BlockPos.MutableBlockPos blockPos = new BlockPos.MutableBlockPos();

        // blocks drawn by the animation layer are not meshed. Null (one volatile read) whenever no block is hidden.
        final long[] animHidden = dev.elemore.vulkrow.anim.AnimSectionMask.bitsFor(section.xOffset(), section.yOffset(), section.zOffset());
        compileResult.animMask = animHidden; // the overlay starts / ends when a build with / without its block lands
        // swinging chains / lanterns. Null (one volatile read, then a palette check) unless the section holds one.
        final dev.elemore.vulkrow.anim.inst.InstScan instScan = dev.elemore.vulkrow.anim.inst.InstLayer.scanFor(this.region);
        compileResult.animInst = instScan;

        // a pack's voxelizeLightBlocks (Iris MixinChunkMeshBuildTask): minecraft:light blocks get a degenerate quad
        final boolean lightVox = dev.elemore.vulkrow.shaderpack.runtime.PackMeshSettings.voxelizeLightBlocksNow();

        for (int y = 0; y < 16; ++y) {
            for (int z = 0; z < 16; ++z) {
                for (int x = 0; x < 16; ++x) {
                    blockPos.set(section.xOffset() + x, section.yOffset() + y, section.zOffset() + z);

                    BlockState blockState = this.region.getBlockState(blockPos);
                    if (blockState.isSolidRender(this.region, blockPos)) {
                        visGraph.setOpaque(blockPos);
                    }

                    if (blockState.hasBlockEntity()) {
                        BlockEntity blockEntity = this.region.getBlockEntity(blockPos);
                        if (blockEntity != null) {
                            this.handleBlockEntity(compileResult, blockEntity);
                        }
                    }

                    FluidState fluidState = blockState.getFluidState();
                    if (!fluidState.isEmpty()) {
                        fluidRenderer.renderLiquid(blockState, fluidState, blockPos);
                    }

                    boolean hidden = animHidden != null && dev.elemore.vulkrow.anim.AnimSectionMask.test(animHidden, x, y, z);
                    if (instScan != null) {
                        int code = dev.elemore.vulkrow.anim.inst.InstLayer.candidateCode(blockState);
                        if (code >= 0) {
                            // drawn by the instanced layer only when masked AND its model exists; otherwise meshed as usual
                            int model = hidden ? dev.elemore.vulkrow.anim.inst.InstModels.idOf(blockState) : -1;
                            instScan.add(x | z << 4 | y << 8, code, model, dev.elemore.vulkrow.anim.inst.InstLayer.light(this.region, blockState, blockPos),
                                    hidden && model >= 0, blockState);
                            hidden = hidden && model >= 0;
                        }
                    }
                    if (lightVox && blockState.getBlock() instanceof net.minecraft.world.level.block.LightBlock)
                        lightBlockQuad(bufferBuilders, blockState, x, y, z);

                    if (blockState.getRenderShape() == RenderShape.MODEL && !hidden) {
                        pos.set(blockPos.getX() & 15, blockPos.getY() & 15, blockPos.getZ() & 15);
                        blockRenderer.renderBlock(blockState, blockPos, pos);
                    }
                }
            }
        }

        TerrainBuilder trasnlucentTerrainBuilder = bufferBuilders.builder(TerrainRenderType.TRANSLUCENT);
        int translucentVertices = trasnlucentTerrainBuilder.getBufferBuilder(QuadFacing.UNDEFINED.ordinal()).getVertices();
        // past 16384 quads the section stays unsorted (no sort state, so no re-sort task is ever scheduled for it)
        if (translucentVertices > 0 && !TerrainBuilder.canSort(translucentVertices))
            TerrainBuilder.warnUnsorted(translucentVertices);
        if (translucentVertices > 0 && TerrainBuilder.canSort(translucentVertices)) {
            trasnlucentTerrainBuilder.setupQuadSortingPoints();
            trasnlucentTerrainBuilder.setupQuadSorting(camX - (float) startBlockPos.getX(), camY - (float) startBlockPos.getY(), camZ - (float) startBlockPos.getZ());
            compileResult.transparencyState = trasnlucentTerrainBuilder.getSortState();
        }

        for (TerrainRenderType renderType : TerrainRenderType.VALUES) {
            TerrainBuilder builder = bufferBuilders.builder(renderType);

            TerrainBuilder.DrawState drawState = builder.endDrawing();

            UploadBuffer uploadBuffer = new UploadBuffer(builder, drawState);
            compileResult.renderedLayers.put(renderType, uploadBuffer);

            builder.clear();
        }

        compileResult.visibilitySet = visGraph.resolve();
        this.region = null;
        return compileResult;
    }

    /**
     * Iris's light-block quad (PackMeshSettings.lightBlockQuad) into the cutout_mipped layer's unassigned-facing
     * bucket, only for a builder in the pack section format (Iris: only with block ids, i.e. a pack loaded).
     */
    private void lightBlockQuad(ThreadBuilderPack bufferBuilders, BlockState blockState, int x, int y, int z) {
        TerrainBuilder tb = getTerrainBuilder(bufferBuilders, TerrainRenderType.CUTOUT_MIPPED);
        if (!tb.packWide())
            return;
        int emission = blockState.getLightEmission();
        var q = dev.elemore.vulkrow.shaderpack.runtime.PackMeshSettings.lightBlockQuad(x, y, z, emission,
                dev.elemore.vulkrow.shaderpack.runtime.PackBlockStates.id(blockState));
        var c = dev.elemore.vulkrow.shaderpack.mesh.WideVertexBuilder.CONTEXT.get();
        System.arraycopy(q.sprite(), 0, c.sprite, 0, 4);
        System.arraycopy(q.blockOrigin(), 0, c.blockOrigin, 0, 3);
        System.arraycopy(q.normal(), 0, c.normal, 0, 3);
        c.emission = q.emission();
        c.blockId = q.blockId();
        c.renderType = q.renderType();
        var bb = tb.getBufferBuilder(QuadFacing.UNDEFINED.ordinal());
        bb.ensureCapacity();
        for (int i = 0; i < 4; i++)
            bb.vertex(q.pos()[3 * i], q.pos()[3 * i + 1], q.pos()[3 * i + 2], 0, 0f, 0f, q.light()[i], 0);
    }

    private void setupBufferBuilders(ThreadBuilderPack builderPack) {
        for (TerrainRenderType renderType : TerrainRenderType.VALUES) {
            TerrainBuilder bufferBuilder = builderPack.builder(renderType);
            bufferBuilder.begin();
        }
    }

    private TerrainBuilder getTerrainBuilder(ThreadBuilderPack bufferBuilders, TerrainRenderType renderType) {
        renderType = compactRenderTypes(renderType);
        return bufferBuilders.builder(renderType);
    }

    /** one mapping for the mesher (TerrainRenderType.getRemapped: SOLID kept apart in the pack format) */
    private TerrainRenderType compactRenderTypes(TerrainRenderType renderType) {
        return TerrainRenderType.getRemapped(renderType);
    }

    private <E extends BlockEntity> void handleBlockEntity(CompileResult compileResult, E blockEntity) {
        BlockEntityRenderer<E> blockEntityRenderer = Minecraft.getInstance().getBlockEntityRenderDispatcher().getRenderer(blockEntity);
        if (blockEntityRenderer != null) {
            compileResult.blockEntities.add(blockEntity);
            if (blockEntityRenderer.shouldRenderOffScreen(blockEntity)) {
                compileResult.globalBlockEntities.add(blockEntity);
            }
        }

    }
}
