package dev.elemore.vulkrow.nav.light;

/**
 * the coloured light volume's data layout and its flood-fill rule, Minecraft-free. This class is the CPU twin of
 * {@code deferred/light_flood.comp} and {@code deferred/light_volume.glsl}: every formula here is integer maths the shader
 * repeats exactly (LightReplay compares the two bit for bit).
 * <p>
 * Volume: {@value #SECTIONS}^3 section slots of 16^3 voxels (128^3 blocks) around the camera's section {@code cs}; the
 * section {@code s} on an axis lives in slot {@code floorMod(s, 8)}, the volume covers sections {@code cs - 4 .. cs + 3}.
 * Toroidal: no voxel moves when the camera does; a slot whose section changes is re-packed and marked fresh for a frame.
 * Index of a block = slot * 4096 + (y & 15) * 256 + (z & 15) * 16 + (x & 15), slot = (sy * 8 + sz) * 8 + sx (slot coords).
 * <ul>
 *   <li>voxel word: bits 0..15 emission hue rgb565, 16..19 boost code (the emitter's brightness as a level
 *       offset, LitModel.boostLevels; 8 = none), 20..23 spare (0), 24..27 emission level 0..15, 28..31 light block 0..15
 *       (BlockState.getLightBlock: 15 = opaque, water / leaves 1);</li>
 *   <li>light word: bits 0..3 boost code (mixed like the hue), 4..7 level (bits 0..7 = level x 16, 0..240: levels are
 *       always multiples of 16), 8..31 hue rgb8;</li>
 *   <li>slot tag: bit 31 valid (voxels uploaded), bit 30 fresh (light of the previous frame belongs to another section),
 *       bits 0..10 sx, 11..18 sy, 19..29 sz (wrapped).</li>
 * </ul>
 * Flood step (per voxel, Minecraft's own light rule, one block per frame): level = max(emission, brightest neighbour - step)
 * with step = 16 x max(1, light block); the hue is the mean of the emission and every neighbour that still reaches this
 * voxel weighted by level squared, so a colour keeps its hue over distance and two colours blend where they meet. Opaque voxels pass
 * nothing on (step 240). Light from an emitter that was removed decays: a voxel never reads itself.
 */
public final class LightModel {
    private LightModel() {}

    public static final int SECTIONS = 8, HALF = 4, SLOTS = SECTIONS * SECTIONS * SECTIONS, SLOT_VOXELS = 4096,
            VOXELS = SLOTS * SLOT_VOXELS, BLOCKS = SECTIONS * 16;
    public static final int TAG_VALID = 1 << 31, TAG_FRESH = 1 << 30;
    public static final int LEVEL_ONE = 16, LEVEL_MAX = 15 * LEVEL_ONE;

    public static final int BOOST_NONE = 8;

    /** voxel word without a boost (code 8) */
    public static int voxel(int r, int g, int b, int emission, int lightBlock) {
        return voxel(r, g, b, emission, lightBlock, BOOST_NONE);
    }

    /** voxel word: hue rgb8 stored as rgb565 (rounded), boost code 0..15 */
    public static int voxel(int r, int g, int b, int emission, int lightBlock, int boost) {
        int r5 = ((r & 255) * 31 + 127) / 255, g6 = ((g & 255) * 63 + 127) / 255, b5 = ((b & 255) * 31 + 127) / 255;
        return r5 | g6 << 5 | b5 << 11 | (boost & 15) << 16 | (emission & 15) << 24 | (lightBlock & 15) << 28;
    }

    /** the voxel's hue back as rgb8 (rgb565 expanded, rounded; the flood shader repeats it) */
    public static int voxelR8(int v) { return ((v & 31) * 255 + 15) / 31; }
    public static int voxelG8(int v) { return ((v >>> 5 & 63) * 255 + 31) / 63; }
    public static int voxelB8(int v) { return ((v >>> 11 & 31) * 255 + 15) / 31; }
    public static int voxelBoost(int v) { return v >>> 16 & 15; }

    public static int light(int level, int r, int g, int b) {
        return light(level, r, g, b, BOOST_NONE);
    }

