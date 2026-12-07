// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors. Planning rules originally Vista's Residency, by the same author.

package dev.elemore.vulkrow.lod.client;

import dev.elemore.vulkrow.lod.data.BlockClass;
import dev.elemore.vulkrow.lod.data.Cell;
import dev.elemore.vulkrow.lod.data.Section;
import dev.elemore.vulkrow.lod.data.SectionKey;
import dev.elemore.vulkrow.lod.store.LodStore;
import dev.elemore.vulkrow.lod.store.PackFile;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * the thread deciding which LOD sections are resident (Vista DESIGN.md section 8, same rules as Vista's Residency:
 * everything in range is loaded nearest first and surface first, whether visible or not; a section leaves only when it
 * is {@link Levels#KEEP} blocks past its range; landmark columns are pinned). What changed is where the bytes go: each
 * section is read by the native store straight into an upload slice ({@link ResidencySlices}), so the read path has
 * no {@code byte[]} and no Java-side copy. The render thread ({@link LodClient}) takes {@link #ready} and
 * {@link #evict}, hands the slices to the renderer and releases them after the GPU copy.
 * <p>
 * adds the spyglass zoom stages (Vista DESIGN.md section 8b): while the view is magnified the sections the magnified
 * windows need inside a cone around the view are loaded one stage (2x, 4x, 8x, 16x) at a time, ahead of everything else;
 * {@link Zoom} on the render thread draws the highest stage whose sections are all in.
 */
public final class Residency implements Runnable {
    private static final Logger LOG = LogManager.getLogger("Vulkrow");

    private final LodStore store;
    private final ResidencySlices slices;
    private final ResidencySlices.Reader reader;
    /** Sections read into slices, oldest first. Render thread polls. */
    public final ConcurrentLinkedQueue<ResidencySlices.Slice> ready = new ConcurrentLinkedQueue<>();
    /** Sections to drop. Render thread polls. */
    public final ConcurrentLinkedQueue<SectionKey> evict = new ConcurrentLinkedQueue<>();
    /**
     * sections in range the plan had no room for: go at once (they hold the room the admitted ones need; a
     * refused surface lies past the horizon, a refused underground section is out of sight), not kept like {@link #evict}
     * until a replacement shows. Render thread polls.
     */
    public final ConcurrentLinkedQueue<SectionKey> evictNow = new ConcurrentLinkedQueue<>();
    /** Keys queued or resident. The render thread removes the ones it evicted or dropped. */
    public final Set<SectionKey> known = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<SectionKey> changed = new ConcurrentLinkedQueue<>();
    private final java.util.function.Consumer<SectionKey> listener = changed::add;

    public volatile double camX, camZ;
    public volatile Levels levels;
    /** Landmark rectangles {x0, z0, x1, z1} in blocks (LodApi landmarks); empty = no pins. */
    public volatile List<int[]> pinRects = List.of();
    /** Pinning applies (Overworld only, and the {@code lod.landmarks} setting). */
    public volatile boolean pinsApply;
    /**
     * Zoom, set by the render thread each frame ({@link Zoom#update}): how much narrower the view is than the player's FOV,
     * the eye height, the world's lowest block, the look direction and the cone half-angle that holds the visible view.
     */
    public volatile double zoom = 1, camY;
    public volatile float fwdX, fwdY, fwdZ, coneHalf;
    public volatile int minY;
    public static final double ZOOM_MIN = 1.6;
    public static final int MAX_STAGE = 16;
    /** Stage zoom factors with the sections each one needs, for the cone around {@code fwd}. */
    public record ZoomPlan(float fwdX, float fwdY, float fwdZ, float coneHalf, int[] stages, List<List<SectionKey>> keys, boolean[] missing) {}
    /**
     * Set by the render thread when a zoom-only section found no room in the budget: no more zoom sections are queued
     * (they would only be dropped again) and the zoomed stages stay undrawn, until the zoom ends.
     */
    public volatile boolean zoomBudgetFull;
    public volatile ZoomPlan zoomPlan;
    private float plannedFwdX, plannedFwdY, plannedFwdZ;
    private double plannedZoom = 1;
    private long zoomSeenAt;
    private Set<SectionKey> zoomKeep = Set.of();
    static final long ZOOM_KEEP_MS = 15_000;

    /** The zoom factors a view magnified {@code zoom} times draws: 2, 4, 8, 16 up to the zoom itself. */
    public static int[] stagesFor(double zoom) {
        int n = 0;
        for (int s = 2; s <= MAX_STAGE && s <= zoom + 1e-3; s *= 2) n++;
        int[] out = new int[n];
        for (int i = 0, s = 2; i < n; i++, s *= 2) out[i] = s;
        return out;
    }

    private volatile boolean running = true;
    private double plannedX = Double.NaN, plannedZ = Double.NaN;
    private Levels plannedLevels;
    private long plannedAt;
    public volatile int candidates, lastPlanMs;
    /** Every non-empty stored section in range at the last plan (pop-in measurement). */
    public volatile List<SectionKey> lastWanted = List.of();
    private final Set<SectionKey> pinned;
    /** Per level: no loads past this distance while the budget is full (reset once the camera moves KEEP blocks). */
    private final double[] cap = filled(Section.MAX_LEVEL + 1);
    private volatile double capX = Double.NaN, capZ = Double.NaN;
    private int pending;
    /** Set by the render thread after it evicted sections for relocation: plan again at the next step. */
    public volatile boolean replan;
    /** Reads that found the slice ring full (the candidate is planned again once it drains). */
    public volatile long ringFull;

    /** how many drawable sections a column holds in the store (-1: not known; the planner has not looked). */
    public interface Expect {
        int expected(int level, int x, int z);
    }

    /** Drawable stored sections per column seen by the last plan, key {@link #column}. Planner writes, render thread reads. */
    private final ConcurrentHashMap<Long, Integer> expected = new ConcurrentHashMap<>();
    /** Columns whose {@link #expectedOf} changed; the render thread drains it into its column table (LodColumns). */
    public final ConcurrentLinkedQueue<Long> expectChanged = new ConcurrentLinkedQueue<>();
    /**
     * sections loaded only to fill a column the windows want from another level that has nothing there (not
     * stored, or past that level's budget cap): the coarser level's column (or, at the outermost level, the finer one's).
     * Never evicted by range while needed. Planner thread writes, others read.
     */
    public volatile Set<SectionKey> fallback = Set.of();
    public volatile int fallbackColumns;
    private Levels capLevels;

    /**
     * what the renderer can hold (set by {@link LodClient} each frame from the voxel heap's capacity, the LOD
     * limit and the renderer's section slots). Each plan admits sections in priority order (landmarks, zoom stages, every
     * column's surface nearest first, fallback columns, then the sections under the surface nearest first, then resident
     * ones in the keep band) until these are used up; the rest is not loaded and resident ones past them are let go. Before,
     * the planner asked for everything in range: past the heap the renderer dropped whatever came next (often a surface
     * section, after the heap had filled with underground ones), capped that level there, and the columns behind showed
     * holes or pits. A large modded world at full detail 800 wants ~590 MiB of voxels; rung "large" holds 512 MiB.
     */
    public volatile long budgetBytes = Long.MAX_VALUE;
    public volatile int budgetSections = Integer.MAX_VALUE;
    /** Sections the last plan left out for room (0 = everything in range fits). */
    public volatile int overBudget;
    /** Heap bytes of each section read (whole {@link ResidencyHeap#UNIT}s); planner thread. */
    private final java.util.HashMap<SectionKey, Integer> sizes = new java.util.HashMap<>();
    /** Sections the plan admitted (planner thread); estimate for a section not read yet: the running mean. */
    private java.util.HashSet<SectionKey> admitted = new java.util.HashSet<>();
    private long usedBytes, meanBytes = 16 << 10, readCount;
    private int usedSections, refused;
    private boolean budgetFull;
    private long planBytes = Long.MAX_VALUE;
    /** The {@link #budgetBytes} the last plan worked with (LodClient replans when it grew while sections were left out). */
    public volatile long plannedBudget = Long.MAX_VALUE;
    private it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap planCounted = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();

    public static long column(int level, int x, int z) {
        return new SectionKey(level, x, 0, z).pack();
    }

    /** Drawable stored sections of column (level, x, z), -1 when the last plan did not look at it. Any thread. */
    public int expectedOf(int level, int x, int z) {
        Integer v = expected.get(column(level, x, z));
        return v == null ? -1 : v;
    }

    private void setExpected(long col, int n, Set<Long> seen) {
        seen.add(col);
        Integer old = expected.put(col, n);
        if (old == null || old != n) expectChanged.add(col);
    }

    private static double[] filled(int n) {
        double[] a = new double[n];
        java.util.Arrays.fill(a, Double.MAX_VALUE);
        return a;
    }

    public Residency(LodStore store, ResidencySlices slices, Set<SectionKey> pinned) {
        this.store = store;
        this.slices = slices;
        this.pinned = pinned;
        this.reader = store::getPackedInto;
        store.listeners.add(listener);
    }

    /** Render thread, budget full: stop loading this level past this distance for now. */
    public synchronized void cap(int level, double distance) {
        cap[level] = Math.min(cap[level], distance);
        capX = camX;
        capZ = camZ;
    }

    /** caps belong to the windows they were set under; new windows start without them. */
    private synchronized void capsFor(Levels lv) {
        if (lv.same(capLevels)) return;
        if (capLevels != null) {
            java.util.Arrays.fill(cap, Double.MAX_VALUE);
            capX = capZ = Double.NaN;
            zoomBudgetFull = false;
        }
        capLevels = lv;
    }

    private synchronized double capFor(int level) {
        if (!Double.isNaN(capX) && Math.hypot(camX - capX, camZ - capZ) > Levels.KEEP) {
            java.util.Arrays.fill(cap, Double.MAX_VALUE);
            capX = capZ = Double.NaN;
        }
        return cap[level];
    }

    /** Test / debug view of a level's cap. */
    public synchronized double capOf(int level) {
        return cap[level];
    }

    public void stop() {
        running = false;
        store.listeners.remove(listener);
    }

    @Override
    public void run() {
        try {
            if (dev.elemore.vulkrow.lod.nat.LodNativeLoader.load()) dev.elemore.vulkrow.lod.nat.LodNative.threadPriority(1);
        } catch (Throwable ignored) {
            // priority is a nicety; a refused call changes nothing
        }
        while (running) {
            try {
                step(System.currentTimeMillis());
                Thread.sleep(50);
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                LOG.error("Distant Terrain: residency planning failed", e);
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    /** One iteration of the thread's loop (tests call it directly): plan when needed, else apply store changes. */
    public void step(long now) {
        Levels lv = levels;
        boolean moved = Double.isNaN(plannedX) || Math.abs(camX - plannedX) > 16 || Math.abs(camZ - plannedZ) > 16;
        double z = zoom;
        if (z >= ZOOM_MIN || plannedZoom >= ZOOM_MIN) {
            // zooming: replan when the stages change or the view turns by a quarter of the cone
            float dot = fwdX * plannedFwdX + fwdY * plannedFwdY + fwdZ * plannedFwdZ;
            if (stagesFor(z).length != stagesFor(plannedZoom).length || dot < Math.cos(coneHalf * 0.25)) moved = true;
        }
        if (lv != null && (moved || replan || lv != plannedLevels || now - plannedAt > 2000
                || !slices.nearlyFull() && candidates > 0 && now - plannedAt > 250)) {
            plan(lv);
            plannedAt = now;
        } else if (lv != null && !changed.isEmpty()) {
            applyChanges(lv);
        }
    }

    /** A full plan around the current camera (Vista's rules). */
    public void plan(Levels lv) {
        long t0 = System.nanoTime();
        replan = false;
        capsFor(lv);
        admitted = new java.util.HashSet<>(); // this plan's budget, taken in priority order below
        usedBytes = 0;
        usedSections = 0;
        refused = 0;
        budgetFull = false;
        double cx = camX, cz = camZ;
        // what this plan will let go by range still holds its room until its replacement shows (LodClient's leaving set):
        // the new windows get what is left (LodClient already took out what is leaving from earlier plans)
        // (only surface sections stay: what was under them goes at once, nothing shows it)
        long soon = 0;
        for (SectionKey k : known) {
            if (pinned.contains(k) || zoomKeep.contains(k)) continue;
            double[] r = range(k, cx, cz);
            if ((k.level() >= lv.count() || r[1] < lv.loadFrom(k.level()) - Levels.KEEP || r[0] > lv.loadTo(k.level()) + Levels.KEEP) && surface(k)) {
                Integer sz = sizes.get(k);
                soon += sz != null ? sz : meanBytes;
            }
        }
        long bb = budgetBytes;
        plannedBudget = bb;
        planBytes = bb == Long.MAX_VALUE ? bb : Math.max(bb - soon, bb / 4);
        plannedX = cx;
        plannedZ = cz;
        plannedLevels = lv;
        double zm = zoom;
        float fx = fwdX, fy = fwdY, fz = fwdZ, half = coneHalf;
        double cy = camY;
        int bottom = minY;
        plannedZoom = zm;
        plannedFwdX = fx;
        plannedFwdY = fy;
        plannedFwdZ = fz;
        long nowMs = System.currentTimeMillis();
        int[] stages = zm >= ZOOM_MIN ? stagesFor(zm) : new int[0];
        if (stages.length > 0) zoomSeenAt = nowMs;
        else {
            zoomBudgetFull = false;
            if (nowMs - zoomSeenAt > ZOOM_KEEP_MS) zoomKeep = Set.of();
        }

        List<SectionKey> reread = new ArrayList<>();
        for (SectionKey k; (k = changed.poll()) != null; ) if (known.contains(k)) reread.add(k); // re-read once admitted below

        // Landmarks: their level-2 sections, anywhere within reach, are pinned (only when level 3 exists to replace them).
        List<int[]> pinCand = new ArrayList<>();
        Set<SectionKey> pinNow = new java.util.HashSet<>();
        if (pinsApply && lv.count() > 3) {
            float reach = lv.loadTo(lv.count() - 1);
            for (int[] r : pinRects) {
                int span = 32 << 2;
                for (int x = Math.floorDiv(r[0], span); x * span < r[2]; x++)
                    for (int z = Math.floorDiv(r[1], span); z * span < r[3]; z++) {
                        double dmin = range(new SectionKey(2, x, 0, z), cx, cz)[0];
                        if (dmin > reach) continue;
                        pinCand.add(new int[]{x, z});
                        for (int y = 0; y < PackFile.HEIGHT; y++) pinNow.add(new SectionKey(2, x, y, z));
                    }
            }
        }
        pinned.retainAll(pinNow);

        // Candidates in range, nearest first (columns past a level's cap are kept aside for the fallback).
        List<long[]> cand = new ArrayList<>(), over = new ArrayList<>();
        it.unimi.dsi.fastutil.longs.LongOpenHashSet base = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        for (int level = 0; level < lv.count(); level++) columns(level, lv.loadFrom(level), lv.loadTo(level), cx, cz, capFor(level), cand, over);
        for (long[] c : cand) base.add(column((int) c[1], (int) c[2], (int) c[3]));
        cand.sort((a, b) -> Long.compare(a[0], b[0]));
        for (int[] p : pinCand) cand.add(0, new long[]{-1, 2, p[0], p[1]}); // landmarks first
        pending = 0;
        List<SectionKey> wanted = new ArrayList<>();
        Set<Long> seen = new java.util.HashSet<>();

        // Zoom stages first, lowest stage first: each needs its windows' sections inside the cone.
        List<List<SectionKey>> stageKeys = new ArrayList<>();
        boolean[] missing = new boolean[stages.length];
        Set<SectionKey> keep = new java.util.HashSet<>();
        for (int si = 0; si < stages.length; si++) {
            int st = stages[si];
            Levels ls = lv.zoomed(st);
            List<long[]> zc = new ArrayList<>();
            for (int level = 0; level < ls.count(); level++) columns(level, ls.loadFrom(level), ls.loadTo(level), cx, cz, Double.MAX_VALUE, zc);
            zc.sort((a, b) -> Long.compare(a[0], b[0]));
            List<SectionKey> mine = new ArrayList<>();
            for (long[] c : zc) {
                int level = (int) c[1], span = 32 << level;
                boolean column = false, coneTouched = false;
                for (int y = 0; y < PackFile.HEIGHT; y++) {
                    SectionKey k = new SectionKey(level, (int) c[2], y, (int) c[3]);
                    if (!Levels.inCone(c[2] * span, bottom + (long) y * span, c[3] * span, span, cx, cy, cz, fx, fy, fz, half)) continue;
                    coneTouched = true;
                    if (!known.contains(k) && !store.has(k)) continue;
                    column = true;
                    if (zoomBudgetFull && !known.contains(k)) {
                        missing[si] = true;
                        continue;
                    }
                    if (consider(k, false, wanted)) {
                        mine.add(k);
                        keep.add(k);
                    }
                }
                // nothing at this level here, but a coarser level has terrain: the finer data hasn't arrived
                if (coneTouched && !column && !missing[si] && coarserHas(level, (int) c[2], (int) c[3])) missing[si] = true;
            }
            stageKeys.add(mine);
        }
        if (stages.length > 0) zoomKeep = keep;
        zoomPlan = stages.length == 0 ? null : new ZoomPlan(fx, fy, fz, half, stages, stageKeys, missing);

        // Surface first: every column's sky-lit layer, nearest first, then everything underground.
        List<SectionKey> below = new ArrayList<>();
        List<long[]> need = new ArrayList<>(); // drawn columns with nothing of their own level to draw
        for (long[] c : over) if (drawnColumn(lv, (int) c[1], (int) c[2], (int) c[3], cx, cz)) need.add(c);
        // a column's count is what this plan admits of it (surface now, the sections under it after every surface)
        it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap counted = planCounted = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
        counted.defaultReturnValue(-1);
        for (long[] c : cand) {
            int level = (int) c[1], x = (int) c[2], z = (int) c[3];
            if (c[0] < 0) {
                int n = 0;
                for (int y = PackFile.HEIGHT - 1; y >= 0; y--) if (consider(new SectionKey(level, x, y, z), true, wanted)) n++;
                setExpected(column(level, x, z), n, seen);
                continue;
            }
            if (slices.nearlyFull()) { // the ring is full: the rest is planned again once it drains
                pending++;
                Integer was = expected.get(column(level, x, z));
                if (was != null) seen.add(column(level, x, z));
                for (int y = 0; y < PackFile.HEIGHT; y++) { // what it holds keeps its room (it is not let go for this)
                    SectionKey k = new SectionKey(level, x, y, z);
                    if (known.contains(k)) admit(k, true);
                }
                continue;
            }
            int[] n = {0};
            boolean[] any = {false};
            store.surfaceSplit(level, x, z, k -> {
                if (drawable(k)) any[0] = true;
                if (consider(k, false, wanted)) n[0]++;
            }, k -> {
                if (drawable(k)) {
                    any[0] = true;
                    below.add(k);
                }
            });
            counted.put(column(level, x, z), any[0] ? n[0] : 0);
            if (!any[0] && drawnColumn(lv, level, x, z, cx, cz)) need.add(c);
        }
        // fallback: a drawn column with nothing of its own level gets the nearest level that has terrain there
        Set<SectionKey> fb = new java.util.HashSet<>();
        it.unimi.dsi.fastutil.longs.LongOpenHashSet fbCols = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        for (long[] c : need) fallbackFor(lv, (int) c[1], (int) c[2], (int) c[3], cx, cz, base, fbCols, fb, wanted, seen);
        fallback = fb;
        fallbackColumns = fbCols.size();
        for (SectionKey k : below) {
            if (slices.nearlyFull() && !known.contains(k)) {
                pending++;
                continue;
            }
            if (consider(k, false, wanted)) counted.addTo(column(k.level(), k.x(), k.z()), 1);
        }
        for (var e : counted.long2IntEntrySet()) setExpected(e.getLongKey(), e.getIntValue(), seen);
        // resident sections in the keep band (past their range, not yet KEEP blocks past it) keep their room while there is some
        for (SectionKey k : known) {
            if (admitted.contains(k) || k.level() >= lv.count()) continue;
            double[] r = range(k, cx, cz);
            if (r[1] < lv.loadFrom(k.level()) - Levels.KEEP || r[0] > lv.loadTo(k.level()) + Levels.KEEP) continue;
            Integer sz = sizes.get(k);
            long b = sz != null ? sz : meanBytes;
            if (usedSections + 1 <= budgetSections && usedBytes + b <= planBytes) {
                admitted.add(k);
                usedSections++;
                usedBytes += b;
            }
        }
        for (SectionKey k : reread) if (admitted.contains(k)) reload(k);
        overBudget = refused;

        // Evict what is past its range plus KEEP (fallback sections stay while they fill a column), and what
        // this plan had no room for.
        for (SectionKey k : known) {
            if (pinned.contains(k) || zoomKeep.contains(k) || fb.contains(k)) continue;
            if (!admitted.contains(k)) {
                // a surface section may still stand in for terrain the new windows have not loaded yet: it leaves once replaced
                // (LodClient's leaving set, as before); one under the surface shows nothing and its room is wanted now
                (surface(k) ? evict : evictNow).add(k);
                known.remove(k);
                continue;
            }
            if (k.level() >= lv.count()) {
                evict.add(k);
                known.remove(k);
                continue;
            }
            double[] r = range(k, cx, cz);
            if (r[1] < lv.loadFrom(k.level()) - Levels.KEEP || r[0] > lv.loadTo(k.level()) + Levels.KEEP) {
                evict.add(k);
                known.remove(k);
            }
        }
        for (var it = expected.keySet().iterator(); it.hasNext(); ) {
            Long col = it.next();
            if (!seen.contains(col)) {
                it.remove();
                expectChanged.add(col);
            }
        }
        // sizes of sections read once stay known (a refused one is weighed by its real size at the next plan, so the budget's
        // edge does not wander with the running mean and swap sections back and forth); trimmed when it grows far past the set
        if (sizes.size() > 4 * Math.max(known.size(), 16384)) sizes.keySet().retainAll(known);
        candidates = pending;
        lastWanted = wanted;
        lastPlanMs = (int) ((System.nanoTime() - t0) / 1_000_000);
    }

    /** Changed sections only: resident ones are re-read, new ones in their level's window are queued. */
    private void applyChanges(Levels lv) {
        double cx = plannedX, cz = plannedZ;
        List<SectionKey> sink = new ArrayList<>();
        int n = 0;
        for (SectionKey k; n < 8192 && (k = changed.poll()) != null; n++) {
            if (known.contains(k)) {
                recount(k);
                reload(k);
                continue;
            }
            int level = k.level();
            if (level < lv.count()) {
                double[] r = range(k, cx, cz);
                // a new section takes room only while the budget has some (budgetFull: the next plan decides)
                if (!(r[0] > lv.loadTo(level) || r[1] < lv.loadFrom(level) || r[0] > capFor(level))) consider(k, false, sink);
            }
            recount(k);
        }
    }

    private void reload(SectionKey k) {
        ResidencySlices.Slice s = slices.read(k, true, reader);
        if (s != null) {
            readDone(k, s.length);
            ready.add(s);
        }
        else if (slices.lastStatus() == ResidencySlices.Status.FULL) {
            ringFull++;
            changed.add(k); // try again at the next step
        }
    }

    private static long units(long bytes) {
        return Math.max(1, (bytes + ResidencyHeap.UNIT - 1) / ResidencyHeap.UNIT) * ResidencyHeap.UNIT;
    }

    private void readDone(SectionKey k, int length) {
        long b = units(length);
        Integer old = sizes.put(k, (int) b);
        if (admitted.contains(k)) usedBytes += b - (old != null ? old : meanBytes);
        readCount++;
        meanBytes += (b - meanBytes) / Math.min(readCount, 256);
    }

    /**
     * takes room for {@code k} in this plan; false when the budget is used up ({@code force}: landmark pins,
     * always taken). Once a section did not fit, nothing later in the plan's order is taken either (bar what is already
     * resident, which only needs its own room): the horizon shrinks, it never gets holes.
     */
    private boolean admit(SectionKey k, boolean force) {
        if (admitted.contains(k)) return true;
        Integer sz = sizes.get(k);
        long b = sz != null ? sz : meanBytes;
        if (!force && (budgetFull || usedSections + 1 > budgetSections || usedBytes + b > planBytes)) {
            budgetFull = true;
            refused++;
            return false;
        }
        admitted.add(k);
        usedSections++;
        usedBytes += b;
        return true;
    }

    /**
     * Queues a section if it is stored and not open air. @return true when it is one to draw (queued now, already
     * known, or waiting for room in the slice ring)
     */
    private boolean consider(SectionKey k, boolean pin, List<SectionKey> wanted) {
        if (!known.contains(k) && !store.has(k)) return false;
        if (known.contains(k)) {
            if (!admit(k, pin)) return false; // no room left in this plan: it is let go
            if (pin) pinned.add(k);
            wanted.add(k);
            return true;
        }
        Integer u = store.uniformValue(k);
        if (u != null && BlockClass.open(store.blocks.classOf(Cell.block(u)))) return false; // empty air: nothing to draw
        if (!admit(k, pin)) return false;
        if (pin) pinned.add(k);
        wanted.add(k);
        if (slices.nearlyFull()) {
            pending++;
            return true;
        }
        ResidencySlices.Slice s = slices.read(k, false, reader);
        if (s == null) {
            if (slices.lastStatus() == ResidencySlices.Status.NOT_STORED) {
                unadmit(k);
                return false;
            }
            ringFull++;
            pending++;
            return true;
        }
        readDone(k, s.length);
        known.add(k);
        ready.add(s);
        return true;
    }

    private void unadmit(SectionKey k) {
        if (!admitted.remove(k)) return;
        Integer sz = sizes.get(k);
        usedSections--;
        usedBytes -= sz != null ? sz : meanBytes;
    }

    /** A stored section changed: a column the last plan counted is counted again. */
    private void recount(SectionKey k) {
        long col = column(k.level(), k.x(), k.z());
        if (!expected.containsKey(col)) return;
        int[] n = {0}; // what the plan admitted (a new section counts once a plan or applyChanges takes it)
        store.surfaceSplit(k.level(), k.x(), k.z(), q -> { if (admitted.contains(q)) n[0]++; }, q -> { if (admitted.contains(q)) n[0]++; });
        Integer old = expected.put(col, n[0]);
        if (old == null || old != n[0]) expectChanged.add(col);
    }

    /** Stored and not open air (what {@link #consider} would queue). */
    private boolean drawable(SectionKey k) {
        if (known.contains(k)) return true;
        Integer u = store.uniformValue(k);
        return u == null || !BlockClass.open(store.blocks.classOf(Cell.block(u)));
    }

    /** {@link LodStore#surfaceSplit}'s rule for one section (sky-lit, or next to one above or beside it). */
    private boolean surface(SectionKey k) {
        int l = k.level(), x = k.x(), y = k.y(), z = k.z();
        return store.skyLit(k) || store.skyLit(new SectionKey(l, x, y + 1, z)) || store.skyLit(new SectionKey(l, x + 1, y, z))
                || store.skyLit(new SectionKey(l, x - 1, y, z)) || store.skyLit(new SectionKey(l, x, y, z + 1)) || store.skyLit(new SectionKey(l, x, y, z - 1));
    }

    /** Whether the windows draw level {@code level} somewhere over column (x, z). */
    private static boolean drawnColumn(Levels lv, int level, int x, int z, double cx, double cz) {
        double[] r = range(new SectionKey(level, x, 0, z), cx, cz);
        return lv.drawnIn(level, r[0], r[1]);
    }

    /**
     * column (level, x, z) is drawn but has nothing of its own level (not stored, or past the level's cap). The
     * coarser columns over it are loaded until one has terrain; when none has (or at the outermost level), the finer
     * columns under it (after a settings change, the old windows' data is often only there). A column the ordinary windows
     * load anyway is left to them.
     */
    private void fallbackFor(Levels lv, int level, int x, int z, double cx, double cz, it.unimi.dsi.fastutil.longs.LongOpenHashSet base,
                             it.unimi.dsi.fastutil.longs.LongOpenHashSet fbCols, Set<SectionKey> fb, List<SectionKey> wanted, Set<Long> seen) {
        int px = x, pz = z;
        for (int m = level + 1; m < lv.count(); m++) {
            px >>= 1;
            pz >>= 1;
            long col = column(m, px, pz);
            if (base.contains(col)) {
                int n = planCounted.get(col); // -1: not looked at yet (the ring was full)
                if (n != 0) return; // the windows load it (and fall back from it if it is empty)
                continue;
            }
            if (range(new SectionKey(m, px, 0, pz), cx, cz)[0] > capFor(m)) continue;
            if (fallbackColumn(m, px, pz, fbCols, fb, wanted, seen) > 0) return;
        }
        if (level == 0) return;
        for (int i = 0; i < 4; i++) { // nothing coarser has terrain here: the finer level's columns, if they are there
            int fx = x << 1 | i & 1, fz = z << 1 | i >> 1;
            long col = column(level - 1, fx, fz);
            if (base.contains(col) || range(new SectionKey(level - 1, fx, 0, fz), cx, cz)[0] > capFor(level - 1)) continue;
            fallbackColumn(level - 1, fx, fz, fbCols, fb, wanted, seen);
        }
    }

    /** Queues a fallback column's sections (once per plan); returns its drawable count. */
    private int fallbackColumn(int level, int x, int z, it.unimi.dsi.fastutil.longs.LongOpenHashSet fbCols, Set<SectionKey> fb,
                               List<SectionKey> wanted, Set<Long> seen) {
        long col = column(level, x, z);
        if (!fbCols.add(col)) {
            Integer n = expected.get(col);
            return n == null ? 0 : n;
        }
        int stored = 0;
        for (int y = 0; y < PackFile.HEIGHT; y++) {
            SectionKey k = new SectionKey(level, x, y, z);
            if (store.has(k) && drawable(k)) stored++;
        }
        if (stored == 0) { // the usual miss: nothing here either (cheap: index lookups only)
            setExpected(col, 0, seen);
            return 0;
        }
        List<SectionKey> keys = new ArrayList<>();
        store.surfaceSplit(level, x, z, keys::add, keys::add);
        int n = 0;
        for (SectionKey k : keys) {
            if (!drawable(k)) continue;
            if (slices.nearlyFull() && !known.contains(k)) {
                if (!admit(k, false)) continue;
                n++;
                fb.add(k);
                pending++;
                continue;
            }
            if (!consider(k, false, wanted)) continue; // no room for it
            n++;
            fb.add(k);
        }
        setExpected(col, n, seen);
        return n;
    }

    /** Whether any coarser level holds a section in the column over level {@code level} column (x, z). */
    private boolean coarserHas(int level, int x, int z) {
        for (int l = level + 1; l <= Section.MAX_LEVEL; l++) {
            int sh = l - level;
            for (int y = 0; y < PackFile.HEIGHT; y++)
                if (store.has(new SectionKey(l, x >> sh, y, z >> sh))) return true;
        }
        return false;
    }

    /** Horizontal {min, max} distance from the camera to a section. */
    public static double[] range(SectionKey k, double cx, double cz) {
        int span = 32 << k.level();
        double dx = Math.max(Math.max(k.x() * (double) span - cx, cx - (k.x() + 1.0) * span), 0);
        double dz = Math.max(Math.max(k.z() * (double) span - cz, cz - (k.z() + 1.0) * span), 0);
        double fx = Math.max(Math.abs(k.x() * (double) span - cx), Math.abs((k.x() + 1.0) * span - cx));
        double fz = Math.max(Math.abs(k.z() * (double) span - cz), Math.abs((k.z() + 1.0) * span - cz));
        return new double[]{Math.sqrt(dx * dx + dz * dz), Math.sqrt(fx * fx + fz * fz)};
    }

    /** Columns of a level whose horizontal range overlaps [from, to], as {dmin, level, x, z}. */
    private static void columns(int level, float from, float to, double cx, double cz, double cap, List<long[]> out) {
        columns(level, from, to, cx, cz, cap, out, null);
    }

    /** As above; columns past {@code cap} go to {@code over} (when given). */
    private static void columns(int level, float from, float to, double cx, double cz, double cap, List<long[]> out, List<long[]> over) {
        int span = 32 << level;
        int x0 = (int) Math.floor((cx - to) / span), x1 = (int) Math.floor((cx + to) / span);
        int z0 = (int) Math.floor((cz - to) / span), z1 = (int) Math.floor((cz + to) / span);
        for (int x = x0; x <= x1; x++)
            for (int z = z0; z <= z1; z++) {
                double dx = Math.max(Math.max(x * span - cx, cx - (x + 1.0) * span), 0);
                double dz = Math.max(Math.max(z * span - cz, cz - (z + 1.0) * span), 0);
                double dmin = Math.sqrt(dx * dx + dz * dz);
                double fx = Math.max(Math.abs(x * span - cx), Math.abs((x + 1.0) * span - cx));
                double fz = Math.max(Math.abs(z * span - cz), Math.abs((z + 1.0) * span - cz));
                double dmax = Math.sqrt(fx * fx + fz * fz);
                if (dmin > to || dmax < from) continue;
                if (dmin > cap) {
                    if (over != null) over.add(new long[]{(long) dmin, level, x, z});
                    continue;
                }
                out.add(new long[]{(long) dmin, level, x, z});
            }
    }
}
