package dev.elemore.vulkrow.frame;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_UNDEFINED;
import static org.lwjgl.vulkan.VK13.VK_ACCESS_2_MEMORY_READ_BIT;
import static org.lwjgl.vulkan.VK13.VK_ACCESS_2_MEMORY_WRITE_BIT;

/**
 * an independent check of a {@link CompiledGraph}, written separately from {@link RenderGraph#compile} so a bug in
 * one is not repeated in the other. It does not trust the compiler's bookkeeping; from the plan alone it
 * <ul>
 *   <li>replays every image's layout through the barriers and checks each use finds the layout it needs, each barrier's
 *       old layout is the real one (or UNDEFINED only before an overwrite), and imported images end in their final layout;</li>
 *   <li>for every hazard (read after write, write after write, write after read, layout transition after any access, and
 *       the same on aliased memory) checks that an execution dependency chain of the recorded barriers orders the two, and
 *       for writes that the memory is made available and then visible to the later access (Vulkan memory model, sync2);</li>
 *   <li>checks aliasing: slot members never overlap in time, and a member's first use is an overwrite behind an
 *       UNDEFINED image barrier.</li>
 * </ul>
 * additions:
 * <ul>
 *   <li>Two queues: the plan is replayed on one timeline (async steps, the async-end barriers, the semaphore, graphics
 *       steps, the graphics-end barriers). The semaphore is the only bridge: crossing it REPLACES what a dependency chain
 *       has reached by the graphics wait stages (an async-queue barrier orders nothing on the graphics queue).</li>
 *   <li>Runtime skips: {@link #verify(CompiledGraph, long)} drops the accesses of the skipped steps and keeps their
 *       barriers; any read of contents an UNDEFINED barrier discarded, and any imported / history image discarded with no
 *       overwrite after it, is reported.</li>
 *   <li>History: both versions rest in one layout at both ends of the frame, this frame's writes are visible to next
 *       frame's readers of {@code name@prev}, and nothing writes {@code name@prev}.</li>
 * </ul>
 * Used by navGraphTest / frameGraphTest (random graphs, synthetic whole frames, mutants with a barrier removed) and, with
 * {@code -Dvulkrow.nav.graph.verify=true}, on every compile in game.
 */
public final class GraphVerifier {
    private GraphVerifier() {}

    private static final long MEMORY_RW = VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT;

    /** one access of a resource (or a layout transition: a write at a barrier); {@code step} is a timeline position */
    private record Acc(int step, long stages, long access, long writeAccess, boolean reads, boolean writes, boolean overwrites,
                       CompiledGraph.ImageBarrier transition) {}

    /** a barrier at a timeline position: global (resource null) or for one image */
    private record Bar(int step, Resource resource, long srcS, long srcA, long dstS, long dstA, CompiledGraph.ImageBarrier image) {}

    /** timeline positions of one plan */
    private record Timeline(int asyncSteps, int n, int asyncFinal, int semaphore, int graphicsFinal, long waitStages) {
        static Timeline of(CompiledGraph g) {
            int a = g.asyncSteps, n = g.steps.size();
            return a == 0 ? new Timeline(0, n, -10, -10, n, 0) : new Timeline(a, n, a, a + 2, n + 3, g.asyncWaitStages);
        }

        int at(int stepIndex) {
            return asyncSteps > 0 && stepIndex >= asyncSteps ? stepIndex + 3 : stepIndex;
        }

        int size() {
            return graphicsFinal + 2;
        }
    }

    public static List<String> verify(CompiledGraph g) {
        return verify(g, 0L);
    }