    public static int light(int level, int r, int g, int b, int boost) {
        return (level & 0xF0) | (boost & 15) | (r & 255) << 8 | (g & 255) << 16 | (b & 255) << 24;
    }

    public static int level(int light) {
        return light & 0xF0;
    }

    public static int boost(int light) {
        return light & 15;
    }

    /** the section's tag bits (without valid / fresh) */
    public static int tagOf(int sx, int sy, int sz) {
        return (sx & 2047) | (sy & 255) << 11 | (sz & 2047) << 19;
    }

    public static int slotAxis(int s) {
        return Math.floorMod(s, SECTIONS);
    }

    public static int slot(int sx, int sy, int sz) {
        return (slotAxis(sy) * SECTIONS + slotAxis(sz)) * SECTIONS + slotAxis(sx);
    }

    /** the section a slot coordinate holds when the camera is in section {@code c} (on that axis) */
    public static int sectionOfSlot(int slotCoord, int c) {
        int lo = c - HALF;
        return lo + Math.floorMod(slotCoord - lo, SECTIONS);
    }

    public static boolean inVolume(int s, int c) {
        return s >= c - HALF && s < c + HALF;
    }

    public static int index(int x, int y, int z) {
        return slot(x >> 4, y >> 4, z >> 4) * SLOT_VOXELS + ((y & 15) << 8) + ((z & 15) << 4) + (x & 15);
    }

    /**
     * Previous light at block (x, y, z), or 0 when the block is outside the volume, its slot holds another section, its
     * voxels are not uploaded, or the slot is fresh this frame.
     */
    static int prevAt(int[] tags, int[] prev, int x, int y, int z, int csx, int csy, int csz) {
        int sx = x >> 4, sy = y >> 4, sz = z >> 4;
        if (!inVolume(sx, csx) || !inVolume(sy, csy) || !inVolume(sz, csz)) return 0;
        int t = tags[slot(sx, sy, sz)];
        if ((t & TAG_VALID) == 0 || (t & TAG_FRESH) != 0 || (t & ~(TAG_VALID | TAG_FRESH)) != tagOf(sx, sy, sz)) return 0;
        return prev[index(x, y, z)];
    }

    /** one flood step of the whole volume (CPU twin of light_flood.comp) */
    public static void step(int[] vox, int[] tags, int[] prev, int[] next, int csx, int csy, int csz) {
        for (int slot = 0; slot < SLOTS; slot++)
            for (int l = 0; l < SLOT_VOXELS; l++) next[slot * SLOT_VOXELS + l] = stepVoxel(vox, tags, prev, slot, l, csx, csy, csz);
    }

    /** hue / boost mixing weight per effective half level h = 2 x level + boost code - 8 (0..37): the energy
     *  LitModel.CURVE_DEFAULT at h / 2 x 1e5 (rounded, at least 1); twin of light_volume.glsl LV_HUE_W (LightReplay checks) */
    public static final int[] HUE_WEIGHT = {1, 85, 170, 310, 450, 885, 1320, 2400, 3480, 5615, 7750, 11150, 14550, 20255,
            25960, 36830, 47700, 63850, 80000, 90000, 100000, 107500, 115000, 121500, 128000, 133000, 138000, 141500,
            145000, 147500, 150000, 150000, 150000, 150000, 150000, 150000, 150000, 150000};

    /** weight of a level (multiple of {@link #LEVEL_ONE}, 0..240) with a boost code 0..15 */
    public static int hueWeight(int level16, int code) {
        return HUE_WEIGHT[Math.max(0, Math.min(37, (level16 >> 4) * 2 + code - 8))];
    }

