// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors. Originally Vista's VkLods (the Vista-on-Vulkrow M3 renderer), relicensed
// into Vulkrow and moved from the public api-4 facade onto Vulkrow's gpu layer.

package dev.elemore.vulkrow.lod.render;

import dev.elemore.vulkrow.api.*;
import dev.elemore.vulkrow.gpu.GpuCore;
import dev.elemore.vulkrow.lod.client.Levels;
import dev.elemore.vulkrow.lod.client.LodClient;
import dev.elemore.vulkrow.lod.client.ResidencyBudget;
import dev.elemore.vulkrow.lod.client.ResidencyHeap;
import dev.elemore.vulkrow.lod.client.ResidencySlices;
import dev.elemore.vulkrow.lod.data.SectionKey;
import dev.elemore.vulkrow.lod.debug.LodCpu;
import dev.elemore.vulkrow.lod.debug.LodProfile;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;

/**
 * Distant Terrain's renderer core on Vulkrow's gpu layer ({@link GpuCore}, owner
 * {@value #OWNER}): Vista's GPU-first passes from the same shader files ({@link LodPrograms}), the CPU slot table
 * {@link LodSlots}. It is the residency client's {@link LodClient.Sink} (a ready section's upload slice is copied by the
 * GPU straight out of the mapped staging memory into its heap span) and the {@link ResidencyHeap.Backing} (a heap chunk is
 * one device buffer, freed through Vulkrow's epoch-deferred buffer free).
 * <p>Frame, split where the game splits it:</p>
 * <ol>
 *   <li>{@link #beginFrame} then the client's {@link LodClient#frame} (uploads, evictions) then {@link #prepare}
 *       (FrameStage.BEFORE_MAIN_PASS): section-table writes (scatter.comp) and meshing (mesh, alloc, copy).</li>
 *   <li>{@link #render} (AFTER_OPAQUE_TERRAIN), inside {@link GpuCore#runOutsideMainPass}: main depth copy, cull A (last
 *       frame's visible set), colour clear + depth prefill + draw A into the LOD's own colour + reversed infinite depth
 *       (depth = 4 / distance, clear 0, GREATER, DEPTH32F everywhere), the Hi-Z pyramid (a float buffer), cull B, water
 *       sort, draw B + water; then the composite UNDER the game's frame in the main pass, built for the REAL main colour /
 *       depth formats (D24S8 on NVIDIA / Intel, D32F on AMD: api 4.2), fog from the {@link LodView}.</li>
 * </ol>
 * Memory: the rung's fixed objects (slot table, quad heap, lists, targets, staging) are chosen by
 * {@link ResidencyBudget#pick} against the LOD's limit and reserved through the {@link ResidencyHeap.Gate} (game:
 * MemoryShares' LOD account); the voxel heap is the elastic residency heap. A failed constructor frees what it took.
 * Far figures, landmark pins and Tempest's weather arrive as a {@link LodScene}. Not here: the
 * shader-pack path draws figures and weather itself, FSR inputs.
 */
public final class LodRenderer implements LodClient.Sink, ResidencyHeap.Backing, AutoCloseable {
    public static final String OWNER = "vulkrow-lod";
    static final int PAGES_PER_SECTION = 128, PAGE_QUADS = 1024, PAGE_BYTES = PAGE_QUADS * 8, SCRATCH_QUADS = 16384, MAX_RELEASES = 4096;
    static final int BUCKETS = 8, REGIONS = 40;
    static final float LOD_NEAR = 4f, V_NEAR = 0.05f, V_FAR = dev.elemore.vulkrow.lod.frame.LodDepthContract.LEGACY_GL_FAR; // Vulkrow's main depth: 1 - near / distance (infinite far)
    static final int PAIR_BYTES = 1 << 20;
    /** The coverage mask (256 x 256 uvec2) and, after it, the column table ({@link LodColumns}: 5 x 256 x 256 u32). */
    static final long LOADED_BYTES = 256L * 256 * 8 + LodColumns.WORDS * 4L;
    /** Coverage (mask + fade) word writes per frame at most; the rest wait a frame. */
    public static final int COVERAGE_PAIRS = 16384;
    static final int VK_COMPARE_OP_LESS = 1, VK_COMPARE_OP_GREATER = 4, VK_COMPARE_OP_ALWAYS = 7;
    /** Voxel address of a span: chunk in the top 3 bits, word in the chunk below (common.glsl vox()). */
    public static final int CHUNK_SHIFT = 29;
    /** Smallest voxel chunk (a chunk must hold the largest packed section many times over). */
    static final long MIN_CHUNK = 4L << 20, MAX_CHUNK = 256L << 20;
    /** Section-table writes per frame are bounded by the scatter pairs buffer (two ints each). */
    static final int MAX_WRITE_PAIRS = PAIR_BYTES / 8;

    /** The game's ladder (ResidencyBudget.LADDER): slot table, voxel heap ceiling, quad heap, list region, jobs, levels. */
    public static final List<ResidencyBudget.Rung> LADDER = ResidencyBudget.LADDER;

    public final GpuCore core;
    public final ResidencyBudget.Rung rung;
    public final String refusals;
    public final long chunkBytes;
    final LodSlots slots;
    /** per LOD column, how complete it is on the GPU (read by cull.comp and lod.fsh to hand a hole to another level). */
    public final LodColumns columns = new LodColumns();
    /** bisect switch: -Dvulkrow.lod.fallback=off draws strictly by the windows (the pre- image). */
    public static final boolean FALLBACK = !"off".equals(System.getProperty("vulkrow.lod.fallback"));
    /** The view is magnified: Zoom draws the magnified windows only once all their sections are in, no fallback then. */
    public volatile boolean zoomed;
    final int minY;
    final int frames;
    final Map<String, LodShaderSource.Program> progs;
    private final ResidencyHeap.Gate gate;
    private long reserved;

    // buffers
    GpuBuffer sections, pageTable, quads, freeRing, scratch, counts, materials, biomes, faces, index, emptyChunk;
    GpuBuffer opaqueA, discardA, opaqueB, discardB, refOpaque, refDiscard, trans, transSorted, transKeys, loaded, fade, hiz;
    GpuBuffer[] jobs, releases, pairs, coveragePairs, figureBufs;
    GpuCore.HostBuffer staging;
    final Map<String, GpuBuffer[]> uniformBufs = new HashMap<>();
    final Map<String, int[]> uses = new HashMap<>(); // program -> {next use index}
    // pipelines
    final Map<String, ComputePipelineHandle> compute = new HashMap<>();
    IndirectPipelineHandle lod, lodEarly, water, depthFill, composite, figure, lodDepthOnly, lodEarlyDepthOnly, figureDepthOnly;
    /** counters (draw calls issued, since construction): the PACK-mode check proves the colour pass is absent. */
    public long colourDraws, depthOnlyDraws;
    /** Test/measurement switch: PACK mode keeps the pre-R-VL9c colour shading of lists A/B (the 'before' of the timing). */
    public volatile boolean packColour;
    /** figures, pins and weather of the next frames (the session sets it once a frame; render thread). */
    public volatile LodScene scene = LodScene.NONE;
    /**
     * the crossfade dither's frame step (lod.fsh {@code ditherFrame}). 0 = screen-stable (no temporal upscaler: Vista's
     * look, goldens unchanged); the frame index while the upscaler jitters, so FSR integrates the level / hand-over crossfades.
     */
    public volatile int ditherFrame;

    /**
     * the {@link #ditherFrame} of frame {@code frameIndex}: its low 6 bits while {@code temporal} (a jittering
     * temporal upscaler integrates the stepping pattern), 0 otherwise and under the REWRITE oracle hold (vulkrow.rw.hold): a stepping
     * crossfade dither under FSR never let two shots of a frozen pose match (vulkrowrw-lod-vt No-RT pose, lavapipe: 4444 px
     * graph-vs-graph, all on LOD level / hand-over bands and the exposure they move).
     */
    public static int ditherStep(long frameIndex, boolean temporal) {
        return temporal ? (int) (dev.elemore.vulkrow.frame.Rw.heldFrame(frameIndex) & 63) : 0;
    }
    /** {@code lod.debugLevels}: lod.fsh tints each detail level (raster path only: a shader pack shades the LODs itself). */
    public volatile boolean debugLevels;
    /** texture LOD bias of the LOD sprites (texture.glsl): log2(render / display) under the upscaler, 0 = Vista's sampling. */
    public volatile float mipBias;
    /** Figures drawn in the last frame (checks, F3). */
    public int figuresDrawn;
    private VulkrowTargets.Format compositeColor, compositeDepth;
    // targets
    RenderTargetHandle lodColor, lodDepth, depthCopy, dummy;
    int hizLevels, fbW, fbH;
    int[][] hizDim;
    final List<GpuResource> owned = new ArrayList<>();
    /** the voxel heap's chunks by index (ResidencyHeap.Backing): one device buffer each */
    private final GpuBuffer[] chunks = new GpuBuffer[LodPrograms.VOXEL_CHUNKS];
    private long chunkBytesLive;

    private boolean granted, dummyCleared, refused, drawnEver, closed;
    private int materialBlocks, materialBiomes;
    public long frameCount;
    /**
     * the frame-graph path meshes (scatter / mesh / alloc / copy on the async queue): {@link #prepare} only takes
     * the frame's work for {@code laneSource().streamWork()}. Off = the old in-frame meshing (the oracle).
     */
    public volatile boolean laneMeshing;
    private volatile dev.elemore.vulkrow.lod.frame.LodLaneSource.StreamWork laneWork = dev.elemore.vulkrow.lod.frame.LodLaneSource.StreamWork.NONE;
    /**
     * set by the game's LodHost: the lane is hosted in the frame ({@code -Dvulkrow.rw.lod=graph}, LodLaneGame) and
     * {@link #laneMeshing} follows {@link dev.elemore.vulkrow.frame.Rw#LOD} at every {@link #prepare}. Offline harnesses leave it
     * off and set laneMeshing themselves.
     */
    public volatile boolean laneHosted;
    /** the lane took this many frames / the legacy path took this many while hosted (figures, curtains, late composite, ...) */
    public long laneFrames, laneLegacyFrames;
    /** why the lane is off for this session (null: not off) */
    public volatile String laneOff;
    private LodLaneGame laneGame;
    private dev.elemore.vulkrow.lod.frame.LodLaneSource laneSrc;
    private long laneListsFrame = -1;
    /** offline replay: sees every frame's lane work as it is taken */
    public java.util.function.Consumer<dev.elemore.vulkrow.lod.frame.LodLaneSource.StreamWork> laneTap;
    /** mesh jobs this frame at most (LodStreamBudget; the rung's own limit still applies) */
    public volatile int jobsCap = Integer.MAX_VALUE;
    /** Counters for checks and stats: mesh jobs of the last frame, totals since start. */
    public int lastJobs;
    public long meshedTotal, uploadedTotal, droppedTotal, coverageWrites, framesHeld, copiedBytes, copiedInStream;
    private int[] maskPairs = new int[0], fadePairs = new int[0];
    private int fadeNow;
    private float fadeMs = 300f;
    private int materialHold;
    private int[][] heldMaterials;

