package dev.elemore.vulkrow.frame;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * the render graph compiled for one frame size and one option set: the live passes in order, the barriers to record
 * before each (one global memory barrier, image barriers only for layout changes, aliasing), the final
 * barriers for imported resources, the transient memory plan (aliasing, D4) and the timestamp slots per pass (for the
 * per-pass compare). Immutable; recompiled when the frame size or the permutation changes.
 * <p>
 * with an async queue the first {@link #asyncSteps} steps form the async submit and the rest the graphics
 * submit, which waits for it at {@link #asyncWaitStages}. {@link #exitLayout} and friends say what each imported / history
 * image is left in (the executor's graph-owned layout tracking). Runtime skips change nothing here: a skipped step's
 * barriers are recorded anyway ({@link #skippedAt}).
 */
public final class CompiledGraph {

    /** one global VkMemoryBarrier2 (sync2 stage/access bits) */
    public record MemoryBarrier(long srcStages, long srcAccess, long dstStages, long dstAccess) {}

    /**
     * one VkImageMemoryBarrier2: a layout change, or the first use of a transient ({@code oldLayout} UNDEFINED, memory taken
     * over from {@code aliasFrom} when that is not null, or from this image's own previous frame)
     */
    public record ImageBarrier(Resource resource, int oldLayout, int newLayout, long srcStages, long srcAccess, long dstStages, long dstAccess,
                               Resource aliasFrom) {}

    public static final class Step {
        public final Pass pass;
        public final int index;
        /** null when no global barrier is needed before this pass */
        public final MemoryBarrier memory;
        public final List<ImageBarrier> images;
        /** timestamp query indices around the pass (begin, end = begin + 1) */
        public final int queryBegin;

        Step(Pass pass, int index, MemoryBarrier memory, List<ImageBarrier> images) {
            this.pass = pass;
            this.index = index;
            this.memory = memory;
            this.images = Collections.unmodifiableList(images);
            this.queryBegin = 2 * index;
        }

        public boolean hasBarrier() {
            return memory != null || !images.isEmpty();
        }
    }

    /** aliasing slot: transients sharing one memory block, in lifetime order */
    public static final class Slot {
        public final int id;
        public final List<Resource> members = new ArrayList<>();
        public long bytes;

        Slot(int id) {
            this.id = id;
        }
    }

    public final int width, height;
    public final List<Step> steps;
    /** after the last pass: imported resources to their final state */
    public final MemoryBarrier finalMemory;
    public final List<ImageBarrier> finalImages;
    public final List<Pass> culled;
    public final List<Slot> slots;
    final Map<Resource, Slot> slotOf;
    final Map<Resource, int[]> lifetime;
    public final List<Resource> resources;
    public final long transientBytes, aliasedBytes;

    /** compile results beyond the basic ones (queues, exit states, skip groups) */
    record Extra(RenderGraph.Options options, int asyncSteps, long asyncWaitStages, boolean asyncAfterGraphics, java.util.Set<Resource> crossQueue,
                 int[] exitLayout, long[] exitStages, long[] exitAccess, long skipGroups, MemoryBarrier asyncFinalMemory,
                 List<ImageBarrier> asyncFinalImages) {}

    public final RenderGraph.Options options;
    /** steps [0, asyncSteps) run on the async queue (0: no async submit, everything on graphics) */
    public final int asyncSteps;
    /** stages of the graphics submit that wait for the async submit (0: no wait) */
    public final long asyncWaitStages;
    /** the async submit touches something the previous frame's graphics work used: it must wait for that frame's serial */
    public final boolean asyncAfterGraphics;
    /** transients used by both queues (own memory, concurrent sharing) */
    public final java.util.Set<Resource> crossQueue;
    /** skip groups present in the live steps (bit per group) */
    public final long skipGroups;
    /** end of the async submit: resources only the async queue touched to their final state */
    public final MemoryBarrier asyncFinalMemory;
    public final List<ImageBarrier> asyncFinalImages;
    final int[] exitLayout;
    final long[] exitStages, exitAccess;
    private final Extra extra;

    CompiledGraph(int width, int height, List<Step> steps, MemoryBarrier finalMemory, List<ImageBarrier> finalImages, List<Pass> culled,
                  List<Slot> slots, Map<Resource, Slot> slotOf, Map<Resource, int[]> lifetime, List<Resource> resources) {
        this(width, height, steps, finalMemory, finalImages, culled, slots, slotOf, lifetime, resources, defaultExtra(resources));
    }

    private static Extra defaultExtra(List<Resource> resources) {
        int[] l = new int[resources.size()];
        long[] s = new long[resources.size()], a = new long[resources.size()];
        for (Resource r : resources) {
            l[r.id] = r.image() ? r.initLayout : -1;
            s[r.id] = r.initStages;
            a[r.id] = r.initAccess;
        }
        return new Extra(RenderGraph.Options.DEFAULT, 0, 0, false, java.util.Set.of(), l, s, a, 0, null, List.of());
    }

    CompiledGraph(int width, int height, List<Step> steps, MemoryBarrier finalMemory, List<ImageBarrier> finalImages, List<Pass> culled,
                  List<Slot> slots, Map<Resource, Slot> slotOf, Map<Resource, int[]> lifetime, List<Resource> resources, Extra extra) {
        this.extra = extra;
        this.options = extra.options();
        this.asyncSteps = extra.asyncSteps();
        this.asyncWaitStages = extra.asyncWaitStages();
        this.asyncAfterGraphics = extra.asyncAfterGraphics();
        this.crossQueue = java.util.Collections.unmodifiableSet(extra.crossQueue());
        this.skipGroups = extra.skipGroups();
        this.asyncFinalMemory = extra.asyncFinalMemory();
        this.asyncFinalImages = Collections.unmodifiableList(extra.asyncFinalImages());
        this.exitLayout = extra.exitLayout();
        this.exitStages = extra.exitStages();
        this.exitAccess = extra.exitAccess();
        this.width = width;
        this.height = height;
        this.steps = Collections.unmodifiableList(steps);
        this.finalMemory = finalMemory;
        this.finalImages = Collections.unmodifiableList(finalImages);
        this.culled = Collections.unmodifiableList(culled);
        this.slots = Collections.unmodifiableList(slots);
        this.slotOf = slotOf;
        this.lifetime = lifetime;
        this.resources = Collections.unmodifiableList(resources);
        long t = 0, a = 0;
        for (Resource r : resources)
            if (!r.imported && lifetime.containsKey(r)) t += r.bytesAt(width, height);
        for (Slot s : slots) a += s.bytes;
        this.transientBytes = t;
        this.aliasedBytes = a;
    }

    /**
     * NEGATIVE CONTROLS ONLY (navGraphReplay): the same plan with every barrier's source stage and access removed and the
     * global barriers dropped; layouts are kept, so the only thing wrong is synchronisation, which the validation layer's
     * synchronization checks must then report.
     */
    public CompiledGraph withoutSourceScopes() {
        List<Step> s = new ArrayList<>();
        for (Step st : steps) {
            List<ImageBarrier> im = new ArrayList<>();
            for (ImageBarrier b : st.images)
                im.add(new ImageBarrier(b.resource(), b.oldLayout(), b.newLayout(), 0, 0, b.dstStages(), b.dstAccess(), b.aliasFrom()));
            s.add(new Step(st.pass, st.index, null, im));
        }
        List<ImageBarrier> fi = new ArrayList<>();
        for (ImageBarrier b : finalImages)
            fi.add(new ImageBarrier(b.resource(), b.oldLayout(), b.newLayout(), 0, 0, b.dstStages(), b.dstAccess(), b.aliasFrom()));
        return new CompiledGraph(width, height, s, null, fi, culled, slots, slotOf, lifetime, resources, extra);
    }

    /** the same plan with other barriers (verifier negative controls: a barrier removed or changed) */
    public CompiledGraph withBarriers(List<Step> newSteps, MemoryBarrier newFinalMemory, List<ImageBarrier> newFinalImages) {
        return new CompiledGraph(width, height, newSteps, newFinalMemory, newFinalImages, culled, slots, slotOf, lifetime, resources, extra);
    }

    /** the same plan with other async-end barriers (negative controls) */
    public CompiledGraph withAsyncFinal(MemoryBarrier mem, List<ImageBarrier> images) {
        return new CompiledGraph(width, height, steps, finalMemory, finalImages, culled, slots, slotOf, lifetime, resources,
                new Extra(options, asyncSteps, asyncWaitStages, asyncAfterGraphics, crossQueue, exitLayout, exitStages, exitAccess, skipGroups, mem, images));
    }

    /** the same plan with another graphics-side wait for the async submit (negative controls) */
    public CompiledGraph withAsyncWait(long waitStages) {
        return new CompiledGraph(width, height, steps, finalMemory, finalImages, culled, slots, slotOf, lifetime, resources,
                new Extra(options, asyncSteps, waitStages, asyncAfterGraphics, crossQueue, exitLayout, exitStages, exitAccess, skipGroups,
                        asyncFinalMemory, asyncFinalImages));
    }

    /** a step with other barriers (negative controls) */
    public static Step step(Step s, MemoryBarrier memory, List<ImageBarrier> images) {
        return new Step(s.pass, s.index, memory, images);
    }

    /** true when the step runs on the async queue */
    public boolean asyncStep(int index) {
        return index < asyncSteps;
    }

    /** true when step {@code s} records nothing this frame (its barriers are still recorded) */
    public static boolean skippedAt(Step s, long skipMask) {
        int g = s.pass.skipGroup;
        return g >= 0 && (skipMask & (1L << g)) != 0;
    }

    /** true for a step the foreign recorder fills: an IMMEDIATE pass without a body (a segment of the frame) */
    public static boolean segment(Step s) {
        return s.pass.kind == Pass.Kind.IMMEDIATE && s.pass.body == null;
    }

    /**
     * the steps from {@code from} up to {@code target} (exclusive; the
     * step count for "the end") that a jump to {@code target} PASSES OVER: everything up to and including the last segment
     * before {@code target}. Segments between are slots the frame never reached (a menu frame, a world stage a mod cancelled);
     * the passes declared after that last segment are {@code target}'s own slot and run. Returns the exclusive end of the
     * passed-over range ({@code from} when nothing is passed over). Pure, allocation free.
     */
    public int passOverEnd(int from, int target) {
        int last = from - 1;
        for (int i = from; i < target; i++) if (segment(steps.get(i))) last = i;
        return last + 1;
    }

    /** the step index of {@code p} at or after {@code from} (-1: not in the plan there, e.g. culled); allocation free */
    public int indexOf(Pass p, int from) {
        for (int i = Math.max(0, from); i < steps.size(); i++) if (steps.get(i).pass == p) return i;
        return -1;
    }

    /** the layout an imported / history image is left in after the frame (buffers: -1) */
    public int exitLayout(Resource r) {
        return exitLayout[r.id];
    }

    /** stages / write access of the last unsynchronised operation on an imported resource after the frame */
    public long exitStages(Resource r) {
        return exitStages[r.id];
    }

    public long exitAccess(Resource r) {
        return exitAccess[r.id];
    }

    public Slot slotOf(Resource r) {
        return slotOf.get(r);
    }

    /** first and last step index using {@code r}, or null when no live pass uses it */
    public int[] lifetime(Resource r) {
        int[] l = lifetime.get(r);
        return l == null ? null : l.clone();
    }

    public int queryCount() {
        return 2 * steps.size();
    }

    public int barrierCount() {
        int n = (finalMemory != null || !finalImages.isEmpty() ? 1 : 0) + (asyncFinalMemory != null || !asyncFinalImages.isEmpty() ? 1 : 0);
        for (Step s : steps) if (s.hasBarrier()) n++;
        return n;
    }

    public int imageBarrierCount() {
        int n = finalImages.size() + asyncFinalImages.size();
        for (Step s : steps) n += s.images.size();
        return n;
    }

    public Step step(String passName) {
        for (Step s : steps) if (s.pass.name.equals(passName)) return s;
        return null;
    }

    /** human-readable plan (logs, -Dvulkrow.nav.graph.dump) */
    public String describe() {
        StringBuilder b = new StringBuilder();
        b.append("render graph ").append(width).append('x').append(height).append(": ").append(steps.size()).append(" passes, ")
                .append(culled.size()).append(" culled, ").append(barrierCount()).append(" barrier points (")
                .append(imageBarrierCount()).append(" image barriers), transients ").append(transientBytes >> 10).append(" KiB -> ")
                .append(aliasedBytes >> 10).append(" KiB in ").append(slots.size()).append(" slots");
        if (asyncSteps > 0) b.append(", ").append(asyncSteps).append(" async steps (graphics waits at ").append(SyncMasks.stageNames(asyncWaitStages)).append(')');
        b.append('\n');
        for (Step s : steps) {
            b.append("  ").append(s.index).append(' ').append(s.pass.name).append(" [").append(s.pass.kind)
                    .append(asyncStep(s.index) ? " async" : "").append(s.pass.skipGroup >= 0 ? " skip" + s.pass.skipGroup : "").append("]");
            if (s.memory != null)
                b.append(" mem{").append(SyncMasks.stageNames(s.memory.srcStages())).append(" -> ").append(SyncMasks.stageNames(s.memory.dstStages())).append('}');
            for (ImageBarrier ib : s.images)
                b.append(" img{").append(ib.resource().name).append(' ').append(SyncMasks.layoutName(ib.oldLayout())).append("->")
                        .append(SyncMasks.layoutName(ib.newLayout())).append(ib.aliasFrom() != null ? " alias " + ib.aliasFrom().name : "").append('}');
            b.append('\n');
        }
        if (finalMemory != null)
            b.append("  final mem{").append(SyncMasks.stageNames(finalMemory.srcStages())).append(" -> ").append(SyncMasks.stageNames(finalMemory.dstStages())).append("}\n");
        for (ImageBarrier ib : finalImages)
            b.append("  final img{").append(ib.resource().name).append(' ').append(SyncMasks.layoutName(ib.oldLayout())).append("->")
                    .append(SyncMasks.layoutName(ib.newLayout())).append("}\n");
        for (Slot sl : slots) {
            b.append("  slot ").append(sl.id).append(' ').append(sl.bytes >> 10).append(" KiB:");
            for (Resource r : sl.members) b.append(' ').append(r.name);
            b.append('\n');
        }
        for (Pass p : culled) b.append("  culled ").append(p.name).append('\n');
        return b.toString();
    }

    static <K, V> Map<K, V> identityMap() {
        return new IdentityHashMap<>();
    }
}