    /** the plan as recorded on a frame whose skip mask is {@code skipMask} (barriers of skipped steps still recorded) */
    public static List<String> verify(CompiledGraph g, long skipMask) {
        List<String> out = new ArrayList<>();
        Timeline t = Timeline.of(g);
        List<Bar> bars = new ArrayList<>();
        int n = g.steps.size();
        CompiledGraph.Step[] stepAt = new CompiledGraph.Step[t.size()];
        @SuppressWarnings("unchecked")
        List<CompiledGraph.ImageBarrier>[] ibsAt = new List[t.size()];
        for (CompiledGraph.Step s : g.steps) {
            int p = t.at(s.index);
            stepAt[p] = s;
            ibsAt[p] = s.images;
            if (s.memory != null) bars.add(new Bar(p, null, s.memory.srcStages(), s.memory.srcAccess(), s.memory.dstStages(), s.memory.dstAccess(), null));
            for (CompiledGraph.ImageBarrier ib : s.images)
                bars.add(new Bar(p, ib.resource(), ib.srcStages(), ib.srcAccess(), ib.dstStages(), ib.dstAccess(), ib));
        }
        finals(bars, ibsAt, t.graphicsFinal, g.finalMemory, g.finalImages);
        if (t.asyncSteps > 0) finals(bars, ibsAt, t.asyncFinal, g.asyncFinalMemory, g.asyncFinalImages);
        else if (g.asyncFinalMemory != null || !g.asyncFinalImages.isEmpty()) out.add("async-end barriers without async steps");

        // which queue last touches each resource (its final state is reached at the end of that queue's submit)
        Map<Resource, Boolean> asyncOnly = new IdentityHashMap<>();
        for (CompiledGraph.Step s : g.steps)
            for (Pass.Use u : s.pass.uses) {
                boolean a = g.asyncStep(s.index);
                asyncOnly.merge(u.resource(), a, (x, y) -> x && y);
            }

        // ---------------------------------------------------------------- per-resource access lists + layout replay
        Map<Resource, List<Acc>> accs = new IdentityHashMap<>();
        Map<Resource, Integer> layout = new IdentityHashMap<>();
        // what happened before this frame on a resource's own queue sits just before that queue's first step: for a
        // graphics-queue resource that is after the semaphore (the previous frame ran on the same queue)
        Map<Resource, Integer> before = new IdentityHashMap<>();
        for (CompiledGraph.Step s : g.steps)
            for (Pass.Use u : s.pass.uses) before.putIfAbsent(u.resource(), g.asyncStep(s.index) || t.asyncSteps == 0 ? -1 : t.semaphore);
        for (Resource r : g.resources) {
            List<Acc> l = new ArrayList<>();
            if (r.imported && r.initStages != 0)
                l.add(new Acc(before.getOrDefault(r, -1), r.initStages, r.initAccess, r.initAccess, false, true, false, null));
            accs.put(r, l);
            if (r.image()) layout.put(r, r.imported ? r.initLayout : VK_IMAGE_LAYOUT_UNDEFINED);
        }
        for (int pos = 0; pos < t.size(); pos++) {
            List<CompiledGraph.ImageBarrier> ibs = ibsAt[pos];
            boolean isFinal = pos == t.graphicsFinal || pos == t.asyncFinal;
            CompiledGraph.Step s = stepAt[pos];
            boolean skipped = s != null && CompiledGraph.skippedAt(s, skipMask);
            if (ibs != null)
                for (CompiledGraph.ImageBarrier ib : ibs) {
                    Resource r = ib.resource();
                    int cur = layout.get(r);
                    if (ib.oldLayout() != cur && ib.oldLayout() != VK_IMAGE_LAYOUT_UNDEFINED)
                        out.add("step " + pos + ": barrier on " + r.name + " says old layout " + SyncMasks.layoutName(ib.oldLayout()) + ", image is in " + SyncMasks.layoutName(cur));
                    if (ib.oldLayout() == VK_IMAGE_LAYOUT_UNDEFINED && s != null) {
                        Access a = s.pass.accessOf(r);
                        if (a == null || !a.overwrites)
                            out.add("step " + pos + ": " + r.name + " discarded (UNDEFINED) before a non-overwrite use " + a);
                    }
                    if (isFinal && ib.oldLayout() == VK_IMAGE_LAYOUT_UNDEFINED)
                        out.add("final barrier discards imported " + r.name);
                    layout.put(r, ib.newLayout());
                    accs.get(r).add(new Acc(pos, 0, 0, 0, false, true, ib.oldLayout() == VK_IMAGE_LAYOUT_UNDEFINED, ib));
                }
            if (s == null || skipped) continue;
            Map<Resource, long[]> seen = new IdentityHashMap<>();
            for (Pass.Use u : s.pass.uses) {
                Resource r = u.resource();
                Access a = u.access();
                if (r.image() && layout.get(r) != a.layout)
                    out.add("step " + pos + " " + s.pass.name + ": " + r.name + " used as " + a + " in layout " + SyncMasks.layoutName(layout.get(r)));
                if (r.historyPrev && a.writes) out.add(s.pass.name + " writes " + r.name + " (last frame's version is read only)");
                if (seen.containsKey(r)) continue; // second read use of the same image: same layout, no write
                seen.put(r, null);
                long st = 0, ac = 0, wa = 0;
                boolean rd = false, wr = false, ow = true;
                for (Pass.Use v : s.pass.uses)
                    if (v.resource() == r) {
                        st |= v.access().stages;
                        ac |= v.access().access;
                        wa |= v.access().writeAccess();
                        rd |= v.access().reads;
                        wr |= v.access().writes;
                        ow &= v.access().overwrites;
                    }
                accs.get(r).add(new Acc(pos, st, ac, wa, rd, wr, ow, null));
            }
        }
        // the first consumer after the graph (imported resources the graph touched): a pseudo access after its queue's end
        for (Resource r : g.resources)
            if (r.imported && r.finalStages != 0 && accs.get(r).stream().anyMatch(a -> a.step >= 0)) {
                long wa = r.finalAccess & SyncMasks.writeBits();
                int pos = t.asyncSteps > 0 && Boolean.TRUE.equals(asyncOnly.get(r)) ? t.asyncFinal + 1 : t.graphicsFinal + 1;
                accs.get(r).add(new Acc(pos, r.finalStages, r.finalAccess, wa, (r.finalAccess & ~SyncMasks.writeBits()) != 0 || wa == 0, wa != 0, false, null));
            }
        for (Resource r : g.resources)
            if (r.image() && r.imported && r.finalLayout != VK_IMAGE_LAYOUT_UNDEFINED && accs.get(r).stream().anyMatch(a -> a.step >= 0)
                    && layout.get(r) != r.finalLayout)
                out.add(r.name + " ends in " + SyncMasks.layoutName(layout.get(r)) + ", declared final " + SyncMasks.layoutName(r.finalLayout));

        // ---------------------------------------------------------------- discarded contents
        for (Resource r : g.resources) {
            List<Acc> l = accs.get(r);
            for (int i = 0; i < l.size(); i++) {
                Acc d = l.get(i);
                if (d.transition == null || d.transition.oldLayout() != VK_IMAGE_LAYOUT_UNDEFINED) continue;
                Acc next = null;
                for (int k = i + 1; k < l.size(); k++)
                    if (l.get(k).transition == null) {
                        next = l.get(k);
                        break;
                    }
                if (next != null && (next.step != d.step || !next.overwrites))
                    out.add(r.name + ": contents discarded at step " + d.step + " and then used without an overwrite at step " + next.step);
                if (next == null && r.imported)
                    out.add(r.name + ": imported contents discarded at step " + d.step + " and never written again (skipped overwrite?)");
            }
        }

        // ---------------------------------------------------------------- history across frames
        for (Resource r : g.resources) {
            if (!r.history() || r.historyPrev) continue;
            Resource p = r.partner;
            int rest = r.initLayout;
            if (r.finalLayout != rest || p.initLayout != rest || p.finalLayout != rest)
                out.add(r.name + ": history versions do not rest in one layout (" + SyncMasks.layoutName(r.initLayout) + "/" + SyncMasks.layoutName(r.finalLayout)
                        + ", @prev " + SyncMasks.layoutName(p.initLayout) + "/" + SyncMasks.layoutName(p.finalLayout) + ")");
            for (CompiledGraph.Step s : g.steps)
                for (Pass.Use u : s.pass.uses)
                    if (u.resource() == p && !(SyncMasks.coversStages(r.finalStages, u.access().stages) && SyncMasks.coversAccess(r.finalAccess, u.access().access)))
                        out.add(r.name + ": this frame's writes are not made visible to next frame's " + s.pass.name + " (" + u.access() + ")");
            boolean prevUsed = accs.get(p).stream().anyMatch(a -> a.step >= 0);
            if (prevUsed && p.finalStages != 0 && (p.finalStages & r.initStages) == 0 && !SyncMasks.coversStages(r.initStages, p.finalStages))
                out.add(r.name + ": @prev's final scope does not chain into next frame's first write");
        }

        // ---------------------------------------------------------------- aliasing
        for (CompiledGraph.Slot sl : g.slots) {
            for (int k = 1; k < sl.members.size(); k++) {
                Resource a = sl.members.get(k - 1), b = sl.members.get(k);
                int[] la = g.lifetime(a), lb = g.lifetime(b);
                if (la[1] >= lb[0]) out.add("slot " + sl.id + ": " + a.name + " [" + la[0] + "," + la[1] + "] overlaps " + b.name + " [" + lb[0] + "," + lb[1] + "]");
                if (t.asyncSteps > 0 && g.asyncStep(la[0]) != g.asyncStep(lb[0])) out.add("slot " + sl.id + ": " + a.name + " and " + b.name + " alias across queues");
            }
            for (Resource r : sl.members) {
                List<Acc> l = accs.get(r);
                Acc first = l.isEmpty() ? null : l.get(0);
                if (first == null) continue;
                if (r.image() && (first.transition == null || first.transition.oldLayout() != VK_IMAGE_LAYOUT_UNDEFINED))
                    out.add(r.name + ": first use of a transient is not behind an UNDEFINED barrier");
                Acc firstUse = l.stream().filter(x -> x.transition == null).findFirst().orElse(null);
                if (firstUse != null && !firstUse.overwrites) out.add(r.name + ": first use of a transient reads garbage");
            }
        }

        // ---------------------------------------------------------------- hazards
        for (Resource r : g.resources) {
            List<Acc> l = accs.get(r);
            // the same memory before this resource (aliasing): the previous slot member's accesses come first
            List<Acc> prior = new ArrayList<>();
            CompiledGraph.Slot sl = g.slotOf(r);
            if (sl != null) {
                int k = sl.members.indexOf(r);
                if (k > 0) prior.addAll(accs.get(sl.members.get(k - 1)));
                else {
                    // the slot's last member in the PREVIOUS frame (same queue): one pseudo access before step 0
                    long st = 0, wa = 0;
                    boolean w = false;
                    for (Acc x : accs.get(sl.members.get(sl.members.size() - 1)))
                        if (x.transition == null) {
                            st |= x.stages;
                            wa |= x.writeAccess;
                            w |= x.writes;
                        }
                    if (st != 0) prior.add(new Acc(before.getOrDefault(r, -1), st, wa, wa, true, w, false, null));
                }
            }
            List<Acc> all = new ArrayList<>(prior);
            all.addAll(l);
            for (int j = prior.size(); j < all.size(); j++) {
                Acc b = all.get(j);
                boolean bWrites = b.writes || b.transition != null;
                // last write before b, and reads since it
                int lw = -1;
                for (int i = j - 1; i >= 0; i--)
                    if (all.get(i).writes || all.get(i).transition != null) {
                        lw = i;
                        break;
                    }
                if (lw >= 0) {
                    Acc a = all.get(lw);
                    // an UNDEFINED transition discards: only execution order is needed against the previous write
                    boolean needMemory = !(b.transition != null && b.transition.oldLayout() == VK_IMAGE_LAYOUT_UNDEFINED);
                    String why = ordered(bars, t, a, b, r, needMemory && (a.writeAccess != 0 || a.transition != null));
                    if (why != null && (b.reads || bWrites))
                        out.add(r.name + ": " + kind(a, b) + " step " + a.step + " -> step " + b.step + ": " + why);
                }
                if (bWrites)
                    for (int i = Math.max(lw + 1, 0); i < j; i++) {
                        Acc a = all.get(i);
                        if (!a.reads || a.step == b.step && a.transition == null) continue;
                        String why = ordered(bars, t, a, b, r, false);
                        if (why != null) out.add(r.name + ": write-after-read step " + a.step + " -> step " + b.step + ": " + why);
                    }
            }
        }
        return out;
    }