    /**
     * @param ladder        rungs to try in order (game: {@link #LADDER}); the first whose fixed objects + one voxel chunk fit
     *                      {@code limitBytes} and whose every allocation succeeds is used
     * @param materialSlots block ids the material / face tables hold (game: 65536)
     * @param limitBytes    what the LOD may hold in all now (LodClient's limit: share, lod.budgetMiB, driver headroom)
     * @param gate          the LOD's account (game: MemoryShares.Account.game(Owner.LOD)); the fixed objects are reserved here too
     * @param stagingBytes  size of the mapped upload-slice ring (at least one packed section)
     */
    public LodRenderer(GpuCore core, int minY, List<ResidencyBudget.Rung> ladder, int materialSlots, long limitBytes, ResidencyHeap.Gate gate,
                       long stagingBytes) {
        this.core = core;
        this.minY = minY;
        this.gate = gate;
        this.frames = Math.max(1, core.framesInFlight());
        StringBuilder why = new StringBuilder();
        long[] lb = new long[1];
        Map<String, LodShaderSource.Program>[] pr = new Map[1];
        long px = Math.max(1L, (long) core.mainColor().width() * core.mainColor().height());
        long staged = (Math.max(stagingBytes, ResidencySlices.MAX_PACKED + ResidencySlices.ALIGN) + 15) & ~15L;
        ResidencyBudget.Rung chosen;
        List<ResidencyBudget.Rung> fitted = fitLadder(ladder, core.device.maxStorageBufferRange());
        if (!fitted.equals(ladder))
            why.append("quad heap / voxel chunks cut to maxStorageBufferRange ").append(core.device.maxStorageBufferRange() >> 20).append(" MiB; ");
        ladder = fitted;
        try {
            // A rung is picked only when its WHOLE voxel ceiling fits next to its fixed objects (Vista's ladder: a rung whose
            // heap could not grow past a few chunks drew nothing near the camera, lodGpuTest's 12 % share). The heap still
            // grows chunk by chunk and sheds under pressure; pick's own chunk term is 0 because the chunk size is per rung.
            chosen = ResidencyBudget.pick(ladder, limitBytes, 0,
                    r -> estimateFixed(r, materialSlots, frames, staged, px) + r.voxelBytes(),
                    r -> {
                        long fixed = estimateFixed(r, materialSlots, frames, staged, px);
                        if (!gate.reserve(fixed)) {
                            why.append(r.name()).append(": the LOD account refused ").append(fixed >> 20).append(" MiB; ");
                            return false;
                        }
                        lb[0] = REGIONS * 4L + (long) REGIONS * r.region() * 20;
                        boolean fits;
                        try {
                            fits = allocate(r, materialSlots, lb[0], staged);
                        } catch (RuntimeException e) {
                            freeOwned();
                            gate.release(fixed);
                            throw e;
                        }
                        if (!fits) {
                            why.append(r.name()).append(": ").append(core.lastRefusal()).append("; ");
                            freeOwned();
                            gate.release(fixed);
                            return false;
                        }
                        reserved = fixed;
                        pr[0] = LodPrograms.all(r.region());
                        return true;
                    }, why);
        } catch (RuntimeException e) {
            freeOwned();
            throw e;
        }
        if (chosen == null) throw new IllegalStateException("Distant Terrain: no memory rung fits the LOD limit " + (limitBytes >> 20) + " MiB: " + why);
        this.rung = chosen;
        this.refusals = why.toString();
        this.chunkBytes = chunkSize(chosen);
        this.slots = new LodSlots(chosen.slots());
        this.slots.listener = columns;
        this.progs = pr[0];
        try {
            buildPipelines();
        } catch (RuntimeException e) {
            close(); // a failed constructor leaves nothing behind
            throw e;
        }
    }

    /** Most voxel chunks this rung's heap may hold: its voxel ceiling in chunks (at most {@link LodPrograms#VOXEL_CHUNKS}). */
    public int maxChunks() {
        return (int) Math.max(1, Math.min(LodPrograms.VOXEL_CHUNKS, (rung.voxelBytes() + chunkBytes - 1) / chunkBytes));
    }

    /**
     * every LOD buffer is bound whole as one storage descriptor, so none may exceed maxStorageBufferRange (lavapipe
     * 128 MiB, RADV ~4 GiB: nothing changes on a real GPU). Only the quad heap and the voxel chunks can: the quad heap is
     * cut to the limit (whole pages), the voxel ceiling to 8 chunks of at most the limit. Rungs are renamed never.
     */
    public static List<ResidencyBudget.Rung> fitLadder(List<ResidencyBudget.Rung> ladder, long storageLimit) {
        long quads = storageLimit / PAGE_BYTES * PAGE_BYTES;
        long voxel = storageLimit * LodPrograms.VOXEL_CHUNKS;
        List<ResidencyBudget.Rung> out = new java.util.ArrayList<>(ladder.size());
        for (ResidencyBudget.Rung r : ladder)
            out.add(r.quadBytes() <= quads && r.voxelBytes() <= voxel ? r
                    : new ResidencyBudget.Rung(r.name(), r.slots(), Math.min(r.voxelBytes(), voxel), Math.min(r.quadBytes(), quads),
                            r.region(), r.jobs(), r.levels(), r.detailDiv()));
        return out;
    }

    /** The voxel heap's chunk size for a rung: an eighth of its voxel ceiling, 4..256 MiB, whole KiB units. */
    public static long chunkSize(ResidencyBudget.Rung r) {
        long c = r.voxelBytes() / LodPrograms.VOXEL_CHUNKS;
        c = Math.max(MIN_CHUNK, Math.min(MAX_CHUNK, c));
        return c / ResidencyHeap.UNIT * ResidencyHeap.UNIT;
    }

    /** Bytes of a rung's fixed objects (what {@link #allocate} creates; {@code px}: pixels of the window-sized targets now). */
    static long estimateFixed(ResidencyBudget.Rung r, int materialSlots, int frames, long staging, long px) {
        long lb = REGIONS * 4L + (long) REGIONS * r.region() * 20;
        long b = r.quadBytes() + (long) r.slots() * LodSlots.WORDS * 4 + (long) r.slots() * PAGES_PER_SECTION * 4 + 16 + r.quadBytes() / PAGE_BYTES * 4
                + (long) r.jobs() * 6 * SCRATCH_QUADS * 8 + (long) r.jobs() * 6 * 16 + (long) materialSlots * 16 + (long) materialSlots * 6 * 8 * 4
                + 256L * 16 + 6 * lb + 2 * (16 + (long) r.slots() * 20) + (long) r.slots() * 4 + LOADED_BYTES + 256L * 256 * 64 * 2
                + (long) PAGES_PER_SECTION * PAGE_QUADS * 6 * 4 + 16
                + frames * (4L + r.jobs() * 4L + 4L + MAX_RELEASES * 4L + PAIR_BYTES + COVERAGE_PAIRS * 2L * 4 * 2 + (long) LodScene.FigureSource.MAX * LodScene.FigureSource.STRIDE);
        return b + staging + px * 12 + px * 4 * 4 / 3 + (64L << 10); // three targets, the Hi-Z pyramid, uniform blocks
    }

    private <T extends GpuResource> T own(T r) {
        if (r != null) owned.add(r);
        else refused = true;
        return r;
    }

    private GpuBuffer buf(String name, long bytes, int usage) {
        return own(core.createBuffer(OWNER, name, (bytes + 3) & ~3L, usage));
    }

    private void freeOwned() {
        for (GpuResource r : owned) r.close();
        owned.clear();
        uniformBufs.clear();
        compute.clear();
        lodColor = lodDepth = depthCopy = null;
        hiz = null;
        staging = null;
        composite = null;
        compositeColor = compositeDepth = null;
    }

    /** All fixed objects of a rung; false (the caller frees what was made) when the share refuses one. */
    private boolean allocate(ResidencyBudget.Rung r, int materialSlots, long lb, long stagingBytes) {
        int S = GpuCore.STORAGE, I = GpuCore.INDIRECT;
        refused = false;
        staging = own(core.createHostBuffer(OWNER, "upload slices", stagingBytes));
        quads = buf("quad heap", r.quadBytes(), S);
        sections = buf("sections", (long) r.slots() * LodSlots.WORDS * 4, S);
        pageTable = buf("page table", (long) r.slots() * PAGES_PER_SECTION * 4, S);
        freeRing = buf("free ring", 16 + r.quadBytes() / PAGE_BYTES * 4, S);
        scratch = buf("scratch", (long) r.jobs() * 6 * SCRATCH_QUADS * 8, S);
        counts = buf("counts", (long) r.jobs() * 6 * 16, S);
        materials = buf("materials", (long) materialSlots * 16, S);
        faces = buf("faces", (long) materialSlots * 6 * 8 * 4, S);
        biomes = buf("biomes", 256L * 16, S);
        emptyChunk = buf("voxel chunk stand-in", 16, S);
        opaqueA = buf("opaque A", lb, S | I);
        discardA = buf("discard A", lb, S | I);
        opaqueB = buf("opaque B", lb, S | I);
        discardB = buf("discard B", lb, S | I);
        refOpaque = buf("ref opaque", lb, S | I);
        refDiscard = buf("ref discard", lb, S | I);
        trans = buf("translucent", 16 + (long) r.slots() * 20, S | I);
        transSorted = buf("translucent sorted", 16 + (long) r.slots() * 20, S | I);
        transKeys = buf("translucent keys", (long) r.slots() * 4, S);
        loaded = buf("loaded chunks + LOD columns", LOADED_BYTES, S);
        fade = buf("section fade", 256L * 256 * 64 * 2, S);
        int maxQuads = PAGES_PER_SECTION * PAGE_QUADS;
        index = buf("index", (long) maxQuads * 6 * 4, GpuCore.INDEX);
        jobs = new GpuBuffer[frames];
        releases = new GpuBuffer[frames];
        pairs = new GpuBuffer[frames];
        coveragePairs = new GpuBuffer[frames];
        figureBufs = new GpuBuffer[frames];
        for (int f = 0; f < frames; f++) {
            figureBufs[f] = buf("figures " + f, (long) LodScene.FigureSource.MAX * LodScene.FigureSource.STRIDE, S);
            jobs[f] = buf("jobs " + f, 4L + r.jobs() * 4L, S);
            releases[f] = buf("releases " + f, 4L + MAX_RELEASES * 4L, S);
            pairs[f] = buf("pairs " + f, PAIR_BYTES, S);
            coveragePairs[f] = buf("coverage pairs " + f, COVERAGE_PAIRS * 2L * 4 * 2, S);
        }
        // window-sized targets and the Hi-Z buffer belong to the rung too, so a refusal steps down instead of failing later
        if (!refused) ensureTargets();
        if (refused) return false;
        ByteBuffer idx = MemoryUtil.memAlloc(maxQuads * 6 * 4).order(ByteOrder.LITTLE_ENDIAN);
        try {
            for (int q = 0; q < maxQuads; q++) {
                int b = q * 4;
                idx.putInt(b).putInt(b + 1).putInt(b + 2).putInt(b + 2).putInt(b + 3).putInt(b);
            }
            idx.flip();
            core.upload(index, 0, idx);
        } finally {
            MemoryUtil.memFree(idx);
        }
        ByteBuffer ring = MemoryUtil.memCalloc(16).order(ByteOrder.LITTLE_ENDIAN);
        try {
            ring.putInt(8, (int) (r.quadBytes() / PAGE_BYTES));
            core.upload(freeRing, 0, ring);
        } finally {
            MemoryUtil.memFree(ring);
        }
        zero(sections);
        zero(trans);
        zero(transSorted);
        zero(loaded);
        zero(fade);
        zero(emptyChunk);
        return true;
    }

    private void zero(GpuBuffer b) {
        long n = b.bytes();
        int chunk = (int) Math.min(n, 8 << 20);
        ByteBuffer z = MemoryUtil.memCalloc(chunk);
        try {
            for (long off = 0; off < n; off += chunk) {
                int len = (int) Math.min(chunk, n - off);
                core.upload(b, off, z.slice(0, len));
            }
        } finally {
            MemoryUtil.memFree(z);
        }
    }

