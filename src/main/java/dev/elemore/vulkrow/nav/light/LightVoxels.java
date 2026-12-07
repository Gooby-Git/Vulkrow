package dev.elemore.vulkrow.nav.light;

import dev.elemore.vulkrow.api.FrameContext;
import dev.elemore.vulkrow.api.VulkrowFrame;
import dev.elemore.vulkrow.api.SectionListener;
import dev.elemore.vulkrow.gpu.GpuCore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * the game side of the coloured light volume. Render thread, BEFORE_MAIN_PASS:
 * <ol>
 *   <li>assign every section slot to its section for this camera section (LightModel's toroidal rule); a slot whose section
 *       changed loses its tag until its voxels are uploaded, then is fresh for one frame;</li>
 *   <li>request packs (nearest first, {@value #SNAPSHOTS_PER_FRAME} per frame): the section's block-state container is
 *       copied here (render thread) and decoded on one low-priority worker into LightModel voxel words (emission level from
 *       the state, colour from LightColours (Vulkrow's display-space look table, RtMaterialRules behind it), map colour for unlisted emitters, light block from the
 *       state); sections Vulkrow's chunk renderer rebuilt (SectionListener) are re-packed in place;</li>
 *   <li>upload finished packs ({@value #UPLOADS_PER_FRAME} per frame) and the tags, then one flood step.</li>
 * </ol>
 * {@code -Dvulkrow.nav.light=off} keeps the volume off; {@code -Dvulkrow.nav.light.stats=true} logs the counts every 5 s.
 * Any failure turns the volume off for the session with one log line.
 */
public final class LightVoxels implements AutoCloseable {
    static final Logger LOG = LoggerFactory.getLogger("Vulkrow");
    static final int SNAPSHOTS_PER_FRAME = 24, UPLOADS_PER_FRAME = 32, POOL = 64;
    static final boolean STATS = Boolean.getBoolean("vulkrow.nav.light.stats");

    private LightVolume volume;
    private boolean dead;
    private ClientLevel level;
    private final int[] tags = new int[LightModel.SLOTS];
    /** section each slot holds (valid when its tag is) or is being packed for */
    private final int[] slotSx = new int[LightModel.SLOTS], slotSy = new int[LightModel.SLOTS], slotSz = new int[LightModel.SLOTS];
    /** per slot: a pack is wanted / generation of the newest request (results of older ones are dropped) */
    private final boolean[] wanted = new boolean[LightModel.SLOTS], assigned = new boolean[LightModel.SLOTS];
    private final int[] gen = new int[LightModel.SLOTS];
    /** review: a slot whose chunk was not loaded is asked again from this frame on (sections never built stay retried) */
    private final long[] retryAt = new long[LightModel.SLOTS];
    private long frames;
    /** every voxel buffer ever allocated (freed at close, wherever it is then) */
    private final java.util.List<ByteBuffer> allocated = new java.util.ArrayList<>();
    private int csx = Integer.MIN_VALUE, csy, csz;
    private final ConcurrentLinkedQueue<Packed> done = new ConcurrentLinkedQueue<>();
    private final ArrayDeque<ByteBuffer> pool = new ArrayDeque<>();
    private final ConcurrentLinkedQueue<ByteBuffer> returned = new ConcurrentLinkedQueue<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Vulkrow light voxels");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    private VulkrowFrame.Registration sections;
    private int inFlight;
    // stats
    private long packed, emitters, uploaded, lastLog;

    record Packed(int slot, int gen, ByteBuffer words, int emitters) {}

    /** BEFORE_MAIN_PASS hook body */
    public void beforeMainPass(FrameContext c) {
        if (dead) return;
        Minecraft mc = Minecraft.getInstance();
        ClientLevel lvl = mc.level;
        if (lvl == null || c.isShadowPass()) return;
        try {
            GpuCore core = GpuCore.get();
            if (volume == null) {
                volume = new LightVolume(core);
                sections = dev.elemore.vulkrow.apiimpl.Sections.add(new SectionListener() {
                    @Override
                    public void sectionBuilt(int sx, int sy, int sz, boolean empty) {
                        dirty(sx, sy, sz);
                    }
                });
                LOG.info("Vulkrow: No-RT light volume ready ({} MiB, {}^3 blocks)", volume.bytes() >> 20, LightModel.BLOCKS);
            }
            if (lvl != level) { // world / dimension change: every slot again
                level = lvl;
                java.util.Arrays.fill(tags, 0);
                java.util.Arrays.fill(assigned, false);
                csx = Integer.MIN_VALUE;
            }
            var cam = c.cameraPos();
            int nx = (int) Math.floor(cam.x()) >> 4, ny = (int) Math.floor(cam.y()) >> 4, nz = (int) Math.floor(cam.z()) >> 4;
            if (nx != csx || ny != csy || nz != csz) reassign(nx, ny, nz);
            frames++;
            for (int i = 0; i < LightModel.SLOTS; i++) tags[i] &= ~LightModel.TAG_FRESH; // fresh for one frame only
            request(lvl);
            int up = 0;
            for (Packed p; up < UPLOADS_PER_FRAME && (p = done.poll()) != null; ) {
                inFlight--;
                if (p.gen != gen[p.slot] || p.words == null) {
                    recycle(p.words);
                    continue;
                }
                volume.uploadSlot(p.slot, p.words);
                if (cpuVox != null) p.words.asIntBuffer().get(0, cpuVox, p.slot * LightModel.SLOT_VOXELS, LightModel.SLOT_VOXELS); // diag twin input
                recycle(p.words);
                boolean wasValid = (tags[p.slot] & LightModel.TAG_VALID) != 0;
                tags[p.slot] = LightModel.TAG_VALID | LightModel.tagOf(slotSx[p.slot], slotSy[p.slot], slotSz[p.slot]) | (wasValid ? 0 : LightModel.TAG_FRESH);
                packed++;
                emitters += p.emitters;
                up++;
            }
            uploaded += up;
            while (!returned.isEmpty()) pool.add(returned.poll());
            volume.uploadTags(tags);
            core.profileBegin(LightVolume.OWNER, "flood");
            if (CPUFLOOD) cpuStep();
            else volume.step(csx, csy, csz);
            core.profileEnd(LightVolume.OWNER);
            long now = System.nanoTime();
            if (STATS && now - lastLog > 5_000_000_000L) {
                lastLog = now;
                int valid = 0;
                for (int t : tags) if ((t & LightModel.TAG_VALID) != 0) valid++;
                LOG.info("Vulkrow: No-RT light volume: {} slots valid, {} packed ({} emitters), {} uploaded, {} in flight, camera section {} {} {}",
                        valid, packed, emitters, uploaded, inFlight, csx, csy, csz);
                if (!twinBusy) diagTwin(c.cameraPos().x(), c.cameraPos().y(), c.cameraPos().z());
            }
        } catch (RuntimeException | LinkageError e) {
            dead = true;
            LOG.warn("Vulkrow: No-RT light volume off for this session ({})", e.toString());
            close();
        }
    }

    // diag (-Dvulkrow.nav.light.stats=true): the CPU twin flood (LightModel.step, bit-exact with the GPU in LightReplay)
    // run on this session's own voxel words, logged as light words on a cross round the camera's feet: tells an input problem
    // (twin wrong too) from a GPU / sync one (twin right, the lightvolume view wrong)
    private final int[] cpuVox = STATS || CPUFLOOD ? new int[LightModel.VOXELS] : null;
    /** diag: -Dvulkrow.nav.light.cpuflood=true runs the flood step on the CPU (the twin) every frame and uploads the light
     *  words, bypassing the GPU flood: tells a GPU flood problem in game from an apply / view one. Slow (8 MiB a frame); diag only */
    static final boolean CPUFLOOD = Boolean.getBoolean("vulkrow.nav.light.cpuflood");
    private int[] cpuA, cpuB;
    private ByteBuffer cpuOut;

    private void cpuStep() {
        if (cpuA == null) {
            cpuA = new int[LightModel.VOXELS];
            cpuB = new int[LightModel.VOXELS];
            cpuOut = MemoryUtil.memAlloc(LightModel.VOXELS * 4).order(ByteOrder.LITTLE_ENDIAN);
        }
        LightModel.step(cpuVox, tags, cpuA, cpuB, csx, csy, csz);
        int[] t = cpuA;
        cpuA = cpuB;
        cpuB = t;
        cpuOut.clear();
        cpuOut.asIntBuffer().put(cpuA);
        cpuOut.limit(LightModel.VOXELS * 4);
        volume.uploadLight(cpuOut);
    }
    private volatile boolean twinBusy;

    private void diagTwin(double cx, double cy, double cz) {
        twinBusy = true;
        int[] vox = cpuVox.clone(), tg = tags.clone();
        for (int i = 0; i < tg.length; i++) tg[i] &= ~LightModel.TAG_FRESH;
        int sx = csx, sy = csy, sz = csz;
        int bx = (int) Math.floor(cx), by = (int) Math.floor(cy), bz = (int) Math.floor(cz);
        worker.execute(() -> {
            try {
                int[] a = new int[LightModel.VOXELS], b = new int[LightModel.VOXELS];
                for (int s = 0; s < 24; s++) {
                    LightModel.step(vox, tg, a, b, sx, sy, sz);
                    int[] t = a;
                    a = b;
                    b = t;
                }
                StringBuilder sb = new StringBuilder();
                for (int dz = -10; dz <= 2; dz += 3)
                    for (int dx = -6; dx <= 6; dx += 3) {
                        int w = a[LightModel.index(bx + dx, by, bz + dz)];
                        sb.append(String.format(" (%d,%d,%d) L%d %d/%d/%d b%d", bx + dx, by, bz + dz, LightModel.level(w) / 16, w >>> 8 & 255, w >>> 16 & 255, w >>> 24, w & 15));
                    }
                LOG.info("Vulkrow: No-RT light twin at camera feet:{}", sb);
            } catch (RuntimeException e) {
                LOG.info("Vulkrow: No-RT light twin failed ({})", e.toString());
            } finally {
                twinBusy = false;
            }
        });
    }

    /** the light buffer of this frame (null when the volume is off) */
    public LightVolume volume() {
        return dead ? null : volume;
    }

    public int[] cameraSection() {
        return new int[]{csx, csy, csz};
    }

    /** the camera section of the last flood step into {@code out} (no allocation: the per-frame path) */
    public void cameraSection(int[] out) {
        out[0] = csx;
        out[1] = csy;
        out[2] = csz;
    }

    private void reassign(int nx, int ny, int nz) {
        csx = nx;
        csy = ny;
        csz = nz;
        for (int qy = 0; qy < LightModel.SECTIONS; qy++)
            for (int qz = 0; qz < LightModel.SECTIONS; qz++)
                for (int qx = 0; qx < LightModel.SECTIONS; qx++) {
                    int sx = LightModel.sectionOfSlot(qx, nx), sy = LightModel.sectionOfSlot(qy, ny), sz = LightModel.sectionOfSlot(qz, nz);
                    int slot = LightModel.slot(sx, sy, sz);
                    if (assigned[slot] && slotSx[slot] == sx && slotSy[slot] == sy && slotSz[slot] == sz) continue;
                    assigned[slot] = true;
                    slotSx[slot] = sx;
                    slotSy[slot] = sy;
                    slotSz[slot] = sz;
                    tags[slot] = 0; // stale voxels: dark until the new pack lands
                    gen[slot]++;
                    wanted[slot] = true;
                }
    }

    /** SectionListener (render thread): a rebuilt section inside the volume is packed again (in place) */
    void dirty(int sx, int sy, int sz) {
        if (csx == Integer.MIN_VALUE || !LightModel.inVolume(sx, csx) || !LightModel.inVolume(sy, csy) || !LightModel.inVolume(sz, csz)) return;
        int slot = LightModel.slot(sx, sy, sz);
        if (!assigned[slot] || slotSx[slot] != sx || slotSy[slot] != sy || slotSz[slot] != sz) return;
        gen[slot]++;
        wanted[slot] = true;
    }

    private final int[] order = new int[LightModel.SLOTS];

    /** snapshots the wanted slots nearest the camera first and hands them to the worker */
    private void request(ClientLevel lvl) {
        int n = 0;
        for (int i = 0; i < LightModel.SLOTS; i++) if (wanted[i]) order[n++] = i;
        if (n == 0) return;
        // nearest first: Chebyshev section distance (a few hundred entries at most; insertion order by distance buckets)
        int taken = 0;
        for (int d = 0; d <= LightModel.HALF && taken < SNAPSHOTS_PER_FRAME; d++)
            for (int k = 0; k < n && taken < SNAPSHOTS_PER_FRAME && inFlight < POOL; k++) {
                int slot = order[k];
                if (!wanted[slot] || retryAt[slot] > frames) continue;
                int dist = Math.max(Math.abs(slotSx[slot] - csx), Math.max(Math.abs(slotSy[slot] - csy), Math.abs(slotSz[slot] - csz)));
                if (dist != d) continue;
                wanted[slot] = false;
                snapshot(lvl, slot);
                taken++;
            }
    }

    private void snapshot(ClientLevel lvl, int slot) {
        int sx = slotSx[slot], sy = slotSy[slot], sz = slotSz[slot], g = gen[slot];
        PalettedContainer<BlockState> states = null;
        int idx = lvl.getSectionIndexFromSectionY(sy);
        if (idx >= 0 && idx < lvl.getSectionsCount()) {
            LevelChunk ch = lvl.getChunkSource().getChunk(sx, sz, ChunkStatus.FULL, false);
            if (ch == null) { // not loaded: dark, asked again in 20 frames (and at once when SectionListener sees it built)
                tags[slot] = 0;
                wanted[slot] = true;
                retryAt[slot] = frames + 20;
                return;
            }
            LevelChunkSection s = ch.getSection(idx);
            if (!s.hasOnlyAir()) states = s.getStates().copy();
        }
        ByteBuffer words = pool.poll();
        if (words == null) {
            words = MemoryUtil.memAlloc(LightModel.SLOT_VOXELS * 4).order(ByteOrder.LITTLE_ENDIAN);
            allocated.add(words);
        }
        inFlight++;
        PalettedContainer<BlockState> st = states;
        ByteBuffer w = words;
        worker.execute(() -> {
            Packed p;
            try {
                p = pack(slot, g, st, w);
            } catch (Throwable t) { // a mod's state method threw: the slot stays as it was, the buffer comes back
                p = new Packed(slot, g, null, 0);
                returned.add(w);
            }
            done.add(p);
        });
    }

    /** worker thread: 4096 voxel words */
    static Packed pack(int slot, int gen, PalettedContainer<BlockState> states, ByteBuffer words) {
        words.clear();
        int em = 0;
        if (states == null) {
            for (int l = 0; l < LightModel.SLOT_VOXELS; l++) words.putInt(0);
        } else {
            BlockState last = null;
            int lastW = 0;
            for (int l = 0; l < LightModel.SLOT_VOXELS; l++) {
                BlockState s = states.get(l & 15, l >> 8, l >> 4 & 15);
                int w = s == last ? lastW : info(s);
                last = s;
                lastW = w;
                if ((w >>> 24 & 15) != 0) em++;
                words.putInt(w);
            }
        }
        words.flip();
        return new Packed(slot, gen, words, em);
    }

    private static final ConcurrentHashMap<BlockState, Integer> INFO = new ConcurrentHashMap<>();

    /** the voxel word of a block state (cached; thread-safe) */
    static int info(BlockState s) {
        Integer w = INFO.get(s);
        if (w != null) return w;
        int v = compute(s);
        INFO.put(s, v);
        return v;
    }

    static int compute(BlockState s) {
        int lb;
        try {
            lb = Math.min(15, Math.max(0, s.getLightBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)));
        } catch (RuntimeException e) {
            lb = s.canOcclude() ? 15 : 0;
        }
        int level = s.getLightEmission();
        if (level <= 0) return LightModel.voxel(0, 0, 0, 0, lb);
        String id = BuiltInRegistries.BLOCK.getKey(s.getBlock()).toString();
        int[] h = LightColours.rgb8(id); // display-space look table, then RtMaterialRules (linear -> display)
        if (h == null) { // a modded / unlisted emitter: its map colour (display space) when it has one
            h = LightColours.fallback();
            try {
                int col = s.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
                if (col != 0) h = LightModel.hue((col >> 16 & 255) / 255f, (col >> 8 & 255) / 255f, (col & 255) / 255f);
            } catch (RuntimeException ignored) {
                // keep the default warm colour
            }
        }
        int v = LightModel.voxel(h[0], h[1], h[2], Math.min(15, level), lb, LightColours.boost(id)); // + boost
        if (STATS) LOG.info("Vulkrow: No-RT light emitter {} level {} lb {} hue {},{},{} boost {} listed {}", s, level, lb, h[0], h[1], h[2],
                LightColours.boost(id), LightColours.listed(id)); // diag: once per state (cached)
        return v;
    }

    private void recycle(ByteBuffer b) {
        if (b != null) returned.add(b);
    }

    @Override
    public void close() {
        if (sections != null) sections.close();
        sections = null;
        worker.shutdownNow();
        if (volume != null) volume.close();
        volume = null;
        boolean idle;
        try {
            idle = worker.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            idle = false;
        }
        pool.clear();
        returned.clear();
        done.clear();
        if (idle) for (ByteBuffer b : allocated) MemoryUtil.memFree(b); // else a task still holds one: leave them (bounded, POOL x 16 KiB)
        allocated.clear();
    }
}
