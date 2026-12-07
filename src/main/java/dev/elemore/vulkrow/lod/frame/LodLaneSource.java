// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.lod.frame;

import dev.elemore.vulkrow.lod.render.LodShaderSource;
import dev.elemore.vulkrow.lod.render.LodView;
import org.joml.Matrix4f;

/**
 * what the new frame-graph LOD path reads from the LOD data layer: raw buffers (VkBuffer handles: the path binds
 * them in its own descriptor sets, it records nothing through the old gpu layer) and the per-frame uniform values (the
 * same values the old path writes, so both paths draw the same image). Today the data layer is {@code LodRenderer}
 * (residency, meshing, section table); moves it out behind this interface.
 */
public interface LodLaneSource {
    /** buffer names {@link LodLaneVk} binds */
    String SECTIONS = "sections", PAGES = "pageTable", QUADS = "quads", MATERIALS = "materials", BIOMES = "biomes", FACES = "faces",
            LOADED = "loaded", FADE = "fade", INDEX = "index", SCRATCH_OPAQUE = "scratchOpaque", SCRATCH_DISCARD = "scratchDiscard",
            TRANS = "trans", KEYS = "keys", SORTED = "sorted", MESH_SCRATCH = "meshScratch", COUNTS = "counts", RING = "freeRing";
    /** voxel heap chunk i (0..7; an empty stand-in when the chunk is not allocated): {@code VOXEL + i} */
    String VOXEL = "voxel";
    int VOXEL_CHUNKS = 8;

    /**
     * one frame's streaming GPU work, taken from the data layer: section-table write pairs (slot word, value),
     * mesh jobs ({count, slot...}), page releases ({count, slot...}), and the coverage writes: loaded-chunk mask +
     * column words ({@code maskPairs}, into the loaded buffer) and section fade times ({@code fadePairs}). The new path
     * records it on the async queue.
     */
    record StreamWork(int[] pairs, int[] jobs, int[] releases, int[] maskPairs, int[] fadePairs) {
        static final int[] NONE_PAIRS = new int[0], NONE_LIST = {0};
        public static final StreamWork NONE = new StreamWork(NONE_PAIRS, NONE_LIST, NONE_LIST, NONE_PAIRS, NONE_PAIRS);

        public StreamWork(int[] pairs, int[] jobs, int[] releases) {
            this(pairs, jobs, releases, NONE_PAIRS, NONE_PAIRS);
        }

        public static StreamWork coverage(int[] maskPairs, int[] fadePairs) {
            return new StreamWork(NONE_PAIRS, NONE_LIST, NONE_LIST, maskPairs, fadePairs);
        }

        public StreamWork withCoverage(int[] maskPairs, int[] fadePairs) {
            return new StreamWork(pairs, jobs, releases, maskPairs, fadePairs);
        }
    }

    /** this frame's streaming work (NONE when there is none); the data layer no longer dispatches it itself */
    StreamWork streamWork();

    /** mesh jobs per frame at most (buffer sizing: the rung's jobs) */
    int jobsMax();

    /** page releases per frame at most */
    int releasesMax();

    /** section-table write pairs per frame at most */
    int pairsMax();

    /** coverage write pairs of one kind (mask / fade) per frame at most */
    int coveragePairsMax();

    /** a frame took {@code w} through {@link #streamWork} and could not record it: the data layer applies it another way */
    default void giveBack(StreamWork w) {
    }

    long buffer(String name);

    long bytes(String name);

    /** commands per region of the region-sliced lists (the rung's REGION) */
    int region();

    /** section slots (water list capacity) */
    int slots();

    /** highest used slot + 1 (cull dispatch size) */
    int highSlot();

    /** regions the cull may fill this frame: levels drawn x 8 buckets */
    int regionsInUse(LodView v);

    /** {@code cull.comp}'s uniforms for phase 0 (A) / 1 (B); the Hi-Z fields name the shared pyramid (virtual levels) */
    void cullUniforms(LodShaderSource.Writer w, LodView v, int phase, int hizLevels, int screenW, int screenH, int[][] hizDim);

    /** {@code lod.vsh} / {@code lod.fsh} uniforms; {@code reversedProj} = the projection through {@link LodDepthContract#reverse} */
    void drawUniforms(LodShaderSource.Writer w, LodView v, Matrix4f reversedProj, float alpha);

    /**
     * a shadow cascade's cull (cull.comp phase 2, the side planes of {@code lightViewProj}: camera-relative
     * world -> the cascade's clip) and draw uniforms (viewProj = {@code lightViewProj}), as the old renderShadow writes them.
     */
    void shadowCullUniforms(LodShaderSource.Writer w, LodView v, Matrix4f lightViewProj);

    void shadowDrawUniforms(LodShaderSource.Writer w, LodView v, Matrix4f lightViewProj);

    /**
     * this frame's far figures written camera-relative into {@code out}
     * (cleared, little endian, room for {@link dev.elemore.vulkrow.lod.render.LodScene.FigureSource#MAX} records of
     * {@link dev.elemore.vulkrow.lod.render.LodScene.FigureSource#STRIDE} bytes) exactly as the old draw B uploads them; returns
     * how many (0: none, no draw). Called once per lane frame, also when the lane draws nothing itself (PACK): it refreshes
     * the name-tag list (FarFigures.visible) as the old path's per-frame build did. Render thread, allocation-free.
     */
    default int figures(java.nio.ByteBuffer out, LodView v, int screenHeight) {
        return 0;
    }

    /** {@code figure.vsh} / {@code figure.fsh} uniforms; {@code reversedProj} as {@link #drawUniforms} (the LOD draw's projection) */
    default void figureUniforms(LodShaderSource.Writer w, LodView v, Matrix4f reversedProj) {
    }
}