    /** the world depth this frame's composite / prefill / Hi-Z base read is reversed (Vulkrow's reversed world phase) */
    static int WORLD_REV() {
        return dev.elemore.vulkrow.gpu.depth.DepthPhase.worldReversed ? 1 : 0;
    }

    private void buildPipelines() {
        for (String c : new String[]{"scatter", "grant", "mesh", "alloc", "copy", "cull", "tsort", "hizBase", "hizDown", "clear"}) {
            LodShaderSource.Program p = progs.get(c);
            compute.put(c, own(core.computePipeline(OWNER, c, p.stages[0], p.storage, p.samplers.size(), p.pushBytes())));
        }
        // the LOD's own targets: RGBA8 + DEPTH32F (present on every device)
        lod = drawPipe("lod", VulkrowTargets.Format.RGBA8, VulkrowTargets.Format.DEPTH32F, VK_COMPARE_OP_GREATER, true, VulkrowTargets.Blend.NONE);
        lodEarly = drawPipe("lodEarly", VulkrowTargets.Format.RGBA8, VulkrowTargets.Format.DEPTH32F, VK_COMPARE_OP_GREATER, true, VulkrowTargets.Blend.NONE);
        water = drawPipe("lod", VulkrowTargets.Format.RGBA8, VulkrowTargets.Format.DEPTH32F, VK_COMPARE_OP_GREATER, false, VulkrowTargets.Blend.ALPHA);
        figure = drawPipe("figure", VulkrowTargets.Format.RGBA8, VulkrowTargets.Format.DEPTH32F, VK_COMPARE_OP_GREATER, true, VulkrowTargets.Blend.NONE);
        // PACK mode draws A/B for the depth only (the pack shades the lists itself)
        checkSameLayout("lod", "lodDepth");
        checkSameLayout("lod", "lodEarlyDepth");
        checkSameLayout("figure", "figureDepth");
        lodDepthOnly = drawPipe("lodDepth", null, VulkrowTargets.Format.DEPTH32F, VK_COMPARE_OP_GREATER, true, VulkrowTargets.Blend.NONE);
        lodEarlyDepthOnly = drawPipe("lodEarlyDepth", null, VulkrowTargets.Format.DEPTH32F, VK_COMPARE_OP_GREATER, true, VulkrowTargets.Blend.NONE);
        figureDepthOnly = drawPipe("figureDepth", null, VulkrowTargets.Format.DEPTH32F, VK_COMPARE_OP_GREATER, true, VulkrowTargets.Blend.NONE);
        depthFill = drawPipe("depthFill", null, VulkrowTargets.Format.DEPTH32F, VK_COMPARE_OP_ALWAYS, true, VulkrowTargets.Blend.NONE);
        ensureComposite();
        dummy = own(core.createTarget(OWNER, "dummy", VulkrowTargets.Format.RGBA8, 1, 1, 0));
        if (dummy == null) throw new IllegalStateException("Distant Terrain: " + core.lastRefusal());
    }

    /** The depth-only twin reuses the colour program's uniform buffer and bindings: the layouts must agree exactly. */
    private void checkSameLayout(String a, String b) {
        LodShaderSource.Program pa = progs.get(a), pb = progs.get(b);
        if (pa.uniforms.stride != pb.uniforms.stride || pa.storage != pb.storage || !pa.samplers.equals(pb.samplers))
            throw new IllegalStateException("Distant Terrain: " + b + " layout differs from " + a);
    }

    /** The composite joins the main pass: built for the main target's REAL formats, rebuilt if they change. */
    private void ensureComposite() {
        VulkrowTargets.Format c = core.mainColor().format(), d = core.mainDepth().format();
        if (composite != null && c == compositeColor && d == compositeDepth) return;
        if (composite != null) {
            composite.close();
            owned.remove(composite);
        }
        composite = drawPipe("composite", c, d, VK_COMPARE_OP_ALWAYS, true, VulkrowTargets.Blend.UNDER);
        compositeColor = c;
        compositeDepth = d;
    }

    private IndirectPipelineHandle drawPipe(String prog, VulkrowTargets.Format color, VulkrowTargets.Format depth, int cmp, boolean write, VulkrowTargets.Blend blend) {
        LodShaderSource.Program p = progs.get(prog);
        return own(core.indirectPipeline(OWNER, prog + (blend == VulkrowTargets.Blend.ALPHA ? " water" : ""), p.stages[0], p.stages[1], p.storage,
                p.samplers.size(), p.pushBytes(), color, depth, cmp, write, blend));
    }

    public int resident() { return slots.resident(); }

    public long gpuBytes() { return core.ownerBytes(OWNER); }

    public int remeshQueued() { return slots.remeshQueued(); }

    /**
     * sections uploaded but not meshed yet, as of the end of the last {@link #prepare} (render thread writes,
     * {@code /vulkrowlod client} on the server thread reads). A frozen LOD set ({@code lod.debugFreeze}) still meshes this
     * backlog, so a settle wait must see it reach 0, not only the upload count stop.
     */
    public volatile int meshBacklog;

    public LodSlots slots() { return slots; }

    /** The mapped staging memory the residency reads into (ResidencySlices' ring). */
    public ByteBuffer slicesMemory() {
        return staging.memory();
    }

    /** Every object of this renderer is still alive (Vulkrow frees owner vulkrow-lod at world unload, shutdown, a failing hook). */
    public boolean alive() {
        if (closed) return false;
        for (GpuResource r : owned) if (!r.alive()) return false;
        for (GpuBuffer b : chunks) if (b != null && !b.alive()) return false;
        return !owned.isEmpty();
    }

    // ------------------------------------------------------------------------------------------------ residency (Sink, Backing)

    /** ResidencyHeap.Backing: a voxel chunk is one device buffer; null when Vulkrow refuses it. */
    @Override
    public Object create(int index, long bytes) {
        if (index < 0 || index >= chunks.length) return null;
        GpuBuffer b = core.createBuffer(OWNER, "voxel chunk " + index, bytes, GpuCore.STORAGE);
        if (b == null) return null;
        chunks[index] = b;
        chunkBytesLive += b.bytes();
        return b;
    }

    /** ResidencyHeap.Backing: freed through Vulkrow's buffer free (deferred past the frames in flight). */
    @Override
    public void free(Object chunk) {
        GpuBuffer b = (GpuBuffer) chunk;
        for (int i = 0; i < chunks.length; i++) if (chunks[i] == b) chunks[i] = null;
        if (b.alive()) chunkBytesLive -= b.bytes();
        b.close();
    }

    /**
     * LodClient.Sink: the sections this rung can hold: its slots, and its quad pages at 1.5 a section (a
     * large modded world measures 1.1-1.5 pages a section by level). alloc.comp marks a section that finds no pages
     * F_FAILED and draws nothing for it, which the CPU never hears about (no readback yet: retro), so the
     * planner must not ask for more than the pages hold.
     */
    @Override
    public int slotCapacity() {
        return (int) Math.min(rung.slots(), rung.quadBytes() / PAGE_BYTES * 2 / 3);
    }

    /** LodClient.Sink: a slot is free (or the section holds one). */
    @Override
    public boolean accepts(SectionKey key) {
        return !closed && slots.hasRoom(key);
    }

    /** LodClient.Sink: record the GPU copy of the slice out of the mapped staging memory into its span, then the slot. */
    @Override
    public void upload(ResidencySlices.Slice slice, ResidencyHeap.Span span) {
        GpuBuffer dst = chunks[span.chunk()];
        if (dst == null) throw new IllegalStateException("voxel chunk " + span.chunk() + " is not live");
        long len = (slice.length + 3) & ~3L; // slices are 16-byte aligned in the ring, spans whole KiB: the padding stays inside both
        if (core.copyFromHost(staging, slice.offset, dst, span.byteOffset(), len)) copiedInStream++;
        copiedBytes += len;
        if (slots.add(slice.key, address(span), slice.update) != LodSlots.Result.OK) // accepts() said there was a slot
            throw new IllegalStateException("Distant Terrain: no slot for " + slice.key + " after accepts() (the heap span would leak)");
        uploadedTotal++;
    }

    /** LodClient.Sink: the section is gone. */
    @Override
    public void evict(SectionKey key, ResidencyHeap.Span span) {
        slots.evict(key);
    }

    /** LodClient.Sink: the planner's drawable counts feed the column table. */
    @Override
    public void expectFrom(dev.elemore.vulkrow.lod.client.Residency.Expect expect) {
        columns.expect = expect;
    }

    @Override
    public void expectChanged(long column) {
        columns.expectChanged(column);
    }

    /** LodClient.Sink: a leaving section goes once what replaces it is complete on the GPU. */
    @Override
    public boolean replaced(SectionKey key, Levels levels, double camX, double camZ) {
        return !fallbackOn() || columns.replaced(key, levels, camX, camZ);
    }

    @Override
    public boolean roomComing() {
        return slots.freeing();
    }

    /** Checks: the fallback per renderer (default {@link #FALLBACK}). */
    public volatile boolean fallbackEnabled = FALLBACK;

    /** Whether this frame's cull and draw hand incomplete columns to another level. */
    public boolean fallbackOn() {
        return fallbackEnabled && !zoomed;
    }

    /** LodClient.Sink: device bytes of everything but the voxel chunks. */
    @Override
    public long fixedBytes() {
        return closed ? 0 : Math.max(0, core.ownerBytes(OWNER) - chunkBytesLive);
    }

    /** The voxel address common.glsl reads: chunk << 29 | word in the chunk. */
    public static int address(ResidencyHeap.Span span) {
        return span.chunk() << CHUNK_SHIFT | (int) (span.byteOffset() >>> 2);
    }

    // ------------------------------------------------------------------------------------------------ materials, coverage

    /** Materials (block / face / biome table layouts), all at once: before the first frame only (tests). */
    public void materials(int[] blocks, int[] faceTex, int[] biomeColours, int blockCount) {
        materialBlocks = blockCount;
        materialBiomes = Math.min(biomeColours.length / 4, 256);
        core.upload(materials, 0, ints(blocks, blockCount * 4));
        core.upload(faces, 0, ints(faceTex, blockCount * 6 * 8));
        core.upload(biomes, 0, ints(biomeColours, Math.min(biomeColours.length, 256 * 4)));
    }

    /**
     * In game: ids only grow, so normally only the new entries are uploaded (bytes no in-flight frame reads). A full rewrite
     * (resource reload) after LODs were drawn waits {@code framesInFlight} frames in which nothing is drawn.
     */
    public void materials(int[] blocks, int[] faceTex, int[] biomeColours, int blockCount, int biomeCount, boolean full) {
        int nb = Math.min(blockCount, (int) (materials.bytes() / 16)), nbi = Math.min(biomeCount, 256);
        if (full && drawnEver) {
            heldMaterials = new int[][]{Arrays.copyOf(blocks, nb * 4), Arrays.copyOf(faceTex, nb * 48), Arrays.copyOf(biomeColours, nbi * 4), {nb, nbi}};
            materialHold = frames;
            return;
        }
        int fromB = full ? 0 : Math.min(materialBlocks, nb), fromBi = full ? 0 : Math.min(materialBiomes, nbi);
        if (nb > fromB) {
            core.upload(materials, fromB * 16L, ints(blocks, fromB * 4, nb * 4));
            core.upload(faces, fromB * 48L * 4, ints(faceTex, fromB * 48, nb * 48));
        }
        if (nbi > fromBi) core.upload(biomes, fromBi * 16L, ints(biomeColours, fromBi * 4, nbi * 4));
        materialBlocks = Math.max(full ? 0 : materialBlocks, nb);
        materialBiomes = Math.max(full ? 0 : materialBiomes, nbi);
    }