    private static void finals(List<Bar> bars, List<CompiledGraph.ImageBarrier>[] ibsAt, int pos, CompiledGraph.MemoryBarrier mem,
                               List<CompiledGraph.ImageBarrier> images) {
        if (mem != null) bars.add(new Bar(pos, null, mem.srcStages(), mem.srcAccess(), mem.dstStages(), mem.dstAccess(), null));
        for (CompiledGraph.ImageBarrier ib : images)
            bars.add(new Bar(pos, ib.resource(), ib.srcStages(), ib.srcAccess(), ib.dstStages(), ib.dstAccess(), ib));
        ibsAt[pos] = images;
    }

    private static String kind(Acc a, Acc b) {
        String bw = b.transition != null ? "transition" : b.writes ? "write" : "read";
        String aw = a.transition != null ? "transition" : "write";
        return bw + "-after-" + aw;
    }

    /**
     * null when barriers in (a.step, b.step] chain an execution dependency from a to b and, with {@code memory}, make a's
     * write available and then visible to b's access; else the reason. A transition {@code b} is reached when its own
     * barrier is in the chain; a transition {@code a} starts the chain at its barrier's destination scope. Crossing the
     * semaphore replaces the chain's state by the graphics wait (everything before the async submit's end is done and
     * visible at the wait stages).
     */
    private static String ordered(List<Bar> bars, Timeline t, Acc a, Acc b, Resource r, boolean memory) {
        long reached = 0, visS = 0, visA = 0;
        boolean avail = !memory;
        if (a.transition != null) {
            CompiledGraph.ImageBarrier tr = a.transition;
            reached = tr.dstStages();
            avail = true;
            visS = tr.dstStages();
            visA = tr.dstAccess();
            if (b.transition == null && b.step == a.step) // used right after its own transition in the same step
                return SyncMasks.coversStages(reached, b.stages) && (!memory || SyncMasks.coversAccess(visA, b.access)) ? null
                        : "transition dst " + SyncMasks.stageNames(reached) + " does not cover " + SyncMasks.stageNames(b.stages);
        }
        // barriers of one step are ONE vkCmdPipelineBarrier2: they cannot chain into each other, so each step is evaluated
        // against the state before it and merged afterwards
        for (int step = a.step + 1; step <= b.step; step++) {
            if (step == t.semaphore) {
                reached = t.waitStages;
                avail = true;
                visS = t.waitStages;
                visA = MEMORY_RW;
                continue;
            }
            long addReached = 0, addVisS = 0, addVisA = 0;
            boolean addAvail = false;
            for (Bar br : bars) {
                if (br.step != step) continue;
                if (br.resource != null && br.resource != r) continue; // another image's barrier does not order this one
                // a's own stages are in a barrier's first scope only on a's queue (before the semaphore is crossed)
                boolean inScope = a.stages != 0 && SyncMasks.coversStages(br.srcS, a.stages) && !crossed(t, a.step, step)
                        || (reached & br.srcS) != 0;
                if (!inScope) continue;
                boolean makesAvail = avail || !crossed(t, a.step, step) && SyncMasks.coversStages(br.srcS, a.stages) && SyncMasks.coversAccess(br.srcA, a.writeAccess);
                if (b.transition != null && br.image == b.transition) // b is this barrier's own transition: after its first scope
                    return makesAvail ? null : "transition does not make the write available";
                addReached |= br.dstS;
                if (makesAvail) {
                    addAvail = true;
                    addVisS |= br.dstS;
                    addVisA |= br.dstA;
                }
            }
            reached |= addReached;
            avail |= addAvail;
            visS |= addVisS;
            visA |= addVisA;
        }
        if (b.transition != null) return "the transition's barrier is not chained after the access (" + SyncMasks.stageNames(a.stages) + ")";
        if (!SyncMasks.coversStages(reached, b.stages))
            return "no execution dependency (" + SyncMasks.stageNames(a.stages) + " -> " + SyncMasks.stageNames(b.stages) + ", reached " + SyncMasks.stageNames(reached) + ")";
        if (memory && !avail) return "write never made available";
        if (memory && !(SyncMasks.coversStages(visS, b.stages) && SyncMasks.coversAccess(visA, b.access)))
            return "write not visible to " + SyncMasks.stageNames(b.stages);
        return null;
    }

    /** true when the semaphore lies between timeline positions {@code from} (exclusive) and {@code to} (inclusive) */
    private static boolean crossed(Timeline t, int from, int to) {
        return t.semaphore > from && t.semaphore <= to;
    }
}
