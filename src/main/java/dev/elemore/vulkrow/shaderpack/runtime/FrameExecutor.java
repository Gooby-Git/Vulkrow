// gl_TextureMatrix[0] of substituted draws and size.buffer truncation follow Iris (LGPL-3.0-only) VanillaTransformer /
// TextureScaleOverride, located through Vitrail-Shaders (LGPL-3.0-only) NOTICE (glsl/GlslTranslator.java, pack/model/TargetSize.java entries);
// behaviour matched, no code copied (see NOTICE).
package dev.elemore.vulkrow.shaderpack.runtime;

import dev.elemore.vulkrow.shaderpack.PackGlsl;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.elemore.vulkrow.shaderpack.PackSource;
import dev.elemore.vulkrow.shaderpack.graph.FormatCaps;
import dev.elemore.vulkrow.shaderpack.graph.PackData;
import dev.elemore.vulkrow.shaderpack.graph.PackPlan;
import dev.elemore.vulkrow.shaderpack.graph.PassGraph;
import dev.elemore.vulkrow.shaderpack.graph.ResourcePlan;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * frame executor: runs one folder's frame plan ({@link PassGraph.Frame} + {@link ResourcePlan}) on a
 * {@link GpuBackend}. It owns no Vulkan: images, pipelines, barriers, clears, mips, copies, draws and dispatches are
 * backend calls, so the same code is checked by the recording fake device and executed by a headless device offline and
 * by Vulkrow's renderer in game.
 * <ul>
 *   <li>Images from the resource plan at the input's render size, named {@code pack:<target>} ({@code #main}/{@code #alt}
 *       for pairs), allocated through a {@link MemoryGate} (MemoryGuard non-essential in game), zeroed by the backend.</li>
 *   <li>Halves come from the plan (no flip logic here: the plan froze it). Barriers: decided ahead of time by
 *       {@link SyncPlan} from every command site of the plan (tight sync1 masks, one barrier per site at most,
 *       cross-frame state solved once) and replayed per site; the old per-access tracker runs only in debug mode.</li>
 *   <li>Passes before {@link PackFrameInputs#startStage()} are supplied by the inputs (captured or synthetic images);
 *       geometry passes after it need the game and are skipped offline (named in the trace).</li>
 *   <li>Fullscreen passes draw a 0..1 quad: iris_Vertex / gl_MultiTexCoord0 = (x, y, 0, 1), compat matrices identity
 *       model-view, ortho(0,1,0,1,-1,1) projection (Iris composite convention), positive-height viewport (
 *       Orientation: targets in GL row order), scaled by {@code scale.<program>} from the origin (GL bottom-left).</li>
 * </ul>
 */
public final class FrameExecutor {

    public interface MemoryGate {
        /** may an optional pack image of this size be allocated? (in game: MemoryGuard.allow(bytes, false)) */
        boolean allow(String name, long bytes);
    }

    /** offline gate: a hard cap on everything the executor allocates (default 1 GiB) */
    public static MemoryGate cap(long bytes) {
        long[] used = {0};
        return (name, b) -> {
            if (used[0] + b > bytes)
                return false;
            used[0] += b;
            return true;
        };
    }

    public static final List<String> STAGES = List.of("setup", "begin", "shadow", "shadowcomp", "prepare", "gbuffers-solid", "deferred",
            "gbuffers-translucent", "composite", "final");
    private static final int COMPOSITE_STAGE = STAGES.indexOf("composite");
    private static final int SHADOW_STAGE = STAGES.indexOf("shadow");
    private static final int SHADOWCOMP_STAGE = STAGES.indexOf("shadowcomp"); // shadow maps may be reused per frame: never a graph chain

    private final PackData data;
    private final PassGraph.Frame frame;
    private final ResourcePlan plan;
    private final GpuBackend gpu;
    private final MemoryGate gate;
    public final List<String> trace = new ArrayList<>();
    public final List<String> problems = new ArrayList<>();
    /** image key (target#half, depthtex0, shadowtex1, noisetex, custom name, dummy:...) -> handle */
    public final Map<String, Integer> images = new TreeMap<>();
    private final Map<String, Integer> pipelines = new LinkedHashMap<>();
    /** last access kind per backend image handle (an array, not a map: no allocation per frame) */
    private final LastAccess lastAccess = new LastAccess();

    static final class LastAccess {
        String[] kinds = new String[256];

        String get(int i) {
            return i >= 0 && i < kinds.length ? kinds[i] : null;
        }

        void put(int i, String k) {
            if (i < 0)
                return;
            if (i >= kinds.length)
                kinds = java.util.Arrays.copyOf(kinds, Math.max(i + 1, kinds.length * 2));
            kinds[i] = k;
        }

        void clear() {
            java.util.Arrays.fill(kinds, null);
        }
    }
    private final Map<String, Integer> uniformBuffers = new HashMap<>();
    private int width, height;
    private boolean prepared;
    /** optional: called after each fullscreen pass with the attachment keys (the frame is submitted around it: debug dumps only) */
    public java.util.function.BiConsumer<String, List<String>> afterPass;
    public int passIndex, drawCount;
    /** backend image the final output is blitted into after the frame (post mode: the scene colour), -1 = none */
    public int presentTo = -1;
    /** pass ids not executed (bisecting in game: vulkrow.pack.skip) */
    public Set<String> skip = Set.of();
    /** called after the inputs were uploaded/copied (capture hook) */
    public Runnable afterInputs;
    /** C: keep last frame's shadow maps: shadow + shadowcomp stages and their clears are skipped this frame */
    public boolean reuseShadow;
    /**
     * dead-pass removal: a fullscreen pass whose every colour output has no reader anywhere in the frame plan
     * (any pass, any frame: the graph's readers include history reads) and is not the output is skipped. Navidson world0
     * with the shipped options: composite (colortex7, the reflection temporal: nothing reads it). The replay goldens
     * prove the picture is unchanged.
     */
    public boolean pruneDead = true;
    private Set<String> deadPasses;

    /** the passes {@link #pruneDead} removes from this frame plan */
    public Set<String> deadPasses() {
        if (deadPasses == null) {
            deadPasses = new java.util.TreeSet<>();
            for (PassGraph.Pass p : frame.passes) {
                if (!p.kind.equals("fullscreen") || p.writes.isEmpty())
                    continue;
                boolean anyRead = false;
                for (Map<String, Object> w : p.writes) {
                    String t = (String) w.get("target");
                    PassGraph.Target tg = frame.targets.get(t);
                    if ("output".equals(t) || tg == null || !tg.readers.isEmpty() || (tg.endOfFrameCopy && tg.pairNeeded()))
                        anyRead = true;
                }
                if (!anyRead)
                    deadPasses.add(p.id);
            }
        }
        return deadPasses;
    }

    /** keep the trace across frames (offline tools only) */
    public boolean keepTrace;
    /** record the trace at all (the game turns it off; strings are not even built then) */
    public boolean tracing = true;

    /** called when the pass loop enters a stage (full-mode capture before "deferred") */
    public java.util.function.Consumer<String> onStage;

    /**
     * image key a replay starting at {@code startStage} uploads a supplied {@code target} into (the half its first
     * reader sees after the plan's flips before that stage), or the plain key for single targets
     */
    public String replayKey(String target, String startStage) {
        return replayKey0(target, startStage);
    }

    /** the executor image key a plan write {target, half} lands in ("target#half" for pairs, else "target") */
    private String writeKey(Map<String, Object> w) {
        Object t = w.get("target");
        if (!(t instanceof String s) || s.equals("output"))
            return null;
        String k = s + "#" + w.get("half");
        return images.containsKey(k) ? k : images.containsKey(s) ? s : null;
    }

    /**
     * image keys the passes of stages [fromStage, toStageExclusive) (STAGES indices) may change: their colour /
     * storage writes by half; every depthtex* (shadowtex* in the shadow stage) when a geometry or capture pass is among them.
     */
    public Set<String> keysWritten(int fromStage, int toStageExclusive) {
        Set<String> out = new java.util.TreeSet<>();
        for (PassGraph.Pass p : frame.passes) {
            int st = STAGES.indexOf(p.stage);
            if (st < fromStage || st >= toStageExclusive)
                continue;
            for (Map<String, Object> w : p.writes) {
                String k = writeKey(w);
                if (k != null)
                    out.add(k);
            }
            if (p.kind.equals("geometry") || p.kind.equals("capture") || p.kind.equals("copy")) {
                String pre = p.stage.equals("shadow") ? "shadowtex" : "depthtex";
                for (String k : images.keySet())
                    if (k.startsWith(pre))
                        out.add(k);
            }
        }
        return out;
    }

    /** the plan's passes in order as {name, stage, kind, writes: [image keys]} (stages.json "passes") */
    public List<Map<String, Object>> passWrites() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (PassGraph.Pass p : frame.passes) {
            List<String> ws = new ArrayList<>();
            for (Map<String, Object> w : p.writes) {
                String k = writeKey(w);
                if (k != null)
                    ws.add(k);
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", p.id);
            m.put("stage", p.stage);
            m.put("kind", p.kind);
            m.put("writes", ws);
            out.add(m);
        }
        return out;
    }

    private String replayKey0(String target, String startStage) {
        if (!images.containsKey(target + "#main"))
            return target;
        int start = STAGES.indexOf(startStage);
        boolean flipped = false;
        for (PassGraph.Pass p : frame.passes) {
            if (STAGES.indexOf(p.stage) >= start)
                break;
            if (p.flipsAfter.contains(target))
                flipped = !flipped;
        }
        return target + (flipped ? "#alt" : "#main");
    }

    public FrameExecutor(PackData data, PackPlan pp, String folder, GpuBackend gpu, MemoryGate gate) {
        this.data = data;
        this.frame = pp.frames.get(folder);
        this.plan = pp.resources.get(folder);
        if (frame == null)
            throw new IllegalArgumentException("no folder " + folder + " in the plan (have " + pp.frames.keySet() + ")");
        this.gpu = gpu;
        this.gate = gate;
        this.syncDebug = syncDebugDefault;
        this.sync = new SyncPlan(gpu, owned, syncDebug, problems);
    }

    // ============================================================================================= barriers

    /**
     * debug mode ({@code -Dvulkrow.pack.syncDebug=true}; the offline harnesses turn it on): the old dynamic tracker
     * runs beside the compiled schedule without emitting, every declared access is checked against the barriers
     * emitted ({@link SyncPlan} class comment). Off in game: then {@link #access} only declares while a site registers.
     */
    public static boolean syncDebugDefault = Boolean.getBoolean("vulkrow.pack.syncDebug");
    final boolean syncDebug;
    private final SyncPlan sync;

    /** the compiled barrier schedule of this executor (stats, debug violations, {@link SyncPlan#describe}) */
    public SyncPlan sync() {
        return sync;
    }

    // plan positions of command sites: pass i at position i + 1; minor: mips 16+k, the pass's command 32; frame end at
    // posEnd (end copies 16+k, depth back 1000, raster-over blit 1001 / draw 1002, present 1003). Regions: the frame begin (any order), and the world pass's gaps
    // between executor segments (substituted attachment sets, blitIn/blitOut/clearExternal).
    static final int R_BEGIN = 1, R_GAP_A = 2, R_GAP_B = 3, R_GAP_C = 4, R_GAP_END = 5, R_GAP_S = 6, R_GAP_H = 7;
    private int posB, posC, posEnd, posS, curPos, heldIdx, curGap = R_GAP_END;
    /** held depth capture index of depthtex2 (the hand gap sits right after it), -1 = none */
    private int heldIdxHand = -1;
    private static final int HELD = -1;

    private void positions() {
        int n = frame.passes.size();
        posB = posC = n + 1;
        for (int i = n - 1; i >= 0; i--) {
            int st = STAGES.indexOf(frame.passes.get(i).stage);
            if (st >= STAGES.indexOf("deferred"))
                posB = i + 1;
            if (st >= STAGES.indexOf("composite"))
                posC = i + 1;
        }
        posEnd = n + 2;
        int split = shadowCasterSplit();
        posS = split < 0 ? posEnd : split + 2;
    }

    private static long order(int pos, int minor) {
        return ((long) pos << 12) | minor;
    }

    private long regionOrder(int region) {
        return switch (region) {
            case R_BEGIN -> 0;
            case R_GAP_A -> 1;
            case R_GAP_B -> order(posB, 0);
            case R_GAP_C -> order(posC, 0);
            case R_GAP_S -> order(posS, 0); // shadow casters drawn between the opaque shadow pass and capture:shadowtex1
            case R_GAP_H -> order(posB, heldIdxHand < 0 ? 1 : 2 * (1 + heldIdxHand) + 1); // the solid hand, after depthtex2
            default -> order(posEnd, 0);
        };
    }

    private void atRegion(int region, int op, int disc, int pipe, Object label) {
        // the frame begin's commands run at most once a frame each (their barriers are hoisted into one); the world
        // pass's gaps repeat attachment sets
        sync.at((1L << 60) | ((long) region << 48) | ((long) op << 32) | (disc & 0xffffffffL), regionOrder(region), region,
                region == R_BEGIN ? SyncPlan.ONCE : 0, pipe, label);
    }

    private void atOrdered(int pos, int minor, int flags, int pipe, Object label) {
        long o = order(pos, minor);
        sync.at(o, o, 0, flags, pipe, label);
    }

    /** a one-off command (inner upload of a lazily made image): always isolated */
    private void atOneOff() {
        sync.at(0, 0, 0, 0, Sync.PIPE_XFER, null);
    }

    private static int mustFor(PassGraph.Pass p) {
        return p.stage.equals("shadow") || p.stage.equals("shadowcomp") ? 0 : SyncPlan.MUST;
    }

    /** storage buffers bound in set 1 (read-modify-write); declared for the compiled schedule only (the old tracker never had buffers) */
    private void accessBuffers(Map<Integer, GpuBackend.Bind> set1) {
        if (!sync.declaring() || set1 == null || set1.isEmpty())
            return;
        for (GpuBackend.Bind b : set1.values())
            if (b.buffer() >= 0)
                sync.decl(Sync.BUF | b.buffer(), "STORAGE_WRITE");
    }

    /**
     * world pass: before {@code gpu.beginAttachments} of a substituted attachment set: its compiled barrier (the
     * attachments are written, its bound pack images sampled / stored). {@link #externalEnded} after endAttachments.
     */
    public void external(SubstPass sp) {
        atRegion(curGap, 9, sp.ordinal, Sync.PIPE_DRAW, sp.passId);
        accessBinds(sp.set0, "STORAGE_WRITE");
        accessBuffers(sp.set1);
        for (int h : sp.colour)
            access(h, "ATTACHMENT_WRITE");
        if (sp.depth >= 0)
            access(sp.depth, "ATTACHMENT_WRITE");
    }

    /** world pass: after {@code gpu.endAttachments} of the set {@link #external} opened */
    public void externalEnded() {
        recorded();
    }

    public PassGraph.Frame frame() {
        return frame;
    }

    // ================================================================================================== prepare

    public void prepare(PackFrameInputs in) {
        frameIn = in;
        width = in.width();
        height = in.height();
        for (ResourcePlan.Image im : plan.images) {
            int w, h, dpt = 1;
            if (im.relative) {
                w = im.extentX(width); // Iris truncates (float), per axis
                h = im.extentY(height);
            } else {
                w = (int) im.w;
                h = (int) im.h;
                dpt = (int) im.depth;
            }
            if (!TexelCodec.supported(im.vkFormat)) {
                problems.add("image " + im.name + ": no codec / format " + im.vkFormat);
                continue;
            }
            int mips = im.mips ? 1 + (int) Math.floor(Math.log(Math.max(w, h)) / Math.log(2)) : 1;
            Set<String> usage = new LinkedHashSet<>(im.usage);
            usage.add("SAMPLED");
            usage.add("TRANSFER_SRC");
            usage.add("TRANSFER_DST");
            if (im.role.contains("depth"))
                usage.remove("COLOR_ATTACHMENT");
            String base = switch (im.role) {
                case "depth", "shadowdepth" -> im.name.replace(" (main depth)", "");
                default -> im.name;
            };
            for (int l = 0; l < im.layers; l++) {
                String key = im.layers == 2 ? base + (l == 0 ? "#main" : "#alt") : base;
                GpuBackend.ImageDesc d = new GpuBackend.ImageDesc("pack:" + key, im.vkFormat, w, h, dpt, mips, usage, im.dims, im.alphaOne);
                if (!gate.allow(d.name(), d.bytes())) {
                    problems.add("memory gate refused " + d.name() + " (" + (d.bytes() >> 10) + " KiB): the ladder's next rung applies");
                    continue;
                }
                images.put(key, newImage(d));
            }
        }
        // output of final (display size)
        images.put("output", newImage(new GpuBackend.ImageDesc("pack:output", "R8G8B8A8_UNORM", width, height, 1, 1,
                Set.of("COLOR_ATTACHMENT", "SAMPLED", "TRANSFER_SRC", "TRANSFER_DST"))));
        createPipelines(in);
        positions();
        prepared = true;
    }

    /**
     * the start stage the pipelines were made for. A frame that starts EARLIER (a FULL frame, "begin", after a
     * post-mode first frame, "deferred": in game the pack can finish loading in the middle of a frame) gets the missing
     * pipelines in {@link #frameBegin}; before, shadow / gbuffers / LOD passes stayed "no pipeline" for the session.
     */
    private int pipelineStart = Integer.MAX_VALUE;

    /** pipelines for the passes {@code in} will run that have none yet */
    private void createPipelines(PackFrameInputs in) {
        pipelineStart = Math.min(pipelineStart, Math.max(0, STAGES.indexOf(in.startStage())));
        for (PassGraph.Pass p : frame.passes)
            if (!pipelines.containsKey(p.id) && runs(p, in))
                createPassPipelines(p, in);
    }

    /** passes whose pipelines failed once (not retried every frame; the problem is reported once) */
    private final Set<String> pipelineFailed = new HashSet<>();

    /**
     * The pipelines of one pass: one per vertex layout its batches use (the first under the pass id), plus the LOD early
     * variant. Also called lazily from {@link #runStages} when a pass has batches but no pipeline (a geometry
     * class that first appears after the executor's first frame: a block entity, a LOD class, a dimension change).
     */
    private void createPassPipelines(PassGraph.Pass p, PackFrameInputs in) {
        if (pipelineFailed.contains(p.id))
            return;
        PackData.Unit u = data.units.get(p.unit);
        if (u == null) {
            problems.add(p.id + ": unit " + p.unit + " missing from the dump");
            pipelineFailed.add(p.id);
            return;
        }
        {
            try {
                List<String> layouts = new ArrayList<>();
                if (p.kind.equals("geometry") && isLodPass(p))
                    layouts.add("lod-pull"); // vertex pulling from Vulkrow's LOD buffers
                else if (p.kind.equals("geometry"))
                    for (PackFrameInputs.Geometry g : batchesFor(p, in))
                        if (g.layout() != null && !layouts.contains(g.layout()))
                            layouts.add(g.layout());
                if (layouts.isEmpty())
                    layouts.add("wide-terrain");
                passLayouts.put(p.id, layouts);
                // one pipeline per (program, vertex layout) over the same SPIR-V; the first under the pass id
                for (int li = 0; li < layouts.size(); li++)
                    pipelines.put(li == 0 ? p.id : p.id + "|" + layouts.get(li), gpu.createPipeline(pipelineDesc(p, u, layouts.get(li))));
                PackData.Unit eu = earlyUnit(p);
                if (eu != null) // Navidson's vista_terrain_early draws the lists that need no discard
                    pipelines.put(p.id + "|early", gpu.createPipeline(pipelineDesc(p, eu, "lod-pull")));
            } catch (IOException | RuntimeException e) {
                problems.add(p.id + ": pipeline not created: " + e);
                pipelineFailed.add(p.id);
            }
        }
    }

    /**
     * a vertex layout that first appears in a later frame's batches (prepare saw other layouts, or none) gets
     * its pipeline variant; before, such batches were left out of the pass silently (geoDraws filter by passLayouts).
     */
    private void ensureLayouts(PassGraph.Pass p, List<PackFrameInputs.Geometry> geo) {
        List<String> lays = passLayouts.get(p.id);
        if (lays == null || pipelineFailed.contains(p.id))
            return;
        PackData.Unit u = data.units.get(p.unit);
        for (int i = 0; i < geo.size(); i++) {
            String l = geo.get(i).layout();
            if (l == null || lays.contains(l))
                continue;
            List<String> grown = new ArrayList<>(lays);
            grown.add(l);
            try {
                pipelines.put(p.id + "|" + l, gpu.createPipeline(pipelineDesc(p, u, l)));
            } catch (IOException | RuntimeException e) {
                problems.add(p.id + ": pipeline for layout " + l + " not created: " + e);
                pipelineFailed.add(p.id);
                return;
            }
            passLayouts.put(p.id, grown);
            lays = grown;
        }
    }

    private boolean runs(PassGraph.Pass p, PackFrameInputs in) {
        if (p.stage.equals("setup")) // dispatched by frameBegin whatever the start stage
            return p.kind.equals("compute") && !setupRan;
        int start = STAGES.indexOf(in.startStage());
        int st = STAGES.indexOf(p.stage);
        if (st < start)
            return false;
        if (p.kind.equals("geometry") && isLodPass(p)) // pipelines whenever LODs are expected (lists come and go)
            return lodExpected || in.lod() != null;
        if (p.kind.equals("geometry")) {
            // pipelines for every terrain-class pass once geometry is supplied at all (a class absent in the first
            // frame, e.g. no water in view, still draws later); other classes only when their batches exist
            if (in.geometry().isEmpty() && !expectGeometry)
                return false;
            for (String g : p.geometry)
                if (sceneClass(g).startsWith("terrain_"))
                    return true;
            return !batchesFor(p, in).isEmpty();
        }
        return p.kind.equals("fullscreen") || p.kind.equals("compute");
    }

    /** caster class -> the scene class whose batches it draws (the shadow pass reuses the main geometry) */
    static String sceneClass(String geometryClass) {
        return switch (geometryClass) {
            case "shadow_terrain_solid" -> "terrain_solid";
            case "shadow_terrain_cutout" -> "terrain_cutout";
            case "shadow_translucent" -> "terrain_translucent";
            case "shadow_entities" -> "entities";
            case "shadow_block_entities" -> "block_entities";
            case "shadow_lightning" -> "lightning";
            default -> geometryClass;
        };
    }

    List<PackFrameInputs.Geometry> batchesFor(PassGraph.Pass p, PackFrameInputs in) {
        List<PackFrameInputs.Geometry> out = new ArrayList<>();
        if (p.geometry == null || in.geometry().isEmpty())
            return out;
        Set<String> want = new HashSet<>();
        for (String g : p.geometry) {
            String c = sceneClass(g);
            want.add(c);
            if (c.equals("terrain_cutout"))
                want.add("terrain_cutout_mipped");
        }
        boolean shadow = shadowPass(p);
        boolean ownShadowList = false;
        if (shadow)
            for (PackFrameInputs.Geometry g : in.geometry())
                if (g.geometryClass().startsWith("shadow:")) {
                    ownShadowList = true;
                    break;
                }
        for (PackFrameInputs.Geometry g : in.geometry()) {
            String c = g.geometryClass();
            if (c.startsWith("shadow:")) {
                if (shadow && want.contains(c.substring(7)))
                    out.add(g);
            } else if ((!shadow || !ownShadowList) && want.contains(c))
                out.add(g);
        }
        return out;
    }

    /** whether a geometry pass has batches, from a per-pass answer cached while the geometry list is the same object */
    private final Map<PassGraph.Pass, Object[]> hasBatchesCache = new java.util.IdentityHashMap<>();

    private boolean hasBatches(PassGraph.Pass p, PackFrameInputs in) {
        List<PackFrameInputs.Geometry> all = in.geometry();
        Object[] c = hasBatchesCache.get(p);
        if (c == null || c[0] != all || (Long) c[2] != in.geometryVersion()) {
            c = new Object[]{all, !batchesFor(p, in).isEmpty(), in.geometryVersion()};
            hasBatchesCache.put(p, c);
        }
        return (Boolean) c[1];
    }

    /**
     * how many of a fullscreen pass's writes are colour attachments. A draw buffer whose target the program
     * also names as a storage image (colorimgN; Rethinking Voxels' prepare2 stores into colorimg3 and draws to colortex3
     * only to discard) cannot be an attachment in the same draw (VUID-vkCmdDraw-None-06537): trailing such buffers are
     * left out of the render pass (the stores through the image still happen; GL left the order of the two undefined).
     */
    public static int attachCount(PassGraph.Pass p, PackData.Unit u) {
        if (!p.kind.equals("fullscreen") || u == null)
            return p.writes.size();
        Set<String> storage = new HashSet<>();
        for (String im : u.images().keySet()) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(colorimg|shadowcolorimg)(\\d+)").matcher(im);
            if (m.matches())
                storage.add((m.group(1).startsWith("shadow") ? "shadowcolor" : "colortex") + m.group(2));
        }
        int n = p.writes.size();
        while (n > 0 && storage.contains(String.valueOf(p.writes.get(n - 1).get("target"))))
            n--;
        return n;
    }

    boolean shadowPass(PassGraph.Pass p) {
        return p.id.startsWith("shadow:");
    }

    /** vertex layout of each geometry pass, from its supplied batches at prepare ("wide-terrain" default) */
    private final Map<String, List<String>> passLayouts = new HashMap<>();

    /** vanilla's TRANSLUCENT_TRANSPARENCY (RenderType.translucent, LOD water as DH draws it) */
    static final List<String> TRANSLUCENT_BLEND = List.of("SRC_ALPHA", "ONE_MINUS_SRC_ALPHA", "ONE", "ONE_MINUS_SRC_ALPHA");

    /**
     * a geometry pass the executor draws itself (section lists, LODs) whose blend is "vanilla" (no
     * {@code blend.<program>} line, or a per-buffer map without that buffer) takes the vanilla render type's state, as Iris
     * leaves it for gbuffers_water (ProgramId.Water has no default override): translucent terrain and LOD water blend,
     * everything else does not. It was "off": with Complementary's DISTANT_HORIZONS-only program line absent (LODs off)
     * water was drawn opaque over the lake floor (in-game captures irisp2 noon-water-b: post-water colour independent
     * of the floor). Substituted draws take the draw's own blend instead (substitutePipeline; this mapping
     * once ran for them too, so every substituted draw of a pass without translucent terrain was drawn with
     * blending OFF: the vanilla sun quad replaced the sky in its rectangle, glint / eyes / particles / clouds overwrote).
     */
    static Object vanillaGeometryBlend(PassGraph.Pass p) {
        for (String g : p.geometry)
            if (g.equals("terrain_translucent") || g.equals("lod_dh_water") || g.equals("lod_vista_water"))
                return TRANSLUCENT_BLEND;
        return "off";
    }

    private GpuBackend.PipelineDesc pipelineDesc(PassGraph.Pass p, PackData.Unit u, String layout) throws IOException {
        return pipelineDesc(p, u, layout, false);
    }

    /**
     * The blend of one attachment of {@code p}: a blend.&lt;program&gt;[.&lt;buffer&gt;] value, Iris' program default, or
     * "vanilla". {@code substituted}: a per-draw substituted pipeline keeps "vanilla" (substitutePipeline puts the draw's
     * GL state there, as Iris leaves the vanilla RenderType state on); the executor's own geometry maps it to the render
     * type's state of its classes ({@link #vanillaGeometryBlend}).
     */
    static Object attachmentBlend(PassGraph.Pass p, String target, boolean substituted) {
        Object b = p.blend;
        if (b instanceof Map<?, ?> m)
            b = m.get(target);
        if ("vanilla".equals(b) && p.kind.equals("geometry") && !substituted)
            b = vanillaGeometryBlend(p);
        return b == null ? "off" : b;
    }

    private GpuBackend.PipelineDesc pipelineDesc(PassGraph.Pass p, PackData.Unit u, String layout, boolean substituted) throws IOException {
        JsonObject r = u.reflection();
        List<GpuBackend.VertexInput> inputs = new ArrayList<>();
        if (r.has("vertexInputs"))
            for (JsonElement e : r.getAsJsonArray("vertexInputs")) {
                JsonObject o = e.getAsJsonObject();
                int loc = o.get("location").getAsInt();
                String feed = switch (loc) {
                    case 0, 12 -> "position";
                    case 2, 14 -> "uv0";
                    case 1, 13 -> "white";
                    default -> "zero";
                };
                inputs.add(new GpuBackend.VertexInput(loc, o.get("type").getAsString(), feed));
            }
        List<String> formats = new ArrayList<>();
        List<Object> blend = new ArrayList<>();
        int attach = attachCount(p, u);
        for (Map<String, Object> w : p.writes.subList(0, attach)) {
            String t = (String) w.get("target");
            formats.add(t.equals("output") ? "R8G8B8A8_UNORM" : formatOf(t));
            blend.add(attachmentBlend(p, t, substituted));
        }
        List<GpuBackend.Slot> slots = new ArrayList<>();
        slots.add(new GpuBackend.Slot(0, 0, "UNIFORM_BUFFER", "VulkrowPackUniforms", "VulkrowPackUniforms"));
        for (String k : new String[]{"samplers", "images"})
            if (r.has(k))
                for (JsonElement e : r.getAsJsonArray(k)) {
                    JsonObject o = e.getAsJsonObject();
                    slots.add(new GpuBackend.Slot(o.get("set").getAsInt(), o.get("binding").getAsInt(),
                            k.equals("images") ? "STORAGE_IMAGE" : "SAMPLER", o.get("type").getAsString(), o.get("name").getAsString()));
                }
        if (r.has("buffers"))
            for (JsonElement e : r.getAsJsonArray("buffers")) {
                JsonObject o = e.getAsJsonObject();
                slots.add(new GpuBackend.Slot(o.get("set").getAsInt(), o.get("binding").getAsInt(),
                        o.get("type").getAsString().equals("ssbo") ? "STORAGE_BUFFER" : "UNIFORM_BUFFER", o.get("type").getAsString(), o.get("name").getAsString()));
            }
        if (p.kind.equals("compute"))
            return new GpuBackend.PipelineDesc(p.id, null, null, data.spirv(u, "compute"), inputs, formats, blend, slots);
        GpuBackend.Geo geo = null;
        if (p.kind.equals("geometry")) {
            boolean shadow = shadowPass(p);
            Integer dh = images.get(shadow ? "shadowtex0" : "depthtex0");
            String df = dh != null ? gpu.desc(dh).vkFormat() : "D32_SFLOAT";
            if (isLodPass(p) && !shadow) { // the LOD depth, standard GL depth like the pack's own
                Integer ld = images.get("lod:depth0");
                df = ld != null ? gpu.desc(ld).vkFormat() : "D32_SFLOAT";
            }
            boolean sky = p.geometry.stream().anyMatch(g -> g.startsWith("sky_"));
            boolean terrain = layout.equals("wide-terrain") || layout.equals("lod-pull");
            // sky draws test nothing and write no depth (vanilla: depthMask false, drawn first); vanilla-format
            // classes keep culling off (entity models, particles and the hand are drawn without GL_CULL_FACE often)
            geo = new GpuBackend.Geo(layout, df, !sky, !sky, terrain && !shadow, false);
        }
        return new GpuBackend.PipelineDesc(p.id, data.spirv(u, "vertex"), data.spirv(u, "fragment"), null, inputs, formats, blend, slots, geo,
                data.hasStage(u, "geometry") ? data.spirv(u, "geometry") : null,
                data.hasStage(u, "tess_control") ? data.spirv(u, "tess_control") : null, // TESS: drawn as 3-vertex patches
                data.hasStage(u, "tess_eval") ? data.spirv(u, "tess_eval") : null);
    }

    private String formatOf(String target) {
        for (ResourcePlan.Image im : plan.images)
            if (im.name.equals(target))
                return im.vkFormat;
        return "R8G8B8A8_UNORM";
    }

    // ==================================================================================================== frame

    public void frame(PackFrameInputs in) {
        frameBegin(in);
        runStages(in, in.startStage(), null, false);
        frameEnd(in);
    }

    // one frame may be recorded in SEGMENTS around the renderer's own world draws (frameBegin, runStages ...,
    // frameEnd); frame() is the three in a row and records exactly what it recorded before (goldens unchanged)
    private int segStart;
    private String segLastStage;
    private final List<PassGraph.Pass> heldCaptures = new ArrayList<>();
    /** pass-index window of the next runStages calls (shadow casters split the shadow stage) */
    private int passLo = 0, passHi = Integer.MAX_VALUE;
    /** terrain-class geometry passes get their pipelines and depth clears even when this frame's inputs carry no batches yet (world pass: batches arrive mid-frame) */
    public boolean expectGeometry;
    /** backend image holding raster draws made inside the world pass over transparent black (premultiplied); composited OVER the output before present; -1 = none */
    public int rasterOver = -1;

    /** the inputs of the frame being recorded (resource-location custom textures resolve to the game's atlas) */
    private PackFrameInputs frameIn;

    /** segment 0: plan, clears, inputs, copies (no passes); the backend frame begins here */
    public void frameBegin(PackFrameInputs in) {
        frameIn = in;
        if (!prepared)
            prepare(in);
        else if (STAGES.indexOf(in.startStage()) < pipelineStart)
            createPipelines(in); // a FULL frame after a post-mode first frame
        // the trace holds the LAST frame only (it grew without bound in game: one list entry per pass per frame)
        if (!keepTrace)
            trace.clear();
        gpu.beginFrame(); // lastAccess holds images created since the last frame (TRANSFER_WRITE) and the last frame's tail
        createDeclaredStorageBuffers();
        // compiles the schedule when sites were registered last frame; fences after creation / a recompile
        sync.noCarryForTest = forgetAtFrameEndForTest;
        sync.untrackedCreateForTest = untrackedCreateForTest;
        sync.frameBegin();
        framePlanFrameBegin();
        centerDepthFrame(in);
        if (tracing) trace.add("frame start=" + in.startStage() + " size=" + width + "x" + height);
        geoDiagFrame++;
        if (GEO_DIAG && geoDiagFrame % 600 == 0) {
            StringBuilder sb = new StringBuilder("VULKROW-GEODIAG frame " + geoDiagFrame + " start=" + in.startStage() + " segStart=" + segStart
                    + " beforeEntities[inactive,noTerrain,world,full]=" + java.util.Arrays.toString(PackRuntime.DIAG_BEFORE_ENTITIES)
                    + " runStages[calls,run,beforeStart,skipSet,dead,reuse,noBatches]:");
            diagStages.forEach((k, v) -> sb.append(' ').append(k).append('=').append(java.util.Arrays.toString(v)));
            System.out.println(sb);
        }
        int start = STAGES.indexOf(in.startStage());

        // halves at the start stage: flips of passes before it (begin/prepare) are replayed from the plan
        Set<String> flippedBefore = flippedCache.get(start);
        if (flippedBefore == null) {
            flippedBefore = new LinkedHashSet<>();
            for (PassGraph.Pass p : frame.passes) {
                if (STAGES.indexOf(p.stage) >= start)
                    break;
                for (String t : p.flipsAfter)
                    if (!flippedBefore.remove(t))
                        flippedBefore.add(t);
            }
            flippedCache.put(start, flippedBefore);
        }
        // clears: targets with clear=true that the inputs do not supply (both halves); planned once per inputs shape
        Set<String> supplied = in.suppliedImages();
        if (clearPlan == null || clearPlanSupplied != supplied || clearPlanReuse != reuseShadow) {
            clearPlan = new ArrayList<>();
            clearPlanSupplied = supplied;
            clearPlanReuse = reuseShadow;
            for (Map.Entry<String, PassGraph.Target> e : frame.targets.entrySet()) {
                PassGraph.Target t = e.getValue();
                if (!t.clear || supplied.contains(t.name) || (t.writers.isEmpty() && t.readers.isEmpty()))
                    continue;
                if (reuseShadow && t.name.startsWith("shadowcolor"))
                    continue;
                for (String key : keysOf(t.name)) {
                    Integer h = images.get(key);
                    if (h != null)
                        clearPlan.add(new Object[]{h, clearColour(t, null, in), t.name.equals("colortex0") && t.clearColor == null});
                }
            }
            // custom images with clear=true start every frame at zero (Iris beginLevelRendering). They were
            // never cleared: Complementary's camera-relative voxel_img / wsr_img kept the voxels of every place the
            // camera had been (ghost solids blocked and broke the coloured light, reflections showed old scenes). Not
            // on shadow-reuse frames: the shadow pass that refills them does not run then.
            if (!reuseShadow)
                for (ResourcePlan.Image im : plan.images) {
                    if (!im.clearEachFrame || supplied.contains(im.name))
                        continue;
                    Integer h = images.get(im.name);
                    if (h != null)
                        clearPlan.add(new Object[]{h, new float[4], false});
                }
        }
        for (String lk : LOD_DEPTHS) { // the LOD depth and its copy start every frame empty (far)
            Integer h = images.get(lk);
            if (h == null)
                continue;
            atRegion(R_BEGIN, 2, h, Sync.PIPE_XFER, "clear");
            access(h, "TRANSFER_WRITE");
            gpu.clear(h, FAR_DEPTH);
            recorded();
        }
        fogClears = 0;
        for (int ci = 0; ci < clearPlan.size(); ci++) {
            Object[] cp = clearPlan.get(ci);
            float[] cc = (float[]) cp[1];
            int h = (Integer) cp[0];
            if ((Boolean) cp[2]) { // colortex0 without an explicit clear colour: this frame's fog colour
                double[] fog = in.uniforms().get("fogColor");
                if (fog != null) {
                    cc[0] = (float) fog[0];
                    cc[1] = (float) fog[1];
                    cc[2] = (float) fog[2];
                }
                if (fogClears < fogClearImages.length) { // refreshed once the frame's fog colour is known
                    fogClearImages[fogClears] = h;
                    fogClearColours[fogClears++] = cc;
                }
            }
            atRegion(R_BEGIN, 1, h, Sync.PIPE_XFER, "clear");
            access(h, "TRANSFER_WRITE");
            gpu.clear(h, cc);
            recorded();
            if (tracing) trace.add("clear " + h + " " + java.util.Arrays.toString(cc));
        }
        fullClearOnce(supplied, in);
        // supplied images: uploaded into the half the first replayed reader sees
        if (!supplied.isEmpty())
        for (String name : supplied) {
            String key = name;
            if (images.containsKey(name + "#main"))
                key = name + (flippedBefore.contains(name) ? "#alt" : "#main");
            Integer h = images.get(key);
            if (h == null) {
                if (tracing) trace.add("supplied " + name + " has no plan image: ignored");
                continue;
            }
            GpuBackend.ImageDesc d = gpu.desc(h);
            int[] ex = in.extent(name);
            if (ex[0] != d.width() || ex[1] != d.height() || ex[2] != d.depth()) {
                problems.add("supplied " + name + " is " + ex[0] + "x" + ex[1] + "x" + ex[2] + ", plan image " + d.width() + "x" + d.height() + "x" + d.depth());
                continue;
            }
            atRegion(R_BEGIN, 2, h, Sync.PIPE_XFER, "upload");
            access(h, "TRANSFER_WRITE");
            gpu.upload(h, in.image(name));
            recorded();
            if (tracing) trace.add("upload " + key);
        }
        // copies from backend images (post mode) and forced clears
        Map<String, Integer> copySrc = in.copySources();
        if (!copySrc.isEmpty())
        for (Map.Entry<String, Integer> e : copySrc.entrySet()) {
            Integer h = inputKeys.get(e.getKey());
            if (h == null) {
                String key = images.containsKey(e.getKey() + "#main") ? e.getKey() + (flippedBefore.contains(e.getKey()) ? "#alt" : "#main") : e.getKey();
                h = images.get(key);
                if (h != null)
                    inputKeys.put(e.getKey(), h);
            }
            if (h == null)
                continue;
            atRegion(R_BEGIN, 3, h, Sync.PIPE_XFER, "blit input");
            access(e.getValue(), "TRANSFER_READ");
            access(h, "TRANSFER_WRITE");
            gpu.blit(e.getValue(), h);
            recorded();
            if (tracing) trace.add("blit input -> " + e.getKey());
        }
        Map<String, float[]> clearVals = in.clearValues();
        if (!clearVals.isEmpty())
        for (Map.Entry<String, float[]> e : clearVals.entrySet()) {
            int[] hs = clearValueKeys.get(e.getKey());
            if (hs == null) {
                List<String> ks = keysOf(e.getKey());
                int n = 0;
                hs = new int[ks.size()];
                for (String key : ks) {
                    Integer h = images.get(key);
                    if (h != null)
                        hs[n++] = h;
                }
                hs = java.util.Arrays.copyOf(hs, n);
                clearValueKeys.put(e.getKey(), hs);
            }
            for (int h : hs) {
                atRegion(R_BEGIN, 4, h, Sync.PIPE_XFER, "clear (input value)");
                access(h, "TRANSFER_WRITE");
                gpu.clear(h, e.getValue());
                recorded();
                if (tracing) trace.add("clear " + e.getKey() + " (input value)");
            }
        }
        if ((!in.geometry().isEmpty() || expectGeometry) && start <= STAGES.indexOf("shadow"))
            for (String dk : reuseShadow ? DEPTH_ONLY : DEPTH_AND_SHADOW) {
                Integer h = images.get(dk);
                if (h == null)
                    continue;
                atRegion(R_BEGIN, 5, h, Sync.PIPE_XFER, "clear depth");
                access(h, "TRANSFER_WRITE");
                gpu.clear(h, FAR_DEPTH);
                recorded();
                if (tracing) trace.add("clear " + dk + " 1.0 (geometry frame)");
            }
        if (afterInputs != null)
            afterInputs.run();
        runSetupOnce(in);
        curGap = R_GAP_A;
        segStart = start;
        segLastStage = null;
        heldCaptures.clear();
    }

    /** diag: per runStages "from" stage: calls, passes run, skipped (start, skip set, dead, reuse, no batches) */
    final Map<String, long[]> diagStages = new java.util.TreeMap<>();

    /**
     * the passes of stages [from, toExclusive) (null = to the end) of the frame begun by {@link #frameBegin}.
     * {@code holdDepthCaptures}: the scene-depth captures (depthtex1/2 := depthtex0) of these stages are kept for
     * {@link #runHeldCaptures} instead: the world pass draws more opaque geometry into depthtex0 after this segment.
     */
    public void runStages(PackFrameInputs in, String from, String toExclusive, boolean holdDepthCaptures) {
        long[] dg = GEO_DIAG ? diagStages.computeIfAbsent(from + ".." + toExclusive, k -> new long[7]) : null;
        if (dg != null) dg[0]++;
        int start = Math.max(segStart, STAGES.indexOf(from));
        int end = toExclusive == null ? Integer.MAX_VALUE : STAGES.indexOf(toExclusive);
        int hi = Math.min(passHi, frame.passes.size());
        if (!(dev.elemore.vulkrow.frame.Rw.PACK_EXEC && runSegment(in, start, end, holdDepthCaptures, dg, passLo, hi))) {
            for (int pi = passLo; pi < hi; pi++) {
                PassGraph.Pass p = frame.passes.get(pi);
                int pre = preamble(p, pi, in, start, end, holdDepthCaptures, dg);
                if (pre == PRE_BREAK)
                    break;
                if (pre == PRE_SKIP)
                    continue;
                runPass(p, in, dg);
            }
        }
        curGap = passHi < frame.passes.size() ? R_GAP_S
                : toExclusive == null ? R_GAP_END : toExclusive.equals("deferred") ? R_GAP_B : toExclusive.equals("composite") ? R_GAP_C : R_GAP_END;
    }

    private static final int PRE_RUN = 0, PRE_SKIP = 1, PRE_BREAK = 2;

    /**
     * runStages' per-pass preamble (two: shared by the legacy loop and the frame-graph segment): the stage
     * range, the stage-change hooks (onStage, centerDepthSmooth), held depth captures and the skip rules. PRE_RUN: record the
     * pass ({@link #runPass}).
     */
    private int preamble(PassGraph.Pass p, int pi, PackFrameInputs in, int start, int end, boolean holdDepthCaptures, long[] dg) {
        int st = STAGES.indexOf(p.stage);
        if (st < start) {
            if (dg != null) dg[2]++;
            return PRE_SKIP;
        }
        if (st >= end)
            return PRE_BREAK;
        if (dg != null) dg[1]++;
        if (!p.stage.equals(segLastStage)) {
            segLastStage = p.stage;
            if (onStage != null)
                onStage.accept(p.stage);
            if (st >= COMPOSITE_STAGE) {
                curPos = pi + 1;
                centerDepthSample();
            }
            if (st > SHADOW_STAGE && !shadowMipsDone) { // Iris ShadowRenderer.generateMipmaps
                shadowMipsDone = true;
                curPos = pi + 1;
                shadowDepthMips();
            }
        }
        if (holdDepthCaptures && p.kind.equals("capture") && p.id.startsWith("capture:depthtex")) {
            heldCaptures.add(p);
            if (tracing) trace.add("hold " + p.id + " (world pass draws into depthtex0 first)");
            return PRE_SKIP;
        }
        if (skip.contains(p.id)) {
            if (dg != null) dg[3]++;
            if (tracing) trace.add("skip " + p.id + " (vulkrow.pack.skip)");
            return PRE_SKIP;
        }
        if (pruneDead && deadPasses().contains(p.id)) {
            if (dg != null) dg[4]++;
            if (tracing) trace.add("skip " + p.id + " (dead: no reader of its outputs)");
            return PRE_SKIP;
        }
        if (reuseShadow && (p.stage.equals("shadow") || p.stage.equals("shadowcomp"))) {
            if (dg != null) dg[5]++;
            if (tracing) trace.add("skip " + p.id + " (shadow maps reused)");
            return PRE_SKIP;
        }
        curPos = pi + 1;
        return PRE_RUN;
    }

    /** records pass {@code p} the legacy way (after its preamble) */
    private void runPass(PassGraph.Pass p, PackFrameInputs in, long[] dg) {
        switch (p.kind) {
            case "fullscreen" -> {
                boolean t = pipelines.containsKey(p.id); // a pass that records nothing gets no timestamp pair
                if (t) gpu.timeBegin(p.id);
                fullscreen(p, in);
                if (t) gpu.timeEnd(p.id);
            }
            case "compute" -> {
                boolean t = pipelines.containsKey(p.id);
                if (t) gpu.timeBegin(p.id);
                compute(p, in);
                if (t) gpu.timeEnd(p.id);
            }
            case "geometry" -> {
                if (isLodPass(p)) {
                    if (!pipelines.containsKey(p.id) && in.lod() != null)
                        createPassPipelines(p, in); // lazily, when the first frame did not run it (only with LODs this frame)
                    boolean t = pipelines.containsKey(p.id) && in.lod() != null;
                    if (t) gpu.timeBegin(p.id);
                    lodGeometry(p, in);
                    if (t) gpu.timeEnd(p.id);
                } else if (!hasBatches(p, in)) {
                    if (dg != null) dg[6]++;
                    if (tracing) trace.add("skip " + p.id + " (no geometry supplied)");
                } else {
                    if (!pipelines.containsKey(p.id))
                        createPassPipelines(p, in); // a class that first appears after the first frame
                    boolean t = pipelines.containsKey(p.id);
                    if (t) gpu.timeBegin(p.id);
                    geometry(p, in);
                    if (t) gpu.timeEnd(p.id);
                }
            }
            case "capture" -> capture(p, in);
            case "flip" -> { if (tracing) trace.add("flip " + p.id + " " + p.flipsAfter + " (frozen in the plan)"); }
            default -> { if (tracing) trace.add("skip " + p.id + " (" + p.kind + ")"); }
        }
    }

    /**
     * {@link #runStages} limited to the passes with index in [lo, hi): the world pass runs the shadow stage up to
     * and including {@link #shadowCasterSplit()}, draws the entity / block entity casters (gap S), then the rest.
     */
    public void runStages(PackFrameInputs in, String from, String toExclusive, boolean holdDepthCaptures, int lo, int hi) {
        passLo = lo;
        passHi = hi;
        try {
            runStages(in, from, toExclusive, holdDepthCaptures);
        } finally {
            passLo = 0;
            passHi = Integer.MAX_VALUE;
        }
    }

    /**
     * index of the shadow-stage geometry pass after which Iris draws the entity and block entity casters (its
     * ShadowRenderer: opaque terrain, entities, block entities, then shadowtex1, then translucent terrain): the last opaque
     * shadow geometry pass naming shadow_entities / shadow_block_entities, -1 when the frame has none.
     */
    public int shadowCasterSplit() {
        int r = -1;
        for (int i = 0; i < frame.passes.size(); i++) {
            PassGraph.Pass p = frame.passes.get(i);
            if (p.kind.equals("capture") && p.id.equals("capture:shadowtex1"))
                break;
            if (p.kind.equals("geometry") && shadowPass(p) && p.geometry != null
                    && (p.geometry.contains("shadow_entities") || p.geometry.contains("shadow_block_entities")))
                r = i;
        }
        return r;
    }

    /** the shadow-stage geometry pass drawing {@code shadowClass} (shadow_entities, ...), null = none */
    public String shadowPassFor(String shadowClass) {
        String k = shadowClass + "@shadow";
        String r = passForClass.get(k);
        if (r == null && !passForClass.containsKey(k)) {
            for (PassGraph.Pass p : frame.passes)
                if (p.kind.equals("geometry") && shadowPass(p) && p.geometry != null && p.geometry.contains(shadowClass)) {
                    r = p.id;
                    break;
                }
            passForClass.put(k, r);
        }
        return r;
    }

    /** the gap of the world pass's shadow casters (after the head segment of the shadow stage) */
    public void enterShadowCasterGap() {
        curGap = R_GAP_S;
    }

    /**
     * Iris copies depthtex2 := depth right before the solid hand (pipeline.beginHand), depthtex1 after it
     * (beginTranslucents). Runs the held depthtex2 capture now and puts the world pass in the hand gap; the other held
     * captures stay for {@link #runHeldCaptures}.
     */
    public void runHandCapture(PackFrameInputs in) {
        heldIdxHand = -1;
        for (int i = 0; i < heldCaptures.size(); i++) {
            PassGraph.Pass p = heldCaptures.get(i);
            if (p != null && p.id.equals("capture:depthtex2")) {
                curPos = HELD;
                heldIdx = i;
                capture(p, in);
                heldCaptures.set(i, null);
                heldIdxHand = i;
            }
        }
        curGap = R_GAP_H;
    }

    /** the depth captures {@link #runStages} held, now (after the world pass's opaque draws) */
    public void runHeldCaptures(PackFrameInputs in) {
        for (int i = 0; i < heldCaptures.size(); i++) {
            if (heldCaptures.get(i) == null) // taken early by runHandCapture
                continue;
            curPos = HELD;
            heldIdx = i;
            capture(heldCaptures.get(i), in);
        }
        heldCaptures.clear();
    }

    /** last segment: end-of-frame copies, depth back, the raster-over composite, present; the backend frame ends */
    public void frameEnd(PackFrameInputs in) {
        framePlanFrameEnd(); // before the end-of-frame copies (a plan still open is dropped, nothing of it after them)
        // end of frame: alt -> main copies for flipped, never-cleared pairs
        if (endCopies == null) {
            List<int[]> l = new ArrayList<>();
            for (PassGraph.Target t : frame.targets.values()) {
                if (!(t.endOfFrameCopy && t.pairNeeded()))
                    continue;
                Integer a = images.get(t.name + "#alt"), m = images.get(t.name + "#main");
                if (a != null && m != null)
                    l.add(new int[]{a, m});
            }
            endCopies = l.toArray(new int[0][]);
        }
        for (int k = 0; k < endCopies.length; k++) {
            int[] am = endCopies[k];
            atOrdered(posEnd, 16 + k, SyncPlan.MUST, Sync.PIPE_XFER, "end copy alt -> main");
            access(am[0], "TRANSFER_READ");
            access(am[1], "TRANSFER_WRITE");
            gpu.copy(am[0], am[1]);
            recorded();
            if (tracing) trace.add("copy " + am[0] + " -> " + am[1] + " (end of frame alt -> main)");
        }
        if (in.depthTo() >= 0 && images.containsKey("depthtex0")) {
            Integer d0 = images.get("depthtex0");
            atOrdered(posEnd, 1000, 0, Sync.PIPE_XFER, "depth back");
            access(d0, "TRANSFER_READ");
            access(in.depthTo(), "TRANSFER_WRITE");
            gpu.blit(d0, in.depthTo());
            recorded();
            if (tracing) trace.add("depth back depthtex0 -> scene depth");
        }
        if (rasterOver >= 0)
            rasterOverComposite();
        if (presentTo >= 0) {
            Integer out = images.get("output");
            atOrdered(posEnd, 1003, 0, Sync.PIPE_XFER, "present");
            access(out, "TRANSFER_READ");
            access(presentTo, "TRANSFER_WRITE");
            gpu.blit(out, presentTo);
            recorded();
            if (tracing) trace.add("present output");
        }
        gpu.endFrame();
        sync.frameEnd();
        if (syncDebug)
            carryTail();
        if (tracing) trace.add("frame end");
    }

    // frame-plan caches (cleared on close)
    private final Map<Integer, Set<String>> flippedCache = new HashMap<>();
    private List<Object[]> clearPlan;
    /** the colortex0 fog-colour clears of this frame's begin (handles, colours as cleared); 0 = none pending */
    private final int[] fogClearImages = new int[4];
    private final float[][] fogClearColours = new float[4][];
    private int fogClears;

    /**
     * Iris clears colortex0 (no explicit clear colour) with the fog colour of THIS frame (its clear pass
     * runs at renderLevel's RenderSystem.clear, after FogRenderer.levelFogColor); Vulkrow's frame begins at WorldRenderEvents.START,
     * where the inputs still hold the previous frame's colour. The world pass calls this before its first recording after the
     * begin (the first substituted draw's attachments, AFTER_SKY, the opaque segment), when the inputs carry the levelFogColor
     * colour (GameInputs.levelFogColor): if it differs from the one cleared, colortex0 is cleared again (nothing has written it
     * since: the pack's begin / shadow / prepare passes run in the opaque segment). Once per frame; true = re-cleared.
     */
    public boolean fogClearNeeded(PackFrameInputs in) {
        if (fogClears == 0)
            return false;
        double[] fog = in == null ? null : in.uniforms().get("fogColor");
        if (fog != null)
            for (int i = 0; i < fogClears; i++) {
                float[] cc = fogClearColours[i];
                if (cc[0] != (float) fog[0] || cc[1] != (float) fog[1] || cc[2] != (float) fog[2])
                    return true;
            }
        fogClears = 0; // unchanged (the steady state): nothing to record, no pass break
        return false;
    }

    /** records the clears {@link #fogClearNeeded} asked for; call outside any render pass */
    public boolean refreshFogClear(PackFrameInputs in) {
        int n = fogClears;
        fogClears = 0;
        if (n == 0 || in == null)
            return false;
        double[] fog = in.uniforms().get("fogColor");
        if (fog == null)
            return false;
        boolean any = false;
        for (int i = 0; i < n; i++) {
            float[] cc = fogClearColours[i];
            if (cc[0] == (float) fog[0] && cc[1] == (float) fog[1] && cc[2] == (float) fog[2])
                continue;
            cc[0] = (float) fog[0];
            cc[1] = (float) fog[1];
            cc[2] = (float) fog[2];
            int h = fogClearImages[i];
            atOneOff();
            access(h, "TRANSFER_WRITE");
            gpu.clear(h, cc);
            recorded();
            if (tracing) trace.add("clear " + h + " " + java.util.Arrays.toString(cc) + " (this frame's fog colour)");
            any = true;
        }
        return any;
    }
    private Set<String> clearPlanSupplied;
    private boolean clearPlanReuse;
    private final Map<String, Integer> inputKeys = new HashMap<>();
    private final Map<String, int[]> clearValueKeys = new HashMap<>();
    private int[][] endCopies;
    private static final String[] DEPTH_ONLY = {"depthtex0"}, DEPTH_AND_SHADOW = {"depthtex0", "shadowtex0"};
    private static final float[] FAR_DEPTH = {1, 0, 0, 0};

    private JsonObject targetsJson() {
        return new JsonObject();
    }

    private List<String> keysOf(String target) {
        if (images.containsKey(target + "#main"))
            return List.of(target + "#main", target + "#alt");
        return List.of(target);
    }

    /** the first frame of this executor did its full clear (targets created or resized) */
    private boolean fullCleared;
    /** how many clear=false images the full clear touched (irisSpecTest) */
    public int fullClearImages;

    /**
     * when the targets are created
     * or resized, Iris clears EVERY colour target once, {@code Clear=false} ones included, with its clear colour (both
     * halves; shadowcolor too). Vulkrow's new images start at zero and the per-frame plan skips clear=false targets, so a
     * pack that never writes such a buffer read vec4(0) instead of its ClearColor (colortex1: white). The executor is
     * rebuilt on resize / dimension / reload, so its first frame is Iris' "full clear required" moment.
     */
    private void fullClearOnce(Set<String> supplied, PackFrameInputs in) {
        if (fullCleared)
            return;
        fullCleared = true;
        for (PassGraph.Target t : frame.targets.values()) {
            if (t.clear || supplied.contains(t.name) || (t.writers.isEmpty() && t.readers.isEmpty()))
                continue; // clear=true targets were cleared above
            if (!t.name.startsWith("colortex") && !t.name.startsWith("shadowcolor"))
                continue;
            float[] cc = clearColour(t, null, in);
            for (String key : keysOf(t.name)) {
                Integer h = images.get(key);
                if (h == null)
                    continue;
                atRegion(R_BEGIN, 1, h, Sync.PIPE_XFER, "clear");
                access(h, "TRANSFER_WRITE");
                gpu.clear(h, cc);
                recorded();
                fullClearImages++;
                if (tracing) trace.add("full clear " + t.name + " " + h + " " + java.util.Arrays.toString(cc));
            }
        }
    }

    private float[] clearColour(PassGraph.Target t, JsonObject unused, PackFrameInputs in) {
        if (t.clearColor != null) {
            float[] v = vec4(t.clearColor);
            if (v != null)
                return v;
        }
        if (t.name.equals("colortex0")) {
            double[] fog = in.uniforms().getOrDefault("fogColor", new double[]{0, 0, 0});
            return new float[]{(float) fog[0], (float) fog[1], (float) fog[2], 1};
        }
        if (t.name.equals("colortex1") || t.name.startsWith("shadowcolor"))
            return new float[]{1, 1, 1, 1};
        FormatCaps.Row row = FormatCaps.of(t.format);
        return row != null && row.promoted() ? new float[]{0, 0, 0, 1} : new float[]{0, 0, 0, 0};
    }

    static float[] vec4(String s) {
        Matcher m = Pattern.compile("-?\\d+(\\.\\d+)?([eE][-+]?\\d+)?").matcher(s.replaceAll("vec4", ""));
        List<Float> l = new ArrayList<>();
        while (m.find())
            l.add(Float.parseFloat(m.group()));
        if (l.isEmpty())
            return null;
        if (l.size() == 1)
            return new float[]{l.get(0), l.get(0), l.get(0), l.get(0)};
        float[] r = new float[4];
        for (int i = 0; i < 4; i++)
            r[i] = i < l.size() ? l.get(i) : (i == 3 ? 1 : 0);
        return r;
    }

    /**
     * one access per image of a program's bindings: an image bound both as a sampler and as storage counts once, as
     * the storage access (a read-modify-write by that program), so the NEXT reader still sees a write and barriers
     */
    /** everything about a pass that is stable from frame to frame (rebuilt only when the inputs' identity changes) */
    static final class PassCache {
        GpuBackend.Draw draw;
        GpuBackend.Dispatch dispatch;
        ByteBuffer ubo;
        int[] mips = new int[0];
        // geometry
        Map<Integer, GpuBackend.Bind> set0, set1;
        int[] colour;
        int depth = -1;
        int[] viewport;
        List<PackFrameInputs.Geometry> geoRef;
        long geoVersion;
        List<PackFrameInputs.Geometry> geo;
        final List<ByteBuffer> batchUbos = new ArrayList<>();
        final List<GpuBackend.GeoBatch> batches = new ArrayList<>();
        List<GpuBackend.GeoDraw> geoDraws;
        // capture
        int capSrc = -1, capDst = -1;
        // LOD pass: vista_terrain_early's own samplers
        Map<Integer, GpuBackend.Bind> earlySet0;
    }

    private final Map<PassGraph.Pass, PassCache> passCache = new java.util.IdentityHashMap<>();
    /**
     * diagnostic (captures): the uniform-block members of the first batch of every geometry pass, decoded from
     * the bytes the GPU reads (not the frame map), "pass id -> member -> values"; matrices left out. Lets a capture show
     * whether a value (atlasSize, renderStage, vulkrow_Uv0Decode ...) reached the draws.
     */
    /**
     * the {@link DrawTrace#KEYS} members of the substituted draw's uniform block as bound
     * ({@code sp.ubo} after {@link #substUniforms} / {@link #runUniforms}); null for a member the program does not declare.
     */
    double[][] traceUbo(SubstPass sp) {
        double[][] out = new double[DrawTrace.KEYS.length][];
        if (sp == null || sp.unit == null || sp.ubo == null)
            return out;
        ByteBuffer b = sp.ubo;
        for (Member mb : layout(sp.unit)) {
            if (mb.cols() > 1 || mb.arr() > 1)
                continue;
            for (int i = 0; i < DrawTrace.KEYS.length; i++)
                if (DrawTrace.KEYS[i].equals(mb.name())) {
                    double[] v = new double[mb.rows()];
                    for (int r = 0; r < mb.rows(); r++) {
                        int pos = mb.off() + r * 4;
                        if (pos + 4 <= b.capacity())
                            v[r] = mb.integer() ? b.getInt(pos) : b.getFloat(pos);
                    }
                    out[i] = v;
                }
        }
        return out;
    }

    public Map<String, Map<String, double[]>> batchUniformDump() {
        Map<String, Map<String, double[]>> out = new java.util.TreeMap<>();
        for (Map.Entry<PassGraph.Pass, PassCache> e : passCache.entrySet()) {
            PassCache c = e.getValue();
            PackData.Unit u = e.getKey().unit == null ? null : data.units.get(e.getKey().unit);
            if (u == null || c.batchUbos.isEmpty())
                continue;
            ByteBuffer b = c.batchUbos.get(0);
            Map<String, double[]> m = new java.util.TreeMap<>();
            for (Member mb : layout(u)) {
                if (mb.cols() > 1 || mb.arr() > 1)
                    continue;
                double[] v = new double[mb.rows()];
                for (int r = 0; r < mb.rows(); r++) {
                    int pos = mb.off() + r * 4;
                    if (pos + 4 <= b.capacity())
                        v[r] = mb.integer() ? b.getInt(pos) : b.getFloat(pos);
                }
                m.put(mb.name(), v);
            }
            out.put(e.getKey().id, m);
        }
        return out;
    }


    private int[] abImg = new int[64];
    private String[] abKind = new String[64];

    private void accessBinds(Map<Integer, GpuBackend.Bind> set0, String storageKind) {
        if (!syncDebug && !sync.declaring())
            return; // a compiled site needs no declarations
        GpuBackend.Bind[] arr = bindArrays.get(set0);
        if (arr == null) {
            arr = set0.values().toArray(new GpuBackend.Bind[0]);
            bindArrays.put(set0, arr);
        }
        if (abImg.length < arr.length) {
            abImg = new int[arr.length];
            abKind = new String[arr.length];
        }
        int n = 0;
        for (GpuBackend.Bind b : arr) {
            if (b.image() < 0)
                continue;
            String k = "STORAGE".equals(b.sampler()) ? storageKind : "SAMPLED_READ";
            int j = 0;
            while (j < n && abImg[j] != b.image())
                j++;
            if (j == n) {
                abImg[n] = b.image();
                abKind[n++] = k;
            } else {
                String a = abKind[j];
                abKind[j] = a.endsWith("WRITE") ? a : k.endsWith("WRITE") ? k : a.startsWith("STORAGE") ? a : k;
            }
        }
        for (int i = 0; i < n; i++)
            access(abImg[i], abKind[i]);
    }

    /** bind maps -> arrays (identity: the maps are cached per pass) */
    private final Map<Map<Integer, GpuBackend.Bind>, GpuBackend.Bind[]> bindArrays = new java.util.IdentityHashMap<>();

    private void unusedAccessBinds() {
    }

    /**
     * every new image is zeroed by the backend (VkPackBackend.createImage records UNDEFINED -> GENERAL and
     * a clear into the current command buffer), so it starts as a TRANSFER_WRITE: the first upload/clear/draw on it then
     * gets its WRITE -> WRITE barrier. Images made by prepare() before the frame stay tracked into it (lastAccess is
     * cleared at the end of a frame, not the start): in game prepare records into the same command buffer as the frame.
     * Only the frame an image is created in pays the barrier.
     */
    private int newImage(GpuBackend.ImageDesc d) {
        int h = gpu.createImage(d);
        owned.set(h);
        sync.created(); // the zeroing clear is not in the schedule: the next site runs isolated (or the frame begin fences)
        if (syncDebug && !untrackedCreateForTest) {
            lastAccess.put(h, "TRANSFER_WRITE");
            noteSinceBarrier(h);
        }
        return h;
    }

    /** negative control for the leak counter (packFullVkRepro -Pmode=old): the pre-fix close kept the SSBOs */
    static boolean keepStorageBuffersForTest;

    /** negative control for the repro (packThreadRepro -PoldCreate): the pre- untracked creation clear */
    static boolean untrackedCreateForTest;

    /** negative control for the repro (packFlightRepro -Pmode=old): the pre- end of frame (every access forgotten) */
    static boolean forgetAtFrameEndForTest;

    /*
     * frames in flight. In game each frame is its own command buffer and frame N+1 is
     * submitted while frame N may still run on the same queue, so forgetting every access at the end of a frame left the
     * first access of frame N+1 with no barrier against frame N's last one (packFlightRepro: WAW end-of-frame alt -> main
     * copy vs the next frame's scene blit into main, WAR copy read vs the next composite draw). gpu.barrier is ONE FULL
     * memory barrier (VkPackBackend: ALL_COMMANDS -> ALL_COMMANDS, MEMORY_WRITE -> MEMORY_READ|WRITE): it orders every
     * earlier command of every image, earlier frames included, before everything after it. So only commands recorded
     * AFTER a frame's last executor barrier can race the next frame: their accesses of executor-owned images are carried
     * into the next frame and dropped at its first barrier; the first conflicting access before that barrier emits it. Imported images
     * (scene colour / depth, atlas) are not carried: their owner writes them between pack frames and the backend
     * transitions them around every blit. Steady-state cost: a barrier only where a real cross-frame conflict exists
     * (Navidson world0: none, barriers per frame unchanged).
     */
    /** executor-owned images (every one goes through newImage) */
    private final java.util.BitSet owned = new java.util.BitSet();
    /**
     * images whose COMMAND may run after the executor's last barrier, in declaration order. access() declares before
     * the command is recorded and may emit the barrier in the middle of one command's declarations (a draw: one barrier
     * per bound image that needs it), so a barrier drops only the entries of commands already recorded (before
     * {@link #cmdStart}); {@link #recorded} marks the end of a command. A missing mark keeps more (more barriers), never fewer.
     */
    private int[] since = new int[64];
    private int nSince, cmdStart;
    private int[] sincePos = new int[256];
    private final java.util.BitSet inSince = new java.util.BitSet();
    /** lastAccess entries carried over from the previous frame's tail (dropped at this frame's first barrier) */
    private final java.util.BitSet carried = new java.util.BitSet();

    private void noteSinceBarrier(int image) {
        if (image < 0 || (inSince.get(image) && sincePos[image] >= cmdStart))
            return;
        if (nSince == since.length)
            since = java.util.Arrays.copyOf(since, nSince * 2);
        if (image >= sincePos.length)
            sincePos = java.util.Arrays.copyOf(sincePos, Math.max(image + 1, sincePos.length * 2));
        inSince.set(image);
        sincePos[image] = nSince;
        since[nSince++] = image;
    }

    /** the command whose accesses were just declared is recorded (the end of a site) */
    private void recorded() {
        sync.after();
        cmdStart = nSince;
    }

    private void barrierEmitted() {
        for (int h = carried.nextSetBit(0); h >= 0; h = carried.nextSetBit(h + 1))
            lastAccess.put(h, null);
        carried.clear();
        // recorded commands are ordered by this barrier; the declarations of the command still pending stay
        inSince.clear();
        int k = 0;
        for (int i = cmdStart; i < nSince; i++) {
            int h = since[i];
            if (inSince.get(h))
                continue;
            inSince.set(h);
            sincePos[h] = k;
            since[k++] = h;
        }
        nSince = k;
        cmdStart = 0;
    }

    /** end of frame: keep only the owned images whose commands ran after the frame's last barrier */
    private void carryTail() {
        if (forgetAtFrameEndForTest) {
            forgetAccesses();
            return;
        }
        int n = 0;
        if (keepH.length < nSince) {
            keepH = new int[since.length];
            keepK = new String[since.length];
        }
        for (int i = 0; i < nSince; i++) {
            int h = since[i];
            String k = lastAccess.get(h);
            if (k != null && owned.get(h)) {
                keepH[n] = h;
                keepK[n++] = k;
            }
        }
        forgetAccesses();
        for (int i = 0; i < n; i++) {
            if (carried.get(keepH[i]))
                continue;
            lastAccess.put(keepH[i], keepK[i]);
            carried.set(keepH[i]);
            noteSinceBarrier(keepH[i]);
        }
        recorded();
    }

    private int[] keepH = new int[64];
    private String[] keepK = new String[64];

    private void forgetAccesses() {
        lastAccess.clear();
        carried.clear();
        inSince.clear();
        nSince = 0;
        cmdStart = 0;
    }

    /** images whose previous-frame access is still carried (tests) */
    int carriedCount() {
        return carried.cardinality();
    }

    /**
     * one access of the command about to be recorded. Declared to the compiled schedule while its site registers
     * (and in debug mode always); in debug mode also run through the old dynamic tracker below, which no longer emits.
     */
    private void access(int image, String kind) {
        if (sync.declaring())
            sync.decl(image, kind);
        if (syncDebug)
            oldAccess(image, kind);
    }

    /** the dynamic tracker (debug only): decides where it would have put its full barrier */
    private void oldAccess(int image, String kind) {
        String last = lastAccess.get(image);
        boolean write = kind.endsWith("WRITE");
        if (last != null && (last.endsWith("WRITE") || write)) {
            sync.oldWould(image);
            barrierEmitted();
        }
        lastAccess.put(image, kind);
        carried.clear(image);
        noteSinceBarrier(image);
    }

    private Integer imageFor(String target, String half) {
        if (target.equals("output"))
            return images.get("output");
        Integer h = images.get(target + "#" + half);
        return h != null ? h : images.get(target);
    }

    private void fullscreen(PassGraph.Pass p, PackFrameInputs in) {
        Integer pipe = pipelines.get(p.id);
        if (pipe == null) {
            if (tracing) trace.add("skip " + p.id + " (no pipeline)");
            return;
        }
        PackData.Unit u = data.units.get(p.unit);
        PassCache c = passCache.get(p);
        int must = mustFor(p);
        if (c != null && c.draw != null && afterPass == null) {
            // steady state: no allocation
            for (int k = 0; k < c.mips.length; k++)
                steadyMip(p, c, k, must);
            steadyDraw(p, c, u, in, must, false);
            return;
        }
        int[] mipHandles = new int[p.mipmapsBefore.size()];
        int nMips = 0;
        mipped = new HashSet<>();
        for (String mip : p.mipmapsBefore) {
            String[] tp = mip.replace("(", "").replace(")", "").split(" ");
            mipped.add(tp[0]);
            Integer h = imageFor(tp[0], tp[1]);
            if (h != null) {
                atOrdered(curPos, 16 + nMips, must, Sync.PIPE_MIPS, p.id);
                mipHandles[nMips++] = h;
                access(h, "TRANSFER_WRITE");
                gpu.generateMips(h);
                recorded();
                if (tracing) trace.add("mips " + tp[0] + "#" + tp[1]);
            }
        }
        Map<Integer, GpuBackend.Bind> set0 = binds(p, u, 0);
        Map<Integer, GpuBackend.Bind> set1 = binds(p, u, 1);
        atOrdered(curPos, 32, must, Sync.PIPE_DRAW, p.id);
        accessBinds(set0, "STORAGE_WRITE"); // a fullscreen program may imageStore too
        accessBuffers(set1);
        int[] colour = new int[attachCount(p, u)];
        List<String> keys = new ArrayList<>();
        int aw = Integer.MAX_VALUE, ah = Integer.MAX_VALUE;
        for (int i = 0; i < p.writes.size(); i++) {
            Map<String, Object> w = p.writes.get(i);
            Integer h = imageFor((String) w.get("target"), (String) w.get("half"));
            if (h == null) {
                problems.add(p.id + ": no image for " + w.get("target") + "/" + w.get("half"));
                sync.cancel();
                return;
            }
            if (i < colour.length) {
                colour[i] = h;
                access(h, "ATTACHMENT_WRITE");
            }
            keys.add(w.get("target") + "#" + w.get("half"));
            aw = Math.min(aw, gpu.desc(h).width());
            ah = Math.min(ah, gpu.desc(h).height());
        }
        int[] viewport = scaledViewport(p.scale, aw, ah);
        c = new PassCache();
        c.ubo = newBlock(u);
        fillUniforms(u, c.ubo, stageVals(p, in.uniforms()), true, 0, 0);
        c.mips = java.util.Arrays.copyOf(mipHandles, nMips);
        c.draw = new GpuBackend.Draw(p.id, pipe, colour, viewport, set0, set1, c.ubo.array());
        passCache.put(p, c);
        gpu.draw(c.draw);
        recorded();
        if (tracing) trace.add("draw " + p.id + " -> " + keys + " viewport " + viewport[2] + "x" + viewport[3] + " reads " + readKeys(p));
        passIndex = frame.passes.indexOf(p);
        drawCount++;
        if (afterPass != null) {
            gpu.endFrame();
            afterPass.accept(p.id, keys);
            gpu.beginFrame();
            forgetAccesses(); // offline debug dumps only: the frame was submitted and waited around afterPass
            sync.full();
        }
    }

    /**
     * {@code scale.<pass> = scale [offsetX offsetY]} as Iris's CompositeRenderer.renderAll sets the viewport:
     * float maths ({@code ViewportData} floats times the int target size) truncated to int, origin {@code (int)(w * offsetX),
     * (int)(h * offsetY)} from the GL bottom-left (targets are in GL row order). Vulkrow rounded the size and dropped the offsets.
     */
    static int[] scaledViewport(Object scale, int w, int h) {
        float s = 1f, ox = 0f, oy = 0f;
        if (scale instanceof List<?> l && !l.isEmpty()) {
            s = ((Number) l.get(0)).floatValue();
            if (l.size() > 2) {
                ox = ((Number) l.get(1)).floatValue();
                oy = ((Number) l.get(2)).floatValue();
            }
        }
        return new int[]{(int) (w * ox), (int) (h * oy), Math.max(1, (int) (w * s)), Math.max(1, (int) (h * s))};
    }

    private void steadyMip(PassGraph.Pass p, PassCache c, int k, int must) {
        int h = c.mips[k];
        atOrdered(curPos, 16 + k, must, Sync.PIPE_MIPS, p.id);
        access(h, "TRANSFER_WRITE");
        gpu.generateMips(h);
        recorded();
    }

    /** the steady fullscreen draw; {@code inScope}: the frame graph opened the pass's scope (PackChainGraph) */
    private void steadyDraw(PassGraph.Pass p, PassCache c, PackData.Unit u, PackFrameInputs in, int must, boolean inScope) {
        atOrdered(curPos, 32, must, Sync.PIPE_DRAW, p.id);
        accessBinds(c.draw.set0(), "STORAGE_WRITE");
        accessBuffers(c.draw.set1());
        for (int h : c.draw.colour())
            access(h, "ATTACHMENT_WRITE");
        fillUniforms(u, c.ubo, stageVals(p, in.uniforms()), true, 0, 0);
        if (inScope)
            ((VkPackBackend) gpu).drawInScope(c.draw);
        else
            gpu.draw(c.draw);
        recorded();
        if (tracing) trace.add("draw " + p.id + " viewport " + c.draw.viewport()[2] + "x" + c.draw.viewport()[3] + " reads " + readKeys(p)
                + (inScope ? " (frame graph)" : ""));
        passIndex = frame.passes.indexOf(p);
        drawCount++;
    }

    // ------------------------------------------------------------------------------------------ segments on the graph

    /**
     * two: one frame-graph plan per runStages range (a SEGMENT: in the replay the whole frame between
     * frameBegin and frameEnd; in game each range the world pass asks for between its own draws), keyed by its pass range.
     */
    private final List<PackChainGraph> segments = new ArrayList<>();
    /** inputs / range of the segment being recorded (the bodies run inside GraphExecutor.record) */
    private PackFrameInputs segIn;
    private int segFrom, segEnd;
    private boolean segHold;
    private long[] segDg;
    private final PackChainGraph.Recorder chainRec = new PackChainGraph.Recorder() {
        @Override
        public void pre(PassGraph.Pass p, int i) {
            flushGraphFull();
            sync.graphOrders = false; // the stage-change hooks (centerDepthSmooth copy) order themselves, outside every scope
            int r = preamble(p, i, segIn, segFrom, segEnd, segHold, segDg);
            sync.graphOrders = true;
            if (r != PRE_RUN && segCur != null) // the plan was built for a pass that is skipped now: rebuilt next frame
                segCur.stale = true;
            gpu.timeBegin(p.id);
        }

        @Override
        public void mip(PassGraph.Pass p, int k) {
            curPos = frame.passes.indexOf(p) + 1;
            steadyMip(p, passCache.get(p), k, mustFor(p));
        }

        @Override
        public void draw(PassGraph.Pass p, boolean inScope) {
            curPos = frame.passes.indexOf(p) + 1;
            steadyDraw(p, passCache.get(p), data.units.get(p.unit), segIn, mustFor(p), inScope);
        }

        @Override
        public void dispatch(PassGraph.Pass p) {
            curPos = frame.passes.indexOf(p) + 1;
            compute(p, segIn);
        }

        @Override
        public void timeEnd(PassGraph.Pass p) {
            gpu.timeEnd(p.id);
        }

        @Override
        public void opaque(PassGraph.Pass p, int i) {
            long a0 = ALLOC_METER ? ALLOC.getCurrentThreadAllocatedBytes() : 0;
            flushGraphFull();
            sync.graphOrders = false; // its own sites record their barriers (no scope is open in an opaque step)
            try {
                if (preamble(p, i, segIn, segFrom, segEnd, segHold, segDg) == PRE_RUN)
                    runPass(p, segIn, segDg);
            } finally {
                sync.graphOrders = true;
                if (ALLOC_METER) segOpaqueAlloc += ALLOC.getCurrentThreadAllocatedBytes() - a0;
            }
        }
    };
    /** the segment being recorded */
    private PackChainGraph segCur;
    /**
     * (-Dvulkrow.pack.allocMeter=true, offline): Java bytes allocated on this thread while segments record, total and
     * inside opaque (legacy) bodies; native path = total - opaque. PackReplay --alloc prints them per steady frame.
     */
    static final boolean ALLOC_METER = Boolean.getBoolean("vulkrow.pack.allocMeter");
    private static final com.sun.management.ThreadMXBean ALLOC = ALLOC_METER
            ? (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean() : null;
    public long segAlloc, segOpaqueAlloc, segRecords;
    /** segments recorded through the frame graph / left on the legacy path (with the reason), for the dump and tests */
    public final List<String> chainReport = new ArrayList<>();

    /** a pending full barrier of a site isolated inside a native step: recorded at the next step outside every scope */
    private void flushGraphFull() {
        if (sync.graphFullPending) {
            sync.graphFullPending = false;
            boolean g = sync.graphOrders;
            sync.graphOrders = false;
            sync.full();
            sync.graphOrders = g;
        }
    }

    /** the stages whose fullscreen / compute passes are NATIVE graph passes (Iris's FULLSCREEN stages and shadowcomp) */
    private static boolean chainStage(String stage) {
        return switch (stage) {
            case "begin", "prepare", "deferred", "composite", "final", "shadowcomp" -> true;
            default -> false;
        };
    }

    /** true when pass {@code p} can be a native graph pass: a fullscreen or compute pass with a pipeline, not skipped or dead */
    private boolean chainMember(PassGraph.Pass p, boolean hold) {
        return chainStage(p.stage) && (p.kind.equals("fullscreen") || p.kind.equals("compute")) && pipelines.containsKey(p.id)
                && !skip.contains(p.id) && !(pruneDead && deadPasses().contains(p.id))
                && !(reuseShadow && p.stage.equals("shadowcomp"));
    }

    /**
     * Records the runStages range [lo, hi) x stages [start, end) as ONE frame-graph plan when every native member is in its
     * steady state (from the second frame); returns false when the caller records it the legacy way. Native members:
     * fullscreen / compute passes of {@link #chainStage}s (the graph declares their accesses and records their barriers);
     * every other pass (geometry, capture, flip, a skipped pass) is an OPAQUE step whose body is the legacy recording with
     * its own SyncPlan barriers, declared to the graph as a read-write of every image and buffer the native steps use (so
     * every later native step waits for it). Steady state allocates nothing.
     */
    private boolean runSegment(PackFrameInputs in, int start, int end, boolean hold, long[] dg, int lo, int hi) {
        if (afterPass != null || !(gpu instanceof VkPackBackend vk) || !vk.graphChains())
            return false;
        int a = lo;
        while (a < hi && STAGES.indexOf(frame.passes.get(a).stage) < start)
            a++;
        int b = a;
        while (b < hi && STAGES.indexOf(frame.passes.get(b).stage) < end)
            b++;
        if (a == b)
            return false;
        int natives = 0;
        for (int j = a; j < b; j++) {
            PassGraph.Pass q = frame.passes.get(j);
            if (chainMember(q, hold)) {
                PassCache c = passCache.get(q);
                if (c == null || (q.kind.equals("compute") ? c.dispatch == null : c.draw == null)) {
                    fpLegacy = true; // this frame's sequence is not a frame plan candidate
                    if (fpCur != null) abandonFramePlan();
                    return false; // a member not in its steady state yet: this frame is legacy (it builds the caches)
                }
                natives++;
            }
        }
        if (FRAME_PLAN) {
            observeRange(a, b, hold);
            if (framePlanRange(vk, in, start, end, hold, dg, a, b))
                return true;
        }
        PackChainGraph ch = null;
        for (int k = 0; k < segments.size(); k++) {
            PackChainGraph x = segments.get(k);
            if (x.lo == a && x.hi == b && x.hold == hold) {
                ch = x;
                break;
            }
        }
        if (ch != null && (ch.stale || !sameMembers(ch, a, b, hold))) {
            ch.close();
            segments.remove(ch);
            ch = null;
        }
        if (ch == null) {
            List<PackChainGraph.Member> ms = new ArrayList<>();
            List<PassGraph.Pass> ps = new ArrayList<>();
            List<Object> cs = new ArrayList<>();
            for (int j = a; j < b; j++) {
                PassGraph.Pass q = frame.passes.get(j);
                ps.add(q);
                if (chainMember(q, hold)) {
                    PassCache c = passCache.get(q);
                    ms.add(new PackChainGraph.Member(q, j, c.draw, c.dispatch, c.mips == null ? new int[0] : c.mips));
                    cs.add(c);
                } else {
                    ms.add(new PackChainGraph.Member(q, j, null, null, null));
                    cs.add(null);
                }
            }
            try {
                ch = PackChainGraph.build(vk, ms, cs.toArray(), chainRec);
            } catch (RuntimeException e) {
                ch = PackChainGraph.ineligible(ps, cs.toArray(), "graph build failed: " + e);
            }
            ch.lo = a;
            ch.hi = b;
            ch.hold = hold;
            segments.add(ch);
            if (chainReport.size() < 256)
                chainReport.add(frame.passes.get(a).stage + ".." + frame.passes.get(b - 1).stage + "@" + a + " " + (b - a) + " passes: "
                        + (ch.why == null ? "frame graph [native " + natives + ": scoped " + ch.scoped + " opaque-raster " + ch.opaque + " compute "
                        + ch.computes + "; legacy bodies " + ch.bodies + "]" : "legacy (" + ch.why + ")"));
        }
        if (ch.exec == null)
            return false;
        if (dg != null)
            for (int j = lo; j < a; j++)
                dg[2]++;
        segIn = in;
        segFrom = start;
        segEnd = end;
        segHold = hold;
        segDg = dg;
        sync.graphOrders = true;
        long a0 = ALLOC_METER ? ALLOC.getCurrentThreadAllocatedBytes() : 0;
        segCur = ch;
        boolean failed = true;
        try {
            ch.record(vk);
            failed = false;
        } catch (RuntimeException e) {
            ch.exec.abandon(); // the next frame starts clean (prepareFrame), the open scope is not ours to end any more
            throw e;
        } finally {
            sync.graphOrders = false;
            segIn = null;
            segDg = null;
            segCur = null;
            if (failed)
                sync.graphFullPending = false; // a scope may still be open: never a barrier on the error path
            else
                flushGraphFull();
            if (ALLOC_METER) {
                segAlloc += ALLOC.getCurrentThreadAllocatedBytes() - a0;
                segRecords++;
            }
        }
        if (tracing) trace.add("segment " + frame.passes.get(a).stage + "@" + a + " (" + (b - a) + " passes) on the frame graph");
        return true;
    }

    // ------------------------------------------------------------------ one frame-graph plan per frame

    /**
     * in game the world pass asks for 3-6 runStages ranges per frame with its own draws between them. In graph mode
     * the whole sequence is ONE plan (as the replay's FULL frame): the ranges' steps in order with a span segment (a gap,
     * {@link PackChainGraph.Member#gap}) between two ranges; GraphExecutor.begin at the frame's first range, advance() at each
     * range, the end of the plan at the last. The plan is keyed by the caster split (the only per-frame shape change of the
     * world pass) and built from the PREVIOUS frame's sequence: decided at the first range of a frame (nothing of the plan is
     * recorded before), every later range must be the plan's next one, else the rest of the frame drops to the per-range
     * segments (steps already recorded stay; imports start after "any earlier write" and SyncPlan keeps the bookkeeping, as
     * between segments). {@code -Dvulkrow.pack.framePlan=false}: per-range segments only (the earlier behaviour).
     */
    static final boolean FRAME_PLAN = !"false".equals(System.getProperty("vulkrow.pack.framePlan"));
    private static final int FP_MAX_RANGES = 8;
    /** frame plans by key, and the last complete sequence of ranges seen per key ({lo, hi, hold} triples) */
    private final List<PackChainGraph> framePlans = new ArrayList<>();
    private final List<int[]> fpSeen = new ArrayList<>();
    /** this frame: ranges observed so far, the plan recording them (null = none / dropped), its next range, decided, key */
    private final int[] fpObs = new int[FP_MAX_RANGES * 3];
    private int fpObsN, fpNext, fpKey;
    private boolean fpDecided, fpLegacy;
    private PackChainGraph fpCur;
    /** frames recorded through a frame plan / frame plans dropped mid-frame (tests, dump) */
    public long framePlanFrames, framePlanDrops;

    /** frameBegin: a plan left open by an aborted frame is dropped, the observation restarts */
    private void framePlanFrameBegin() {
        if (fpCur != null) abandonFramePlan();
        fpObsN = 0;
        fpDecided = false;
        fpLegacy = false;
    }

    /** frameEnd: a plan still open (the frame asked for fewer ranges) is dropped; a clean sequence is kept for the next frame */
    private void framePlanFrameEnd() {
        if (!FRAME_PLAN || !fpDecided) return;
        if (fpCur != null) abandonFramePlan();
        if (fpLegacy || fpObsN == 0 || fpObsN > FP_MAX_RANGES) return;
        int n = fpObsN * 3;
        for (int k = 0; k < fpSeen.size(); k++) {
            int[] sq = fpSeen.get(k);
            if (sq[0] != fpKey) continue;
            if (sq.length == n + 1 && java.util.Arrays.equals(sq, 1, n + 1, fpObs, 0, n)) return; // unchanged: no allocation
            fpSeen.remove(k);
            break;
        }
        int[] sq = new int[n + 1];
        sq[0] = fpKey;
        System.arraycopy(fpObs, 0, sq, 1, n);
        fpSeen.add(sq);
    }

    private void observeRange(int a, int b, boolean hold) {
        if (fpObsN < FP_MAX_RANGES) {
            fpObs[fpObsN * 3] = a;
            fpObs[fpObsN * 3 + 1] = b;
            fpObs[fpObsN * 3 + 2] = hold ? 1 : 0;
        }
        fpObsN++;
    }

    private void abandonFramePlan() {
        fpCur.abandonFrame();
        fpCur = null;
        framePlanDrops++;
        if (tracing) trace.add("frame plan dropped mid-frame (range " + fpNext + ")");
    }

    /** records range [a, b) through this frame's plan; false when the frame has no plan (any more) and the range records alone */
    private boolean framePlanRange(VkPackBackend vk, PackFrameInputs in, int start, int end, boolean hold, long[] dg, int a, int b) {
        if (!fpDecided) {
            fpDecided = true;
            fpKey = passHi < frame.passes.size() ? passHi : -1;
            fpNext = 0;
            fpCur = framePlanFor(vk, fpKey);
            if (fpCur != null) {
                try {
                    fpCur.begin(vk);
                } catch (RuntimeException e) {
                    fpCur.abandonFrame();
                    fpCur = null;
                    throw e;
                }
            }
        }
        if (fpCur == null) return false;
        int[] r = fpCur.ranges;
        int k = fpNext * 3;
        if (k >= r.length || r[k] != a || r[k + 1] != b || (r[k + 2] == 1) != hold || fpCur.beganOn != vk.commandBuffer()) {
            fpCur.stale = true; // the sequence changed: rebuilt from this frame's sequence next frame
            abandonFramePlan();
            return false;
        }
        segIn = in;
        segFrom = start;
        segEnd = end;
        segHold = hold;
        segDg = dg;
        sync.graphOrders = true;
        long a0 = ALLOC_METER ? ALLOC.getCurrentThreadAllocatedBytes() : 0;
        segCur = fpCur;
        boolean failed = true;
        try {
            boolean gap = fpCur.advance();
            fpNext++;
            boolean last = fpNext * 3 == r.length;
            if (gap == last) // the plan and its range list disagree (never expected): stop using it
                throw new IllegalStateException("frame plan: advance " + (gap ? "stopped at a gap after the last range" : "ended before the last range"));
            if (last) {
                fpCur = null;
                framePlanFrames++;
            }
            failed = false;
        } catch (RuntimeException e) {
            if (fpCur != null) {
                fpCur.stale = true;
                abandonFramePlan();
            }
            throw e;
        } finally {
            sync.graphOrders = false;
            segIn = null;
            segDg = null;
            segCur = null;
            if (failed)
                sync.graphFullPending = false; // a scope may still be open: never a barrier on the error path
            else
                flushGraphFull();
            if (ALLOC_METER) {
                segAlloc += ALLOC.getCurrentThreadAllocatedBytes() - a0;
                segRecords++;
            }
        }
        if (tracing) trace.add("frame plan range " + (fpNext - 1) + ": " + frame.passes.get(a).stage + "@" + a + " (" + (b - a) + " passes)");
        return true;
    }

    /** the usable frame plan for {@code key}: the existing one when its members are unchanged, else one built from the last sequence */
    private PackChainGraph framePlanFor(VkPackBackend vk, int key) {
        PackChainGraph fp = null;
        for (int k = 0; k < framePlans.size(); k++)
            if (framePlans.get(k).key == key) {
                fp = framePlans.get(k);
                break;
            }
        if (fp != null && (fp.stale || !sameFrameMembers(fp))) {
            fp.close();
            framePlans.remove(fp);
            fp = null;
        }
        if (fp != null) return fp.exec != null ? fp : null;
        int[] sq = null;
        for (int k = 0; k < fpSeen.size(); k++)
            if (fpSeen.get(k)[0] == key) {
                sq = fpSeen.get(k);
                break;
            }
        if (sq == null || sq.length < 7) return null; // never seen, or one range (its segment plan is already the whole frame)
        List<PackChainGraph.Member> ms = new ArrayList<>();
        List<PassGraph.Pass> ps = new ArrayList<>();
        List<Object> cs = new ArrayList<>();
        int natives = 0;
        for (int i = 1; i < sq.length; i += 3) {
            if (i > 1) ms.add(PackChainGraph.Member.gap(i / 3));
            for (int j = sq[i]; j < sq[i + 1]; j++) {
                PassGraph.Pass q = frame.passes.get(j);
                ps.add(q);
                if (chainMember(q, sq[i + 2] == 1)) {
                    PassCache c = passCache.get(q);
                    if (c == null || (q.kind.equals("compute") ? c.dispatch == null : c.draw == null))
                        return null; // not steady (cannot happen right after a clean frame; checked anyway)
                    ms.add(new PackChainGraph.Member(q, j, c.draw, c.dispatch, c.mips == null ? new int[0] : c.mips));
                    cs.add(c);
                    natives++;
                } else {
                    ms.add(new PackChainGraph.Member(q, j, null, null, null));
                    cs.add(null);
                }
            }
        }
        try {
            fp = PackChainGraph.build(vk, ms, cs.toArray(), chainRec);
        } catch (RuntimeException e) {
            fp = PackChainGraph.ineligible(ps, cs.toArray(), "frame plan build failed: " + e);
        }
        fp.ranges = java.util.Arrays.copyOfRange(sq, 1, sq.length);
        fp.key = key;
        framePlans.add(fp);
        if (fp.exec != null) // the per-range segments of this sequence are not used any more while the plan holds
            for (int i = 0; i < fp.ranges.length; i += 3)
                for (int k = segments.size() - 1; k >= 0; k--) {
                    PackChainGraph x = segments.get(k);
                    if (x.lo == fp.ranges[i] && x.hi == fp.ranges[i + 1] && x.hold == (fp.ranges[i + 2] == 1)) {
                        x.close();
                        segments.remove(k);
                    }
                }
        if (chainReport.size() < 256) {
            StringBuilder sb = new StringBuilder("frame plan split " + key + " ranges " + fp.ranges.length / 3 + " [");
            for (int i = 0; i < fp.ranges.length; i += 3)
                sb.append(i > 0 ? " | " : "").append(frame.passes.get(fp.ranges[i]).stage).append("..")
                        .append(frame.passes.get(fp.ranges[i + 1] - 1).stage).append('@').append(fp.ranges[i]);
            chainReport.add(sb.append("] ").append(ps.size()).append(" passes: ").append(fp.why == null ? "frame graph [native " + natives
                    + ": scoped " + fp.scoped + " opaque-raster " + fp.opaque + " compute " + fp.computes + "; legacy bodies " + fp.bodies
                    + "; gaps " + fp.gaps + "]" : "legacy (" + fp.why + ")").toString());
        }
        return fp.exec != null ? fp : null;
    }

    /** every range of the frame plan still has the members it was built from */
    private boolean sameFrameMembers(PackChainGraph fp) {
        int o = 0;
        int[] r = fp.ranges;
        for (int i = 0; i < r.length; i += 3)
            for (int j = r[i]; j < r[i + 1]; j++, o++) {
                PassGraph.Pass q = frame.passes.get(j);
                Object c = chainMember(q, r[i + 2] == 1) ? passCache.get(q) : null;
                if (fp.caches[o] != c)
                    return false;
            }
        return true;
    }

    /** the segment's members are still the same: native / opaque per pass and the native passes' PassCache objects */
    private boolean sameMembers(PackChainGraph ch, int a, int b, boolean hold) {
        for (int j = a; j < b; j++) {
            PassGraph.Pass q = frame.passes.get(j);
            Object c = chainMember(q, hold) ? passCache.get(q) : null;
            if (ch.caches[j - a] != c)
                return false;
        }
        return true;
    }

    /** vertex buffers of the supplied geometry, created once per Geometry object (replay) */
    private final Map<PackFrameInputs.Geometry, Integer> vertexBuffers = new java.util.IdentityHashMap<>();

    /**
     * Iris's default normals texel is bytes (127, 127, 255, 255) (PBRType.NORMAL 0x7F7FFFFF through
     * NativeImageBackedSingleColorTexture). 0.5f encodes to 128 (TexelCodec rounds), which tilts every unmapped normal by
     * +1/255 in x and y where Iris tilts it by -1/255 (Bliss refraction / SSR normals). -Dvulkrow.pack.normals128=true = the old 128.
     */
    static final boolean NORMALS_128 = Boolean.getBoolean("vulkrow.pack.normals128");

    /** the geometry textures (atlas, normals, specular) or Iris' defaults */
    private Integer geoTexture(String res, PackFrameInputs in) {
        String k = res.startsWith("atlas normals") ? "normals" : res.startsWith("atlas specular") ? "specular" : "tex";
        String key = "geo:" + k;
        Integer ext = in.geometryImages().get(key);
        if (ext != null)
            return ext; // owned by the renderer: never freed by the executor
        Integer h = images.get(key);
        if (h != null)
            return h;
        int[] ex = in.geometryTextures().contains(key) ? in.extent(key) : null;
        float[] px = ex != null ? in.image(key) : null;
        int w = ex != null ? ex[0] : 1, hh = ex != null ? ex[1] : 1;
        if (px == null)
            px = switch (k) {
                case "normals" -> NORMALS_128 ? new float[]{0.5f, 0.5f, 1f, 1f} : new float[]{127 / 255f, 127 / 255f, 1f, 1f};
                case "specular" -> new float[]{0, 0, 0, 0};
                default -> new float[]{1, 1, 1, 1};
            };
        h = newImage(new GpuBackend.ImageDesc("pack:" + key, "R8G8B8A8_UNORM", w, hh, 1, 1, Set.of("SAMPLED", "TRANSFER_DST")));
        atOneOff();
        access(h, "TRANSFER_WRITE");
        gpu.upload(h, px);
        recorded();
        images.put(key, h);
        return h;
    }

    /**
     * One geometry pass: every supplied batch of its classes in ONE render pass instance with depth. Main:
     * gl_ModelViewMatrix = gbufferModelView, gl_ProjectionMatrix = gbufferProjection, depth = depthtex0; shadow:
     * shadowModelView / shadowProjection, depth = shadowtex0. gl_Vertex = camera-relative position (decode folds the
     * wide vertex's 1/2048 grid, its +4 offset and the section origin, as Iris' vaPosition + chunkOffset).
     */
    // per-batch uniform scratch (reused; the backend copies each block when it records the draw)
    private final double[] gUv0 = {1, 0, 0, 0};
    private final double[] gDecode = new double[4], gViewInv = new double[16], gProjInv = new double[16], gMvp = new double[16],
            gNormal = new double[9], gTmp = new double[16], gStage = new double[1];
    private static final double[] MINUS_ONE = {-1}, ZERO1 = {0}, NORMAL_IDENTITY = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    private final Map<String, double[]> gPer = new HashMap<>();
    /** frame-map keys of fogMode / fogShape as Iris's gbuffer programs see them (FogMode.PER_VERTEX) */
    static final String GBUFFER_FOG_MODE = "vulkrow_gbufferFogMode", GBUFFER_FOG_SHAPE = "vulkrow_gbufferFogShape";

    /**
     * Iris's FogUniforms in FogMode.PER_VERTEX for gbuffer draws (the frame map holds FogMode.OFF's 0 / -1).
     * plus the terrain fog state Iris's gbuffer programs are bound under (fogStart / fogEnd / gl_Fog,
     * {@link IrisFog}); shadow programs are bound before the sky fog is set, so they keep the frame values.
     */
    private void gbufferFog(Map<String, double[]> base, boolean shadow) {
        double[] m = base.get(GBUFFER_FOG_MODE), sh = base.get(GBUFFER_FOG_SHAPE);
        if (m != null && sh != null) {
            gPer.put("fogMode", m);
            gPer.put("fogShape", sh);
        }
        for (String k : TERRAIN_FOG_KEYS) // back to the frame value, then the terrain view on top
            if (gPer.containsKey(k))
                gPer.put(k, MutableLayered.INHERIT);
        if (!shadow)
            IrisFog.applyTerrain(base, gPer);
    }

    private final double[] gAlphaRef = new double[1], gSkyFogStart = new double[1], gSkyFogEnd = new double[1];

    /**
     * Iris's alphaTestRef / iris_currentAlphaTest = the drawing program's AlphaTest reference
     * (ExtendedShader.apply -> CapturedRenderingState.setCurrentAlphaTest; 0 for ALWAYS, 0.1 cutout, 0.0001 non-zero). Vulkrow
     * never wrote it: a pack's own initialiser (Photon gbuffers_all_solid: 0.1) or 0 stood in. Returns {@code at}.
     */
    private double[] alphaTestRef(double[] at) {
        gAlphaRef[0] = alphaRefOf(at);
        gPer.put("alphaTestRef", gAlphaRef);
        return at;
    }

    /** the reference of an {@link PackGlsl#ALPHA_TEST_MEMBER} value (function code, reference) */
    static double alphaRefOf(double[] at) {
        return at != null && at.length > 1 ? at[1] : 0;
    }

    private static final String[] TERRAIN_FOG_KEYS = {"fogStart", "fogEnd", IrisFog.GL_FOG};
    private static final String[] STAGE_KEYS = {"blendFunc", "fogStart", "fogEnd", IrisFog.GL_FOG};
    private final Map<String, double[]> stageTop = new HashMap<>();
    private final MutableLayered stageLayer = new MutableLayered(stageTop);

    { // the keys stay in the map (INHERIT = unset): a put on a present key reuses its node, clear() + put allocated one per pass
        for (String k : STAGE_KEYS)
            stageTop.put(k, MutableLayered.INHERIT);
    }

    /** the frame values as a fullscreen / compute program of this pass's stage sees them (deferred: terrain fog) */
    private Map<String, double[]> stageVals(PassGraph.Pass p, Map<String, double[]> base) {
        double[] bf = IrisBlendFunc.override(p); // Iris blendFunc: full-screen passes run unblended unless blend.<program>
        if (!IrisFog.terrainFogStage(p.stage) && bf == null)
            return base;
        for (String k : STAGE_KEYS)
            stageTop.put(k, MutableLayered.INHERIT);
        boolean any = bf != null;
        if (any)
            stageTop.put("blendFunc", bf);
        if (IrisFog.terrainFogStage(p.stage)) {
            IrisFog.applyTerrain(base, stageTop);
            any |= stageTop.get("fogStart") != MutableLayered.INHERIT;
        }
        if (!any)
            return base;
        stageLayer.base = base;
        return stageLayer;
    }
    private final MutableLayered gLayer = new MutableLayered(gPer);

    /** {@link Layered} with a replaceable base (the frame's uniform map) */
    static final class MutableLayered extends java.util.AbstractMap<String, double[]> {
        final Map<String, double[]> top;
        Map<String, double[]> base = Map.of();

        MutableLayered(Map<String, double[]> top) {
            this.top = top;
        }

        /** a top entry holding this array falls through to the base (an allocation-free "unset") */
        static final double[] INHERIT = new double[0];

        @Override
        public double[] get(Object k) {
            double[] v = top.get(k);
            return v != null && v != INHERIT ? v : base.get(k);
        }

        @Override
        public Set<Entry<String, double[]>> entrySet() {
            Map<String, double[]> m = new HashMap<>(base);
            top.forEach((k, v) -> {
                if (v != INHERIT)
                    m.put(k, v);
            });
            return m.entrySet();
        }
    }

    /**
     * One geometry pass: every supplied batch of its classes in ONE render pass instance with depth. Main:
     * gl_ModelViewMatrix = gbufferModelView, gl_ProjectionMatrix = gbufferProjection, depth = depthtex0; shadow:
     * shadowModelView / shadowProjection, depth = shadowtex0. gl_Vertex = camera-relative position (decode folds the
     * wide vertex's 1/2048 grid, its +4 offset and the section origin, as Iris' vaPosition + chunkOffset).
     * bindings, attachments, batch objects and uniform blocks are cached per pass while the inputs' geometry
     * list is the same object; the per-batch values are written into reused scratch arrays.
     */
    private void geometry(PassGraph.Pass p, PackFrameInputs in) {
        Integer pipe = pipelines.get(p.id);
        if (pipe == null) {
            if (tracing) trace.add("skip " + p.id + " (no pipeline)");
            return;
        }
        boolean shadow = shadowPass(p);
        PackData.Unit u = data.units.get(p.unit);
        PassCache c = passCache.get(p);
        if (c == null || c.set0 == null) {
            c = new PassCache();
            mipped = Set.of();
            geoIn = in;
            c.set0 = binds(p, u, 0);
            c.set1 = binds(p, u, 1);
            geoIn = null;
            c.colour = new int[p.writes.size()];
            for (int i = 0; i < c.colour.length; i++) {
                Map<String, Object> w = p.writes.get(i);
                Integer h = imageFor((String) w.get("target"), (String) w.get("half"));
                if (h == null) {
                    problems.add(p.id + ": no image for " + w.get("target") + "/" + w.get("half"));
                    return;
                }
                c.colour[i] = h;
            }
            Integer depth = images.get(shadow ? "shadowtex0" : "depthtex0");
            if (depth == null) {
                problems.add(p.id + ": no depth image");
                return;
            }
            c.depth = depth;
            GpuBackend.ImageDesc dd = gpu.desc(depth);
            c.viewport = new int[]{0, 0, dd.width(), dd.height()};
            passCache.put(p, c);
        }
        Map<String, double[]> base = in.uniforms();
        double[] view = shadow ? base.get("shadowModelView") : base.get("gbufferModelView");
        double[] proj = shadow ? base.get("shadowProjection") : base.get("gbufferProjection");
        if (view == null || proj == null) {
            problems.add(p.id + ": no " + (shadow ? "shadow" : "gbuffer") + " matrices in the inputs");
            return;
        }
        List<PackFrameInputs.Geometry> all = in.geometry();
        boolean sameList = c.geoRef == all && c.geoVersion == in.geometryVersion();
        if (!sameList) {
            c.geoRef = all;
            c.geoVersion = in.geometryVersion();
            c.geo = batchesFor(p, in);
            c.batches.clear();
            c.geoDraws = null;
            ensureLayouts(p, c.geo);
        }
        Mat.invert(view, gViewInv);
        Mat.invert(proj, gProjInv);
        Mat.mul(proj, view, gMvp);
        Mat.normal(view, gTmp, gNormal);
        gPer.put("vulkrow_ModelViewMatrix", view);
        gPer.put("vulkrow_ModelViewMatrixInverse", gViewInv);
        gPer.put("vulkrow_ProjectionMatrix", proj);
        gPer.put("vulkrow_ProjectionMatrixInverse", gProjInv);
        // the core-profile names (Iris "implicit uniforms": modelViewMatrix, projectionMatrix, normalMatrix) used
        // by core-style programs such as Navidson's gbuffers_line (vaPosition/vaNormal)
        gPer.put("modelViewMatrix", view);
        gPer.put("modelViewMatrixInverse", gViewInv);
        gPer.put("projectionMatrix", proj);
        gPer.put("projectionMatrixInverse", gProjInv);
        gPer.put("normalMatrix", gNormal);
        gPer.put("vulkrow_ModelViewProjectionMatrix", gMvp);
        gPer.put("vulkrow_NormalMatrix", gNormal);
        gPer.put("vulkrow_TextureMatrix", VANILLA_TEXTURE_MATRICES);
        gPer.put("blockEntityId", MINUS_ONE);
        gPer.put("entityId", MINUS_ONE);
        gPer.put("vulkrow_VertexDecode", gDecode);
        gPer.put(PackGlsl.UV0_DECODE, gUv0);
        gPer.put("renderStage", gStage);
        gPer.put("blendFunc", IrisBlendFunc.terrain(p, "gbuffers-translucent".equals(p.stage))); // Iris blendFunc (GL state)
        gbufferFog(in.uniforms(), shadow); // (b2)
        gLayer.base = base;
        int vw = 0, vh = 0;
        int quads = 0;
        ByteBuffer tmpl = null; // first plain batch's block; later plain batches copy it and patch PER_BATCH_KEYS
        Member[] patch = perBatchMembers(u);
        for (int i = 0; i < c.geo.size(); i++) {
            PackFrameInputs.Geometry g = c.geo.get(i);
            if (c.batchUbos.size() <= i)
                c.batchUbos.add(newBlock(u));
            ByteBuffer ub = c.batchUbos.get(i);
            double[] o = g.origin();
            boolean wideV = "wide-terrain".equals(g.layout());
            gDecode[0] = wideV ? 1.0 / 2048 : 1;
            gDecode[1] = (wideV ? 4 : 0) + o[0];
            gDecode[2] = (wideV ? 4 : 0) + o[1];
            gDecode[3] = (wideV ? 4 : 0) + o[2];
            gPer.put("chunkOffset", o);
            // gl_TextureMatrix[0] is the identity as
            // in Iris and the wide vertex's x32768 uv grid is decoded into gl_MultiTexCoord0 itself, so mc_midTexCoord
            // (true uv) and gl_MultiTexCoord0 agree (Complementary: midCoord = gl_TextureMatrix[0] * mc_midTexCoord)
            gUv0[0] = wideV ? dev.elemore.vulkrow.shaderpack.mesh.WideTerrainVertex.UV0_TO_UNIT : 1;
            // Iris's u_TexCoordShrink net nudge, (1 / atlas size) / 2^subTexelBits per axis, signed per corner by
            // the vertex's uv bias bits (WideTerrainVertex.uvBiasBits); 0 for every other layout
            double[] atlasSize = wideV ? in.uniforms().get("atlasSize") : null;
            gUv0[1] = atlasSize != null ? dev.elemore.vulkrow.shaderpack.mesh.WideTerrainVertex.uvNudge(atlasSize[0]) : 0;
            gUv0[2] = atlasSize != null ? dev.elemore.vulkrow.shaderpack.mesh.WideTerrainVertex.uvNudge(atlasSize[1]) : 0;
            gPer.put("vulkrow_TextureMatrix", VANILLA_TEXTURE_MATRICES);
            gStage[0] = renderStage(g.geometryClass(), shadow);
            gPer.put(PackGlsl.ALPHA_TEST_MEMBER, alphaTestRef(alphaTest(p.alphaTest, g.geometryClass())));
            boolean viewSpace = g.geometryClass().startsWith("hand");
            if (viewSpace) { // the hand is drawn in view space (vanilla: its own model-view, identity camera rotation)
                gPer.put("modelViewMatrix", IDENTITY);
                gPer.put("modelViewMatrixInverse", IDENTITY);
                gPer.put("normalMatrix", NORMAL_IDENTITY);
                gPer.put("vulkrow_ModelViewMatrix", IDENTITY);
                gPer.put("vulkrow_ModelViewMatrixInverse", IDENTITY);
                gPer.put("vulkrow_ModelViewProjectionMatrix", proj);
                gPer.put("vulkrow_NormalMatrix", NORMAL_IDENTITY);
            }
            Map<String, double[]> extra = g.uniforms();
            if (extra != null)
                gPer.putAll(extra);
            if (extra == null && !viewSpace && tmpl != null) {
                System.arraycopy(tmpl.array(), 0, ub.array(), 0, ub.capacity());
                for (Member m : patch) {
                    double[] v = gLayer.get(m.name());
                    writeMember(ub, m, v != null ? v : m.fallback());
                }
            } else {
                fillUniforms(u, ub, gLayer, false, vw, vh);
                if (extra == null && !viewSpace)
                    tmpl = ub;
            }
            if (extra != null)
                for (String k : extra.keySet()) { // back to the frame's value (or the per-draw default) for the next batch
                    double[] bv = base.get(k);
                    gPer.put(k, bv != null ? bv : k.equals("entityId") || k.equals("blockEntityId") ? MINUS_ONE : ZERO1);
                }
            if (extra != null && extra.containsKey("renderStage"))
                gPer.put("renderStage", gStage); // a per-batch stage (moon) must not replace the shared slot
            if (viewSpace) {
                gPer.put("modelViewMatrix", view);
                gPer.put("modelViewMatrixInverse", gViewInv);
                gPer.put("normalMatrix", gNormal);
                gPer.put("vulkrow_ModelViewMatrix", view);
                gPer.put("vulkrow_ModelViewMatrixInverse", gViewInv);
                gPer.put("vulkrow_ModelViewProjectionMatrix", gMvp);
                gPer.put("vulkrow_NormalMatrix", gNormal);
            }
            if (c.batches.size() <= i) {
                Integer vb = g.indirect() != null ? Integer.valueOf(-1) : vertexBuffers.get(g);
                if (vb == null) {
                    vb = gpu.createVertexBuffer("pack:geo " + g.geometryClass(), g.vertices().duplicate());
                    vertexBuffers.put(g, vb);
                }
                c.batches.add(new GpuBackend.GeoBatch(ub.array(), vb, g.quads(), 0L, 0L, g.indirect()));
            }
            quads += g.quads();
        }
        gLayer.base = Map.of();
        if (c.geoDraws == null) {
            // one GeoDraw (render pass instance) per vertex layout, each with its pipeline variant
            c.geoDraws = new ArrayList<>();
            List<String> lays = passLayouts.getOrDefault(p.id, List.of("wide-terrain"));
            for (int li = 0; li < lays.size(); li++) {
                List<GpuBackend.GeoBatch> sub = new ArrayList<>();
                for (int i = 0; i < c.geo.size(); i++)
                    if (lays.get(li).equals(c.geo.get(i).layout()) || (li == 0 && c.geo.get(i).layout() == null))
                        sub.add(c.batches.get(i));
                Integer lp = pipelines.get(li == 0 ? p.id : p.id + "|" + lays.get(li));
                if (!sub.isEmpty() && lp != null)
                    c.geoDraws.add(new GpuBackend.GeoDraw(p.id, lp, c.colour, c.depth, c.viewport, c.set0, c.set1, sub));
            }
        }
        for (int di = 0; di < c.geoDraws.size(); di++) {
            // one render pass instance per vertex layout, each writing the same attachments (a REPEAT site)
            atOrdered(curPos, 32, SyncPlan.REPEAT, Sync.PIPE_DRAW, p.id);
            // storage images in a geometry program are written (shadow voxelisation: imageStore from the shadow pass)
            accessBinds(c.set0, "STORAGE_WRITE");
            accessBuffers(c.set1);
            for (int h : c.colour)
                access(h, "ATTACHMENT_WRITE");
            access(c.depth, "ATTACHMENT_WRITE");
            gpu.drawGeometry(c.geoDraws.get(di));
            recorded();
        }
        if (tracing) trace.add("geometry " + p.id + " + " + (shadow ? "shadowtex0" : "depthtex0") + " batches " + c.batches.size()
                + " quads " + quads + " reads " + readKeys(p));
        if (GEO_DIAG && geoDiagFrame % 600 < 2)
            geoDiag(p, in, c, pipe, quads);
        drawCount++;
        if (afterPass != null) { // offline per-pass dumps include geometry passes (water blend checks)
            passIndex = frame.passes.indexOf(p);
            List<String> keys = new ArrayList<>();
            for (Map<String, Object> w : p.writes)
                if (w.get("target") instanceof String t && !t.equals("output"))
                    keys.add(images.containsKey(t + "#" + w.get("half")) ? t + "#" + w.get("half") : t);
            gpu.endFrame();
            afterPass.accept(p.id, keys);
            gpu.beginFrame();
            forgetAccesses();
            sync.full();
        }
    }

    /** diagnostic (-Dvulkrow.pack.geoDiag=true): per geometry pass, twice every 600 frames, what the pass drew */
    static final boolean GEO_DIAG = Boolean.getBoolean("vulkrow.pack.geoDiag");
    long geoDiagFrame;

    private void geoDiag(PassGraph.Pass p, PackFrameInputs in, PassCache c, Integer pipe, int quads) {
        Map<String, Integer> hist = new java.util.TreeMap<>();
        int ind = 0, indDraws = 0;
        for (PackFrameInputs.Geometry g : in.geometry()) {
            hist.merge(String.valueOf(g.geometryClass()), 1, Integer::sum);
            if (g.indirect() != null) {
                ind++;
                indDraws += g.indirect().drawCount();
            }
        }
        int sub = 0;
        if (c.geoDraws != null)
            for (GpuBackend.GeoDraw d : c.geoDraws)
                sub += d.batches().size();
        System.out.println("VULKROW-GEODIAG frame " + geoDiagFrame + " pass " + p.id + " classes " + p.geometry + " pipe " + pipe
                + " in.geometry " + in.geometry().size() + " v" + in.geometryVersion() + " " + hist + " indirect " + ind + "/" + indDraws
                + " | c.geo " + (c.geo == null ? -1 : c.geo.size()) + " batches " + c.batches.size() + " geoDraws "
                + (c.geoDraws == null ? -1 : c.geoDraws.size()) + " drawBatches " + sub + " quads " + quads
                + " layouts " + passLayouts.get(p.id) + " batchLayouts " + (c.geo == null ? "-" : c.geo.stream().map(g -> String.valueOf(g.layout())).distinct().toList()));
    }

    /** gl_TextureMatrix[0] identity (true uvs; also the wide terrain vertex), [1] the lightmap matrix (0..240 raw light -> texel centres of the 16x16 lightmap) */
    static final double[] VANILLA_TEXTURE_MATRICES = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1,
            1 / 256.0, 0, 0, 0, 0, 1 / 256.0, 0, 0, 0, 0, 1 / 256.0, 0, 8 / 256.0, 8 / 256.0, 8 / 256.0, 1};

    private static final String[] ALPHA_FUNCS = {"ALWAYS", "NEVER", "LESS", "EQUAL", "LEQUAL", "GREATER", "NOTEQUAL", "GEQUAL"};
    static final double[] ALPHA_ALWAYS = {0, 0}, ALPHA_ONE_TENTH = {5, 0.1}, ALPHA_NON_ZERO = {5, 0.0001};
    private static final Map<Object, double[]> ALPHA_DIRECTIVES = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<Object, double[]> ALPHA_BY_IDENTITY = new java.util.IdentityHashMap<>();

    /**
     * the alpha test of one draw, as {@link PackGlsl#ALPHA_TEST_MEMBER} (function code, reference). The pack's
     * {@code alphaTest.<program>} directive wins ("off" = always); otherwise Iris' per-render-type defaults
     * (ShaderKey and its terrain program table): cutout terrain and its shadow, entities, block entities, hand, particles, weather,
     * clouds and the crumbling overlay test {@code > 0.1}; textured/basic, glint and eyes {@code > 0.0001}; solid and
     * translucent terrain, sky, lines, lightning and beacon beams do not test. Returned arrays are shared: never write them.
     */
    public static double[] alphaTest(Object directive, String geometryClass) {
        double[] d = directiveTest(directive);
        if (d != null)
            return d;
        String c = geometryClass == null ? "" : geometryClass;
        if (c.startsWith("shadow:"))
            c = c.substring(7);
        else if (c.startsWith("shadow_"))
            c = c.substring(7);
        if (c.startsWith("terrain_cutout") || c.startsWith("entities") || c.startsWith("block_entities") || c.startsWith("hand")
                || c.startsWith("particles") || c.equals("weather") || c.equals("clouds") || c.startsWith("damaged")
                || c.equals("block"))
            return ALPHA_ONE_TENTH;
        // the eyes class is "spider_eyes" (the old "spidereyes" never matched; Iris ShaderKey ENTITIES_EYES is
        // NON_ZERO_ALPHA); lightning has no test in Iris (LIGHTNING / SHADOW_LIGHTNING AlphaTests.OFF), it was 0.1 here
        if (c.startsWith("textured") || c.startsWith("basic") || c.startsWith("armor_glint") || c.equals("spider_eyes"))
            return ALPHA_NON_ZERO;
        return ALPHA_ALWAYS;
    }

    /**
     * the alpha test of a substituted draw whose Iris ShaderKey is known: the pack's {@code alphaTest.<program>}
     * directive wins, else the key's own test ({@code keyDefault}, e.g. ENTITIES_SOLID off, ENTITIES_CUTOUT 0.1, the sunrise
     * fan's SKY_BASIC_COLOR and the glint NON_ZERO). Iris: ExtendedShader's alpha = directive override or ShaderKey.getAlphaTest.
     */
    public static double[] alphaTest(Object directive, double[] keyDefault) {
        double[] d = directiveTest(directive);
        return d != null ? d : keyDefault;
    }

    /** the pack's alphaTest directive as a test, null = none / "vanilla" / unparseable */
    private static double[] directiveTest(Object directive) {
        if (directive == null || "vanilla".equals(directive))
            return null;
        // a Map directive's hashCode() allocates an iterator, so
        // the per-draw lookup goes by identity first (pass fields are stable instances; no allocation per frame)
        synchronized (ALPHA_BY_IDENTITY) {
            double[] d = ALPHA_BY_IDENTITY.get(directive);
            if (d == null && !ALPHA_BY_IDENTITY.containsKey(directive)) {
                d = ALPHA_DIRECTIVES.computeIfAbsent(directive, FrameExecutor::alphaDirective);
                if (ALPHA_BY_IDENTITY.size() < 4096)
                    ALPHA_BY_IDENTITY.put(directive, d);
            }
            return d;
        }
    }

    private static double[] alphaDirective(Object d) {
        if (d instanceof String s && (s.equalsIgnoreCase("off") || s.equalsIgnoreCase("false")))
            return ALPHA_ALWAYS;
        if (d instanceof Map<?, ?> m && m.get("func") instanceof String f && m.get("ref") instanceof Number ref) {
            for (int i = 0; i < ALPHA_FUNCS.length; i++)
                if (ALPHA_FUNCS[i].equalsIgnoreCase(f))
                    return new double[]{i, ref.doubleValue()};
        }
        return null;
    }

    /**
     * the renderStage uniform of a draw, the ordinal of Iris' WorldRenderingPhase, which is also what
     * {@link dev.elemore.vulkrow.shaderpack.StandardMacros} defines as MC_RENDER_STAGE_* (the two came from one list so
     * they cannot drift again: an earlier table used other numbers, solid terrain read as MC_RENDER_STAGE_STARS,
     * and no pack's shadow pass ever saw a terrain stage). The shadow pass keeps the terrain stage as Iris does
     * ({@code "shadow:<class>"} lists and {@code shadow_*} plan classes): Complementary and Navidson voxelise coloured
     * light and world-space reflections there. sky_textured is the sun unless the draw overrides renderStage (moon).
     */
    public static int renderStage(String geometryClass, boolean shadow) {
        String c = geometryClass == null ? "" : geometryClass;
        if (c.startsWith("shadow:"))
            c = c.substring(7);
        else if (c.startsWith("shadow_"))
            c = sceneClass(c);
        Integer v = RENDER_STAGE_OF_CLASS.get(c);
        return v == null ? 0 : v;
    }

    private static final Map<String, Integer> RENDER_STAGE_OF_CLASS = renderStages();
    static final int MOON_STAGE = dev.elemore.vulkrow.shaderpack.StandardMacros.RENDER_STAGES.indexOf("MOON");

    private static Map<String, Integer> renderStages() {
        // the reference mesher draws the
        // SOLID and CUTOUT passes inside the solid layer call, where Iris's renderSectionLayer HEAD set TERRAIN_SOLID; the cutout /
        // cutout_mipped calls draw nothing. So cutout terrain reads MC_RENDER_STAGE_TERRAIN_SOLID under Iris (its program is
        // still gbuffers_terrain_cutout); tripwire is meshed into the translucent layer (TerrainRenderType remap) = the
        // translucent pass: TERRAIN_TRANSLUCENT. Same in the shadow pass.
        String[][] m = {{"sky_basic", "SKY"}, {"sky_textured", "SUN"}, {"terrain_solid", "TERRAIN_SOLID"},
                {"terrain_cutout_mipped", "TERRAIN_SOLID"}, {"terrain_cutout", "TERRAIN_SOLID"},
                {"entities", "ENTITIES"}, {"entities_glowing", "ENTITIES"}, {"entities_translucent", "ENTITIES"},
                {"armor_glint", "ENTITIES"}, {"spider_eyes", "ENTITIES"}, {"lightning", "ENTITIES"},
                {"block_entities", "BLOCK_ENTITIES"}, {"block_entities_translucent", "BLOCK_ENTITIES"},
                {"beacon_beam", "BLOCK_ENTITIES"}, {"damaged_block", "NONE"}, {"outline", "OUTLINE"},
                {"basic", "ENTITIES"}, // the leash is drawn from the entity batch (Iris ENTITIES phase); UNVERIFIED for debug draws
                {"terrain_translucent", "TERRAIN_TRANSLUCENT"}, {"particles_opaque", "PARTICLES"},
                {"particles_translucent", "PARTICLES"}, {"clouds", "CLOUDS"}, {"weather", "RAIN_SNOW"},
                {"world_border", "WORLD_BORDER"}, {"hand_solid", "HAND_SOLID"}, {"hand_translucent", "HAND_TRANSLUCENT"}};
        Map<String, Integer> out = new HashMap<>();
        for (String[] e : m) {
            int i = dev.elemore.vulkrow.shaderpack.StandardMacros.RENDER_STAGES.indexOf(e[1]);
            if (i < 0)
                throw new IllegalStateException("no MC_RENDER_STAGE_" + e[1]);
            out.put(e[0], i);
        }
        return Map.copyOf(out);
    }

    /** read-through view: {@code top} first, then {@code base} (no copy of the whole uniform map per batch) */
    static final class Layered extends java.util.AbstractMap<String, double[]> {
        final Map<String, double[]> top, base;

        Layered(Map<String, double[]> top, Map<String, double[]> base) {
            this.top = top;
            this.base = base;
        }

        @Override
        public double[] get(Object k) {
            double[] v = top.get(k);
            return v != null ? v : base.get(k);
        }

        @Override
        public boolean containsKey(Object k) {
            return top.containsKey(k) || base.containsKey(k);
        }

        @Override
        public Set<Entry<String, double[]>> entrySet() {
            Map<String, double[]> m = new HashMap<>(base);
            m.putAll(top);
            return m.entrySet();
        }
    }

    private static PackFrameInputs overlay(PackFrameInputs in, Map<String, double[]> per) {
        Map<String, double[]> m = new Layered(per, in.uniforms());
        return new PackFrameInputs() {
            public int width() { return in.width(); }
            public int height() { return in.height(); }
            public Map<String, double[]> uniforms() { return m; }
            public Set<String> suppliedImages() { return in.suppliedImages(); }
            public float[] image(String n) { return in.image(n); }
            public int[] extent(String n) { return in.extent(n); }
            public String startStage() { return in.startStage(); }
            public double frameSeconds() { return in.frameSeconds(); }
        };
    }

    // ================================================================================================== LODs

    static final String[] LOD_DEPTHS = {"lod:depth0", "lod:depth1"};
    /** pipelines for the LOD passes even before the first frame that has LODs (they come and go with the world) */
    private boolean lodExpected = true;
    /** binds are being resolved for a LOD pass (its attachment is lod:depth0) */
    private boolean bindingLod;

    public void expectLod(boolean on) {
        lodExpected = on;
    }

    /** a pass drawing Vulkrow's LODs (dh_* or vista_* programs) */
    static boolean isLodPass(PassGraph.Pass p) {
        if (!p.kind.equals("geometry")) return false;
        for (int i = 0, n = p.geometry.size(); i < n; i++) // no stream: this runs per pass per frame (packPerfTest: zero allocation)
            if (PassGraph.isLod(p.geometry.get(i))) return true;
        return false;
    }

    /** Navidson's vista_terrain_early beside a lod_vista pass (served), else null */
    private PackData.Unit earlyUnit(PassGraph.Pass p) {
        if (!p.kind.equals("geometry") || !p.geometry.contains("lod_vista") || p.unit == null || !p.unit.endsWith("vista_terrain"))
            return null;
        PackData.Unit e = data.units.get(p.unit + "_early");
        return e != null && e.enabled && e.passed ? e : null;
    }

    /**
     * one LOD pass: the LOD renderer's culled lists drawn with the pack's LOD program(s) into the program's
     * DRAWBUFFERS targets and the LOD depth (shadow: the shadow map), vertices pulled from the LOD buffers (set 1). Main
     * passes: gl_ModelViewMatrix = gbufferModelView, gl_ProjectionMatrix = dhProjection (the game projection with the LOD
     * near / far), gl_TextureMatrix identity (the pull hands normalised light). After the opaque LODs the LOD depth is
     * copied into lod:depth1 (dhDepthTex1 / vistaDepthTex1).
     */
    private void lodGeometry(PassGraph.Pass p, PackFrameInputs in) {
        Integer pipe = pipelines.get(p.id);
        PackLod lod = in.lod();
        if (pipe == null || lod == null) {
            if (tracing) trace.add("skip " + p.id + (pipe == null ? " (no pipeline)" : " (no LODs this frame)"));
            return;
        }
        boolean shadow = shadowPass(p), water = p.stage.equals("gbuffers-translucent");
        List<PackLod.DrawList> lists = shadow ? lod.shadow() : water ? lod.water() : lod.opaque();
        PackData.Unit u = data.units.get(p.unit);
        PackData.Unit eu = earlyUnit(p);
        Integer earlyPipe = eu != null ? pipelines.get(p.id + "|early") : null;
        PassCache c = passCache.get(p);
        if (c == null || c.set0 == null) {
            c = new PassCache();
            mipped = Set.of();
            geoIn = in;
            bindingLod = !shadow;
            try {
                c.set0 = binds(p, u, 0);
                c.earlySet0 = eu != null ? binds(p, eu, 0) : null;
            } finally {
                bindingLod = false;
                geoIn = null;
            }
            c.colour = new int[p.writes.size()];
            for (int i = 0; i < c.colour.length; i++) {
                Map<String, Object> w = p.writes.get(i);
                Integer h = imageFor((String) w.get("target"), (String) w.get("half"));
                if (h == null) {
                    problems.add(p.id + ": no image for " + w.get("target") + "/" + w.get("half"));
                    return;
                }
                c.colour[i] = h;
            }
            Integer depth = images.get(shadow ? "shadowtex0" : "lod:depth0");
            if (depth == null) {
                problems.add(p.id + ": no " + (shadow ? "shadow" : "LOD") + " depth image");
                return;
            }
            c.depth = depth;
            GpuBackend.ImageDesc dd = gpu.desc(depth);
            c.viewport = new int[]{0, 0, dd.width(), dd.height()};
            c.batchUbos.add(newBlock(u));
            if (eu != null)
                c.batchUbos.add(newBlock(eu));
            passCache.put(p, c);
        }
        Map<String, double[]> base = in.uniforms();
        double[] view = shadow ? base.get("shadowModelView") : base.get("gbufferModelView");
        double[] proj = shadow ? base.get("shadowProjection") : base.get(p.geometry.contains("lod_vista") || p.geometry.contains("lod_vista_water")
                ? "vistaProjection" : "dhProjection");
        if (view == null || proj == null) {
            problems.add(p.id + ": no " + (shadow ? "shadow" : "LOD") + " matrices in the inputs");
            return;
        }
        Map<String, double[]> per = new HashMap<>();
        double[] viewInv = Mat.invert(view), projInv = Mat.invert(proj), mvp = Mat.mul(proj, view), nrm = Mat.normal(view);
        for (String k : new String[]{"vulkrow_ModelViewMatrix", "modelViewMatrix"})
            per.put(k, view);
        for (String k : new String[]{"vulkrow_ModelViewMatrixInverse", "modelViewMatrixInverse"})
            per.put(k, viewInv);
        for (String k : new String[]{"vulkrow_ProjectionMatrix", "projectionMatrix"})
            per.put(k, proj);
        for (String k : new String[]{"vulkrow_ProjectionMatrixInverse", "projectionMatrixInverse"})
            per.put(k, projInv);
        per.put("vulkrow_ModelViewProjectionMatrix", mvp);
        per.put("vulkrow_NormalMatrix", nrm);
        per.put("normalMatrix", nrm);
        per.put("vulkrow_TextureMatrix", IDENTITY);
        per.put("blockEntityId", MINUS_ONE);
        per.put("entityId", MINUS_ONE);
        per.put("renderStage", new double[]{shadow ? 0 : water ? 12 : 6});
        per.put("blendFunc", IrisBlendFunc.terrain(p.blend, water)); // Iris blendFunc (GL state of the terrain layer)
        per.put("chunkOffset", new double[]{0, 0, 0});
        Map<String, double[]> vals = new Layered(per, base);
        int vw = 0, vh = 0;
        fillUniforms(u, c.batchUbos.get(0), vals, false, vw, vh);
        if (eu != null)
            fillUniforms(eu, c.batchUbos.get(1), vals, false, vw, vh);
        // set 1: the LOD buffers (per frame: the LOD renderer may rebuild them), the program's own SSBOs otherwise
        Map<Integer, GpuBackend.Bind> set1 = lodSet1(p, u, lod), earlySet1 = eu != null ? lodSet1(p, eu, lod) : null;
        List<GpuBackend.GeoBatch> main = new ArrayList<>(), early = new ArrayList<>();
        for (PackLod.DrawList l : lists) {
            PackFrameInputs.Indirect ind = new PackFrameInputs.Indirect(0L, lod.indexBuffer(), org.lwjgl.vulkan.VK10.VK_INDEX_TYPE_UINT32,
                    l.buffer(), l.offset(), l.maxDraws(), l.stride(), l.countBuffer(), l.countOffset());
            boolean e = l.early() && earlyPipe != null;
            (e ? early : main).add(new GpuBackend.GeoBatch((e ? c.batchUbos.get(1) : c.batchUbos.get(0)).array(), -1, 0, 0L, 0L, ind));
        }
        if (GEO_DIAG && geoDiagFrame % 600 < 2) {
            int md = 0;
            for (PackLod.DrawList l : lists)
                md += l.maxDraws();
            System.out.println("VULKROW-GEODIAG frame " + geoDiagFrame + " lodpass " + p.id + " pipe " + pipe + " early " + earlyPipe
                    + " lists " + lists.size() + " maxDraws " + md + " main " + main.size() + " earlyBatches " + early.size()
                    + " countBuffers " + lists.stream().filter(l -> l.countBuffer() != 0).count());
        }
        int minor = 32;
        if (!shadow && !water && p.geometry.contains("lod_vista") && PREFILL && (!early.isEmpty() || !main.isEmpty()))
            lodPrefill(p, base, c.depth, c.viewport);
        // early-Z lists first (no discard: the depth test runs before their shading), then the rest
        if (!early.isEmpty())
            lodDraw(p, new GpuBackend.GeoDraw(p.id, earlyPipe, c.colour, c.depth, c.viewport, c.earlySet0, earlySet1, early), minor++);
        if (!main.isEmpty())
            lodDraw(p, new GpuBackend.GeoDraw(p.id, pipe, c.colour, c.depth, c.viewport, c.set0, set1, main), minor);
        if (!shadow && !water) { // the opaque LOD depth for dhDepthTex1 / vistaDepthTex1 (and for the water pass's reads)
            Integer d0 = images.get("lod:depth0"), d1 = images.get("lod:depth1");
            if (d0 != null && d1 != null) {
                atOrdered(curPos, 48, 0, Sync.PIPE_XFER, p.id + ":lod depth1");
                access(d0, "TRANSFER_READ");
                access(d1, "TRANSFER_WRITE");
                gpu.copy(d0, d1);
                recorded();
            }
        }
        if (tracing) trace.add("lod " + p.id + " lists " + lists.size() + " (early " + early.size() + ") into " + (shadow ? "shadowtex0" : "lod:depth0"));
        drawCount++;
    }

    // LODPACK: the real terrain's depth, converted to the LOD projection's depth, goes into lod:depth0 before the opaque LODs of a vista_* pass
    static final String PREFILL_VS = """
            #version 450
            void main() { int i = gl_VertexIndex & 3; gl_Position = vec4((i == 1 || i == 2) ? 1.0 : -1.0, i >= 2 ? 1.0 : -1.0, 0.0, 1.0); }
            """;
    static final String PREFILL_FS = """
            #version 450
            layout(set = 0, binding = 0) uniform VulkrowLodPrefill { vec4 real; vec4 lod; }; // near, far of the pack's depth / of the LOD projection
            layout(set = 0, binding = 1) uniform sampler2D realDepth;
            void main() {
                float d = texelFetch(realDepth, ivec2(gl_FragCoord.xy), 0).r;
                if (d >= 1.0) discard; // no real terrain here: the LOD depth stays at 1
                float z = 2.0 * real.x * real.y / (real.y + real.x - (d * 2.0 - 1.0) * (real.y - real.x));
                float nd = (lod.y + lod.x) / (lod.y - lod.x) - 2.0 * lod.y * lod.x / ((lod.y - lod.x) * z);
                gl_FragDepth = clamp(nd * 0.5 + 0.5, 0.0, 1.0);
            }
            """;
    /** -Dvulkrow.pack.lodPrefill=false: the old behaviour (A/B, tests) */
    static final boolean PREFILL = !"false".equals(System.getProperty("vulkrow.pack.lodPrefill"));
    private int prefillPipe = -1, prefillVb = -1;
    private boolean prefillFailed;
    private final byte[] prefillUbo = new byte[32];
    private GpuBackend.GeoDraw prefillDraw;

    /**
     * LODPACK: Vista's LODs are drawn AFTER the real terrain into their own depth (lod:depth0, cleared to 1), so nothing
     * stopped an LOD fragment BEHIND real terrain from painting over it except the pack's discard, and the early-Z lists
     * (no discard: the cull only guarantees they are beyond the real render distance, not that no real terrain is in front
     * of them on screen: a cave 400 blocks away seen through the ground) have none. Like the native LOD path's depth prefill,
     * the real depth is converted into the LOD depth range and written first; the LOD depth test then rejects everything behind it.
     * Packs read dhDepthTex / vistaDepthTex as min(real, lod), which the prefilled value leaves unchanged.
     */
    private void lodPrefill(PassGraph.Pass p, Map<String, double[]> base, int lodDepth, int[] viewport) {
        Integer real = images.get("depthtex0");
        double[] rn = base.get("vistaRealNearFar"), ln = base.get("vistaLodNearFar");
        if (real == null || rn == null || ln == null || prefillFailed)
            return;
        if (prefillDraw == null) {
            GpuBackend.ImageDesc rd = gpu.desc(real), ld = gpu.desc(lodDepth);
            if (rd.width() != ld.width() || rd.height() != ld.height()) { // the shader fetches texel for texel
                problems.add("lod prefill: depthtex0 " + rd.width() + "x" + rd.height() + " != lod:depth0 " + ld.width() + "x" + ld.height());
                prefillFailed = true;
                return;
            }
            try {
                var vs = dev.elemore.vulkrow.shaderpack.PackCompiler.compile(dev.elemore.vulkrow.shaderpack.PackGlsl.Stage.VERTEX, PREFILL_VS, "vulkrow-lodprefill.vsh");
                var fs = dev.elemore.vulkrow.shaderpack.PackCompiler.compile(dev.elemore.vulkrow.shaderpack.PackGlsl.Stage.FRAGMENT, PREFILL_FS, "vulkrow-lodprefill.fsh");
                if (vs.spirv() == null || fs.spirv() == null)
                    throw new IllegalStateException(vs.error() + " " + fs.error());
                prefillPipe = gpu.createPipeline(new GpuBackend.PipelineDesc("engine:lodprefill", vs.spirv(), fs.spirv(), null, List.of(), List.of(), List.of(),
                        List.of(new GpuBackend.Slot(0, 0, "UNIFORM_BUFFER", "VulkrowLodPrefill", "VulkrowLodPrefill"),
                                new GpuBackend.Slot(0, 1, "SAMPLER", "sampler2D", "realDepth")),
                        new GpuBackend.Geo("lod-pull", gpu.desc(lodDepth).vkFormat(), true, true, false, false)));
            } catch (RuntimeException e) {
                problems.add("lod prefill: pipeline not created: " + e);
                prefillFailed = true;
                return;
            }
            pipelines.put("engine:lodprefill", prefillPipe);
            ByteBuffer dummy = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder());
            prefillVb = gpu.createVertexBuffer("lod:prefill", dummy);
            Map<Integer, GpuBackend.Bind> set0 = new TreeMap<>();
            set0.put(1, GpuBackend.Bind.image(real, "NEAREST"));
            prefillDraw = new GpuBackend.GeoDraw("engine:lodprefill", prefillPipe, new int[0], lodDepth, viewport, set0, Map.of(),
                    List.of(new GpuBackend.GeoBatch(prefillUbo, prefillVb, 1)));
        }
        ByteBuffer ub = ByteBuffer.wrap(prefillUbo).order(ByteOrder.nativeOrder());
        ub.putFloat(0, (float) rn[0]).putFloat(4, (float) rn[1]).putFloat(16, (float) ln[0]).putFloat(20, (float) ln[1]);
        atOrdered(curPos, 30, SyncPlan.REPEAT, Sync.PIPE_DRAW, p.id + ":lod prefill");
        access(real, "SAMPLED_READ");
        access(lodDepth, "ATTACHMENT_WRITE");
        gpu.drawGeometry(prefillDraw);
        recorded();
        if (tracing) trace.add("lod prefill " + p.id + " real depth -> lod:depth0");
    }

    private void lodDraw(PassGraph.Pass p, GpuBackend.GeoDraw d, int minor) {
        atOrdered(curPos, minor, SyncPlan.REPEAT, Sync.PIPE_DRAW, p.id);
        accessBinds(d.set0(), "STORAGE_WRITE");
        accessBuffers(d.set1());
        for (int h : d.colour())
            access(h, "ATTACHMENT_WRITE");
        access(d.depth(), "ATTACHMENT_WRITE");
        gpu.drawGeometry(d);
        recorded();
    }

    /** set 1 of a LOD program: the bindings the LOD renderer serves are its buffers, every other one the pack's own */
    private Map<Integer, GpuBackend.Bind> lodSet1(PassGraph.Pass p, PackData.Unit u, PackLod lod) {
        Map<Integer, GpuBackend.Bind> m = new TreeMap<>();
        JsonObject r = u.reflection();
        if (!r.has("buffers"))
            return m;
        Map<Integer, Long> lb = lod.buffers();
        for (JsonElement e : r.getAsJsonArray("buffers")) {
            JsonObject o = e.getAsJsonObject();
            if (o.get("set").getAsInt() != 1)
                continue;
            int b = o.get("binding").getAsInt();
            Long ext = lb.get(b);
            if (ext != null && ext != 0L) {
                m.put(b, GpuBackend.Bind.external(ext));
            } else {
                String key = "ssbo:" + b;
                Integer h = uniformBuffers.computeIfAbsent(key, x -> gpu.createBuffer("pack:" + key, ssboBytes(b)));
                m.put(b, GpuBackend.Bind.buffer(h));
            }
        }
        return m;
    }

    /** depth captures: depthtex1 / depthtex2 := depthtex0 now, shadowtex1 := shadowtex0 now */
    private void capture(PassGraph.Pass p, PackFrameInputs in) {
        if (in.geometry().isEmpty()) {
            if (tracing) trace.add("skip " + p.id + " (depth capture: supplied)");
            return;
        }
        PassCache c = passCache.get(p);
        if (c == null) {
            c = new PassCache();
            String dst0 = p.id.substring("capture:".length());
            Integer a0 = images.get(dst0.startsWith("shadowtex") ? "shadowtex0" : "depthtex0"), b0 = images.get(dst0);
            c.capSrc = a0 == null ? -1 : a0;
            c.capDst = b0 == null ? -1 : b0;
            passCache.put(p, c);
        }
        int a = c.capSrc, b = c.capDst;
        if (a < 0 || b < 0) {
            if (tracing) trace.add("skip " + p.id + " (no image)");
            return;
        }
        if (curPos == HELD) // held depth captures run after the world pass's opaque draws (gap B)
            atOrdered(posB, 2 * (1 + heldIdx), 0, Sync.PIPE_XFER, p.id);
        else
            atOrdered(curPos, 32, 0, Sync.PIPE_XFER, p.id);
        access(a, "TRANSFER_READ");
        access(b, "TRANSFER_WRITE");
        gpu.copy(a, b);
        recorded();
        if (tracing) trace.add("capture " + p.id);
    }

    /** true once this executor dispatched the pack's setup programs */
    private boolean setupRan;
    /** setup dispatches done by this executor (tests) */
    public int setupDispatches;

    /**
     * Iris dispatches setup, setup1..99 once, after the clears, when the render targets are created
     * or resized (pipeline constructor, beginLevelRendering "changed"). The executor is rebuilt on resize, dimension
     * change and pack reload, so "first frame of this executor" is that moment. One-off commands for the barrier
     * schedule (never in a steady-state frame).
     */
    private void runSetupOnce(PackFrameInputs in) {
        if (setupRan)
            return;
        setupRan = true;
        for (PassGraph.Pass p : frame.passes) {
            if (!p.stage.equals("setup"))
                break;
            if (!p.kind.equals("compute") || skip.contains(p.id))
                continue;
            boolean t = pipelines.containsKey(p.id);
            if (t) gpu.timeBegin(p.id);
            compute(p, in);
            if (t) gpu.timeEnd(p.id);
            setupDispatches++;
        }
    }

    private void compute(PassGraph.Pass p, PackFrameInputs in) {
        mipped = Set.of();
        Integer pipe = pipelines.get(p.id);
        if (pipe == null) {
            if (tracing) trace.add("skip " + p.id + " (no pipeline)");
            return;
        }
        PackData.Unit u = data.units.get(p.unit);
        PassCache c = passCache.get(p);
        if (c == null || c.dispatch == null) {
            c = new PassCache();
            c.ubo = newBlock(u);
            c.dispatch = new GpuBackend.Dispatch(p.id, pipe, groups(p, u), binds(p, u, 0), binds(p, u, 1), c.ubo.array());
            passCache.put(p, c);
        }
        if (p.stage.equals("setup"))
            sync.at(0, 0, 0, 0, Sync.PIPE_DISPATCH, null); // one-off: isolated, never in the compiled schedule
        else
            atOrdered(curPos, 32, mustFor(p), Sync.PIPE_DISPATCH, p.id);
        accessBinds(c.dispatch.set0(), "STORAGE_WRITE");
        accessBuffers(c.dispatch.set1());
        int[] groups = c.dispatch.groups();
        fillUniforms(u, c.ubo, stageVals(p, in.uniforms()), false, 0, 0);
        gpu.dispatch(c.dispatch);
        recorded();
        if (tracing) trace.add("dispatch " + p.id + " " + java.util.Arrays.toString(groups));
    }

    private int[] groups(PassGraph.Pass p, PackData.Unit u) {
        Object g = p.dispatch == null ? null : p.dispatch.get("groups");
        if (g instanceof List<?> l)
            return new int[]{((Number) l.get(0)).intValue(), ((Number) l.get(1)).intValue(), ((Number) l.get(2)).intValue()};
        int[] ls = u.localSize();
        if (ls == null)
            ls = new int[]{1, 1, 1};
        double fx = 1, fy = 1;
        double w = p.stage.equals("setup") ? 1 : width, h = p.stage.equals("setup") ? 1 : height; // Iris setup: dispatch(1, 1)
        if ("shadow".equals(p.program)) // shadow.csh dispatch(shadowMapResolution, shadowMapResolution)
            w = h = plan.shadowRes;
        String r = u.constDirectives().get("workGroupsRender");
        if (r != null) {
            float[] v = vec4(r);
            if (v != null) {
                fx = v[0];
                fy = v[1];
            }
        }
        return new int[]{(int) Math.ceil(w * fx / ls[0]), (int) Math.ceil(h * fy / ls[1]), 1};
    }

    private String readKeys(PassGraph.Pass p) {
        List<String> l = new ArrayList<>();
        for (Map<String, Object> r : p.reads)
            if (r.containsKey("half"))
                l.add(r.get("resource") + "#" + r.get("half"));
        return l.toString();
    }

    // ------------------------------------------------------------------------------------------------ bindings

    private Map<Integer, GpuBackend.Bind> binds(PassGraph.Pass p, PackData.Unit u, int set) {
        Map<Integer, GpuBackend.Bind> m = new TreeMap<>();
        JsonObject r = u.reflection();
        Map<String, Map<String, Object>> reads = new HashMap<>();
        for (Map<String, Object> rd : p.reads)
            reads.put((String) rd.get("name"), rd);
        if (set == 0) {
            for (String k : new String[]{"samplers", "images"}) {
                if (!r.has(k))
                    continue;
                for (JsonElement e : r.getAsJsonArray(k)) {
                    JsonObject o = e.getAsJsonObject();
                    if (o.get("set").getAsInt() != 0)
                        continue;
                    String name = o.get("name").getAsString();
                    String type = o.get("type").getAsString();
                    String fmt = o.has("format") ? o.get("format").getAsString() : null;
                    boolean storage = k.equals("images");
                    m.put(o.get("binding").getAsInt(), resolve(name, type, fmt, storage, reads.get(name)));
                }
            }
        } else if (r.has("buffers")) {
            for (JsonElement e : r.getAsJsonArray("buffers")) {
                JsonObject o = e.getAsJsonObject();
                if (o.get("set").getAsInt() != 1)
                    continue;
                String key = "ssbo:" + o.get("binding").getAsInt();
                Integer b = uniformBuffers.computeIfAbsent(key, x -> gpu.createBuffer("pack:" + key, ssboBytes(o.get("binding").getAsInt())));
                m.put(o.get("binding").getAsInt(), GpuBackend.Bind.buffer(b));
            }
        }
        return m;
    }

    private long ssboBytes(int binding) {
        JsonObject bo = data.properties().getAsJsonObject("bufferObjects");
        if (bo != null && bo.has(String.valueOf(binding)))
            return ssboBytes(bo.getAsJsonObject(String.valueOf(binding)), width, height);
        return 256;
    }

    /**
     * Iris ShaderStorageBuffer: a fixed buffer is {@code bytes}; a relative one
     * ({@code bufferObject.N = bytes true scaleX scaleY}) is {@code (int)(w*scaleX) * (int)(h*scaleY) * bytes}.
     */
    public static long ssboBytes(JsonObject o, int w, int h) {
        long bytes = o.get("bytes").getAsLong();
        if (o.has("relative") && o.get("relative").getAsBoolean() && o.has("scale")) {
            var sc = o.getAsJsonArray("scale");
            long sw = (long) (w * sc.get(0).getAsDouble()), sh = (long) (h * sc.get(1).getAsDouble());
            return Math.max(16, sw * sh * bytes);
        }
        return bytes;
    }

    /**
     * every SSBO the pack declares (shaders.properties bufferObject.N) exists, zeroed, before the first pass of the
     * frame, created outside any render pass (the backend zeroes big ones with a transfer). Iris makes them all when the
     * pipeline is built, whether or not a program of the current dimension binds them.
     */
    private boolean declaredSsbosMade;

    private void createDeclaredStorageBuffers() {
        if (declaredSsbosMade) // once per buffer set (the key-set walk + "ssbo:" + b allocated every frame)
            return;
        declaredSsbosMade = true;
        JsonObject bo = data.properties().getAsJsonObject("bufferObjects");
        if (bo == null)
            return;
        for (String k : bo.keySet()) {
            int b;
            try {
                b = Integer.parseInt(k.trim());
            } catch (NumberFormatException e) {
                continue;
            }
            uniformBuffers.computeIfAbsent("ssbo:" + b, x -> gpu.createBuffer("pack:" + x, ssboBytes(b)));
        }
    }

    /**
     * Targets the current pass samples WITH mipmaps: the ones its mipmap directive generated (Iris: a buffer is
     * min-filtered LINEAR_MIPMAP_LINEAR only in the pass that mipmaps it, plain LINEAR elsewhere). Every other linear
     * read uses LINEAR_NOMIP (maxLod 0): implicit-LOD texture() calls with large derivatives (FXAA's sub-texel taps)
     * otherwise pick a stale or never-written mip (G1 artefact: dark texel outlines from composite7 FXAA).
     */
    private Set<String> mipped = Set.of();
    /** PACKLINT: {@code -Dvulkrow.pack.mipPersist=false} restores LINEAR_NOMIP for reads of textures mipmapped earlier in the frame */
    static final boolean MIP_PERSIST = !"false".equalsIgnoreCase(System.getProperty("vulkrow.pack.mipPersist", "true"));
    /** the inputs of the geometry pass being bound (draw textures) */
    private PackFrameInputs geoIn;

    private GpuBackend.Bind resolve(String name, String type, String fmt, boolean storage, Map<String, Object> read) {
        String sampler = storage ? "STORAGE" : type.contains("Shadow") ? "COMPARE"
                : type.startsWith("u") || type.startsWith("i") ? "NEAREST" : "LINEAR";
        Integer h = null;
        if (read != null) {
            String kind = (String) read.get("kind");
            String res = String.valueOf(read.get("resource"));
            switch (kind) {
                case "colortex", "shadowcolor" -> {
                    h = imageFor(res, String.valueOf(read.getOrDefault("half", "main")));
                    // PACKLINT: a texture an earlier pass mipmapped this frame keeps Iris's LINEAR_MIPMAP_LINEAR until the frame
                    // ends (PassGraph.mipsThisFrame): MIP_LINEAR reads its levels (stale ones if rewritten since, as Iris)
                    if (sampler.equals("LINEAR") && !mipped.contains(res))
                        sampler = MIP_PERSIST && Boolean.TRUE.equals(read.get("mipsThisFrame")) ? "MIP_LINEAR" : "LINEAR_NOMIP";
                }
                case "colortex-image" -> h = imageFor(res, "main");
                case "depth" -> {
                    String dk = res.startsWith("depthtex1") ? "depthtex1" : res.startsWith("depthtex2") ? "depthtex2" : "depthtex0";
                    h = images.get(dk);
                    if (!type.contains("Shadow"))
                        sampler = "NEAREST";
                }
                case "shadowdepth" -> {
                    h = images.get(res);
                    if (Boolean.TRUE.equals(read.get("nearest"))) // shadowtex<i>Nearest under Iris
                        sampler = sampler.equals("COMPARE") ? "COMPARE_NEAREST" : "NEAREST";
                    if (Boolean.TRUE.equals(read.get("mipmap"))) // Iris's MIPPED_* sampler (LINEAR_MIPMAP_LINEAR / NEAREST_MIPMAP_NEAREST)
                        sampler = "MIP_" + sampler;
                }
                case "noise" -> { // the pack's texture.noise file, else Iris' generated noise; both wrap (REPEAT)
                    if (!res.startsWith("generated")) {
                        h = customTexture(name, res, "custom", "sampler2D");
                        sampler = customSampler(res, type);
                    } else {
                        h = generatedNoise();
                        sampler = "REPEAT_LINEAR";
                    }
                }
                case "lod" -> { // Vulkrow's LOD depth, the real depth and the atlas for the LOD programs
                    String n = res.contains(" ") ? res.substring(0, res.indexOf(' ')) : res;
                    switch (n) {
                        // inside a LOD pass the LOD depth is the attachment: its opaque copy is read instead
                        case "dhDepthTex", "dhDepthTex0", "vistaDepthTex0" -> h = images.get(bindingLod ? "lod:depth1" : "lod:depth0");
                        case "dhDepthTex1", "vistaDepthTex1" -> h = images.get("lod:depth1");
                        case "vistaRealDepth" -> h = images.get("depthtex0");
                        case "vistaAtlas" -> {
                            if (geoIn != null)
                                h = geoTexture("draw texture (atlas / entity texture)", geoIn);
                        }
                        default -> {
                        }
                    }
                    if (!n.equals("vistaAtlas") && !type.contains("Shadow"))
                        sampler = "NEAREST";
                }
                case "image" -> h = images.get(res);
                case "custom", "dynamic" -> {
                    // a mod's CPU-updated texture (Tempest's tempest:dynamic/*, elemore-core's lights) the game side
                    // imported this frame ("dyn:<id>"); Iris finds it in the texture manager. Before it exists: the neutral one
                    PackFrameInputs din = geoIn != null ? geoIn : frameIn;
                    Integer dyn = din != null ? din.geometryImages().get("dyn:" + res) : null;
                    if (dyn != null) {
                        h = dyn;
                        sampler = dynamicSamplers.getOrDefault(res, "REPEAT_LINEAR");
                        break;
                    }
                    // Iris resolves a resource location through the texture manager; the block atlas is the one Vulkrow
                    // has (Complementary's world-space reflections read customTexture.textureAtlas)
                    if (res.equals("minecraft:textures/atlas/blocks.png") && (geoIn != null || frameIn != null)) {
                        h = geoTexture("draw texture (atlas / entity texture)", geoIn != null ? geoIn : frameIn);
                        sampler = GpuBackend.Bind.OWN; // Iris binds the texture id: the atlas's own (mipmapped) sampling
                        break;
                    }
                    h = customTexture(name, res, kind, type);
                    if (kind.equals("custom"))
                        sampler = customSampler(res, type);
                }
                case "geometry" -> {
                    if (geoIn != null)
                        h = geoTexture(res, geoIn);
                    // the atlas (and its normals / specular) is sampled as the renderer samples it: Iris binds the
                    // albedo unit without a sampler object, so vanilla's NEAREST_MIPMAP_LINEAR over mipmapLevels applies (was
                    // NEAREST with maxLod 0: distant terrain aliased, Complementary Unbound / Navidson far-fog MAE ~2)
                    if (sampler.equals("LINEAR"))
                        sampler = GpuBackend.Bind.OWN;
                }
                default -> {
                }
            }
        }
        // this program declares a 3D sampler for a name that is a 2D target elsewhere (Photon: depthtex0, colortex0/6/7
        // in the stages that bind no 3D custom texture): the 2D image would clash with the 3D view, so it reads a neutral 3D one
        if (h != null && type.contains("3D") && read != null && !storage && !"image".equals(read.get("kind")) && !"custom".equals(read.get("kind"))
                && !"dynamic".equals(read.get("kind")))
            h = null;
        // a 1D sampler / image only ever reads a 1D image (a 2D target or the atlas under that name would bind a 2D
        // view to a 1D descriptor: undefined on the GPU); Iris binds nothing there, the shader reads zero
        if (h != null && type.contains("1D") && gpu.desc(h).dims() != 1)
            h = null;
        if (h == null)
            h = dummy(type, fmt, storage);
        return GpuBackend.Bind.image(h, sampler);
    }

    /**
     * Custom textures: pack files (folder or zip) decoded once, per (texture line, declared dimensionality); a 2D image
     * file (PNG) or raw texels in the line's own format ({@code TEXTURE_3D RGB16F 32 64 32 RGB HALF_FLOAT}). Dynamic (mod)
     * textures, resource-location textures and anything unreadable are a neutral texture of the declared dimensionality
     * until the game supplies them (the capability gate warns about the unreadable ones).
     */
    private Integer customTexture(String sampler, String res, String kind, String declaredType) {
        int declared = declaredType.contains("3D") ? 3 : declaredType.contains("1D") ? 1 : 2;
        String key = "custom:" + res + ":" + declared + "D";
        if (images.containsKey(key))
            return images.get(key);
        Integer h = null;
        dev.elemore.vulkrow.shaderpack.CustomTexture ct = kind.equals("custom") ? dev.elemore.vulkrow.shaderpack.CustomTexture.parse(res) : null;
        if (ct != null && ct.dim() == declared && (declared != 1 || ct.raw())) { // raw TEXTURE_1D files too
            try {
                byte[] file = PackSource.readFile(Path.of(data.origin()), ct.path());
                if (file == null) {
                    problems.add("custom texture " + res + " not found in " + data.origin());
                } else if (ct.raw()) {
                    float[] px = ct.decode(file);
                    GpuBackend.ImageDesc d = new GpuBackend.ImageDesc("pack:" + key, ct.vk(), ct.w(), ct.h(), ct.d() > 1 ? ct.d() : 1, 1,
                            Set.of("SAMPLED", "TRANSFER_DST", "TRANSFER_SRC"), ct.dim() == 1 ? 1 : ct.d() > 1 ? 3 : 2);
                    if (ct.dim() == 3 && ct.d() < 2) {
                        problems.add("custom texture " + res + ": a 3D texture needs depth 2 or more");
                    } else if (gate.allow(d.name(), d.bytes())) {
                        h = newImage(d);
                        atOneOff();
                        access(h, "TRANSFER_WRITE");
                        gpu.upload(h, px);
                        recorded();
                    }
                } else {
                    BufferedImage bi = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(file));
                    if (bi != null && (long) bi.getWidth() * bi.getHeight() <= 4096L * 4096) {
                        float[] px = new float[bi.getWidth() * bi.getHeight() * 4];
                        for (int y = 0; y < bi.getHeight(); y++)
                            for (int x = 0; x < bi.getWidth(); x++) {
                                // the file's TOP row is texture row 0 (t = 0), as Iris uploads a NativeImage (rows top-down
                                // into glTexImage2D). Was flipped (bottom row at t 0): Complementary's noisetex / cloud-water read
                                // mirrored texels (light shafts, caustics, clouds placed differently from Iris). PackTextureTest rowOrder.
                                int argb = bi.getRGB(x, y);
                                int i = 4 * (y * bi.getWidth() + x);
                                px[i] = ((argb >> 16) & 0xff) / 255f;
                                px[i + 1] = ((argb >> 8) & 0xff) / 255f;
                                px[i + 2] = (argb & 0xff) / 255f;
                                px[i + 3] = ((argb >>> 24) & 0xff) / 255f;
                            }
                        GpuBackend.ImageDesc d = new GpuBackend.ImageDesc("pack:" + key, "R8G8B8A8_UNORM", bi.getWidth(), bi.getHeight(), 1, 1,
                                Set.of("SAMPLED", "TRANSFER_DST", "TRANSFER_SRC"));
                        if (gate.allow(d.name(), d.bytes())) {
                            h = newImage(d);
                            atOneOff();
                            access(h, "TRANSFER_WRITE");
                            gpu.upload(h, px);
                            recorded();
                        }
                    }
                }
            } catch (IOException | IllegalArgumentException e) {
                problems.add("custom texture " + res + ": " + e.getMessage());
            }
        }
        if (h == null)
            h = dummy(declared == 3 ? "sampler3D" : declared == 1 ? "sampler1D" : "sampler2D", null, false);
        images.put(key, h);
        return h;
    }

    private final Map<String, String> customSamplers = new HashMap<>();

    /**
     * a pack texture file's sampler as Iris sets it (ShaderPack.readTexture + NativeImageBackedCustomTexture /
     * GlTexture): PNG default unblurred (NEAREST) and not clamped (REPEAT), raw default blurred and clamped; a
     * {@code <file>.mcmeta} {"texture": {"blur", "clamp"}} overrides either. Integer textures never filter. Before
     * every pack texture was LINEAR + CLAMP: Complementary's clouds (cloud-water.png sampled far outside 0..1) read one
     * edge texel and never formed.
     */
    String customSampler(String res, String type) {
        return customSamplers.computeIfAbsent(res + "|" + type, k -> {
            dev.elemore.vulkrow.shaderpack.CustomTexture ct = dev.elemore.vulkrow.shaderpack.CustomTexture.parse(res);
            if (ct == null)
                return "LINEAR";
            boolean blur = ct.raw(), clamp = ct.raw();
            try {
                byte[] meta = PackSource.readFile(Path.of(data.origin()), ct.path() + ".mcmeta");
                if (meta != null) {
                    JsonObject t = com.google.gson.JsonParser.parseString(new String(meta, java.nio.charset.StandardCharsets.UTF_8))
                            .getAsJsonObject().getAsJsonObject("texture");
                    if (t != null && t.has("blur"))
                        blur = t.get("blur").getAsBoolean();
                    if (t != null && t.has("clamp"))
                        clamp = t.get("clamp").getAsBoolean();
                }
            } catch (IOException | RuntimeException e) {
                problems.add("custom texture " + res + ": unreadable .mcmeta (" + e.getMessage() + "), Iris defaults used");
            }
            if (type.startsWith("u") || type.startsWith("i"))
                blur = false;
            String f = blur ? "LINEAR_NOMIP" : "NEAREST";
            return clamp ? f : "REPEAT_" + f;
        });
    }

    /**
     * Iris' generated noise texture, filled once. The texels are Iris's NativeImageBackedNoiseTexture
     * (one Random(0).nextInt per texel, x outer / y inner); had ported the unused NoiseTexture class (nextBytes over
     * RGB), statistically alike but a different value at every texel.
     */
    private Integer generatedNoise() {
        Integer h = images.get("noisetex");
        if (h == null || !noiseFilled.add(h))
            return h;
        GpuBackend.ImageDesc d = gpu.desc(h);
        float[] px = d.width() == d.height() ? IrisNoiseTexture.rgba(d.width()) : new float[4 * d.width() * d.height()];
        atOneOff();
        access(h, "TRANSFER_WRITE");
        gpu.upload(h, px);
        recorded();
        return h;
    }

    private final Set<Integer> noiseFilled = new HashSet<>();

    private Integer dummy(String type, String fmt, boolean storage) {
        boolean three = type.contains("3D");
        boolean one = type.contains("1D"); // a sampler1D / image1D needs a 1D view
        boolean uint = type.startsWith("u");
        boolean sint = type.startsWith("i");
        boolean depth = type.contains("Shadow");
        // an isampler / iimage reads a SINT view (a UINT one mismatches the shader's sampled type: undefined)
        String vk = depth ? "D32_SFLOAT" : uint ? "R32_UINT" : sint ? "R32_SINT" : "R8G8B8A8_UNORM";
        if (storage && fmt != null) {
            FormatCaps.Row row = FormatCaps.of(fmt);
            if (row != null)
                vk = row.vk();
        }
        String key = "dummy:" + (three ? "3d:" : one ? "1d:" : "2d:") + vk + (storage ? ":storage" : "");
        Integer h = images.get(key);
        if (h != null)
            return h;
        Set<String> usage = storage ? Set.of("STORAGE", "SAMPLED", "TRANSFER_DST") : Set.of("SAMPLED", "TRANSFER_DST");
        h = newImage(new GpuBackend.ImageDesc("pack:" + key, vk, 1, 1, three ? 2 : 1, 1, usage, three ? 3 : one ? 1 : 2));
        if (depth) {
            atOneOff();
            access(h, "TRANSFER_WRITE");
            gpu.upload(h, new float[]{1, 0, 0, 0}); // far plane: compare passes (lit)
            recorded();
        }
        images.put(key, h);
        return h;
    }

    // ------------------------------------------------------------------------------------------------ uniforms

    /** one std140 member, parsed once per unit (no regex / JSON walk per frame) */
    private record Member(String name, int off, boolean integer, int cols, int rows, int arr, int elemStride, double[] fallback,
                          double[] fullscreenValue) {}

    private final Map<String, Member[]> layouts = new HashMap<>();
    private final Map<String, Integer> blockSizes = new HashMap<>();

    private Member[] layout(PackData.Unit u) {
        Member[] l = layouts.get(u.id);
        if (l != null)
            return l;
        JsonObject r = u.reflection();
        if (!r.has("uniformBlock")) {
            blockSizes.put(u.id, 16);
            layouts.put(u.id, l = new Member[0]);
            return l;
        }
        JsonObject blk = r.getAsJsonObject("uniformBlock");
        blockSizes.put(u.id, Math.max(16, blk.get("size").getAsInt()));
        List<Member> ms = new ArrayList<>();
        for (JsonElement e : blk.getAsJsonArray("members")) {
            JsonObject m = e.getAsJsonObject();
            String name = m.get("name").getAsString();
            String type = m.get("type").getAsString();
            int arr = 1;
            String base = type;
            Matcher am = Pattern.compile("(\\w+)\\[(\\d+)]").matcher(type);
            if (am.matches()) {
                base = am.group(1);
                arr = Integer.parseInt(am.group(2));
            }
            boolean integer = base.startsWith("i") || base.startsWith("u") || base.startsWith("b") || base.equals("int") || base.equals("uint") || base.equals("bool");
            int cols = 1, rows = 1;
            if (base.startsWith("mat")) {
                cols = base.charAt(3) - '0';
                rows = base.length() > 5 ? base.charAt(5) - '0' : cols;
            } else if (base.contains("vec")) {
                rows = base.charAt(base.length() - 1) - '0';
            } else if (base.equals(IrisFog.STRUCT)) { // gl_Fog (was 1 float: only color.r reached the block)
                rows = IrisFog.STRUCT_FLOATS;
            }
            int elemStride = base.startsWith("mat") ? cols * 16 : (arr > 1 ? 16 : 0);
            double[] fb = m.has("default") ? literal(m.get("default").getAsString()) : null;
            if (fb == null)
                fb = defaults(name, type);
            ms.add(new Member(name, m.get("offset").getAsInt(), integer, cols, rows, arr, elemStride, fb, fullscreenCompat(name)));
        }
        layouts.put(u.id, l = ms.toArray(new Member[0]));
        return l;
    }

    /** fills {@code b} (block size of {@code u}) from the inputs; view size overridden when vw > 0 (upscaler sides) */
    /** the uniform-block values that change between plain batches of one geometry pass (the rest is per pass) */
    static final java.util.List<String> PER_BATCH_KEYS = java.util.List.of("chunkOffset", "vulkrow_VertexDecode", PackGlsl.UV0_DECODE, "vulkrow_TextureMatrix",
            "renderStage", PackGlsl.ALPHA_TEST_MEMBER, "alphaTestRef");
    private final Map<String, Member[]> perBatch = new HashMap<>();

    private Member[] perBatchMembers(PackData.Unit u) {
        Member[] r = perBatch.get(u.id);
        if (r == null) {
            List<Member> l = new ArrayList<>();
            for (Member m : layout(u))
                if (PER_BATCH_KEYS.contains(m.name()))
                    l.add(m);
            r = l.toArray(new Member[0]);
            perBatch.put(u.id, r);
        }
        return r;
    }

    // ------------------------------------------------------------------------------------------------ centerDepthSmooth

    /**
     * Iris' centerDepthSmooth (pathways/CenterDepthSampler): depthtex0 at the screen centre after the translucent
     * world draws (Iris: beginHand), smoothed {@code mix(old, now, 1 - exp(-decay * frameTime))}, decay = ln2 /
     * (centerDepthHalflife * 0.1 s), the first sample taken as is; only the begin / prepare / deferred / composite / final
     * programs see it (CompositeTransformer). Vulkrow reads the texel back (one 1x1 copy per frame, only when a program
     * declares the uniform) and smooths on the CPU, so the value lags the GPU by the frames in flight (UNVERIFIED as visible:
     * 2 frames against a 0.1 s half-life).
     */
    public static final class CenterDepth {
        public double value = Double.NaN;

        /** one Iris step: {@code sample} the new centre depth, {@code dt} seconds since the last frame */
        public double step(double sample, double dt, double halfLife) {
            if (Double.isNaN(sample))
                return value;
            if (Double.isNaN(value)) // Iris: isnan(oldDepth) -> oldDepth = currentDepth
                return value = sample;
            double decay = Math.log(2) / (halfLife * 0.1);
            double k = 1 - Math.exp(-decay * dt);
            return value = value + (sample - value) * k;
        }
    }

    public final CenterDepth centerDepth = new CenterDepth();

    /** sampler kind of each game-supplied dynamic texture (the texture's own filter / wrap, as Iris binds it) */
    public Map<String, String> dynamicSamplers = new HashMap<>();
    private final double[] centerDepthValue = {0};
    private volatile double centerDepthSample = Double.NaN;
    private int centerDepthWanted = -1; // -1 unknown, 0 no program declares it, 1 yes
    private boolean centerDepthTaken;
    private final java.util.function.Consumer<float[]> centerDepthDone = px -> centerDepthSample = px.length > 0 ? px[0] : Double.NaN;

    private boolean centerDepthWanted() {
        if (centerDepthWanted < 0) {
            boolean any = false;
            for (PassGraph.Pass p : frame.passes)
                if (p.kind.equals("fullscreen") && p.unit != null && data.units.get(p.unit) != null)
                    for (Member m : layout(data.units.get(p.unit)))
                        any |= m.name().equals("centerDepthSmooth");
            centerDepthWanted = any ? 1 : 0;
        }
        return centerDepthWanted == 1;
    }

    /** frame begin: fold in the newest centre sample (the frames in flight old one) */
    private void centerDepthFrame(PackFrameInputs in) {
        centerDepthTaken = false;
        shadowMipsDone = false;
        if (!centerDepthWanted())
            return;
        double hl = 1.0;
        try {
            hl = Double.parseDouble(frame.directives.getOrDefault("centerDepthHalflife", "1.0").trim().replaceAll("[fF]$", ""));
        } catch (NumberFormatException ignored) {
        }
        double v = centerDepth.step(centerDepthSample, in.frameSeconds(), hl);
        centerDepthValue[0] = Double.isNaN(v) ? 0 : v;
    }

    /** this frame's shadow depth mip chains are built (or not wanted) */
    private boolean shadowMipsDone;

    /**
     * (Iris ShadowRenderer.configureSampler, generateMipmaps): a shadowtex Iris mipmaps
     * (shadowtex&lt;i&gt;Mipmap / shadowtexMipmap / generateShadowMipmap) gets its mip chain once the shadow pass is done (after
     * the translucent shadow terrain and the shadowtex1 copy), before shadowcomp; frames that reuse the shadow maps keep the
     * chain they have. The plan gave those images a full chain (ResourcePlan); reads sample them with Iris's MIPPED sampler.
     */
    private void shadowDepthMips() {
        if (reuseShadow)
            return;
        for (int i = 0; i < 2; i++) {
            Integer h = images.get(i == 0 ? "shadowtex0" : "shadowtex1");
            if (h == null || gpu.desc(h).mips() <= 1)
                continue;
            atOrdered(curPos, 2 + i, 0, Sync.PIPE_MIPS, "shadowtex" + i + " mips");
            access(h, "TRANSFER_WRITE");
            gpu.generateMips(h);
            recorded();
            if (tracing) trace.add("mips shadowtex" + i + " (Iris generateShadowMipmap)");
        }
    }

    /** the composite stage begins: depthtex0 holds every world draw (Iris samples at beginHand); read its centre texel */
    private void centerDepthSample() {
        if (centerDepthTaken || !centerDepthWanted())
            return;
        centerDepthTaken = true;
        Integer h = images.get("depthtex0");
        if (h == null)
            return;
        GpuBackend.ImageDesc d = gpu.desc(h);
        atOrdered(curPos, 1, 0, Sync.PIPE_XFER, "centerDepthSmooth");
        access(h, "TRANSFER_READ");
        // texture(depth, vec2(0.5)) with NEAREST: texel (w/2, h/2) (rows bottom-up as GL; the centre either way)
        gpu.readTexelAsync(h, d.width() / 2, d.height() / 2, centerDepthDone);
        recorded();
        if (tracing) trace.add("sample centerDepthSmooth depthtex0 texel " + d.width() / 2 + "," + d.height() / 2);
    }

    private void fillUniforms(PackData.Unit u, ByteBuffer b, Map<String, double[]> vals, boolean fullscreen, int vw, int vh) {
        for (Member m : layout(u)) {
            double[] v = fullscreen ? m.fullscreenValue() : null;
            if (v == null && fullscreen && centerDepthWanted == 1 && m.name().equals("centerDepthSmooth"))
                v = centerDepthValue;
            if (v == null && vw > 0) {
                if (m.name().equals("viewWidth")) {
                    viewSize[0] = vw;
                    v = viewSize;
                } else if (m.name().equals("viewHeight")) {
                    viewSize2[0] = vh;
                    v = viewSize2;
                }
            }
            if (v == null)
                v = vals.get(m.name());
            if (v == null)
                v = m.fallback();
            writeMember(b, m, v);
        }
    }

    private final double[] viewSize = new double[1], viewSize2 = new double[1];

    static void writeMember(ByteBuffer b, Member mb, double[] v) {
        int k = 0;
        for (int a = 0; a < mb.arr(); a++) {
            int eoff = mb.off() + a * mb.elemStride();
            if (a > 0 && k >= v.length)
                k = 0;
            for (int c = 0; c < mb.cols(); c++)
                for (int r = 0; r < mb.rows(); r++) {
                    double x = k < v.length ? v[k] : 0;
                    k++;
                    int pos = eoff + (mb.cols() > 1 ? c * 16 : 0) + r * 4;
                    if (pos + 4 > b.capacity())
                        continue;
                    if (mb.integer())
                        b.putInt(pos, (int) Math.round(x));
                    else
                        b.putFloat(pos, (float) x);
                }
        }
    }

    private ByteBuffer newBlock(PackData.Unit u) {
        layout(u);
        return ByteBuffer.allocate(blockSizes.get(u.id)).order(ByteOrder.LITTLE_ENDIAN);
    }

    /** std140 bytes of the program's VulkrowPackUniforms block from the inputs (fullscreen compat matrices per pass) */
    byte[] uniformBlock(PackData.Unit u, PackFrameInputs in, boolean fullscreen) {
        JsonObject r = u.reflection();
        if (!r.has("uniformBlock"))
            return new byte[16];
        JsonObject blk = r.getAsJsonObject("uniformBlock");
        int size = Math.max(16, blk.get("size").getAsInt());
        ByteBuffer b = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        Map<String, double[]> vals = in.uniforms();
        for (JsonElement e : blk.getAsJsonArray("members")) {
            JsonObject m = e.getAsJsonObject();
            String name = m.get("name").getAsString();
            String type = m.get("type").getAsString();
            int off = m.get("offset").getAsInt();
            double[] v = fullscreen ? fullscreenCompat(name) : null;
            if (v == null)
                v = vals.get(name);
            if (v == null && m.has("default"))
                v = literal(m.get("default").getAsString());
            if (v == null)
                v = defaults(name, type);
            write(b, off, type, v);
        }
        return b.array();
    }

    static final double[] IDENTITY = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
    private static final double[] ZERO3 = new double[3];
    /** GL ortho(0, 1, 0, 1, -1, 1), column-major */
    static final double[] ORTHO01 = {2, 0, 0, 0, 0, 2, 0, 0, 0, 0, -1, 0, -1, -1, 0, 1};

    static double[] fullscreenCompat(String name) {
        return switch (name) {
            case "vulkrow_ModelViewMatrix", "vulkrow_ModelViewMatrixInverse", "vulkrow_TextureMatrix", "vulkrow_TextureMatrixInverse",
                 "modelViewMatrix", "modelViewMatrixInverse", "textureMatrix" -> IDENTITY;
            case "vulkrow_ProjectionMatrix", "vulkrow_ModelViewProjectionMatrix", "projectionMatrix" -> ORTHO01;
            case "vulkrow_NormalMatrix", "normalMatrix" -> new double[]{1, 0, 0, 0, 1, 0, 0, 0, 1};
            case "vulkrow_VertexDecode", PackGlsl.UV0_DECODE -> new double[]{1, 0, 0, 0};
            default -> null;
        };
    }

    static double[] defaults(String name, String type) {
        if (name.equals("vulkrow_VertexDecode") || name.equals(PackGlsl.UV0_DECODE))
            return new double[]{1, 0, 0, 0};
        if (name.equals(PackGlsl.COLOR_MODULATOR)) // white unless a substituted draw sets RenderSystem's shader colour
            return new double[]{1, 1, 1, 1};
        if (type.startsWith("mat4"))
            return IDENTITY;
        if (type.startsWith("mat3"))
            return new double[]{1, 0, 0, 0, 1, 0, 0, 0, 1};
        return new double[16];
    }

    static double[] literal(String s) {
        s = s.trim();
        if (s.equals("true"))
            return new double[]{1};
        if (s.equals("false"))
            return new double[]{0};
        try {
            return new double[]{Double.parseDouble(s.replaceAll("[fFuU]$", ""))};
        } catch (NumberFormatException e) {
            float[] v = vec4(s);
            if (v == null)
                return null;
            return new double[]{v[0], v[1], v[2], v[3]};
        }
    }

    static void write(ByteBuffer b, int off, String type, double[] v) {
        int arr = 1;
        String base = type;
        Matcher am = Pattern.compile("(\\w+)\\[(\\d+)]").matcher(type);
        if (am.matches()) {
            base = am.group(1);
            arr = Integer.parseInt(am.group(2));
        }
        boolean integer = base.startsWith("i") || base.startsWith("u") || base.startsWith("b") || base.equals("int") || base.equals("uint") || base.equals("bool");
        int cols = 1, rows = 1;
        if (base.startsWith("mat")) {
            cols = base.charAt(3) - '0';
            rows = base.length() > 5 ? base.charAt(5) - '0' : cols;
        } else if (base.contains("vec")) {
            rows = base.charAt(base.length() - 1) - '0';
        } else if (base.equals(IrisFog.STRUCT)) { // gl_Fog, vec4 + 4 floats = 8 consecutive std140 floats
            rows = IrisFog.STRUCT_FLOATS;
        }
        int elemStride = base.startsWith("mat") ? cols * 16 : (arr > 1 ? 16 : 0);
        int k = 0;
        for (int a = 0; a < arr; a++) {
            int eoff = off + a * elemStride;
            if (a > 0 && k >= v.length)
                k = 0; // one value repeats (vulkrow_TextureMatrix identity for every unit)
            for (int c = 0; c < cols; c++)
                for (int r = 0; r < rows; r++) {
                    double x = k < v.length ? v[k] : 0;
                    k++;
                    int pos = eoff + (base.startsWith("mat") ? c * 16 : 0) + r * 4;
                    if (pos + 4 > b.capacity())
                        continue;
                    if (integer)
                        b.putInt(pos, (int) Math.round(x));
                    else
                        b.putFloat(pos, (float) x);
                }
        }
    }

    /** frees every image and pipeline this executor created (world unload, resize, dimension change, disable) */
    public void close() {
        for (PackChainGraph ch : segments)
            ch.close();
        segments.clear();
        for (PackChainGraph ch : framePlans)
            ch.close();
        framePlans.clear();
        fpSeen.clear();
        fpCur = null;
        for (Integer h : new java.util.LinkedHashSet<>(images.values()))
            gpu.freeImage(h);
        images.clear();
        owned.clear();
        for (Integer p : pipelines.values())
            gpu.freePipeline(p);
        pipelines.clear();
        for (Integer vb : vertexBuffers.values())
            gpu.freeBuffer(vb);
        vertexBuffers.clear();
        if (prefillVb >= 0)
            gpu.freeBuffer(prefillVb);
        prefillVb = -1;
        prefillDraw = null;
        prefillPipe = -1;
        prefillFailed = false;
        // the pack's SSBOs (set 1) belong to this executor too; every rebuild (resize, dimension) leaked them
        if (!keepStorageBuffersForTest)
            for (Integer b : uniformBuffers.values())
                gpu.freeStorageBuffer(b);
        uniformBuffers.clear();
        declaredSsbosMade = false;
        forgetAccesses();
        sync.reset();
        passCache.clear();
        hasBatchesCache.clear();
        passLayouts.clear();
        bindArrays.clear();
        flippedCache.clear();
        clearPlan = null;
        inputKeys.clear();
        clearValueKeys.clear();
        endCopies = null;
        for (Integer sp : substPipes.values())
            if (sp >= 0)
                gpu.freePipeline(sp);
        substPipes.clear();
        substPasses.clear();
        passForClass.clear();
        overDraw = null;
        overPipe = -1;
        overFailed = false;
        heldCaptures.clear();
        prepared = false;
        pipelineStart = Integer.MAX_VALUE;
        pipelineFailed.clear();
        if (tracing) trace.add("closed");
    }

    // ------------------------------------------------------------------------------------------------ world pass

    /** premultiplied raster-over: out = raster.rgb + output.rgb * (1 - raster.a) (raster draws were made over transparent black) */
    static final String OVER_FS = """
            #version 450
            layout(location = 0) in vec2 uv;
            layout(location = 0) out vec4 col;
            layout(set = 0, binding = 0) uniform VulkrowOver { vec4 unused; };
            layout(set = 0, binding = 1) uniform sampler2D raster;
            void main() { col = texelFetch(raster, ivec2(gl_FragCoord.xy), 0); }
            """;
    private int overPipe = -1;
    private GpuBackend.Draw overDraw;
    private boolean overFailed;

    /** blits the raster scene colour into a pack image and draws it over the output (blend ONE, ONE_MINUS_SRC_ALPHA) */
    private void rasterOverComposite() {
        Integer out = images.get("output");
        if (out == null || overFailed)
            return;
        if (overDraw == null) {
            GpuBackend.ImageDesc od = gpu.desc(out), rd = gpu.desc(rasterOver);
            if (od.width() != rd.width() || od.height() != rd.height()) {
                problems.add("raster-over: scene colour " + rd.width() + "x" + rd.height() + " != output " + od.width() + "x" + od.height() + ": raster draws of the world pass not composited");
                overFailed = true;
                return;
            }
            int img = newImage(new GpuBackend.ImageDesc("pack:engine:raster", "R8G8B8A8_UNORM", od.width(), od.height(), 1, 1,
                    Set.of("SAMPLED", "TRANSFER_SRC", "TRANSFER_DST")));
            images.put("engine:raster", img);
            try {
                var vs = dev.elemore.vulkrow.shaderpack.PackCompiler.compile(dev.elemore.vulkrow.shaderpack.PackGlsl.Stage.VERTEX, FULLSCREEN_VS, "vulkrow-over.vsh");
                var fs = dev.elemore.vulkrow.shaderpack.PackCompiler.compile(dev.elemore.vulkrow.shaderpack.PackGlsl.Stage.FRAGMENT, OVER_FS, "vulkrow-over.fsh");
                if (vs.spirv() == null || fs.spirv() == null)
                    throw new IllegalStateException(vs.error() + " " + fs.error());
                overPipe = gpu.createPipeline(new GpuBackend.PipelineDesc("engine:over", vs.spirv(), fs.spirv(), null,
                        List.of(new GpuBackend.VertexInput(0, "vec4", "position")), List.of("R8G8B8A8_UNORM"),
                        List.of(List.of("ONE", "ONE_MINUS_SRC_ALPHA", "ONE", "ONE_MINUS_SRC_ALPHA")),
                        List.of(new GpuBackend.Slot(0, 0, "UNIFORM_BUFFER", "VulkrowOver", "VulkrowOver"),
                                new GpuBackend.Slot(0, 1, "SAMPLER", "sampler2D", "raster"))));
            } catch (RuntimeException e) {
                problems.add("raster-over: pipeline not created: " + e);
                overFailed = true;
                return;
            }
            pipelines.put("engine:over", overPipe);
            Map<Integer, GpuBackend.Bind> set0 = new TreeMap<>();
            set0.put(1, GpuBackend.Bind.image(img, "NEAREST"));
            overDraw = new GpuBackend.Draw("engine:over", overPipe, new int[]{out}, new int[]{0, 0, od.width(), od.height()}, set0, Map.of(), new byte[16]);
        }
        int img = images.get("engine:raster");
        atOrdered(posEnd, 1001, 0, Sync.PIPE_XFER, "raster-over blit");
        access(rasterOver, "TRANSFER_READ");
        access(img, "TRANSFER_WRITE");
        gpu.blit(rasterOver, img);
        recorded();
        atOrdered(posEnd, 1002, 0, Sync.PIPE_DRAW, "raster-over draw");
        access(img, "SAMPLED_READ");
        access(out, "ATTACHMENT_WRITE");
        gpu.draw(overDraw);
        recorded();
        if (tracing) trace.add("raster-over composite (world-pass raster draws over the output)");
    }

    // ------------------------------------------------------------------------------------------------ engine passes

    /** full-screen triangle-pair vertex shader of the engine passes (raster-over, bicubic) */
    static final String FULLSCREEN_VS = """
            #version 450
            layout(location = 0) in vec4 pos;
            layout(location = 0) out vec2 uv;
            void main() { uv = pos.xy; gl_Position = vec4(pos.xy * 2.0 - 1.0, 0.0, 1.0); }
            """;
    /** copies a pack image (target key or target name, main half) into a backend image (depth back mid-frame) */
    public void blitOut(String key, int dst) {
        Integer h = images.get(key);
        if (h == null)
            h = imageFor(key, "main");
        if (h == null)
            return;
        atRegion(curGap, 6, h, Sync.PIPE_XFER, "blit out");
        access(h, "TRANSFER_READ");
        access(dst, "TRANSFER_WRITE");
        gpu.blit(h, dst);
        recorded();
        if (tracing) trace.add("blit " + key + " -> external");
    }

    /** copies a backend image into a pack target's main half (a raster sky into colortex0 mid-frame) */
    public void blitIn(int src, String target) {
        Integer h = imageFor(target, "main");
        if (h == null)
            return;
        atRegion(curGap, 7, h, Sync.PIPE_XFER, "blit in");
        access(src, "TRANSFER_READ");
        access(h, "TRANSFER_WRITE");
        gpu.blit(src, h);
        recorded();
        if (tracing) trace.add("blit external -> " + target);
    }

    /** clears a backend image the executor does not own (the scene colour to transparent for the raster remainder) */
    public void clearExternal(int image, float[] rgba) {
        atRegion(curGap, 8, image, Sync.PIPE_XFER, "clear external");
        access(image, "TRANSFER_WRITE");
        gpu.clear(image, rgba);
        recorded();
        if (tracing) trace.add("clear external");
    }

    /** what a substituted draw needs from one pack geometry pass (cached per pass; per-draw fields reused) */
    public static final class SubstPass {
        public final String passId, stage;
        public final int[] colour;
        public final int depth;
        public final int[] viewport;
        public final Map<Integer, GpuBackend.Bind> set0, set1;
        /** set-0 bindings that take the draw's texture (the pack's tex / gtexture / texture sampler) */
        public final int[] texBindings;
        /** {@link #texBindings} boxed once (bindings above 127 are not in Integer's cache: a put per draw allocated 16 B) */
        public final Integer[] texBindingKeys;
        final PackData.Unit unit;
        final PassGraph.Pass pass;
        final ByteBuffer ubo;
        /** site discriminator of this attachment set */
        int ordinal;

        SubstPass(PassGraph.Pass p, PackData.Unit u, int[] colour, int depth, int[] viewport, Map<Integer, GpuBackend.Bind> set0,
                  Map<Integer, GpuBackend.Bind> set1, int[] texBindings, ByteBuffer ubo) {
            this.passId = p.id;
            this.stage = p.stage;
            this.pass = p;
            this.unit = u;
            this.colour = colour;
            this.depth = depth;
            this.viewport = viewport;
            this.set0 = set0;
            this.set1 = set1;
            this.texBindings = texBindings;
            this.texBindingKeys = java.util.Arrays.stream(texBindings).boxed().toArray(Integer[]::new);
            this.ubo = ubo;
        }
    }

    private final Map<String, SubstPass> substPasses = new HashMap<>();
    private final Map<String, String> passForClass = new HashMap<>();
    private final Map<String, Integer> substPipes = new HashMap<>();

    /** the program source a pass draws with (after the plan's fallback chain), null = no such pass */
    public String programOf(String passId) {
        if (passId != null)
            for (PassGraph.Pass p : frame.passes)
                if (p.id.equals(passId))
                    return p.program;
        return null;
    }

    /** the geometry pass serving {@code geometryClass} in {@code stage} (gbuffers-solid / gbuffers-translucent), null = none */
    public String passFor(String geometryClass, String stage) {
        String k = geometryClass + "@" + stage;
        String r = passForClass.get(k);
        if (r == null && !passForClass.containsKey(k)) {
            for (PassGraph.Pass p : frame.passes)
                if (p.kind.equals("geometry") && p.stage.equals(stage) && !shadowPass(p) && p.geometry != null && p.geometry.contains(geometryClass)) {
                    r = p.id;
                    break;
                }
            passForClass.put(k, r);
        }
        return r;
    }

    /** attachments, bindings and uniform scratch of a pack geometry pass for substituted draws; null when it cannot serve */
    /** {@link #substPass} would return a cached pass (no images created, nothing recorded) */
    public boolean substPassBuilt(String passId) {
        return substPasses.containsKey(passId);
    }

    public SubstPass substPass(String passId, PackFrameInputs in) {
        SubstPass sp = substPasses.get(passId);
        if (sp != null)
            return sp;
        PassGraph.Pass p = null;
        for (PassGraph.Pass q : frame.passes)
            if (q.id.equals(passId))
                p = q;
        if (p == null || !prepared)
            return null;
        PackData.Unit u = data.units.get(p.unit);
        if (u == null)
            return null;
        int[] colour = new int[p.writes.size()];
        for (int i = 0; i < colour.length; i++) {
            Integer h = imageFor((String) p.writes.get(i).get("target"), (String) p.writes.get(i).get("half"));
            if (h == null) {
                problems.add(passId + ": no image for " + p.writes.get(i).get("target") + " (substitution)");
                return null;
            }
            colour[i] = h;
        }
        Integer depth = images.get(shadowPass(p) ? "shadowtex0" : "depthtex0"); // shadow casters draw into the shadow map
        if (depth == null)
            return null;
        GpuBackend.ImageDesc dd = gpu.desc(depth);
        mipped = Set.of();
        geoIn = in;
        Map<Integer, GpuBackend.Bind> set0 = binds(p, u, 0), set1 = binds(p, u, 1);
        geoIn = null;
        List<Integer> tex = new ArrayList<>();
        Map<String, Map<String, Object>> reads = new HashMap<>();
        for (Map<String, Object> rd : p.reads)
            reads.put((String) rd.get("name"), rd);
        JsonObject r = u.reflection();
        if (r.has("samplers"))
            for (JsonElement e : r.getAsJsonArray("samplers")) {
                JsonObject o = e.getAsJsonObject();
                Map<String, Object> rd = reads.get(o.get("name").getAsString());
                if (o.get("set").getAsInt() == 0 && rd != null && "geometry".equals(rd.get("kind"))
                        && !String.valueOf(rd.get("resource")).startsWith("atlas normals") && !String.valueOf(rd.get("resource")).startsWith("atlas specular"))
                    tex.add(o.get("binding").getAsInt());
            }
        int[] tb = new int[tex.size()];
        for (int i = 0; i < tb.length; i++)
            tb[i] = tex.get(i);
        sp = new SubstPass(p, u, colour, depth, new int[]{0, 0, dd.width(), dd.height()}, set0, set1, tb, newBlock(u));
        sp.ordinal = substPasses.size();
        substPasses.put(passId, sp);
        return sp;
    }

    /**
     * the pipeline of {@code passId}'s program for a vanilla vertex layout and render state (cached; created on a
     * miss). {@code blend}: 4 VK blend factor names for attachments whose pack directive is "vanilla", null = no blend.
     * Returns -1 when the pipeline cannot be created (the caller degrades).
     */
    public int substitutePipeline(String passId, String layout, long stateKey, boolean depthTest, boolean depthWrite, boolean cull, List<String> blend) {
        return substitutePipeline(passId, layout, stateKey, depthTest, depthWrite, cull, blend, WorldPass.DrawState.DEFAULT);
    }

    /**
     * with the draw's depth compare, colour write mask, polygon offset and blend op ({@code ds};
     * {@code blend} may carry the op names as elements 4 and 5). {@code stateKey} must already encode {@code ds}
     * ({@link WorldPass#stateKey}). Iris swaps only the program, so all of it is the vanilla render type's state.
     */
    public int substitutePipeline(String passId, String layout, long stateKey, boolean depthTest, boolean depthWrite, boolean cull, List<String> blend,
                                  WorldPass.DrawState ds) {
        String key = passId + "|" + layout + "|" + Long.toHexString(stateKey);
        Integer h = substPipes.get(key);
        if (h != null)
            return h;
        PassGraph.Pass p = null;
        for (PassGraph.Pass q : frame.passes)
            if (q.id.equals(passId))
                p = q;
        PackData.Unit u = p != null ? data.units.get(p.unit) : null;
        if (u == null) {
            substPipes.put(key, -1);
            return -1;
        }
        try {
            GpuBackend.PipelineDesc d = pipelineDesc(p, u, layout, true);
            List<Object> bl = new ArrayList<>();
            for (Object b : d.blend())
                bl.add(b instanceof List<?> ? b : "vanilla".equals(b) && blend != null ? blend : b instanceof String sb && !sb.equals("vanilla") ? sb : "off");
            GpuBackend.Geo g = d.geo();
            d = new GpuBackend.PipelineDesc(d.id() + " [" + layout + " " + Long.toHexString(stateKey) + "]", d.vertexSpirv(), d.fragmentSpirv(), null,
                    d.inputs(), d.colourFormats(), bl, d.slots(), new GpuBackend.Geo(layout, g.depthFormat(), depthTest, depthWrite, cull, false,
                            WorldPass.vkCompareOp(ds.glDepthFunc()), ds.colorMask() & 0xF, ds.biasConstant(), ds.biasSlope()), d.geometrySpirv(),
                    d.tessControlSpirv(), d.tessEvalSpirv()); // TESS: substituted draws of a tessellated program are patches too (Iris switches every draw)
            h = gpu.createPipeline(d);
        } catch (IOException | RuntimeException e) {
            problems.add(passId + ": substituted pipeline " + layout + " not created: " + e);
            h = -1;
        }
        substPipes.put(key, h);
        return h;
    }

    private final double[] gMod = {1, 1, 1, 1};
    /** gl_TextureMatrix[0..1] of a substituted draw (reused: [0] the draw's, [1] the lightmap constant) */
    private final double[] gTexMats = VANILLA_TEXTURE_MATRICES.clone();
    private final double[] gLineMv = new double[16], gLine = new double[4];

    /** Iris VIEW_SCALE (1 - 1/256 on x, y, z) x the column-major model-view {@code mv}, into {@code out} */
    static void viewScale(double[] mv, double[] out) {
        double k = 1.0 - 1.0 / 256.0;
        for (int c = 0; c < 4; c++)
            for (int r = 0; r < 4; r++)
                out[c * 4 + r] = r < 3 ? mv[c * 4 + r] * k : mv[c * 4 + r];
    }
    static final String[] PER_DRAW_KEYS = {"entityId", "blockEntityId", "currentRenderedItemId", "entityColor",
            "atlasSize", "gtextureSize", "blendFunc"}; // Iris' atlasSize is the bound texture's size only when it is the block atlas

    /** number of substituted pipeline variants created (warm-up / perf report) */
    public int substitutedPipelines() {
        return substPipes.size();
    }

    /**
     * the per-draw uniform block of a substituted draw in {@code sp.ubo} (reused: zero allocation): the frame's
     * uniforms, the draw's model-view (vanilla: camera rotation; vertices camera-relative) and projection, gl_Vertex
     * decode identity, vanilla texture matrices, renderStage of the class, plus {@code perDraw} (entityId,
     * blockEntityId, currentRenderedItemId, entityColor). The backend copies the bytes when the draw is bound.
     */
    public byte[] substUniforms(SubstPass sp, PackFrameInputs in, String geometryClass, double[] modelView, double[] proj, Map<String, double[]> perDraw) {
        return substUniforms(sp, in, geometryClass, modelView, proj, perDraw, null);
    }

    /** {@code alpha} = the draw's Iris ShaderKey alpha test (null = by class); the pack's alphaTest directive wins */
    public byte[] substUniforms(SubstPass sp, PackFrameInputs in, String geometryClass, double[] modelView, double[] proj, Map<String, double[]> perDraw,
                                double[] alpha) {
        Mat.invert(modelView, gViewInv);
        Mat.invert(proj, gProjInv);
        Mat.normal(modelView, gTmp, gNormal);
        // Iris new lines read gl_ModelViewMatrix as iris_VIEW_SCALE x iris_ModelViewMat (xyz rows x
        // (1 - 1/256), as vanilla's rendertype_lines); the inverse, the normal matrix and the core names stay unscaled
        double[] nl = perDraw != null ? perDraw.get(WorldPass.NEW_LINES) : null;
        double[] mvc = modelView;
        if (nl != null && nl[0] > 0) {
            viewScale(modelView, gLineMv);
            mvc = gLineMv;
        }
        Mat.mul(proj, mvc, gMvp);
        double[] lw = perDraw != null ? perDraw.get(WorldPass.LINE_WIDTH) : null;
        gLine[0] = lw != null ? lw[0] : 1; // Iris iris_LineWidth = RenderSystem.getShaderLineWidth()
        // iris_ScreenSize = GlStateManager.Viewport at the draw: the pass's attachments (shadow pass: the shadow map)
        gLine[1] = Math.max(1, sp.viewport != null ? sp.viewport[2] : in.width());
        gLine[2] = Math.max(1, sp.viewport != null ? sp.viewport[3] : in.height());
        gPer.put(PackGlsl.LINE_PARAMS, gLine);
        gPer.put("vulkrow_ModelViewMatrix", mvc);
        gPer.put("vulkrow_ModelViewMatrixInverse", gViewInv);
        gPer.put("vulkrow_ProjectionMatrix", proj);
        gPer.put("vulkrow_ProjectionMatrixInverse", gProjInv);
        gPer.put("modelViewMatrix", modelView);
        gPer.put("modelViewMatrixInverse", gViewInv);
        gPer.put("projectionMatrix", proj);
        gPer.put("projectionMatrixInverse", gProjInv);
        gPer.put("normalMatrix", gNormal);
        gPer.put("vulkrow_ModelViewProjectionMatrix", gMvp);
        gPer.put("vulkrow_NormalMatrix", gNormal);
        // gl_TextureMatrix[0] / core textureMatrix = the draw's own texture matrix (Iris iris_TextureMat:
        // RenderSystem.getTextureMatrix at the draw: the glint's scroll and scale), [1] the lightmap constant
        double[] tm0 = perDraw != null ? perDraw.get(WorldPass.TEXTURE_MATRIX0) : null;
        System.arraycopy(tm0 != null ? tm0 : IDENTITY, 0, gTexMats, 0, 16);
        gPer.put("vulkrow_TextureMatrix", gTexMats);
        gPer.put("textureMatrix", tm0 != null ? tm0 : IDENTITY);
        gPer.put("blockEntityId", MINUS_ONE);
        gPer.put("entityId", MINUS_ONE);
        gDecode[0] = 1;
        gDecode[1] = gDecode[2] = gDecode[3] = 0;
        gPer.put("vulkrow_VertexDecode", gDecode);
        gUv0[0] = 1;
        gUv0[1] = gUv0[2] = 0;
        gPer.put(PackGlsl.UV0_DECODE, gUv0);
        gPer.put("chunkOffset", ZERO3);
        gStage[0] = renderStage(geometryClass, false);
        // the game marks the moon draw (Iris: MOON vs SUN stage; Complementary shades the two differently)
        double[] moon = perDraw != null ? perDraw.get("moon") : null;
        if (moon != null && moon[0] > 0 && "sky_textured".equals(geometryClass))
            gStage[0] = MOON_STAGE;
        double[] skyStage = perDraw != null ? perDraw.get(WorldPass.SKY_STAGE) : null; // SKY / SUNSET / STARS / VOID
        // CUSTOM_SKY (End sky box) also overrides sky_textured, which would read SUN
        if (skyStage != null && skyStage[0] >= 0 && ("sky_basic".equals(geometryClass) || "sky_textured".equals(geometryClass)))
            gStage[0] = (int) skyStage[0];
        double[] handStage = perDraw != null ? perDraw.get(WorldPass.HAND_STAGE) : null; // Iris HandRenderer: the phase of the whole hand pass
        if (handStage != null && handStage[0] >= 0)
            gStage[0] = (int) handStage[0];
        gPer.put("renderStage", gStage);
        gbufferFog(in.uniforms(), shadowPass(sp.pass)); // (b2)
        if (perDraw != null && IrisFog.skyClass(geometryClass)) // sky programs see the FOG_SKY state, not the terrain's
            IrisFog.applyDraw(perDraw.get(IrisFog.DRAW_FOG), perDraw.get(IrisFog.DRAW_FOG_LIVE), gSkyFogStart, gSkyFogEnd, gPer);
        // per-key alpha test; alphaTestRef carries the reference of that same test
        gPer.put(PackGlsl.ALPHA_TEST_MEMBER, alphaTestRef(alpha != null ? alphaTest(sp.pass.alphaTest, alpha) : alphaTest(sp.pass.alphaTest, geometryClass)));
        gPer.put("blendFunc", IrisBlendFunc.OFF); // a source without the draw's blend state (offline scenes): unblended
        // Iris gl_Color = iris_Color x iris_ColorModulator (RenderSystem's shader colour: sun fade in rain, star
        // brightness, the black void disc, world border); the glint program: (modulator.rgb, modulator.a x GlintAlpha)
        double[] sc = perDraw != null ? perDraw.get("shaderColor") : null;
        gMod[0] = sc != null ? sc[0] : 1;
        gMod[1] = sc != null ? sc[1] : 1;
        gMod[2] = sc != null ? sc[2] : 1;
        gMod[3] = sc != null ? sc[3] : 1;
        double[] ga = perDraw != null ? perDraw.get("glintAlpha") : null;
        if (ga != null && "armor_glint".equals(geometryClass))
            gMod[3] *= ga[0];
        gPer.put(PackGlsl.COLOR_MODULATOR, gMod);
        if (perDraw != null) // fixed keys, no iterator (zero allocation per draw)
            for (String k : PER_DRAW_KEYS) {
                double[] v = perDraw.get(k);
                if (v != null)
                    gPer.put(k, v);
            }
        gLayer.base = in.uniforms();
        fillUniforms(sp.unit, sp.ubo, gLayer, false, 0, 0);
        gLayer.base = Map.of();
        // the per-draw values live in the shared layer only for this draw. They stayed there, so terrain batches
        // recorded after a substituted draw (the sky comes first) read its atlasSize 0 / entityColor / item id instead of
        // the frame's: every terrain draw in game had atlasSize 0 (sea lantern emission, generated normals, water waves)
        for (String k : PER_DRAW_KEYS) // put on a present key: no allocation (remove + put would allocate a node per draw)
            if (gPer.containsKey(k))
                gPer.put(k, MutableLayered.INHERIT);
        gPer.put(PackGlsl.COLOR_MODULATOR, MutableLayered.INHERIT); // terrain batches after this draw: white (defaults)
        return sp.ubo.array();
    }

    /** the members a run of one batched draw changes (Iris's per-vertex iris_Entity + overlay values) */
    static final String[] RUN_KEYS = {"entityId", "blockEntityId", "currentRenderedItemId", "entityColor"};

    /**
     * the uniform block of the next run of the draw {@link #substUniforms} just filled: only the
     * {@link #RUN_KEYS} members are rewritten in {@code sp.ubo} (everything else is the same draw's; custom uniforms never
     * read these, IrisCustomEval.DYNAMIC). Zero allocation.
     */
    public byte[] runUniforms(SubstPass sp, Map<String, double[]> perDraw) {
        for (Member m : layout(sp.unit))
            for (String k : RUN_KEYS)
                if (k.equals(m.name())) {
                    double[] v = perDraw.get(k);
                    if (v != null)
                        writeMember(sp.ubo, m, v);
                }
        return sp.ubo.array();
    }

    // ------------------------------------------------------------------------------------------------ results

    /** read back and check every pack colour target and the output: NaN / inf / range / all-zero */
    public Map<String, Map<String, Object>> inspect() {
        Map<String, Map<String, Object>> out = new TreeMap<>();
        for (Map.Entry<String, Integer> e : images.entrySet()) {
            if (e.getKey().startsWith("dummy:") || e.getKey().startsWith("custom:"))
                continue;
            GpuBackend.ImageDesc d = gpu.desc(e.getValue());
            float[] px = gpu.readback(e.getValue());
            if (px == null)
                continue;
            long nan = 0, inf = 0;
            double[] min = {Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE};
            double[] max = {-Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE};
            double[] sum = new double[4];
            int n = px.length / 4;
            for (int i = 0; i < n; i++)
                for (int c = 0; c < 4; c++) {
                    float x = px[4 * i + c];
                    if (Float.isNaN(x)) {
                        nan++;
                        continue;
                    }
                    if (Float.isInfinite(x)) {
                        inf++;
                        continue;
                    }
                    min[c] = Math.min(min[c], x);
                    max[c] = Math.max(max[c], x);
                    sum[c] += x;
                }
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("format", d.vkFormat());
            s.put("extent", d.width() + "x" + d.height() + (d.depth() > 1 ? "x" + d.depth() : ""));
            s.put("nan", nan);
            s.put("inf", inf);
            List<Double> mean = new ArrayList<>();
            List<Double> mn = new ArrayList<>(), mx = new ArrayList<>();
            for (int c = 0; c < 4; c++) {
                mean.add(round4(sum[c] / Math.max(1, n)));
                mn.add(round4(min[c]));
                mx.add(round4(max[c]));
            }
            s.put("mean", mean);
            s.put("min", mn);
            s.put("max", mx);
            boolean zero = true;
            for (int c = 0; c < 3; c++)
                if (max[c] != 0 || min[c] != 0)
                    zero = false;
            s.put("allZeroRgb", zero);
            out.put(e.getKey(), s);
        }
        return out;
    }

    static double round4(double v) {
        return Math.round(v * 1e4) / 1e4;
    }
}