    /** A full material rewrite is waiting: this frame neither meshes nor draws. */
    public boolean holding() {
        return materialHold > 0;
    }

    /** The fade clock for coverage.glsl: now (ms & 0xFFFF) and the hand-over length (lod.transitionMs). */
    public void coverageClock(int now, int transitionMs) {
        fadeNow = now;
        fadeMs = Math.max(1, transitionMs);
    }

    /** This frame's coverage changes as (word, value) pairs; applied by a compute scatter at the start of {@link #render}. */
    public void coverageWrites(int[] mask, int[] fade) {
        maskPairs = mask;
        fadePairs = fade;
    }

    /**
     * applies the old way (api-4 dispatches; outside any pass) the stream work no lane frame took: the prepared
     * {@link #laneWork} and work a failed lane frame gave back. {@code jobs} false (a material rewrite waits): only the
     * section-table and coverage writes, the mesh jobs stay pending.
     */
    private void drainLaneLegacy(boolean jobs) {
        var back = laneGiveBack;
        laneGiveBack = null;
        var w = laneWork;
        if (back != null) {
            meshLegacy(back.pairs(), back.jobs(), back.releases(), slotNow());
            applyCoverage(back.maskPairs(), back.fadePairs());
        }
        if (w.pairs().length == 0 && (!jobs || w.jobs()[0] + w.releases()[0] == 0)) return;
        meshLegacy(w.pairs(), jobs ? w.jobs() : null, jobs ? w.releases() : null, slotNow());
        laneWork = jobs ? dev.elemore.vulkrow.lod.frame.LodLaneSource.StreamWork.NONE
                : new dev.elemore.vulkrow.lod.frame.LodLaneSource.StreamWork(new int[0], w.jobs(), w.releases());
    }

    /** work a lane frame took and could not record (applied by {@link #drainLaneLegacy}) */
    private volatile dev.elemore.vulkrow.lod.frame.LodLaneSource.StreamWork laneGiveBack;

    private void applyCoverage() {
        int[][] cov = takeCoverage();
        applyCoverage(cov[0], cov[1]);
    }

    private void applyCoverage(int[] mp, int[] fp) {
        if (laneTap != null && mp.length + fp.length > 0) laneTap.accept(dev.elemore.vulkrow.lod.frame.LodLaneSource.StreamWork.coverage(mp, fp));
        int nm = mp.length / 2, nf = fp.length / 2;
        if (nm + nf == 0) return;
        int slot = slotNow();
        int[] all = Arrays.copyOf(mp, mp.length + fp.length);
        System.arraycopy(fp, 0, all, mp.length, fp.length);
        core.upload(coveragePairs[slot], 0, ints(all, all.length));
        if (nm > 0) {
            ByteBuffer push = use("scatter", w -> w.i("base", 0).i("count", nm));
            dispatch("scatter", new VulkrowCompute.Binding[]{rw(loaded), r(coveragePairs[slot])}, null, push, (nm + 63) / 64, 1);
        }
        if (nf > 0) {
            ByteBuffer push = use("scatter", w -> w.i("base", nm * 2).i("count", nf));
            dispatch("scatter", new VulkrowCompute.Binding[]{rw(fade), r(coveragePairs[slot])}, null, push, (nf + 63) / 64, 1);
        }
        coverageWrites += nm + nf;
    }

    /** This frame's coverage writes (mask + column words, fade), taken: {mask pairs, fade pairs}. */
    private int[][] takeCoverage() {
        columns.update();
        if (columns.pending() > 0 && maskPairs.length / 2 < COVERAGE_PAIRS) { // column words share the mask's pairs
            int[] cp = columns.takePairs(COVERAGE_PAIRS - maskPairs.length / 2);
            int[] m = Arrays.copyOf(maskPairs, maskPairs.length + cp.length);
            System.arraycopy(cp, 0, m, maskPairs.length, cp.length);
            maskPairs = m;
        }
        int nm = maskPairs.length / 2, nf = fadePairs.length / 2;
        if (nm > COVERAGE_PAIRS || nf > COVERAGE_PAIRS) throw new IllegalStateException("coverage: more than " + COVERAGE_PAIRS + " writes of one kind in a frame");
        int[][] r = {maskPairs, fadePairs};
        maskPairs = fadePairs = new int[0];
        return r;
    }

    /**
     * The loaded-chunk mask (256 x 256 uvec2) and section fade (256 x 256 x 64 u16), whole. Offline / before the first frame
     * only (a whole-buffer upload would land under in-flight frames in game; the game uses {@link #coverageWrites}).
     */
    public void coverage(int[] mask, short[] fadeTimes) {
        core.upload(loaded, 0, ints(mask, mask.length));
        if (fadeTimes != null) {
            ByteBuffer b = MemoryUtil.memAlloc(fadeTimes.length * 2).order(ByteOrder.LITTLE_ENDIAN);
            try {
                for (short t : fadeTimes) b.putShort(t);
                b.flip();
                core.upload(fade, 0, b);
            } finally {
                MemoryUtil.memFree(b);
            }
        }
    }

    private static ByteBuffer ints(int[] v, int n) {
        return ints(v, 0, n);
    }

    private static ByteBuffer ints(int[] v, int from, int to) {
        ByteBuffer b = ByteBuffer.allocateDirect(Math.max(1, to - from) * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = from; i < to; i++) b.putInt(i < v.length ? v[i] : 0);
        b.flip();
        return b;
    }

    // ------------------------------------------------------------------------------------------------ uniforms

    private int slotNow() {
        return core.frameSlot() % frames;
    }

    /** One use of {@code prog}'s uniform block this frame: written, uploaded to its own element; returns the push constant. */
    private ByteBuffer use(String prog, java.util.function.Consumer<LodShaderSource.Writer> fill) {
        LodShaderSource.Program p = progs.get(prog);
        if (p.uniforms == null) return null;
        int maxUses = 32;
        GpuBuffer[] ub = uniformBufs.computeIfAbsent(prog, k -> {
            GpuBuffer[] a = new GpuBuffer[frames];
            for (int f = 0; f < frames; f++) {
                a[f] = own(core.createBuffer(OWNER, "uniforms " + prog + " " + f, (long) p.uniforms.stride * maxUses, GpuCore.STORAGE));
                if (a[f] == null) throw new IllegalStateException("Distant Terrain: " + core.lastRefusal());
            }
            return a;
        });
        int[] u = uses.computeIfAbsent(prog, k -> new int[1]);
        if (u[0] >= maxUses) throw new IllegalStateException(prog + ": more than " + maxUses + " uses in a frame");
        int ix = u[0]++;
        LodShaderSource.Writer w = p.uniforms.writer();
        fill.accept(w);
        ByteBuffer d = ByteBuffer.allocateDirect(p.uniforms.stride).order(ByteOrder.LITTLE_ENDIAN);
        d.put(w.data.array(), 0, p.uniforms.stride).flip();
        core.upload(ub[slotNow()], (long) ix * p.uniforms.stride, d);
        ByteBuffer push = ByteBuffer.allocateDirect(4).order(ByteOrder.LITTLE_ENDIAN);
        push.putInt(ix).flip();
        return push;
    }

    private GpuBuffer uniforms(String prog) {
        GpuBuffer[] ub = uniformBufs.get(prog);
        return ub[slotNow()];
    }

    private static VulkrowCompute.Binding r(GpuBuffer b) { return VulkrowCompute.Binding.read(b); }
    private static VulkrowCompute.Binding w(GpuBuffer b) { return VulkrowCompute.Binding.write(b); }
    private static VulkrowCompute.Binding rw(GpuBuffer b) { return VulkrowCompute.Binding.readWrite(b); }

    private VulkrowCompute.Binding[] with(String prog, VulkrowCompute.Binding... b) {
        if (progs.get(prog).uniforms == null) return b;
        VulkrowCompute.Binding[] o = Arrays.copyOf(b, b.length + 1);
        o[b.length] = r(uniforms(prog));
        return o;
    }

    private void dispatch(String prog, VulkrowCompute.Binding[] b, GpuTexture[] tex, ByteBuffer push, int x, int y) {
        core.dispatch(compute.get(prog), with(prog, b), tex == null ? new GpuTexture[0] : tex, push, x, y, 1);
    }

    private void clear(GpuBuffer b, int firstWord, int words) {
        ByteBuffer push = use("clear", w -> w.i("first", firstWord).i("count", words));
        dispatch("clear", new VulkrowCompute.Binding[]{rw(b)}, null, push, (words + 63) / 64, 1);
    }

    // ------------------------------------------------------------------------------------------------ prepare

    /** FrameStage.BEFORE_MAIN_PASS, before the residency client's frame: per-frame state, slots freed last frame. */
    public void beginFrame() {
        uses.clear();
        frameCount++;
        slots.beginFrame();
    }

    /** FrameStage.BEFORE_MAIN_PASS, after the residency client's frame (its uploads are recorded): section-table writes, meshing. */
    public void prepare() {
        long cpu0 = LodCpu.begin();
        try {
            if (laneHosted) laneMeshing = dev.elemore.vulkrow.frame.Rw.LOD && laneOff == null;
            if (!granted) {
                int pages = (int) (rung.quadBytes() / PAGE_BYTES);
                ByteBuffer push = use("grant", w -> w.i("first", 0).i("count", pages));
                dispatch("grant", new VulkrowCompute.Binding[]{rw(freeRing)}, null, push, 1, 1);
                granted = true;
            }
            if (materialHold > 0 && --materialHold == 0) { // the frames that read the old tables are done: rewrite them
                int[][] m = heldMaterials;
                heldMaterials = null;
                drawnEver = false;
                materials(m[0], m[1], m[2], m[3][0], m[3][1], true);
            }
            if (laneHosted) drainLaneLegacy(materialHold == 0); // review: work no lane frame took is applied the old way, never dropped
            int[] p = slots.takeWritePairs();
            int slot = slotNow();
            if (laneMeshing) { // the new path records this frame's streaming work on the async queue
                if (p.length / 2 > MAX_WRITE_PAIRS)
                    throw new IllegalStateException("more section-table writes in one frame (" + p.length / 2 + ") than the pairs buffer holds");
                dev.elemore.vulkrow.lod.frame.LodLaneSource.StreamWork pending = laneWork;
                if (pending.pairs().length + pending.jobs()[0] + pending.releases()[0] > 0) { // review #1: the lane has not taken the last
                    int[] m = Arrays.copyOf(pending.pairs(), pending.pairs().length + p.length); // frame's work: keep it, add the new pairs,
                    System.arraycopy(p, 0, m, pending.pairs().length, p.length);                 // take no new jobs / releases this frame
                    if (m.length / 2 > MAX_WRITE_PAIRS) throw new IllegalStateException("section-table writes pile up: the lane did not take its work");
                    laneWork = new dev.elemore.vulkrow.lod.frame.LodLaneSource.StreamWork(m, pending.jobs(), pending.releases());
                    return;
                }
                if (materialHold > 0) {
                    laneWork = new dev.elemore.vulkrow.lod.frame.LodLaneSource.StreamWork(p, new int[]{0}, new int[]{0});
                    if (laneTap != null) laneTap.accept(laneWork);
                    return;
                }
                int[] j = slots.takeJobs(Math.min(rung.jobs(), jobsCap));
                int[] rel = slots.takeReleases(MAX_RELEASES);
                lastJobs = j[0];
                meshedTotal += j[0];
                laneWork = new dev.elemore.vulkrow.lod.frame.LodLaneSource.StreamWork(p, j, rel);
                if (laneTap != null) laneTap.accept(laneWork);
                return;
            }
            if (materialHold > 0) { // the mesh pass reads the material tables too: no meshing while a rewrite waits
                if (laneTap != null) laneTap.accept(new dev.elemore.vulkrow.lod.frame.LodLaneSource.StreamWork(p, new int[]{0}, new int[]{0}));
                meshLegacy(p, null, null, slot);
                return;
            }
            int[] j = slots.takeJobs(Math.min(rung.jobs(), jobsCap));
            int[] rel = slots.takeReleases(MAX_RELEASES);
            if (laneTap != null) laneTap.accept(new dev.elemore.vulkrow.lod.frame.LodLaneSource.StreamWork(p, j, rel)); // offline oracle tap
            lastJobs = j[0];
            meshedTotal += j[0];
            meshLegacy(p, j, rel, slot);
        } finally {
            meshBacklog = slots.remeshQueued();
            LodCpu.end(LodCpu.PREPARE, cpu0);
        }
    }

