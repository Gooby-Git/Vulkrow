package dev.elemore.vulkrow.frame;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_UNDEFINED;
import static org.lwjgl.vulkan.VK13.VK_ACCESS_2_MEMORY_READ_BIT;
import static org.lwjgl.vulkan.VK13.VK_ACCESS_2_MEMORY_WRITE_BIT;

/**
 * the declarative render graph of the No-RT tier. Passes are declared in frame order with every resource
 * they read and write; {@link #compile} then
 * <ol>
 *   <li>drops passes that are switched off (a shipped option is off: the permutation does not contain them) and passes
 *       nobody needs (no live reader of their results, no side effect, no output): dead passes do not exist;</li>
 *   <li>checks that no live pass reads a transient before something overwrote it;</li>
 *   <li>plans transient memory: transients whose lifetimes do not overlap share one slot (aliasing, D4);</li>
 *   <li>derives the barriers: per pass ONE global memory barrier for every read-after-write, write-after-write and
 *       write-after-read hazard, image barriers only where a layout changes or a transient takes its memory over
 *       (global-barrier-first, D2). A write already made visible to a stage/access is not synchronised again.</li>
 * </ol>
 * Pure (no Vulkan calls): the same plan is executed by the Vulkan recorder in game and on lavapipe, and checked against
 * an independent brute-force model ({@link GraphVerifier}) in navGraphTest.
 */
public final class RenderGraph {
    private final List<Resource> resources = new ArrayList<>();
    private final List<Pass> passes = new ArrayList<>();
    private boolean aliasing = true;

    public RenderGraph aliasing(boolean on) {
        aliasing = on;
        return this;
    }

    // ------------------------------------------------------------------------------------------------ declarations

    /** relative sizes resolve against this extent while it is set (0 = the frame size, the default) */
    private int extentW, extentH;

    /**
     * until {@link #clearExtent}, images declared with a relative
     * {@link Resource.Size} ({@link #transientImage(String, int, Resource.Size)}, {@link #transientImageOwnMemory},
     * {@link #history(String, int, Resource.Size, int)}) are ABSOLUTE resources of that size class of {@code w x h}
     * instead of the frame size: a subsystem whose passes run at another resolution than the graph's frame (the No-RT
     * world chain at the render size of the render-scale world images) declares them unchanged. Never set = old behaviour.
     */
    public RenderGraph extent(int w, int h) {
        if (w < 0 || h < 0 || (w == 0) != (h == 0)) throw new IllegalArgumentException("extent " + w + "x" + h);
        extentW = w;
        extentH = h;
        return this;
    }

    /** relative sizes follow the frame size again */
    public RenderGraph clearExtent() {
        extentW = extentH = 0;
        return this;
    }

    /** the extent set by {@link #extent} (0 x 0 = none) */
    public int extentWidth() {
        return extentW;
    }

    public int extentHeight() {
        return extentH;
    }

    private Resource sized(String name, int format, Resource.Size size, boolean aliasable) {
        if (extentW > 0 && size != Resource.Size.ABSOLUTE) {
            Resource probe = new Resource(-1, name, Resource.Kind.IMAGE, format, size, 0, 0, 1, 0, false, 0, 0, VK_IMAGE_LAYOUT_UNDEFINED,
                    VK_IMAGE_LAYOUT_UNDEFINED, 0, 0, false, aliasable);
            return add(new Resource(resources.size(), name, Resource.Kind.IMAGE, format, Resource.Size.ABSOLUTE, probe.widthAt(extentW),
                    probe.heightAt(extentH), 1, 0, false, 0, 0, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_UNDEFINED, 0, 0, false, aliasable));
        }
        return add(new Resource(resources.size(), name, Resource.Kind.IMAGE, format, size, 0, 0, 1, 0, false, 0, 0, VK_IMAGE_LAYOUT_UNDEFINED,
                VK_IMAGE_LAYOUT_UNDEFINED, 0, 0, false, aliasable));
    }

    public Resource transientImage(String name, int format, Resource.Size size) {
        if (extentW > 0) return sized(name, format, size, true);
        return add(new Resource(resources.size(), name, Resource.Kind.IMAGE, format, size, 0, 0, 1, 0, false, 0, 0, VK_IMAGE_LAYOUT_UNDEFINED,
                VK_IMAGE_LAYOUT_UNDEFINED, 0, 0, false, true));
    }

    public Resource transientImage(String name, int format, int width, int height) {
        return add(new Resource(resources.size(), name, Resource.Kind.IMAGE, format, Resource.Size.ABSOLUTE, width, height, 1, 0, false, 0, 0,
                VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_UNDEFINED, 0, 0, false, true));
    }

