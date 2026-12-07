package net.vulkanmod.render.chunk.build.task;

import net.minecraft.client.renderer.chunk.VisibilitySet;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.vulkanmod.interfaces.VisibilitySetExtended;
import net.vulkanmod.render.chunk.RenderSection;
import net.vulkanmod.render.chunk.build.UploadBuffer;
import net.vulkanmod.render.vertex.QuadSorter;
import net.vulkanmod.render.vertex.TerrainRenderType;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;

public class CompileResult {
    public final RenderSection renderSection;
    public final boolean fullUpdate;

    final List<BlockEntity> globalBlockEntities = new ArrayList<>();
    final List<BlockEntity> blockEntities = new ArrayList<>();
    public final EnumMap<TerrainRenderType, UploadBuffer> renderedLayers = new EnumMap<>(TerrainRenderType.class);

    VisibilitySet visibilitySet;
    QuadSorter.SortState transparencyState;
    CompiledSection compiledSection;

    /** the block-animation mask this build used (null = none hidden); the overlay hands over when it lands */
    public long[] animMask;
    /** the permanent animation layer's candidates of this build (null: none, or the layer collects nothing) */
    public dev.elemore.vulkrow.anim.inst.InstScan animInst;

    /** where the section was when the task that built this result was created. */
    private final int originX, originY, originZ;

    CompileResult(RenderSection renderSection, boolean fullUpdate, int originX, int originY, int originZ) {
        this.renderSection = renderSection;
        this.fullUpdate = fullUpdate;
        this.originX = originX;
        this.originY = originY;
        this.originZ = originZ;
    }

    /** Public entry for the offline tests (same as the task path). */
    public static CompileResult forOrigin(RenderSection renderSection, boolean fullUpdate, int originX, int originY, int originZ) {
        return new CompileResult(renderSection, fullUpdate, originX, originY, originZ);
    }

    /**
     * true when the section was relocated (RenderSection.setOrigin) after the task was created: the mesh belongs
     * to the old position and must not be uploaded into the section's new slot.
     */
    public boolean originStale() {
        return this.renderSection.xOffset() != this.originX || this.renderSection.yOffset() != this.originY
                || this.renderSection.zOffset() != this.originZ;
    }

    /**
     * true when the section's column is not render-ready now (it lost readiness while the build
     * ran, RenderSection.dropMesh): the mesh must not be uploaded, the column waits dirty for readiness to come back.
     */
    public boolean columnDropped() {
        return !this.renderSection.columnReady;
    }

    /** bytes this result will upload (intake budget prediction). */
    public long byteSize() {
        long b = 0;
        for (var u : this.renderedLayers.values())
            if (u != null) b += u.byteSize();
        return b;
    }

    public void updateSection() {
        this.renderSection.updateGlobalBlockEntities(globalBlockEntities);
        this.renderSection.setCompiledSection(compiledSection);
        this.renderSection.setVisibility(((VisibilitySetExtended)visibilitySet).getVisibility());
        this.renderSection.setCompletelyEmpty(compiledSection.isCompletelyEmpty);
        this.renderSection.setContainsBlockEntities(!blockEntities.isEmpty());
        var cull = net.vulkanmod.render.chunk.cull.SectionCullData.current(); // compiled + opaque flags for the GPU cull
        if (cull != null)
            cull.sectionCompiled(this.renderSection.gridIndex, this.renderSection.xOffset() >> 4, this.renderSection.zOffset() >> 4,
                    this.renderSection.getVisibility(), compiledSection.isCompletelyEmpty);
    }
}