    /**
     * The old path's in-frame meshing of one frame's work (section-table writes {@code p}; mesh jobs {@code j} and releases
     * {@code rel}, null: none). Also the legacy fallback of a hosted frame the lane did not take (its prepared work).
     */
    private void meshLegacy(int[] p, int[] j, int[] rel, int slot) {
        if (p.length > 0) {
            if (p.length / 2 > MAX_WRITE_PAIRS)
                throw new IllegalStateException("more section-table writes in one frame (" + p.length / 2 + ") than the pairs buffer holds");
            core.upload(pairs[slot], 0, ints(p, p.length));
            int count = p.length / 2;
            ByteBuffer push = use("scatter", w -> w.i("base", 0).i("count", count));
            core.profileBegin(OWNER, "scatter"); // prepare split into scatter / mesh / alloc / copy
            dispatch("scatter", new VulkrowCompute.Binding[]{rw(sections), r(pairs[slot])}, null, push, (count + 63) / 64, 1);
            core.profileEnd(OWNER);
        }
        if (j == null) return;
        if (j[0] > 0 || rel[0] > 0) {
            core.upload(jobs[slot], 0, ints(j, j.length));
            core.upload(releases[slot], 0, ints(rel, rel.length));
            if (j[0] > 0) {
                VulkrowCompute.Binding[] mb = new VulkrowCompute.Binding[6 + LodPrograms.VOXEL_CHUNKS - 1];
                mb[0] = r(chunkOrEmpty(0));
                mb[1] = r(sections);
                mb[2] = r(jobs[slot]);
                mb[3] = w(scratch);
                mb[4] = rw(counts);
                mb[5] = r(materials);
                for (int c = 1; c < LodPrograms.VOXEL_CHUNKS; c++) mb[5 + c] = r(chunkOrEmpty(c));
                core.profileBegin(OWNER, "mesh");
                dispatch("mesh", mb, null, null, j[0] * 6, 1);
                core.profileEnd(OWNER);
            }
            core.profileBegin(OWNER, "alloc");
            dispatch("alloc", new VulkrowCompute.Binding[]{rw(sections), rw(pageTable), rw(freeRing), r(jobs[slot]), rw(counts), r(releases[slot])}, null, null, 1, 1);
            core.profileEnd(OWNER);
            if (j[0] > 0) {
                core.profileBegin(OWNER, "copy");
                dispatch("copy", new VulkrowCompute.Binding[]{r(sections), r(pageTable), rw(quads), r(jobs[slot]), r(scratch), r(counts)}, null, null, j[0] * 6, 1);
                core.profileEnd(OWNER);
            }
        }
    }

    private GpuBuffer chunkOrEmpty(int i) {
        GpuBuffer b = chunks[i];
        return b != null && b.alive() ? b : emptyChunk;
    }

    // ------------------------------------------------------------------------------------------------ render

    /** the values of one frame's uniforms; mutable so the lane's per-frame calls reuse two instances (no allocation) */
    private static final class Frame {
        int bx, by, bz;
        float fx, fy, fz;
        Levels lv;
        Matrix4f viewProj, viewProjN;
        LodView v;

        Frame(int bx, int by, int bz, float fx, float fy, float fz, Levels lv, Matrix4f viewProj, Matrix4f viewProjN, LodView v) {
            set(bx, by, bz, fx, fy, fz, lv, viewProj, viewProjN, v);
        }

        Frame set(int bx, int by, int bz, float fx, float fy, float fz, Levels lv, Matrix4f viewProj, Matrix4f viewProjN, LodView v) {
            this.bx = bx;
            this.by = by;
            this.bz = bz;
            this.fx = fx;
            this.fy = fy;
            this.fz = fz;
            this.lv = lv;
            this.viewProj = viewProj;
            this.viewProjN = viewProjN;
            this.v = v;
            return this;
        }
    }

    // scratch of the lane's uniform calls (render thread; one call finishes with them before the next starts)
    private final Frame laneF = new Frame(0, 0, 0, 0, 0, 0, null, null, null, null), laneShadowF = new Frame(0, 0, 0, 0, 0, 0, null, null, null, null);
    private final Matrix4f laneVp = new Matrix4f(), laneVpn = new Matrix4f(), laneProj = new Matrix4f(), laneLight = new Matrix4f();
    private final Vector4f lanePlane = new Vector4f();

    /** the memory-pressure window step in force (1 = none, 2 = full-detail window halved); set by {@link LodDriver} from the client each frame. */
    public volatile int pressureDiv = 1;

    /**
     * The levels this rung draws: at most {@code rung.levels}, the full-detail window divided by {@code rung.detailDiv} and by
     * the pressure step ({@link #pressureDiv}). The residency planner gets the same windows, so draw and residency agree.
     */
    public Levels effective(Levels lv) {
        int p = pressureDiv;
        Levels[] memo = effMemo;
        if (memo != null && memo[0] == lv && effDiv == p) return memo[1]; // one instance per input: the planner replans on identity
        Levels l = Levels.drawn(lv, rung.detailDiv(), rung.levels(), p); // the one shared windows function
        effMemo = new Levels[]{lv, l};
        effDiv = p;
        return l;
    }

    private volatile Levels[] effMemo;
    private volatile int effDiv;

    /** Window-sized targets (Vulkrow refits them to the phase: render size in the world phase); the Hi-Z buffer follows their size. */
    private void ensureTargets() {
        refused = false; // per call: an earlier own(null) elsewhere must not fail every later frame
        if (lodColor == null) {
            lodColor = own(core.createTarget(OWNER, "lod colour", VulkrowTargets.Format.RGBA8, 0, 0, 1));
            lodDepth = own(core.createTarget(OWNER, "lod depth", VulkrowTargets.Format.DEPTH32F, 0, 0, 1));
            depthCopy = own(core.createTarget(OWNER, "main depth copy", VulkrowTargets.Format.DEPTH32F, 0, 0, 1));
            if (lodColor == null || lodDepth == null || depthCopy == null) {
                refused = true;
                return;
            }
        }
        if (hiz != null && lodColor.width() == fbW && lodColor.height() == fbH) return;
        if (hiz != null) {
            hiz.close();
            owned.remove(hiz);
            hiz = null;
        }
        fbW = lodColor.width();
        fbH = lodColor.height();
        hizLevels = Math.min(16, 32 - Integer.numberOfLeadingZeros(Math.max(fbW, fbH)));
        hizDim = new int[hizLevels][4];
        long texels = 0;
        for (int l = 0; l < hizLevels; l++) {
            hizDim[l][0] = Math.max(1, fbW >> l);
            hizDim[l][1] = Math.max(1, fbH >> l);
            hizDim[l][2] = (int) texels;
            texels += (long) hizDim[l][0] * hizDim[l][1];
        }
        hiz = own(core.createBuffer(OWNER, "hi-z", texels * 4, GpuCore.STORAGE));
    }

    /**
     * where the LOD image goes. NOW: composited under the main image at the end of {@link #render} (no shader pack);
     * PACK: not composited, the pack's LOD programs draw this frame's lists ({@link #packLists}); LATE: composited by
     * {@link #compositeLate} after a pack without LOD programs presented its picture.
     */
    public enum Composite { NOW, PACK, LATE }

    private Composite compositeMode = Composite.NOW;
    private Frame lastFrame;
    private LodView lastView;
    private long listsFrame = -1;

    public void compositeMode(Composite c) {
        compositeMode = c;
    }

    public Composite compositeMode() {
        return compositeMode;
    }

    /** AFTER_OPAQUE_TERRAIN (a world frame stage). Ends with the composite under the main image (unless a pack takes it). */
    public void render(LodView v) {
        long cpu0 = LodCpu.begin();
        try {
            render0(v);
        } finally {
            LodCpu.end(LodCpu.RENDER, cpu0);
        }
    }

    private void render0(LodView v) {
        if (materialHold > 0) { // a full material rewrite is waiting for the in-flight frames that read the old tables
            framesHeld++;
            return;
        }
        drawnEver = true;
        Levels lv = effective(v.levels());
        int bx = (int) Math.floor(v.camX()), by = (int) Math.floor(v.camY()), bz = (int) Math.floor(v.camZ());
        float fx = (float) (v.camX() - bx), fy = (float) (v.camY() - by), fz = (float) (v.camZ() - bz);
        Matrix4f proj = new Matrix4f(v.projection());
        proj.m02(0).m12(0).m22(0).m32(LOD_NEAR); // reversed, infinite: depth = near / distance
        Frame f = new Frame(bx, by, bz, fx, fy, fz, lv, new Matrix4f(proj).mul(v.view()), new Matrix4f(v.projection()).mul(v.view()), v);
        if (laneMeshing && laneHosted) {
            String why = laneFrameRefused(v);
            if (why == null && renderLane(v)) {
                lastFrame = f;
                lastView = v;
                listsFrame = frameCount;
                laneListsFrame = frameCount;
                laneFrames++;
                return; // PRIVATE: composited by the lane; PACK: the pack draws the lane's lists (packLists)
            }
            laneLegacyFrames++;
        }
        ensureComposite();
        core.runOutsideMainPass(() -> {
            if (laneHosted) drainLaneLegacy(true); // a hosted frame the lane did not take: its prepared stream work the old way
            core.fitPhase(lodColor); // render size in the world phase (render scale / FSR)
            core.fitPhase(lodDepth);
            core.fitPhase(depthCopy);
            ensureTargets(); // after a resize / refit: the Hi-Z buffer follows the targets' new size
            if (refused || hiz == null) throw new IllegalStateException("Distant Terrain: Hi-Z buffer refused after a resize: " + core.lastRefusal());
            applyCoverage();
            if (!dummyCleared) {
                core.beginRendering(dummy, null, true, new float[]{0, 0, 0, 0}, 0f);
                core.endRendering();
                dummyCleared = true;
            }
            core.profileBegin(OWNER, "depth copy"); // the copy, the colour clear and the prefill have their own scopes
            core.mainDepthCopy(depthCopy);
            core.profileEnd(OWNER);
            LodProfile.begin(LodProfile.CULL); // the coarse passes (owner "lod"); the fine ones below are this renderer's
            core.profileBegin(OWNER, "cull A");
            cullPass(f, 0, opaqueA, discardA, false);
            core.profileEnd(OWNER);
            LodProfile.end();
            LodProfile.begin(LodProfile.DRAW);
            if (compositeMode != Composite.PACK || packColour) { // PACK: nothing reads LOD colour (the pack shades the lists itself)
                core.profileBegin(OWNER, "clear");
                core.beginRendering(lodColor, null, true, new float[]{0, 0, 0, 0}, 0f); // colour clear
                core.endRendering();
                core.profileEnd(OWNER);
            }
            core.profileBegin(OWNER, "prefill");
            ByteBuffer fill = v.prefill() ? use("depthFill", w -> w.f("realNearFar", V_NEAR, V_FAR).i("reversed", 1).i("worldRev", WORLD_REV()).f("lodNear", LOD_NEAR)
                    .f("lodNearFar", LOD_NEAR, 1e6f).f("slack", 1f)) : null;
            // depth clear (0 = nothing, reversed) + prefill: a depth-only pass
            // the private LOD depth is REVERSED on every launch (lodNear / dist), cleared to its far value
            float lodFar = dev.elemore.vulkrow.frame.DepthConvention.REVERSED.clearValue();
            if (v.prefill()) core.beginRendering(null, lodDepth, true, null, lodFar, uniforms("depthFill"));
            else core.beginRendering(null, lodDepth, true, null, lodFar);
            if (v.prefill()) core.draw(depthFill, with("depthFill"), new GpuTexture[]{depthCopy}, fill, 3, 1);
            core.endRendering();
            core.profileEnd(OWNER);
            core.profileBegin(OWNER, "draw A");
            drawOpaque(f, opaqueA, discardA, false);
            core.profileEnd(OWNER);
            core.profileBegin(OWNER, "hiz");
            buildPyramid();
            core.profileEnd(OWNER);
            core.profileBegin(OWNER, "cull B");
            cullPass(f, 1, opaqueB, discardB, true);
            core.dispatch(compute.get("tsort"), new VulkrowCompute.Binding[]{r(trans), r(transKeys), w(transSorted)}, new GpuTexture[0], null, 1, 1, 1);
            core.profileEnd(OWNER);
            core.profileBegin(OWNER, "draw B");
            drawOpaque(f, opaqueB, discardB, true);
            core.profileEnd(OWNER);
            LodProfile.end();
        });
        lastFrame = f;
        lastView = v;
        listsFrame = frameCount;
        if (compositeMode != Composite.NOW) return; // the pack draws the lists, or the composite waits for the pack's picture
        compositeNow(f, v);
    }