    /** a transient that keeps its own memory (debug, or a format the device cannot alias) */
    public Resource transientImageOwnMemory(String name, int format, Resource.Size size) {
        if (extentW > 0) return sized(name, format, size, false);
        return add(new Resource(resources.size(), name, Resource.Kind.IMAGE, format, size, 0, 0, 1, 0, false, 0, 0, VK_IMAGE_LAYOUT_UNDEFINED,
                VK_IMAGE_LAYOUT_UNDEFINED, 0, 0, false, false));
    }

    public Resource transientBuffer(String name, long bytes) {
        return add(new Resource(resources.size(), name, Resource.Kind.BUFFER, 0, Resource.Size.ABSOLUTE, 0, 0, 1, bytes, false, 0, 0, -1, -1,
                0, 0, false, true));
    }

    /**
     * An image owned outside the graph. {@code initStages/initAccess}: the last write before the graph (0, 0 when its
     * contents were written in an earlier submit and are already visible); {@code initLayout}: its layout now;
     * {@code finalLayout}/{@code finalStages}/{@code finalAccess}: what the graph leaves for the next user. {@code output}:
     * the graph's writes are wanted outside (never culled).
     */
    public Resource importImage(String name, int format, int width, int height, long initStages, long initAccess, int initLayout,
                                int finalLayout, long finalStages, long finalAccess, boolean output) {
        return add(new Resource(resources.size(), name, Resource.Kind.IMAGE, format, Resource.Size.ABSOLUTE, width, height, 1, 0, true,
                initStages, initAccess, initLayout, finalLayout, finalStages, finalAccess, output, false));
    }

    /**
     * {@link #importImage} for an image with {@code mips} levels: its barriers cover every level (a mip chain
     * built by a pass and sampled by a later one). The other overload is {@code mips} 1.
     */
    public Resource importImage(String name, int format, int width, int height, int mips, long initStages, long initAccess, int initLayout,
                                int finalLayout, long finalStages, long finalAccess, boolean output) {
        if (mips < 1) throw new IllegalArgumentException("import " + name + ": " + mips + " mip levels");
        return add(new Resource(resources.size(), name, Resource.Kind.IMAGE, format, Resource.Size.ABSOLUTE, width, height, mips, 0, true,
                initStages, initAccess, initLayout, finalLayout, finalStages, finalAccess, output, false));
    }

    /**
     * records the depth convention of a depth image (and of its history partner). Default STANDARD. Compile
     * checks it against every {@link Pass#expect} and, once declared, against the clear value of every pass that
     * overwrites it (an undeclared depth reads as STANDARD and its clears are not checked: graphs that never declare one compile unchanged).
     * declaring the same convention again is a no-op; a CONFLICTING re-declaration (on the image or its history
     * partner) throws: the first declaration (MainGraph's key, a lane's import) owns it, a later lane never relabels it.
     */
    public Resource convention(Resource depth, DepthConvention c) {
        if (!depth.depthFormat()) throw new IllegalArgumentException("convention(" + depth.name + "): not a depth image");
        if (depth.snapshotOf != null) throw new IllegalArgumentException("convention(" + depth.name + "): a snapshot takes its source's");
        if (c == null) throw new IllegalArgumentException("convention(" + depth.name + "): null");
        if ((depth.convention != null && depth.convention != c) || (depth.partner != null && depth.partner.convention != null && depth.partner.convention != c))
            throw new IllegalStateException("convention(" + depth.name + ", " + c + "): already declared "
                    + (depth.convention != null ? depth.convention : depth.partner.convention));
        depth.convention = c;
        if (depth.partner != null) depth.partner.convention = c;
        return depth;
    }

    public Resource importBuffer(String name, long bytes, long initStages, long initAccess, long finalStages, long finalAccess, boolean output) {
        return add(new Resource(resources.size(), name, Resource.Kind.BUFFER, 0, Resource.Size.ABSOLUTE, 0, 0, 1, bytes, true,
                initStages, initAccess, -1, -1, finalStages, finalAccess, output, false));
    }

    /**
     * a HISTORY image (two physical versions kept across frames, owned by the executor). Returns this frame's
     * version; {@link Resource#prev()} is last frame's ({@code name@prev}, read only). Both start and end every frame in
     * {@code restLayout}; this frame's version may be discarded (UNDEFINED) by an overwrite. The executor clears both
     * versions when it creates them, and tells passes when the previous version holds no real frame yet.
     */
    public Resource history(String name, int format, Resource.Size size, int restLayout) {
        if (extentW > 0 && size != Resource.Size.ABSOLUTE) {
            Resource probe = new Resource(-1, name, Resource.Kind.IMAGE, format, size, 0, 0, 1, 0, true, 0, 0, restLayout, restLayout, 0, 0, true, false);
            return history(name, format, probe.widthAt(extentW), probe.heightAt(extentH), restLayout);
        }
        Resource cur = add(new Resource(resources.size(), name, Resource.Kind.IMAGE, format, size, 0, 0, 1, 0, true, 0, 0, restLayout,
                restLayout, 0, 0, true, false));
        Resource prev = add(new Resource(resources.size(), name + "@prev", Resource.Kind.IMAGE, format, size, 0, 0, 1, 0, true, 0, 0,
                restLayout, restLayout, 0, 0, false, false));
        cur.partner = prev;
        prev.partner = cur;
        prev.historyPrev = true;
        return cur;
    }