    static final int[][] N6 = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};

    public static int stepVoxel(int[] vox, int[] tags, int[] prev, int slot, int l, int csx, int csy, int csz) {
        int t = tags[slot];
        if ((t & TAG_VALID) == 0) return 0;
        int qx = slot % SECTIONS, qz = slot / SECTIONS % SECTIONS, qy = slot / (SECTIONS * SECTIONS);
        int x = sectionOfSlot(qx, csx) * 16 + (l & 15), y = sectionOfSlot(qy, csy) * 16 + (l >> 8), z = sectionOfSlot(qz, csz) * 16 + (l >> 4 & 15);
        if ((t & ~(TAG_VALID | TAG_FRESH)) != tagOf(x >> 4, y >> 4, z >> 4)) return 0;
        int v = vox[slot * SLOT_VOXELS + l];
        int emit = (v >>> 24 & 15) * LEVEL_ONE, lb = v >>> 28;
        int step = LEVEL_ONE * Math.max(1, lb);
        // hue / boost follow the effective level E (half levels), sources strictly brighter in E only (no feedback
        // loops, see light_flood.comp); bit-exact twin of the shader
        int best = emit, sh = 2 * (step / LEVEL_ONE);
        int eEmit = emit > 0 ? Math.max(1, 2 * (emit / LEVEL_ONE) + voxelBoost(v) - 8) : 0, eBest = eEmit;
        int[] pn = new int[6], wn = new int[6], en = new int[6];
        for (int i = 0; i < 6; i++) {
            int[] d = N6[i];
            pn[i] = prevAt(tags, prev, x + d[0], y + d[1], z + d[2], csx, csy, csz);
            int lv = level(pn[i]);
            wn[i] = lv - step;
            en[i] = lv == 0 ? 0 : Math.max(1, 2 * (lv / LEVEL_ONE) + (pn[i] & 15) - 8);
            best = Math.max(best, wn[i]);
            if (lv > 0) eBest = Math.max(eBest, en[i] - sh);
        }
        if (best <= 0) return 0;
        eBest = Math.max(eBest, 1);
        int sr = 0, sg = 0, sb = 0, sw = 0;
        if (emit > 0 && eEmit >= eBest) {
            int e2 = HUE_WEIGHT[Math.min(eEmit, 37)];
            sr = voxelR8(v) * e2;
            sg = voxelG8(v) * e2;
            sb = voxelB8(v) * e2;
            sw = e2;
        }
        for (int i = 0; i < 6; i++) {
            if (wn[i] + step <= 0 || en[i] <= eBest || en[i] - sh < eBest - 1) continue;
            int p = pn[i], w2 = HUE_WEIGHT[Math.min(en[i], 37)];
            sr += (p >>> 8 & 255) * w2;
            sg += (p >>> 16 & 255) * w2;
            sb += (p >>> 24) * w2;
            sw += w2;
        }
        if (sw == 0)
            for (int i = 0; i < 6; i++) {
                if (wn[i] != best) continue;
                int p = pn[i], w2 = HUE_WEIGHT[Math.min(en[i], 37)];
                sr += (p >>> 8 & 255) * w2;
                sg += (p >>> 16 & 255) * w2;
                sb += (p >>> 24) * w2;
                sw += w2;
            }
        if (sw == 0) { sr = sg = sb = 255; sw = 1; }
        int code = Math.max(0, Math.min(15, eBest - 2 * (best / LEVEL_ONE) + 8)), h = sw / 2;
        int dr = (sr + h) / sw, dg = (sg + h) / sw, db = (sb + h) / sw;
        int ar = 0, ag = 0, ab = 0, aw = 0; // soft edge: half the hue from every lit neighbour (gain 1/2, bounded)
        for (int i = 0; i < 6; i++) {
            if (wn[i] + step <= 0) continue;
            int p = pn[i], w2 = HUE_WEIGHT[Math.min(en[i], 37)];
            ar += (p >>> 8 & 255) * w2;
            ag += (p >>> 16 & 255) * w2;
            ab += (p >>> 24) * w2;
            aw += w2;
        }
        if (aw != 0) {
            int ah = aw / 2;
            dr = (dr + (ar + ah) / aw + 1) / 2;
            dg = (dg + (ag + ah) / aw + 1) / 2;
            db = (db + (ab + ah) / aw + 1) / 2;
        }
        return light(best, dr, dg, db, code);
    }

    /** hue of an emitter colour (linear 0..1, any scale): max channel 255, others rounded */
    public static int[] hue(float r, float g, float b) {
        float m = Math.max(r, Math.max(g, b));
        if (m <= 0) return new int[]{255, 255, 255};
        return new int[]{Math.round(r / m * 255f), Math.round(g / m * 255f), Math.round(b / m * 255f)};
    }
}