    /**
     * the composite of the last {@link #render} under the main image now (a pack without LOD programs presented its
     * picture and copied its depth into the main depth): the main depth is copied again first.
     */
    public void compositeLate() {
        if (lastFrame == null || listsFrame != frameCount) return;
        long cpu0 = LodCpu.begin();
        core.runOutsideMainPass(() -> {
            core.profileBegin(OWNER, "depth copy 2"); // the late composite's own copy of the pack's depth
            core.mainDepthCopy(depthCopy);
            core.profileEnd(OWNER);
        });
        compositeNow(lastFrame, lastView);
        LodCpu.end(LodCpu.LATE, cpu0);
    }

    private void compositeNow(Frame f, LodView v) {
        long cpu0 = LodCpu.begin();
        try {
            compositeNow0(f, v);
        } finally {
            LodCpu.end(LodCpu.COMPOSITE, cpu0);
        }
    }

    private void compositeNow0(Frame f, LodView v) {
        LodProfile.begin(LodProfile.COMPOSITE);
        core.profileBegin(OWNER, "composite");
        ByteBuffer push = use("composite", w -> {
            w.f("lodNear", LOD_NEAR).f("vNear", V_NEAR).f("vFar", V_FAR).i("worldRev", WORLD_REV()).f("fogColorLit", v.fogColor()[0], v.fogColor()[1], v.fogColor()[2])
                    .i("showDiff", 0).mat4("invViewProj", new Matrix4f(f.viewProjN).invert().get(new float[16]))
                    .i("tempestOn", scene.curtains() && scene.weatherLive() ? 1 : 0)
                    .i("tempestCamBlock", f.bx, f.by, f.bz).f("tempestCamFrac", f.fx, f.fy, f.fz);
            Vector3f fwd = new Matrix4f(v.view()).invert().transformDirection(new Vector3f(0, 0, -1)).normalize();
            w.f("viewForward", fwd.x, fwd.y, fwd.z);
        });
        core.beginRendering(core.mainColor(), core.mainDepth(), false, null, 1f, uniforms("composite"));
        LodScene sc = scene;
        boolean cx = sc.curtains() && sc.weatherLive();
        core.draw(composite, with("composite"), new GpuTexture[]{lodColor, lodDepth, depthCopy, cx ? sc.tempestGround() : dummy,
                cx ? sc.tempestData() : dummy, dummy}, push, 3, 1);
        core.endRendering();
        core.profileEnd(OWNER);
        LodProfile.end();
    }

    /** this frame's lists for a pack's LOD programs, null before the first render of this frame. Render thread. */
    private dev.elemore.vulkrow.shaderpack.runtime.PackLod packCache;
    private long packCacheFrame = -1;

    public dev.elemore.vulkrow.shaderpack.runtime.PackLod packLists() {
        if (lastFrame == null || listsFrame != frameCount) return null;
        if (laneListsFrame == frameCount && laneGame != null) return laneGame.packLists(); // the lane's compacted lists
        if (packCacheFrame == listsFrame) return packCache; // the executor asks once per LOD pass
        packCacheFrame = listsFrame;
        return packCache = buildPackLists();
    }

    private dev.elemore.vulkrow.shaderpack.runtime.PackLod buildPackLists() {
        java.util.Map<Integer, Long> b = new java.util.HashMap<>();
        GpuBuffer[] src = {sections, pageTable, quads, materials, biomes, faces, loaded, fade};
        int[] at = {21, 22, 23, 24, 25, 26, 27, 28}; // shaderpack.LodPull bindings (the Vista contract numbers, coverage 27/28)
        for (int i = 0; i < src.length; i++) b.put(at[i], core.vkBuffer(src[i]));
        boolean count = core.supportsDrawIndirectCount(); // T-B: prepareIndirectCount zero-tailed the lists, draw them whole
        int regions = lastFrame.lv.count() * BUCKETS;
        java.util.List<dev.elemore.vulkrow.shaderpack.runtime.PackLod.DrawList> opaque = new java.util.ArrayList<>();
        for (GpuBuffer[] phase : new GpuBuffer[][]{{opaqueA, discardA}, {opaqueB, discardB}})
            for (int r = 0; r < regions; r++)
                for (int k = 0; k < 2; k++) {
                    long list = core.vkBuffer(phase[k]);
                    opaque.add(new dev.elemore.vulkrow.shaderpack.runtime.PackLod.DrawList(list, REGIONS * 4L + (long) r * rung.region() * 20,
                            count ? list : 0L, r * 4L, rung.region(), 20, k == 0));
                }
        long ws = core.vkBuffer(transSorted);
        java.util.List<dev.elemore.vulkrow.shaderpack.runtime.PackLod.DrawList> water = java.util.List.of(
                new dev.elemore.vulkrow.shaderpack.runtime.PackLod.DrawList(ws, 16, count ? ws : 0L, 0, rung.slots(), 20, false));
        long idx = core.vkBuffer(index);
        return new dev.elemore.vulkrow.shaderpack.runtime.PackLod() {
            @Override public java.util.Map<Integer, Long> buffers() { return b; }
            @Override public long indexBuffer() { return idx; }
            @Override public java.util.List<DrawList> opaque() { return opaque; }
            @Override public java.util.List<DrawList> water() { return water; }
        };
    }

    /** the LOD frame values a pack reads (dh* / vista* / the pull's camera), from the last render's levels and clock */
    public dev.elemore.vulkrow.shaderpack.runtime.PackLod.Frame packFrame(double[] cam, double[] projection, double[] previous, double realNear, double realFar) {
        LodView v = lastView;
        if (v == null) return null;
        Levels lv = effective(v.levels());
        int rdChunks = v.renderDistanceBlocks() / 16;
        float far = lv.distance() * 1.5f + 1024f;
        int cx = (int) Math.floor(cam[0]), cz = (int) Math.floor(cam[2]);
        return new dev.elemore.vulkrow.shaderpack.runtime.PackLod.Frame(cam[0], cam[1], cam[2], minY, PACK_NEAR, far, lv.distance(), projection, previous,
                lv.start(), lv.end(), lv.count(), lv.band(), Math.min(127, rdChunks + 2), cx >> 4, cz >> 4,
                dev.elemore.vulkrow.chunk.SectionDistance.lodRealRadius(v.renderDistanceBlocks()),
                fadeNow, fadeMs, realNear, realFar);
    }

    /** the near plane of the LOD projection a pack draws with (Vista's vistaNearPlane) */
    static final float PACK_NEAR = 16f;

    private void frameUniforms(LodShaderSource.Writer w, Frame f) {
        w.i("camBlock", f.bx, f.by, f.bz).f("camFrac", f.fx, f.fy, f.fz).i("minY", minY);
        for (int i = 0; i < f.lv.start().length; i++) w.fAt("levelStart", i, f.lv.start()[i]).fAt("levelEnd", i, f.lv.end()[i]);
        w.i("levelCount", f.lv.count()).f("band", f.lv.band()).i("lodFallback", fallbackOn() ? 1 : 0);
        // landmark squares, camera-relative (docs section 14); only meaningful when level 3 exists
        List<int[]> pins = f.lv.count() > 3 ? scene.pins() : List.of();
        int n = Math.min(pins.size(), LodScene.MAX_PINS);
        double ox = f.bx + (double) f.fx, oz = f.bz + (double) f.fz;
        for (int i = 0; i < n; i++) {
            int[] r = pins.get(i);
            w.fAt("pinRects", i, (float) (r[0] - ox), (float) (r[1] - oz), (float) (r[2] - ox), (float) (r[3] - oz));
        }
        w.i("pinCount", n);
    }

    private void coverageUniforms(LodShaderSource.Writer w, Frame f) {
        int rdChunks = f.v.renderDistanceBlocks() / 16;
        w.i("loadedRadius", Math.min(127, rdChunks + 2)).i("camChunk", f.bx >> 4, f.bz >> 4).f("realRadius", dev.elemore.vulkrow.chunk.SectionDistance.lodRealRadius(f.v.renderDistanceBlocks())) // the near terrain's radius
                .i("fadeNow", fadeNow).f("fadeMs", fadeMs);
    }

    /** phase 0 (A), 1 (B: Hi-Z test, unless {@link LodView#occlusion} is off), 2 (reference: everything that passes range/coverage/frustum). */
    private void cullPass(Frame f, int phase, GpuBuffer opaqueOut, GpuBuffer discardOut, boolean clearTrans) {
        clear(opaqueOut, 0, REGIONS);
        clear(discardOut, 0, REGIONS);
        if (clearTrans) clear(trans, 0, 4);
        boolean noOcclusion = !f.v.occlusion();
        ByteBuffer push = use("cull", w -> {
            frameUniforms(w, f);
            coverageUniforms(w, f);
            w.i("slotCount", slots.highSlot()).i("phase", phase).i("debugMode", noOcclusion ? 32 : 0);
            Vector4f p = new Vector4f();
            for (int i = 0; i < 4; i++) {
                f.viewProjN.frustumPlane(i, p);
                w.fAt("planes", i, p.x, p.y, p.z, p.w);
            }
            w.fAt("planes", 4, 0, 0, 0, 1).fAt("planes", 5, 0, 0, 0, 1);
            w.mat4("viewProjN", f.viewProjN);
            w.i("hizLevels", hizLevels).f("screen", fbW, fbH);
            for (int l = 0; l < hizLevels; l++) w.iAt("hizDim", l, hizDim[l][0], hizDim[l][1], hizDim[l][2], 0);
        });
        int groups = Math.max(1, (slots.highSlot() + 63) / 64);
        dispatch("cull", new VulkrowCompute.Binding[]{rw(sections), rw(opaqueOut), rw(trans), w(transKeys), rw(discardOut), r(loaded), r(fade), r(hiz)},
                null, push, groups, 1);
    }