    /**
     * A {@link #history} of a fixed {@code width x height} (Size.ABSOLUTE: does not follow the frame size), e.g. a 1 x 1
     * auto-exposure state. Same rules as the frame-sized form.
     */
    public Resource history(String name, int format, int width, int height, int restLayout) {
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("history " + name + ": size " + width + "x" + height);
        Resource cur = add(new Resource(resources.size(), name, Resource.Kind.IMAGE, format, Resource.Size.ABSOLUTE, width, height, 1, 0, true,
                0, 0, restLayout, restLayout, 0, 0, true, false));
        Resource prev = add(new Resource(resources.size(), name + "@prev", Resource.Kind.IMAGE, format, Resource.Size.ABSOLUTE, width, height, 1, 0,
                true, 0, 0, restLayout, restLayout, 0, 0, false, false));
        cur.partner = prev;
        prev.partner = cur;
        prev.historyPrev = true;
        return cur;
    }

    /** the fixed-size {@link #history} resting in the read layout for its format */
    public Resource history(String name, int format, int width, int height) {
        return history(name, format, width, height, Resource.isDepth(format) ? org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL
                : org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
    }

    /** {@link #history} resting in the read layout for its format (sampled colour, or read-only depth) */
    public Resource history(String name, int format, Resource.Size size) {
        return history(name, format, size, Resource.isDepth(format) ? org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL
                : org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
    }

    /**
     * a SNAPSHOT of {@code source} at this point of the declaration order (after the passes declared so far,
     * before the ones declared later): a transient with the source's format and size, filled by an implicit transfer pass
     * {@code snapshot:<name>}. Made once per frame and only when a live pass reads it (otherwise the copy is culled). This
     * replaces private depth copies ({@code depth@afterOpaque} and friends).
     */
    public Resource snapshot(String name, Resource source) {
        if (!source.image()) throw new IllegalArgumentException("snapshot " + name + ": " + source.name + " is not an image");
        if (source.historyPrev) throw new IllegalArgumentException("snapshot " + name + ": snapshot the current version, not " + source.name);
        Resource snap = add(new Resource(resources.size(), name, Resource.Kind.IMAGE, source.format, source.size, source.width, source.height,
                1, 0, false, 0, 0, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_UNDEFINED, 0, 0, false, true));
        snap.snapshotOf = source;
        Pass copy = pass("snapshot:" + name, Pass.Kind.TRANSFER, true);
        copy.use(source, Access.COPY_SRC).use(snap, Access.COPY_DST);
        copy.snapshotSrc = source;
        copy.snapshotDst = snap;
        return snap;
    }

    private Resource add(Resource r) {
        for (Resource o : resources)
            if (o.name.equals(r.name)) throw new IllegalArgumentException("render graph: two resources named " + r.name);
        resources.add(r);
        return r;
    }

    public Pass raster(String name) {
        return pass(name, Pass.Kind.RASTER, true);
    }

    public Pass compute(String name) {
        return pass(name, Pass.Kind.COMPUTE, true);
    }

    public Pass transfer(String name) {
        return pass(name, Pass.Kind.TRANSFER, true);
    }

    /** a rendering scope filled by a foreign recorder while it is open (Blaze3D draws); see {@link Pass} */
    public Pass immediate(String name) {
        return pass(name, Pass.Kind.IMMEDIATE, true);
    }

    /** a pass contributed through the mod api (declares resources; never opens scopes or records barriers) */
    public Pass extension(String name) {
        return pass(name, Pass.Kind.EXTENSION, true);
    }

    /** a pass of the fixed graph that exists only when {@code enabled} (a specialization of the permutation) */
    public Pass pass(String name, Pass.Kind kind, boolean enabled) {
        for (Pass p : passes)
            if (p.name.equals(name)) throw new IllegalArgumentException("render graph: two passes named " + name);
        Pass p = new Pass(name, kind, enabled);
        passes.add(p);
        return p;
    }

    public List<Resource> resources() {
        return List.copyOf(resources);
    }

    public List<Pass> passes() {
        return List.copyOf(passes);
    }

    /**
     * What a compiled plan depends on besides the declarations and the frame size: {@code asyncQueue} = the device has a
     * separate compute+transfer family the frame may use (RADV: yes; lavapipe: no). Part of the cache key.
     */
    public record Options(boolean asyncQueue) {
        public static final Options DEFAULT = new Options(false);
    }

    // ------------------------------------------------------------------------------------------------ compile

    /** merged use of one resource by one pass (two read uses of one image may share a layout) */
    private record Merged(Resource r, long stages, long access, long writeAccess, int layout, boolean reads, boolean writes, boolean overwrites) {}

    private static List<Merged> merged(Pass p) {
        List<Merged> out = new ArrayList<>();
        Map<Resource, Merged> by = new IdentityHashMap<>();
        for (Pass.Use u : p.uses) {
            Access a = u.access();
            Merged m = by.get(u.resource());
            if (m == null) {
                m = new Merged(u.resource(), a.stages, a.access, a.writeAccess(), a.layout, a.reads, a.writes, a.overwrites);
                out.add(m);
            } else {
                Merged n = new Merged(m.r, m.stages | a.stages, m.access | a.access, m.writeAccess | a.writeAccess(), m.layout,
                        m.reads | a.reads, m.writes | a.writes, false);
                out.set(out.indexOf(m), n);
                m = n;
            }
            by.put(u.resource(), m);
        }
        return out;
    }

    /** per-resource synchronisation state while walking the live passes */
    private static final class St {
        int layout;
        /** stages/access of the last write (a layout transition counts: stages = its destination stages, access 0) */
        long writeStages, writeAccess;
        /** destination stages/access the last write has been made visible to */
        long visStages, visAccess;
        /**
         * stages that read since the last write; of those, the stages of reads no barrier has ordered yet (pending), and the
         * stages before which every already-ordered read is ordered
         */
        long readStages, readPending, readOrdered;
        /** the pending "write" is only an execution-order point (an imported image's earlier use with no access to make visible) */
        boolean execOnly;
    }

    public CompiledGraph compile(int width, int height) {
        return compile(width, height, Options.DEFAULT);
    }

    /**
     * Compiles the declarations for one frame size and {@code opt}. Runs at configuration changes only (the result is cached
     * by {@link GraphCache}); nothing here is on the per-frame path. Rules on top:
     * <ul>
     *   <li>History: {@code name@prev} is never written; both versions' init/final scopes come from the live uses (rest
     *       layout at both ends, the current version's writes made visible to the previous version's readers).</li>
     *   <li>Queues: an ASYNC pass may not touch a resource after a GRAPHICS pass touched it in the same frame (the async
     *       submit goes first). With {@code opt.asyncQueue} the async passes form their own list before the graphics ones;
     *       one timeline wait at the union of the graphics stages that use async results orders the two
     *       ({@link CompiledGraph#asyncWaitStages}); transients used by both queues get their own memory (no aliasing) and
     *       concurrent sharing ({@link CompiledGraph#crossQueue}). Without an async queue the tag changes nothing.</li>
     *   <li>Runtime skips: a transient whose first writer is skippable must be used only by passes of the same skip group
     *       (else a skipped frame would read garbage); a skippable overwrite of an imported or history image keeps its old
     *       layout instead of discarding it (a skipped frame leaves stale, never undefined, contents). Barriers of skipped
     *       steps are still recorded, so every permutation shares one plan ({@link GraphVerifier#verify(CompiledGraph, long)}).</li>
     * </ul>
     */
    public CompiledGraph compile(int width, int height, Options opt) {
        // 1. enabled passes, then culling from the outputs backwards
        List<Pass> enabled = new ArrayList<>();
        List<Pass> culled = new ArrayList<>();
        for (Pass p : passes) {
            if (p.enabled) enabled.add(p);
            else culled.add(p);
        }
        Map<Pass, List<Merged>> mergedOf = new IdentityHashMap<>();
        for (Pass p : passes) mergedOf.put(p, merged(p));
        for (Pass p : enabled)
            for (Merged m : mergedOf.get(p)) {
                if (m.r.historyPrev && m.writes)
                    throw new IllegalStateException("render graph: pass " + p.name + " writes " + m.r.name + " (last frame's version is read only)");
                if (p.queue == Pass.Queue.ASYNC && p.scope())
                    throw new IllegalStateException("render graph: pass " + p.name + " opens a rendering scope on the async queue");
                if (p.queue == Pass.Queue.ASYNC && m.r.history())
                    throw new IllegalStateException("render graph: async pass " + p.name + " uses history " + m.r.name + " (history images live on the graphics queue)");
            }
        // depth conventions (a wrong mix is a compile error)
        for (Pass p : enabled) {
            for (var e : p.expects.entrySet())
                if (e.getKey().convention() != e.getValue())
                    throw new IllegalStateException("render graph: pass " + p.name + " expects " + e.getValue() + " depth in " + e.getKey().name
                            + ", which is " + e.getKey().convention());
            for (Pass.Use u : p.uses)
                if (u.resource().depthFormat() && u.resource().conventionDeclared() && u.access() == Access.DEPTH_WRITE && p.clearDepth != u.resource().convention().clearValue())
                    throw new IllegalStateException("render graph: pass " + p.name + " clears " + u.resource().convention() + " depth "
                            + u.resource().name + " to " + p.clearDepth + " (far = " + u.resource().convention().clearValue() + ")");
        }
        Set<Resource> needed = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        for (Resource r : resources) if (r.imported && r.output) needed.add(r);
        boolean[] live = new boolean[enabled.size()];
        for (int i = enabled.size() - 1; i >= 0; i--) {
            Pass p = enabled.get(i);
            boolean l = p.sideEffect;
            for (Merged m : mergedOf.get(p)) if (m.writes && needed.contains(m.r)) l = true;
            if (!l) continue;
            live[i] = true;
            for (Merged m : mergedOf.get(p)) {
                // an overwrite ends the need for earlier writers, except a skippable one (a skipped frame keeps the old contents)
                if (m.overwrites && p.skipGroup < 0) needed.remove(m.r);
                if (m.reads) needed.add(m.r);
            }
        }
        List<Pass> declared = new ArrayList<>();
        for (int i = 0; i < enabled.size(); i++) {
            if (live[i]) declared.add(enabled.get(i));
            else culled.add(enabled.get(i));
        }

        // 2. queue rules (always, so one set of declarations compiles with and without an async queue)
        Map<Resource, Pass> firstGraphics = new IdentityHashMap<>();
        Set<Resource> asyncTouched = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        for (Pass p : declared)
            for (Merged m : mergedOf.get(p)) {
                if (p.queue == Pass.Queue.ASYNC) {
                    Pass g = firstGraphics.get(m.r);
                    if (g != null)
                        throw new IllegalStateException("render graph: async pass " + p.name + " uses " + m.r.name + " after graphics pass " + g.name
                                + " in the same frame (async work is submitted first; use last frame's result or move the pass)");
                    asyncTouched.add(m.r);
                } else firstGraphics.putIfAbsent(m.r, p);
            }
        boolean split = opt.asyncQueue() && declared.stream().anyMatch(p -> p.queue == Pass.Queue.ASYNC);
        List<Pass> order = new ArrayList<>();
        if (split) {
            for (Pass p : declared) if (p.queue == Pass.Queue.ASYNC) order.add(p);
            for (Pass p : declared) if (p.queue != Pass.Queue.ASYNC) order.add(p);
        } else order.addAll(declared);
        int asyncCount = split ? (int) declared.stream().filter(p -> p.queue == Pass.Queue.ASYNC).count() : 0;
        Set<Resource> crossQueue = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        long waitStages = 0;
        if (split)
            for (int i = asyncCount; i < order.size(); i++)
                for (Merged m : mergedOf.get(order.get(i)))
                    if (asyncTouched.contains(m.r)) {
                        crossQueue.add(m.r);
                        waitStages |= m.stages;
                    }

        // 3. history: init/final scopes from the live uses
        for (Resource r : resources) {
            if (!r.history() || r.historyPrev) continue;
            Resource prev = r.partner;
            long curS = 0, prevS = 0, prevA = 0;
            for (Pass p : order)
                for (Merged m : mergedOf.get(p)) {
                    if (m.r == r) curS |= m.stages;
                    if (m.r == prev) {
                        prevS |= m.stages;
                        prevA |= m.access;
                    }
                }
            r.initStages = curS | prevS; // execution order after the last frames' uses of this physical image
            r.initAccess = 0;
            r.finalStages = curS | prevS;
            r.finalAccess = prevA; // this frame's writes visible to next frame's readers of name@prev
            prev.initStages = 0; // made visible by last frame's final barrier
            prev.initAccess = 0;
            prev.finalStages = curS | prevS; // a transition back to rest lands before next frame's writer
            prev.finalAccess = 0;
        }

        // 4. lifetimes + read-before-write check + skip rule for transients
        Map<Resource, int[]> lifetime = new IdentityHashMap<>();
        Set<Resource> written = new HashSet<>();
        Map<Resource, Pass> firstWriter = new IdentityHashMap<>();
        for (int i = 0; i < order.size(); i++) {
            Pass p = order.get(i);
            for (Merged m : mergedOf.get(p)) {
                int[] l = lifetime.get(m.r);
                if (l == null) lifetime.put(m.r, new int[]{i, i});
                else l[1] = i;
                if (!m.r.imported && !written.contains(m.r) && !m.overwrites)
                    throw new IllegalStateException("render graph: pass " + p.name + " reads transient " + m.r.name
                            + " before any pass overwrote it (" + (m.writes ? "load of" : "read of") + " undefined contents)");
                if (m.writes && written.add(m.r)) firstWriter.put(m.r, p);
                Pass f = firstWriter.get(m.r);
                if (!m.r.imported && f != null && f.skipGroup >= 0 && p.skipGroup != f.skipGroup)
                    throw new IllegalStateException("render graph: transient " + m.r.name + " is first written by skippable pass " + f.name
                            + " (group " + f.skipGroup + ") and used by " + p.name + " (group " + p.skipGroup + "): a skipped frame would read garbage");
            }
        }

        // 5. aliasing plan: by first use; best-fit slot whose last member ended strictly before (same queue only; a
        //    transient both queues use keeps its own memory)
        List<CompiledGraph.Slot> slots = new ArrayList<>();
        Map<Resource, CompiledGraph.Slot> slotOf = new IdentityHashMap<>();
        List<Resource> transients = new ArrayList<>();
        for (Resource r : resources) if (!r.imported && lifetime.containsKey(r)) transients.add(r);
        transients.sort(Comparator.comparingInt((Resource r) -> lifetime.get(r)[0]).thenComparingInt(r -> r.id));
        for (Resource r : transients) {
            long bytes = r.bytesAt(width, height);
            CompiledGraph.Slot best = null;
            boolean async = lifetime.get(r)[0] < asyncCount;
            if (aliasing && r.aliasable && !crossQueue.contains(r)) {
                int first = lifetime.get(r)[0];
                for (CompiledGraph.Slot s : slots) {
                    Resource last = s.members.get(s.members.size() - 1);
                    if (!last.aliasable || crossQueue.contains(last) || last.kind != r.kind || lifetime.get(last)[1] >= first) continue;
                    if ((lifetime.get(last)[0] < asyncCount) != async) continue;
                    if (best == null || fit(s, bytes) < fit(best, bytes)) best = s;
                }
            }
            if (best == null) {
                best = new CompiledGraph.Slot(slots.size());
                slots.add(best);
            }
            best.members.add(r);
            best.bytes = Math.max(best.bytes, bytes);
            slotOf.put(r, best);
        }

        // 6. barriers
        Map<Resource, St> state = new IdentityHashMap<>();
        // conservative whole-frame use of each transient (the next frame's first use of its slot waits for it)
        Map<Resource, long[]> frameUse = new IdentityHashMap<>();
        for (Pass p : order)
            for (Merged m : mergedOf.get(p)) {
                long[] u = frameUse.computeIfAbsent(m.r, k -> new long[2]);
                u[0] |= m.stages;
                u[1] |= m.writeAccess;
            }
        // imported resources carry their state from the start: a global barrier before their first use already counts
        for (Resource r : resources)
            if (r.imported && lifetime.containsKey(r)) {
                St st = new St();
                st.layout = r.initLayout;
                st.writeStages = r.initStages;
                st.writeAccess = r.initAccess;
                st.execOnly = r.initAccess == 0;
                state.put(r, st);
            }
        List<CompiledGraph.Step> steps = new ArrayList<>();
        List<CompiledGraph.MemoryBarrier> earlier = new ArrayList<>(); // global barriers recorded so far this frame
        List<Integer> earlierStep = new ArrayList<>();
        for (int i = 0; i < order.size(); i++) {
            Pass p = order.get(i);
            if (split && i == asyncCount) {
                // the graphics submit waits for the async submit at waitStages: everything async did is done and visible there
                for (Resource r : crossQueue) {
                    St st = state.get(r);
                    if (st == null) continue;
                    st.writeStages = waitStages;
                    st.writeAccess = 0;
                    st.visStages = waitStages;
                    st.visAccess = MEMORY_RW;
                    st.readStages = 0;
                    st.readPending = 0;
                    st.readOrdered = 0;
                }
                earlier.clear(); // async-queue barriers order nothing on the graphics queue
                earlierStep.clear();
            }
            long mSrcS = 0, mSrcA = 0, mDstS = 0, mDstA = 0;
            List<CompiledGraph.ImageBarrier> images = new ArrayList<>();
            // resources whose image barrier is in this step: the step's global barrier is the SAME vkCmdPipelineBarrier2
            // call, so it cannot order or make visible their transition (no chaining inside one call)
            Set<Resource> transitioned = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
            List<Merged> ms = mergedOf.get(p);
            for (Merged m : ms) {
                Resource r = m.r;
                St st = state.get(r);
                if (st == null) {
                    st = new St();
                    state.put(r, st);
                    {
                        // first use of a transient: its memory is taken over from the slot's previous member (or, for the first
                        // member, the slot's last member in the previous frame: same queue, so the barrier orders against it)
                        CompiledGraph.Slot s = slotOf.get(r);
                        int k = s.members.indexOf(r);
                        Resource prev = k > 0 ? s.members.get(k - 1) : s.members.get(s.members.size() - 1);
                        long[] pu = frameUse.get(prev);
                        Resource aliasFrom = prev == r ? null : prev;
                        if (r.image()) {
                            images.add(new CompiledGraph.ImageBarrier(r, VK_IMAGE_LAYOUT_UNDEFINED, m.layout, pu[0], pu[1], m.stages, m.access, aliasFrom));
                            transitioned.add(r);
                            st.layout = m.layout;
                            st.writeStages = m.stages;
                            st.writeAccess = 0;
                            st.visStages = m.stages;
                            st.visAccess = m.access;
                        } else if (!coveredEarlier(earlier, earlierStep, prev == r ? -1 : lifetime.get(prev)[1], pu[0], pu[1], m.stages, m.access)) {
                            // the memory's previous user (previous frame / previous slot member) must be done; a global
                            // barrier earlier in this frame whose scopes hold both sides already orders it
                            mSrcS |= pu[0];
                            mSrcA |= pu[1];
                            mDstS |= m.stages;
                            mDstA |= m.access;
                        }
                        continue;
                    }
                }
                boolean pendingWrite = st.writeStages != 0 || st.writeAccess != 0;
                boolean raw = (m.reads || m.writes) && pendingWrite
                        && !(SyncMasks.coversStages(st.visStages, m.stages) && (st.execOnly || SyncMasks.coversAccess(st.visAccess, m.access)));
                boolean war = m.writes && st.readStages != 0 && (st.readPending != 0 || !SyncMasks.coversStages(st.readOrdered, m.stages));
                if (r.image() && st.layout != m.layout) {
                    // an overwrite may discard (UNDEFINED), except a skippable one (a skipped frame must not lose the contents)
                    boolean discard = m.overwrites && p.skipGroup < 0;
                    int old = discard ? VK_IMAGE_LAYOUT_UNDEFINED : st.layout;
                    images.add(new CompiledGraph.ImageBarrier(r, old, m.layout, st.writeStages | st.readStages, st.writeAccess,
                            m.stages, m.access, null));
                    transitioned.add(r);
                    st.layout = m.layout;
                    st.writeStages = m.stages;
                    st.writeAccess = 0;
                    st.execOnly = false;
                    st.visStages = m.stages;
                    st.visAccess = m.access;
                    st.readStages = 0;
                    st.readPending = 0;
                    st.readOrdered = 0;
                    continue;
                }
                if (raw) {
                    mSrcS |= st.writeStages;
                    mSrcA |= st.writeAccess;
                    mDstS |= m.stages;
                    mDstA |= m.access;
                }
                if (war) {
                    mSrcS |= st.readStages;
                    mDstS |= m.stages;
                }
            }
            CompiledGraph.MemoryBarrier mem = (mSrcS | mDstS) != 0 ? new CompiledGraph.MemoryBarrier(mSrcS, mSrcA, mDstS, mDstA) : null;
            if (mem != null) {
                // a barrier orders only its own queue: async-step barriers say nothing about graphics-only resources, and
                // graphics-step barriers nothing about async-only ones (their final state is reached on the async queue)
                if (split) {
                    boolean onAsync = i < asyncCount;
                    for (Resource r : state.keySet()) {
                        boolean asyncOnly = asyncTouched.contains(r) && !crossQueue.contains(r);
                        if (onAsync ? !asyncTouched.contains(r) : asyncOnly) transitioned.add(r);
                    }
                }
                applyGlobal(state, mem, transitioned);
                earlier.add(mem);
                earlierStep.add(i);
            }
            // the pass's own accesses
            for (Merged m : ms) {
                St st = state.get(m.r);
                if (m.writes) {
                    st.writeStages = m.stages;
                    st.writeAccess = m.writeAccess;
                    st.execOnly = false;
                    st.visStages = 0;
                    st.visAccess = 0;
                    st.readStages = 0;
                    st.readPending = 0;
                    st.readOrdered = 0;
                } else if (m.reads) {
                    st.readStages |= m.stages;
                    st.readPending |= m.stages;
                }
            }
            steps.add(new CompiledGraph.Step(p, i, mem, images));
        }

        // 7. imported resources to their final state; what each is left in (the executor's ImageState after the frame). A
        //    resource only the async queue touched reaches its final state at the end of the async submit.
        long[] fin = new long[8]; // graphics src/srcA/dst/dstA, async src/srcA/dst/dstA
        List<CompiledGraph.ImageBarrier> finalImages = new ArrayList<>(), asyncFinalImages = new ArrayList<>();
        int[] exitLayout = new int[resources.size()];
        long[] exitStages = new long[resources.size()], exitAccess = new long[resources.size()];
        for (Resource r : resources) {
            exitLayout[r.id] = r.image() ? r.initLayout : -1;
            exitStages[r.id] = r.initStages;
            exitAccess[r.id] = r.initAccess;
            if (!r.imported) continue;
            St st = state.get(r);
            if (st == null) continue; // untouched: unchanged
            boolean onAsync = split && asyncTouched.contains(r) && !crossQueue.contains(r);
            int o = onAsync ? 4 : 0;
            exitLayout[r.id] = r.image() ? st.layout : -1;
            exitStages[r.id] = st.writeStages | st.readStages;
            exitAccess[r.id] = st.writeAccess;
            if (r.image() && r.finalLayout != st.layout && r.finalLayout != VK_IMAGE_LAYOUT_UNDEFINED) {
                (onAsync ? asyncFinalImages : finalImages).add(new CompiledGraph.ImageBarrier(r, st.layout, r.finalLayout, st.writeStages | st.readStages,
                        st.writeAccess, r.finalStages, r.finalAccess, null));
                exitLayout[r.id] = r.finalLayout;
                exitStages[r.id] = r.finalStages;
                exitAccess[r.id] = 0;
                continue;
            }
            boolean pendingWrite = st.writeStages != 0 || st.writeAccess != 0;
            if (pendingWrite && r.finalStages != 0
                    && !(SyncMasks.coversStages(st.visStages, r.finalStages) && (st.execOnly || SyncMasks.coversAccess(st.visAccess, r.finalAccess)))) {
                fin[o] |= st.writeStages;
                fin[o + 1] |= st.writeAccess;
                fin[o + 2] |= r.finalStages;
                fin[o + 3] |= r.finalAccess;
                exitStages[r.id] = r.finalStages;
                exitAccess[r.id] = 0;
            }
            if (st.readStages != 0 && r.finalStages != 0 && (r.finalAccess & SyncMasks.writeBits()) != 0
                    && (st.readPending != 0 || !SyncMasks.coversStages(st.readOrdered, r.finalStages))) {
                fin[o] |= st.readStages;
                fin[o + 2] |= r.finalStages;
            }
        }
        CompiledGraph.MemoryBarrier finMem = (fin[0] | fin[2]) != 0 ? new CompiledGraph.MemoryBarrier(fin[0], fin[1], fin[2], fin[3]) : null;
        CompiledGraph.MemoryBarrier asyncFinMem = (fin[4] | fin[6]) != 0 ? new CompiledGraph.MemoryBarrier(fin[4], fin[5], fin[6], fin[7]) : null;
        long skipGroups = 0;
        for (Pass p : order) if (p.skipGroup >= 0) skipGroups |= 1L << p.skipGroup;
        boolean asyncAfterGraphics = false;
        if (split) for (Resource r : asyncTouched) if (r.imported || crossQueue.contains(r)) asyncAfterGraphics = true;
        return new CompiledGraph(width, height, steps, finMem, finalImages, culled, slots, slotOf, lifetime, resources,
                new CompiledGraph.Extra(opt, asyncCount, split ? waitStages : 0, asyncAfterGraphics, crossQueue, exitLayout, exitStages, exitAccess,
                        skipGroups, asyncFinMem, asyncFinalImages));
    }

    private static final long MEMORY_RW = VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT;

    /** a global barrier recorded after step {@code after} (-1: anywhere this frame) whose scopes hold both sides */
    private static boolean coveredEarlier(List<CompiledGraph.MemoryBarrier> earlier, List<Integer> steps, int after, long srcS, long srcA, long dstS, long dstA) {
        for (int k = 0; k < earlier.size(); k++) {
            CompiledGraph.MemoryBarrier b = earlier.get(k);
            if (steps.get(k) > after && SyncMasks.coversStages(b.srcStages(), srcS) && SyncMasks.coversAccess(b.srcAccess(), srcA)
                    && SyncMasks.coversStages(b.dstStages(), dstS) && SyncMasks.coversAccess(b.dstAccess(), dstA)) return true;
        }
        return false;
    }

    private static long fit(CompiledGraph.Slot s, long bytes) {
        // prefer the smallest slot that already holds the size; else the one that grows least
        return s.bytes >= bytes ? s.bytes - bytes : (bytes - s.bytes) * 4;
    }

    /** a global barrier makes every write in its source scope visible to its destination scope and orders earlier reads */
    private static void applyGlobal(Map<Resource, St> state, CompiledGraph.MemoryBarrier b, Set<Resource> skip) {
        for (Map.Entry<Resource, St> e : state.entrySet()) {
            if (skip.contains(e.getKey())) continue;
            St st = e.getValue();
            if ((st.writeStages != 0 || st.writeAccess != 0) && SyncMasks.coversStages(b.srcStages(), st.writeStages)
                    && SyncMasks.coversAccess(b.srcAccess(), st.writeAccess)) {
                st.visStages |= b.dstStages();
                st.visAccess |= b.dstAccess();
            }
            if (st.readPending != 0) {
                if (SyncMasks.coversStages(b.srcStages(), st.readPending)) {
                    // the new reads are ordered before dst; older ordered reads only where they chain into this barrier
                    boolean chain = st.readOrdered == 0 || (st.readOrdered & b.srcStages()) != 0;
                    st.readOrdered = chain ? b.dstStages() : st.readOrdered & b.dstStages();
                    st.readPending = 0;
                }
            } else if (st.readStages != 0 && (st.readOrdered & b.srcStages()) != 0) {
                st.readOrdered |= b.dstStages();
            }
        }
    }
}
