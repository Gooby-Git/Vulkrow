// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.
package dev.elemore.vulkrow.shaderpack.runtime;

import dev.elemore.vulkrow.render.TerrainFormatSwitch;
import net.minecraft.client.Minecraft;
import net.vulkanmod.render.PipelineManager;
import net.vulkanmod.render.chunk.WorldRenderer;
import net.vulkanmod.render.chunk.buffer.DrawBuffers;
import net.vulkanmod.render.vertex.CustomVertexFormat;

/**
 * the game's side of {@link TerrainFormatSwitch} (loaded only when a pack path change asks for a format; the
 * jar stays inert without a pack). Render thread, between frames ({@link PackRuntime#applyFormatNow} runs from the
 * task queue).
 */
final class PackFormatSeams implements TerrainFormatSwitch.Seams {
    static final PackFormatSeams GAME = new PackFormatSeams();

    /** old terrain pipelines retired by the last switch (log line) */
    int retired;

    @Override
    public boolean wide() {
        return PipelineManager.terrainVertexFormat == CustomVertexFormat.PACK_WIDE_TERRAIN;
    }

    @Override
    public void stopBuilders() {
        WorldRenderer wr = WorldRenderer.getInstance();
        if (wr != null)
            wr.getTaskDispatcher().stopThreads(); // joined (bounded); allChanged makes new ones in the new format
    }

    @Override
    public void rebuildPipelines(boolean wide) {
        retired = PipelineManager.switchTerrainFormat(wide ? CustomVertexFormat.PACK_WIDE_TERRAIN : CustomVertexFormat.COMPRESSED_TERRAIN);
    }

    @Override
    public void refreshStatics(boolean wide) {
        DrawBuffers.formatChanged();
        net.vulkanmod.render.chunk.build.task.TaskDispatcher.formatChanged();
        dev.elemore.vulkrow.anim.render.AnimRenderer.formatChanged();
        if (!wide)
            WorldRenderer.packTerrainActive = false; // decided again at the next WorldRenderEvents.START
        PackStartup.FULL = wide;
    }

    @Override
    public void packFormatChanged() {
        PackRuntime.formatChanged();
    }

    @Override
    public void remesh() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level != null && mc.levelRenderer != null)
            mc.levelRenderer.allChanged(); // Vulkrow's WorldRenderer.allChanged: builders, area buffers, world arena, remesh
    }
}