    private ByteBuffer lodUse(String prog, Frame f, float alpha) {
        LodView v = f.v;
        return use(prog, w -> {
            frameUniforms(w, f);
            coverageUniforms(w, f);
            w.mat4("viewProj", f.viewProj).f("vtime", v.timeSeconds() % 3600f).f("motion", v.motion() ? 1f : 0f)
                    .f("brightness", v.brightness()).f("saturation", v.saturation()).i("nightLights", v.nightLights() ? 1 : 0).i("debugLevels", debugLevels ? 1 : 0)
                    .f("fogStart", v.fogStart()).f("fogEnd", v.fogEnd()).f("fogColor", v.fogColor()).i("fogShape", v.fogShape())
                    .f("alpha", alpha).i("ditherFrame", ditherFrame).f("mipBias", mipBias).i("tempestOn", scene.weather() && scene.weatherLive() ? 1 : 0)
                    .i("tempestCamBlock", f.bx, f.by, f.bz).f("tempestCamFrac", f.fx, f.fy, f.fz);
        });
    }

    private GpuTexture[] lodTextures() {
        LodScene sc = scene;
        boolean wx = sc.weather() && sc.weatherLive();
        return new GpuTexture[]{wx ? sc.tempestGround() : dummy, wx ? sc.tempestData() : dummy, core.externalTexture(GpuCore.BLOCK_ATLAS),
                core.externalTexture(GpuCore.LIGHTMAP)};
    }

    private VulkrowCompute.Binding[] lodBindings(String prog) {
        return with(prog, r(sections), r(pageTable), r(quads), r(materials), r(biomes), r(faces), r(loaded), r(fade));
    }

    /** Level by level, nearest bucket first: early-Z list then the discard list per region; B adds the sorted water. */
    private void drawOpaque(Frame f, GpuBuffer cmds, GpuBuffer discardCmds, boolean withWater) {
        long cpu0 = LodCpu.begin();
        try {
            drawOpaque0(f, cmds, discardCmds, withWater);
        } finally {
            LodCpu.end(LodCpu.DRAW_OPAQUE, cpu0);
        }
    }

    private void drawOpaque0(Frame f, GpuBuffer cmds, GpuBuffer discardCmds, boolean withWater) {
        int regions = f.lv.count() * BUCKETS;
        for (int r = 0; r < regions; r++) {
            core.prepareIndirectCount(cmds, REGIONS * 4L + (long) r * rung.region() * 20, cmds, r * 4L, rung.region(), 20);
            core.prepareIndirectCount(discardCmds, REGIONS * 4L + (long) r * rung.region() * 20, discardCmds, r * 4L, rung.region(), 20);
        }
        if (withWater) core.prepareIndirectCount(transSorted, 16, transSorted, 0, rung.slots(), 20);
        ByteBuffer pe = lodUse("lodEarly", f, 1f), pd = lodUse("lod", f, 1f), pw = withWater ? lodUse("lod", f, 0.78f) : null;
        int figs = withWater ? uploadFigures(f) : 0; // drawn in draw B's pass, before the water blends over them
        ByteBuffer pf = figs > 0 ? figureUse(f) : null;
        List<GpuBuffer> reads = new ArrayList<>(List.of(sections, pageTable, quads, materials, biomes, faces, loaded, fade,
                uniforms("lodEarly"), uniforms("lod"), cmds, discardCmds, transSorted, index));
        if (figs > 0) {
            reads.add(figureBufs[slotNow()]);
            reads.add(uniforms("figure"));
        }
        boolean depthOnly = compositeMode == Composite.PACK && !packColour; // same geometry, same discards, same depth; no colour
        core.beginRendering(depthOnly ? null : lodColor, lodDepth, false, null, 0f, reads.toArray(new GpuBuffer[0]));
        GpuTexture[] tex = lodTextures();
        IndirectPipelineHandle pipeEarly = depthOnly ? lodEarlyDepthOnly : lodEarly, pipeLod = depthOnly ? lodDepthOnly : lod;
        for (int r = 0; r < regions; r++) {
            long off = REGIONS * 4L + (long) r * rung.region() * 20;
            core.multiDrawIndirectCount(pipeEarly, lodBindings("lodEarly"), tex, pe, index, true, cmds, off, cmds, r * 4L, rung.region(), 20);
            core.multiDrawIndirectCount(pipeLod, lodBindings("lod"), tex, pd, index, true, discardCmds, off, discardCmds, r * 4L, rung.region(), 20);
        }
        if (depthOnly) depthOnlyDraws += 2L * regions; else colourDraws += 2L * regions;
        if (figs > 0) {
            LodScene sc = scene;
            boolean wx = sc.weather() && sc.weatherLive();
            core.draw(depthOnly ? figureDepthOnly : figure, with("figure", r(figureBufs[slotNow()])),
                    new GpuTexture[]{wx ? sc.tempestGround() : dummy, wx ? sc.tempestData() : dummy, core.externalTexture(GpuCore.LIGHTMAP)},
                    pf, 6 * 36, figs);
            if (depthOnly) depthOnlyDraws++; else colourDraws++;
        }
        if (withWater && !depthOnly) { // water writes no depth: the pack draws it itself
            core.multiDrawIndirectCount(water, lodBindings("lod"), tex, pw, index, true, transSorted, 16, transSorted, 0, rung.slots(), 20);
            colourDraws++;
        }
        core.endRendering();
    }

    // ------------------------------------------------------------------------------------------------ shadows

    private IndirectPipelineHandle shadowEarly, shadowDiscard;
    private VulkrowTargets.Format shadowFormat;

    /**
     * this frame's LODs into a shadow cascade, depth only, standard depth (LESS, the
     * cascade cleared to 1 by its owner), {@code lightViewProj} = camera-relative world to the cascade's clip. A cull pass
     * with the light box's side planes (phase 2: no Hi-Z, the same range and coverage rules, into the reference lists),
     * then the opaque lists as in draw A. Only after {@link #render} drew this frame. Returns false when nothing was drawn.
     */
    public boolean renderShadow(float[] lightViewProj, RenderTargetHandle target, VulkrowTargets.Format format) {
        if (lastFrame == null || listsFrame != frameCount || materialHold > 0) return false;
        if (shadowFormat != format) {
            shadowEarly = drawPipe("lodEarlyDepth", null, format, VK_COMPARE_OP_LESS, true, VulkrowTargets.Blend.NONE);
            shadowDiscard = drawPipe("lodDepth", null, format, VK_COMPARE_OP_LESS, true, VulkrowTargets.Blend.NONE);
            shadowFormat = format;
        }
        Frame lf = lastFrame;
        Matrix4f m = new Matrix4f().set(lightViewProj);
        Frame f = new Frame(lf.bx, lf.by, lf.bz, lf.fx, lf.fy, lf.fz, lf.lv, m, m, lf.v);
        core.runOutsideMainPass(() -> {
            core.profileBegin(OWNER, "shadow");
            cullPass(f, 2, refOpaque, refDiscard, false);
            int regions = f.lv.count() * BUCKETS;
            for (int r = 0; r < regions; r++) {
                core.prepareIndirectCount(refOpaque, REGIONS * 4L + (long) r * rung.region() * 20, refOpaque, r * 4L, rung.region(), 20);
                core.prepareIndirectCount(refDiscard, REGIONS * 4L + (long) r * rung.region() * 20, refDiscard, r * 4L, rung.region(), 20);
            }
            ByteBuffer pe = lodUse("lodEarly", f, 1f), pd = lodUse("lod", f, 1f);
            core.beginRendering(null, target, false, null, 1f, sections, pageTable, quads, materials, biomes, faces, loaded, fade,
                    uniforms("lodEarly"), uniforms("lod"), refOpaque, refDiscard, index);
            GpuTexture[] tex = lodTextures();
            for (int r = 0; r < regions; r++) {
                long off = REGIONS * 4L + (long) r * rung.region() * 20;
                core.multiDrawIndirectCount(shadowEarly, lodBindings("lodEarly"), tex, pe, index, true, refOpaque, off, refOpaque, r * 4L, rung.region(), 20);
                core.multiDrawIndirectCount(shadowDiscard, lodBindings("lod"), tex, pd, index, true, refDiscard, off, refDiscard, r * 4L, rung.region(), 20);
            }
            depthOnlyDraws += 2L * regions;
            core.endRendering();
            core.profileEnd(OWNER);
        });
        return true;
    }

    /** Writes this frame's far figures into the frame slot's instance buffer; returns how many (0: none, no draw). */
    private int uploadFigures(Frame f) {
        figuresDrawn = 0;
        LodScene.FigureSource src = scene.figures();
        if (src == null) return 0;
        ByteBuffer d = ByteBuffer.allocateDirect(LodScene.FigureSource.MAX * LodScene.FigureSource.STRIDE).order(ByteOrder.LITTLE_ENDIAN);
        // one pixel covers 2 / (m11 * height) blocks per block of distance (the jittered projection is the one drawn with)
        int n = src.build(d, f.bx + (double) f.fx, f.by + (double) f.fy, f.bz + (double) f.fz,
                2f / (f.v.projection().m11() * Math.max(1, fbH)));
        if (n <= 0) return 0;
        d.limit(n * LodScene.FigureSource.STRIDE).position(0);
        core.upload(figureBufs[slotNow()], 0, d);
        return figuresDrawn = n;
    }

    private ByteBuffer figureUse(Frame f) {
        LodView v = f.v;
        LodScene sc = scene;
        return use("figure", w -> w.mat4("viewProj", f.viewProj)
                .f("fogStart", v.fogStart()).f("fogEnd", v.fogEnd()).f("fogColor", v.fogColor()).i("fogShape", v.fogShape())
                .i("tempestOn", sc.weather() && sc.weatherLive() ? 1 : 0)
                .i("tempestCamBlock", f.bx, f.by, f.bz).f("tempestCamFrac", f.fx, f.fy, f.fz));
    }

    private void buildPyramid() {
        ByteBuffer pb = use("hizBase", w -> w.f("lodNear", LOD_NEAR).f("vNear", V_NEAR).f("vFar", V_FAR).i("worldRev", WORLD_REV()).i("size", fbW, fbH));
        dispatch("hizBase", new VulkrowCompute.Binding[]{w(hiz)}, new GpuTexture[]{lodDepth, depthCopy}, pb, (fbW + 15) / 16, (fbH + 15) / 16);
        for (int l = 1; l < hizLevels; l++) {
            int[] s = hizDim[l - 1], d = hizDim[l];
            ByteBuffer p = use("hizDown", w -> w.i("srcSize", s[0], s[1]).i("dstSize", d[0], d[1]).i("srcBase", s[2]).i("dstBase", d[2]));
            dispatch("hizDown", new VulkrowCompute.Binding[]{rw(hiz)}, null, p, (d[0] + 15) / 16, (d[1] + 15) / 16);
        }
    }

    // ------------------------------------------------------------------------------------------------ checks (offline)

    /** The reference lists of a cull test: phase 2 (no occlusion, every candidate), into refOpaque / refDiscard. */
    public void referenceCull(LodView v) {
        Levels lv = effective(v.levels());
        int bx = (int) Math.floor(v.camX()), by = (int) Math.floor(v.camY()), bz = (int) Math.floor(v.camZ());
        Frame f = new Frame(bx, by, bz, (float) (v.camX() - bx), (float) (v.camY() - by), (float) (v.camZ() - bz), lv,
                new Matrix4f(v.projection()).mul(v.view()), new Matrix4f(v.projection()).mul(v.view()), v);
        core.runOutsideMainPass(() -> cullPass(f, 2, refOpaque, refDiscard, true));
    }

    // ------------------------------------------------------------------------------------------------ source

    /**
     * this renderer as the data layer of the new frame-graph path ({@code lod.frame.LodLaneVk}): its buffers by
     * raw handle and the same uniform values the old path writes. Read-only; the old path is unchanged (the oracle).
     */
    /**
     * why the lane cannot take this frame (null: it can). The legacy path draws what the lane has not ported:
     * Tempest weather curtains (the old composite), a pack without LOD programs (LATE), a pack that wants LOD colour, the
     * level tint debug view. Far figures are the lane's own now (draw B, {@code figures} of the
     * source). The old refusal also starved the figures: a lane frame never built them, so once {@code visible()} was empty
     * the lane kept every later frame and a far player who came into view was never drawn (nor its packets drained).
     */
    private String laneFrameRefused(LodView v) {
        if (compositeMode == Composite.LATE) return "late composite";
        if (compositeMode == Composite.PACK && packColour) return "pack LOD colour";
        if (debugLevels) return "debug levels";
        LodScene sc = scene;
        if (sc.curtains() && sc.weatherLive()) return "weather curtains";
        return null;
    }

    /** records this frame through the lane (true) or leaves it to the legacy path (false, nothing recorded) */
    private boolean renderLane(LodView v) {
        if (laneGame == null) laneGame = new LodLaneGame(core, why -> laneOff = why);
        if (laneSrc == null) laneSrc = laneSource();
        LodScene sc = scene;
        boolean wx = sc.weather() && sc.weatherLive();
        drawnEver = true;
        return laneGame.frame(laneSrc, v, compositeMode == Composite.PACK, wx ? sc.tempestGround() : null, wx ? sc.tempestData() : null);
    }

    public dev.elemore.vulkrow.lod.frame.LodLaneSource laneSource() {
        return new dev.elemore.vulkrow.lod.frame.LodLaneSource() {
            @Override public long buffer(String name) { return core.vkBuffer(laneBuffer(name)); }
            @Override public long bytes(String name) { return laneBuffer(name).bytes(); }
            @Override public int region() { return rung.region(); }
            @Override public int slots() { return rung.slots(); }
            @Override public int highSlot() { return slots.highSlot(); }
            @Override public int regionsInUse(LodView v) { return effective(v.levels()).count() * BUCKETS; }
            @Override public int jobsMax() { return rung.jobs(); }
            @Override public int releasesMax() { return MAX_RELEASES; }
            @Override public int pairsMax() { return MAX_WRITE_PAIRS; }

            @Override
            public StreamWork streamWork() {
                StreamWork w = laneWork;
                laneWork = StreamWork.NONE;
                int[][] cov = takeCoverage(); // the old path applies these in render(); the lane path in its scatter pass
                return cov[0].length + cov[1].length == 0 ? w : w.withCoverage(cov[0], cov[1]);
            }

            @Override public int coveragePairsMax() { return COVERAGE_PAIRS; }

            @Override
            public void giveBack(StreamWork w) {
                laneGiveBack = w;
            }

            @Override
            public void shadowCullUniforms(LodShaderSource.Writer w, LodView v, Matrix4f lightViewProj) {
                Frame f = laneShadowFrame(v, lightViewProj);
                frameUniforms(w, f);
                coverageUniforms(w, f);
                w.i("slotCount", slots.highSlot()).i("phase", 2).i("debugMode", v.occlusion() ? 0 : 32);
                Vector4f p = lanePlane;
                for (int i = 0; i < 4; i++) {
                    f.viewProjN.frustumPlane(i, p);
                    w.fAt("planes", i, p.x, p.y, p.z, p.w);
                }
                w.fAt("planes", 4, 0, 0, 0, 1).fAt("planes", 5, 0, 0, 0, 1);
                w.mat4("viewProjN", f.viewProjN);
            }

            @Override
            public void shadowDrawUniforms(LodShaderSource.Writer w, LodView v, Matrix4f lightViewProj) {
                Frame f = laneShadowFrame(v, lightViewProj);
                frameUniforms(w, f);
                coverageUniforms(w, f);
                w.mat4("viewProj", f.viewProj).f("vtime", v.timeSeconds() % 3600f).f("motion", v.motion() ? 1f : 0f)
                        .f("brightness", v.brightness()).f("saturation", v.saturation()).i("nightLights", v.nightLights() ? 1 : 0).i("debugLevels", debugLevels ? 1 : 0)
                        .f("fogStart", v.fogStart()).f("fogEnd", v.fogEnd()).f("fogColor", v.fogColor()).i("fogShape", v.fogShape())
                        .f("alpha", 1f).i("ditherFrame", ditherFrame).f("mipBias", mipBias).i("tempestOn", scene.weather() && scene.weatherLive() ? 1 : 0)
                        .i("tempestCamBlock", f.bx, f.by, f.bz).f("tempestCamFrac", f.fx, f.fy, f.fz);
            }

            @Override
            public void cullUniforms(LodShaderSource.Writer w, LodView v, int phase, int levels, int screenW, int screenH, int[][] dims) {
                Frame f = laneFrame(v, laneProj.set(v.projection()));
                frameUniforms(w, f);
                coverageUniforms(w, f);
                w.i("slotCount", slots.highSlot()).i("phase", phase).i("debugMode", v.occlusion() ? 0 : 32);
                Vector4f p = lanePlane;
                for (int i = 0; i < 4; i++) {
                    f.viewProjN.frustumPlane(i, p);
                    w.fAt("planes", i, p.x, p.y, p.z, p.w);
                }
                w.fAt("planes", 4, 0, 0, 0, 1).fAt("planes", 5, 0, 0, 0, 1);
                w.mat4("viewProjN", f.viewProjN);
                w.i("hizLevels", levels).f("screen", screenW, screenH);
                for (int l = 0; l < dims.length; l++) w.iAt("hizDim", l, dims[l][0], dims[l][1], dims[l][2], 0);
            }

            @Override
            public int figures(ByteBuffer out, LodView v, int screenHeight) {
                LodScene.FigureSource s = scene.figures();
                if (s == null) return figuresDrawn = 0;
                // the old uploadFigures' arguments: the frame's camera as block + float fraction, the pixel footprint of the drawn projection
                int bx = (int) Math.floor(v.camX()), by = (int) Math.floor(v.camY()), bz = (int) Math.floor(v.camZ());
                int n = s.build(out, bx + (double) (float) (v.camX() - bx), by + (double) (float) (v.camY() - by), bz + (double) (float) (v.camZ() - bz),
                        2f / (v.projection().m11() * Math.max(1, screenHeight)));
                return figuresDrawn = Math.max(0, n);
            }

            @Override
            public void figureUniforms(LodShaderSource.Writer w, LodView v, Matrix4f reversedProj) {
                Frame f = laneFrame(v, reversedProj);
                LodScene sc = scene;
                w.mat4("viewProj", f.viewProj).f("fogStart", v.fogStart()).f("fogEnd", v.fogEnd()).f("fogColor", v.fogColor()).i("fogShape", v.fogShape())
                        .i("tempestOn", sc.weather() && sc.weatherLive() ? 1 : 0)
                        .i("tempestCamBlock", f.bx, f.by, f.bz).f("tempestCamFrac", f.fx, f.fy, f.fz);
            }

            @Override
            public void drawUniforms(LodShaderSource.Writer w, LodView v, Matrix4f reversedProj, float alpha) {
                Frame f = laneFrame(v, reversedProj);
                frameUniforms(w, f);
                coverageUniforms(w, f);
                w.mat4("viewProj", f.viewProj).f("vtime", v.timeSeconds() % 3600f).f("motion", v.motion() ? 1f : 0f)
                        .f("brightness", v.brightness()).f("saturation", v.saturation()).i("nightLights", v.nightLights() ? 1 : 0).i("debugLevels", debugLevels ? 1 : 0)
                        .f("fogStart", v.fogStart()).f("fogEnd", v.fogEnd()).f("fogColor", v.fogColor()).i("fogShape", v.fogShape())
                        .f("alpha", alpha).i("ditherFrame", ditherFrame).f("mipBias", mipBias).i("tempestOn", scene.weather() && scene.weatherLive() ? 1 : 0)
                        .i("tempestCamBlock", f.bx, f.by, f.bz).f("tempestCamFrac", f.fx, f.fy, f.fz);
            }
        };
    }

    /** the old renderShadow's frame (viewProj = viewProjN = the cascade's matrix) */
    private Frame laneShadowFrame(LodView v, Matrix4f lightViewProj) {
        Frame f = laneFrame(v, laneProj.set(v.projection()));
        Matrix4f m = laneLight.set(lightViewProj);
        return laneShadowF.set(f.bx, f.by, f.bz, f.fx, f.fy, f.fz, f.lv, m, m, v);
    }

    private Frame laneFrame(LodView v, Matrix4f reversedProj) {
        Levels lv = effective(v.levels());
        int bx = (int) Math.floor(v.camX()), by = (int) Math.floor(v.camY()), bz = (int) Math.floor(v.camZ());
        return laneF.set(bx, by, bz, (float) (v.camX() - bx), (float) (v.camY() - by), (float) (v.camZ() - bz), lv,
                laneVp.set(reversedProj).mul(v.view()), laneVpn.set(v.projection()).mul(v.view()), v);
    }

    /** a data buffer by {@link dev.elemore.vulkrow.lod.frame.LodLaneSource} name (the region lists double as the lane's scratch) */
    public GpuBuffer laneBuffer(String name) {
        return switch (name) {
            case "sections" -> sections;
            case "pageTable" -> pageTable;
            case "quads" -> quads;
            case "materials" -> materials;
            case "biomes" -> biomes;
            case "faces" -> faces;
            case "loaded" -> loaded;
            case "fade" -> fade;
            case "index" -> index;
            case "scratchOpaque" -> opaqueA;
            case "scratchDiscard" -> discardA;
            case "trans" -> trans;
            case "keys" -> transKeys;
            case "sorted" -> transSorted;
            case "meshScratch" -> scratch;
            case "counts" -> counts;
            case "freeRing" -> freeRing;
            case "voxel0", "voxel1", "voxel2", "voxel3", "voxel4", "voxel5", "voxel6", "voxel7" -> chunkOrEmpty(name.charAt(5) - '0');
            default -> throw new IllegalArgumentException("LOD lane: no buffer " + name);
        };
    }

    public GpuBuffer[] lists() {
        return new GpuBuffer[]{opaqueA, discardA, opaqueB, discardB, refOpaque, refDiscard, trans, sections, hiz};
    }

    public RenderTargetHandle[] targets() {
        return new RenderTargetHandle[]{lodColor, lodDepth, depthCopy};
    }

    public int[][] hizDims() {
        return hizDim;
    }

    public String stats() {
        return String.format("renderer: rung %s, %d resident (%d slots), %d meshed, %d uploaded (%d MiB copied, %d in-stream), %d dropped, %d MiB fixed + %d MiB voxel chunks, fallback %s (%d column changes, %d pending)",
                rung.name(), slots.resident(), rung.slots(), meshedTotal, uploadedTotal, copiedBytes >> 20, copiedInStream, droppedTotal,
                fixedBytes() >> 20, chunkBytesLive >> 20, fallbackOn() ? "on" : "off", columns.changes, columns.pending());
    }

    /** Frees every fixed object (the residency heap frees its chunks through {@link #free}) and the account reservation. */
    @Override
    public void close() {
        if (laneGame != null) {
            laneGame.close();
            laneGame = null;
        }
        if (closed) return;
        closed = true;
        freeOwned();
        for (int i = 0; i < chunks.length; i++) {
            if (chunks[i] != null) chunks[i].close();
            chunks[i] = null;
        }
        chunkBytesLive = 0;
        if (reserved > 0) gate.release(reserved);
        reserved = 0;
    }
}
