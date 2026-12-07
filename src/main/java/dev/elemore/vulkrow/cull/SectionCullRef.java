package dev.elemore.vulkrow.cull;

/**
 * the CPU reference of {@code section_cull.comp} (double precision), used by sectionCullReplay as the oracle
 * of the GPU verdicts, and the place the conservative rule is written down once:
 * <p><b>Rule.</b> A record is left out of a frame only when (a) its box lies outside one of the four side planes of THIS
 * frame's view (widened by the pixel margin), or (a2, slice 3) its facing bucket's planes all lie on their back side of THIS
 * frame's camera (the pipeline culls back faces), or (a3, slice 3) THIS frame's projected box rectangle covers no pixel
 * centre (+ 1/16 px + the pixel margin; no sample can exist), or (a4, slice 4) THIS frame's horizon table (built from this frame's
 * camera and occluder flags, {@link HorizonTable}) holds, in every azimuth bin the box reaches, an occluder nearer than the box
 * whose elevation interval contains the box's, or (b) THIS frame's depth, as reduced into the Hi-Z pyramid after the pass-1
 * draws, lies nearer than the box's nearest point (minus slack) over every pixel centre the box can cover. The previous
 * frame's pyramid only decides which records wait for the retest (pass 2) instead of drawing in pass 1, so a camera cut,
 * a teleport or a stale pyramid costs time, never pixels (no pop, no one-frame-late hole). Anything the tests cannot
 * judge (a box crossing the camera plane or the near plane, no pixel centre, no level small enough, pass 1's rectangle
 * leaving the old screen) is kept.
 * <p><b>Borderline.</b> Float rounding on the GPU may decide a comparison that is within a hair the other way. Each test
 * runs twice, once biased towards keeping and once towards culling ({@link #BIAS_BLOCKS}, {@link #BIAS_PX},
 * {@link #BIAS_DEPTH}); when the two disagree the record is borderline and either GPU verdict is accepted.
 */
public final class SectionCullRef {
    public static final int CULLED_FRUSTUM = 0, DRAWN_P1 = 1, FLAGGED = 2, DRAWN_P2 = 3, CULLED_HIZ = 4, EMPTY = 5, CULLED_FACING = 6, CULLED_SCREEN = 7,
            CULLED_HORIZON = 8;
    public static final String[] NAMES = {"frustum", "drawn1", "flagged", "drawn2", "hiz", "empty", "facing", "screen", "horizon"};
    static final double BIAS_BLOCKS = 1e-3, BIAS_PX = 2e-3, BIAS_DEPTH = 2e-6;

    private SectionCullRef() {}

    /** the Hi-Z pyramid as hiz_reduce.comp builds it (level 0 = 2x2 of the depth, odd tails folded into the last texel) */
    public static final class Pyramid {
        public final int srcW, srcH, w0, h0, levels;
        public final boolean reversed;
        public final float[][] lv;

        public Pyramid(float[] depth, int w, int h, boolean reversed) {
            this.srcW = w;
            this.srcH = h;
            this.reversed = reversed;
            this.w0 = Math.max(1, (w + 1) >> 1);
            this.h0 = Math.max(1, (h + 1) >> 1);
            this.levels = Math.min(16, 32 - Integer.numberOfLeadingZeros(Math.max(this.w0, this.h0)));
            this.lv = new float[this.levels][];
            float[] src = depth;
            int sw = w, sh = h;
            for (int k = 0; k < this.levels; k++) {
                int dw = Math.max(1, this.w0 >> k), dh = Math.max(1, this.h0 >> k);
                float[] dst = new float[dw * dh];
                for (int y = 0; y < dh; y++)
                    for (int x = 0; x < dw; x++) {
                        int lx = 2 * x, ly = 2 * y, hx = Math.min(lx + 1, sw - 1), hy = Math.min(ly + 1, sh - 1);
                        if ((sw & 1) != 0 && x == dw - 1) hx = sw - 1;
                        if ((sh & 1) != 0 && y == dh - 1) hy = sh - 1;
                        float d = src[Math.min(ly, sh - 1) * sw + Math.min(lx, sw - 1)];
                        for (int yy = ly; yy <= hy; yy++)
                            for (int xx = lx; xx <= hx; xx++) d = farther(d, src[yy * sw + xx]);
                        dst[y * dw + x] = d;
                    }
                this.lv[k] = dst;
                src = dst;
                sw = dw;
                sh = dh;
            }
        }

        float farther(float a, float b) {
            return this.reversed ? Math.min(a, b) : Math.max(a, b);
        }

        public float texel(int level, int x, int y) {
            int dw = Math.max(1, this.w0 >> level);
            return this.lv[level][y * dw + x];
        }
    }

    /** one record's verdict and whether float rounding could flip it */
    public static final class Verdict {
        public int code;
        public boolean borderline;
    }

    static double[] box(CullView v, int sx, int sy, int sz, int packed, double grow) {
        double[] b = new double[6];
        int[] sec = {sx - v.camSecX, sy - v.camSecY, sz - v.camSecZ};
        double[] frac = {v.camFracX, v.camFracY, v.camFracZ};
        double m = CullView.BOX_PAD + v.marginBlocks + grow;
        for (int a = 0; a < 3; a++) {
            b[a] = sec[a] * 16 + SectionRecords.corner(packed, a, false) - frac[a] - m;
            b[3 + a] = sec[a] * 16 + SectionRecords.corner(packed, a, true) - frac[a] + m;
        }
        return b;
    }

    static double[] mul(float[] m, double x, double y, double z) {
        double[] c = new double[4];
        for (int r = 0; r < 4; r++) c[r] = m[r] * x + m[4 + r] * y + m[8 + r] * z + m[12 + r];
        return c;
    }

    /** frustum: true when the box is outside a side plane; px = extra pixel margin (bias) */
    static boolean outsideFrustum(CullView v, double[] b, double px) {
        double[] lo = {b[0], b[1], b[2]}, hi = {b[3], b[4], b[5]};
        if (v.mutateCenter) for (int a = 0; a < 3; a++) lo[a] = hi[a] = 0.5 * (lo[a] + hi[a]);
        float[] m = v.mvp;
        double[] k = {1 + 2 * (v.marginPx + px) / Math.max(v.vpW, 1), 1 + 2 * (v.marginPx + px) / Math.max(v.vpH, 1)};
        for (int i = 0; i < 4; i++) {
            int r = i >> 1;
            double sgn = ((i & 1) == 0 ? 1 : -1) / k[r];
            double[] pl = new double[4];
            for (int c = 0; c < 4; c++) pl[c] = m[c * 4 + 3] + sgn * m[c * 4 + r];
            double d = pl[3];
            for (int a = 0; a < 3; a++) d += pl[a] * (pl[a] > 0 ? hi[a] : lo[a]);
            if (d < 0) return true;
        }
        return false;
    }

    /**
     * slice 3, facingCulled of the shader: facing f (QuadFacing ordinal 0..5) is front-facing only from the + (resp. -) side of
     * its planes, all inside the camera-relative box; bias > 0 keeps (box already grown by the caller's bias)
     */
    static boolean facingCulled(double[] b, int f) {
        boolean keep = switch (f) {
            case 0 -> b[0] <= 0;
            case 1 -> b[3] > 0;
            case 2 -> b[1] <= 0;
            case 3 -> b[4] > 0;
            case 4 -> b[2] <= 0;
            default -> b[5] > 0;
        };
        return !keep;
    }

    /** slice 3, screenEmpty of the shader: no pixel centre inside the projected rectangle (+ 1/16 px + marginPx + px) */
    static boolean screenEmpty(CullView v, double[] b, double px) {
        double mnx = 1e30, mny = 1e30, mxx = -1e30, mxy = -1e30;
        for (int k = 0; k < 8; k++) {
            double[] c = mul(v.mvp, (k & 1) != 0 ? b[3] : b[0], (k & 2) != 0 ? b[4] : b[1], (k & 4) != 0 ? b[5] : b[2]);
            if (c[3] <= 1e-3) return false;
            double sx = v.vpX + (c[0] / c[3] * 0.5 + 0.5) * v.vpW, sy = v.vpY + (c[1] / c[3] * 0.5 + 0.5) * v.vpH;
            mnx = Math.min(mnx, sx);
            mny = Math.min(mny, sy);
            mxx = Math.max(mxx, sx);
            mxy = Math.max(mxy, sy);
        }
        double m = 0.0625 + v.marginPx + px;
        return Math.floor(mxx + m - 0.5) < Math.ceil(mnx - m - 0.5) || Math.floor(mxy + m - 0.5) < Math.ceil(mny - m - 0.5);
    }

    /**
     * slice 4, horizonHidden of the shader on a camera-relative box {@code b} and a table ({@link HorizonTable#keys}); the
     * caller's bias is already in the box (grown = keep side). Also the terrain_cull.comp rule, in double.
     */
    static boolean horizonHidden(double[] b, int[] keys) {
        double lx = b[0], ly = b[1], lz = b[2], hx = b[3], hy = b[4], hz = b[5];
        if (lx <= 0 && hx >= 0 && lz <= 0 && hz >= 0) return false;
        double dmin = HorizonTable.nearDist(lx, hx, lz, hz), dmax = HorizonTable.farDist(lx, hx, lz, hz);
        int ring = (int) Math.floor(dmin / HorizonTable.RING_BLOCKS) - 1;
        if (ring < 0) return false;
        ring = Math.min(ring, HorizonTable.RINGS - 1);
        double aMax = Math.atan2(hy, hy >= 0 ? dmin : dmax), aMin = Math.atan2(ly, ly >= 0 ? dmax : dmin);
        double qMax = Math.ceil((aMax / Math.PI + 0.5) * 65535.0) + 1, qMin = Math.floor((aMin / Math.PI + 0.5) * 65535.0) - 1;
        double s0 = HorizonTable.spanLo(lx, hx, lz, hz), s1 = HorizonTable.spanHi(lx, hx, lz, hz);
        int b0 = (int) Math.floor((s0 - 1e-3) / HorizonTable.BIN_W), b1 = (int) Math.floor((s1 + 1e-3) / HorizonTable.BIN_W);
        if (b1 - b0 >= 64) return false;
        for (int bin = b0; bin <= b1; bin++) {
            int key = keys[ring * HorizonTable.BINS + Math.floorMod(bin, HorizonTable.BINS)];
            double qH = key >>> 16, qL = 65535 - (key & 0xFFFF);
            if (!(qMin >= qL && qMax <= qH)) return false;
        }
        return true;
    }

    /**
     * slice 4, SHADOW views: orthoOutside of the shader (the legacy light-box test, x, y in -1..1, z in 0..1) on the box of
     * the legacy arithmetic (frame origin = the view's camera section; SectionCull's F_ORTHO); grow = bias (blocks)
     */
    static boolean orthoOutside(CullView v, int sx, int sy, int sz, int packed, double grow) {
        double[] b = box(v, sx, sy, sz, packed, grow);
        if (SectionRecords.keep(packed)) { // the compressed vertex format's whole range (-12..20: CullBounds' absent / overflow box)
            int[] sec = {sx - v.camSecX, sy - v.camSecY, sz - v.camSecZ};
            double[] frac = {v.camFracX, v.camFracY, v.camFracZ};
            double m = CullView.BOX_PAD + v.marginBlocks + grow;
            for (int a = 0; a < 3; a++) {
                b[a] = sec[a] * 16 - 12 - frac[a] - m;
                b[3 + a] = sec[a] * 16 + 20 - frac[a] + m;
            }
        }
        double[] c = {0.5 * (b[0] + b[3]), 0.5 * (b[1] + b[4]), 0.5 * (b[2] + b[5])}, e = {0.5 * (b[3] - b[0]), 0.5 * (b[4] - b[1]), 0.5 * (b[5] - b[2])};
        float[] m = v.mvp;
        for (int r = 0; r < 3; r++) {
            double cc = m[12 + r], ee = 0;
            for (int a = 0; a < 3; a++) {
                cc += m[a * 4 + r] * c[a];
                ee += Math.abs(m[a * 4 + r]) * e[a];
            }
            double lb = r == 2 ? 0 : -1;
            if (cc + ee < lb || cc - ee > 1) return true;
        }
        return false;
    }

    /** hizOccluded of the shader: m, shift (box + shift), needInside; px / dz = pixel margin and depth slack bias */
    static boolean hizOccluded(CullView v, Pyramid p, double[] b, float[] m, double shX, double shY, double shZ, boolean needInside, double px, double dz) {
        boolean rev = v.reversed();
        if (p.reversed != rev) return false; // SectionCull.writeParams: a pyramid of the other convention never culls
        double mnx = 1e30, mny = 1e30, mxx = -1e30, mxy = -1e30, zn = rev ? -1e30 : 1e30;
        for (int k = 0; k < 8; k++) {
            double x = ((k & 1) != 0 ? b[3] : b[0]) + shX, y = ((k & 2) != 0 ? b[4] : b[1]) + shY, z = ((k & 4) != 0 ? b[5] : b[2]) + shZ;
            double[] c = mul(m, x, y, z);
            if (c[3] <= 1e-3) return false;
            double nx = c[0] / c[3], ny = c[1] / c[3], nz = c[2] / c[3];
            double sx = v.vpX + (nx * 0.5 + 0.5) * v.vpW, sy = v.vpY + (ny * 0.5 + 0.5) * v.vpH;
            mnx = Math.min(mnx, sx);
            mny = Math.min(mny, sy);
            mxx = Math.max(mxx, sx);
            mxy = Math.max(mxy, sy);
            zn = rev ? Math.max(zn, nz) : Math.min(zn, nz);
        }
        if (rev ? zn >= 1 : zn <= 0) return false;
        double marg = CullView.HIZ_MARGIN_PX + v.marginPx + px;
        int sw = v.depthW, sh = v.depthH;
        int p0x = (int) Math.ceil(clamp(mnx) - 0.5 - marg), p0y = (int) Math.ceil(clamp(mny) - 0.5 - marg);
        int p1x = (int) Math.floor(clamp(mxx) - 0.5 + marg), p1y = (int) Math.floor(clamp(mxy) - 0.5 + marg);
        if (needInside && (p0x < 0 || p0y < 0 || p1x >= sw || p1y >= sh)) return false;
        p0x = Math.max(p0x, 0);
        p0y = Math.max(p0y, 0);
        p1x = Math.min(p1x, sw - 1);
        p1y = Math.min(p1y, sh - 1);
        if (p0x > p1x || p0y > p1y) return false;
        int L = 0;
        while (L < p.levels && ((p1x >> (L + 1)) - (p0x >> (L + 1)) > 1 || (p1y >> (L + 1)) - (p0y >> (L + 1)) > 1)) L++;
        if (L >= p.levels) return false;
        int lw = Math.max(1, p.w0 >> L), lh = Math.max(1, p.h0 >> L);
        int t0x = Math.min(p0x >> (L + 1), lw - 1), t0y = Math.min(p0y >> (L + 1), lh - 1), t1x = Math.min(p1x >> (L + 1), lw - 1), t1y = Math.min(p1y >> (L + 1), lh - 1);
        double far = rev ? 1e30 : -1e30;
        for (int y = t0y; y <= t1y; y++)
            for (int x = t0x; x <= t1x; x++) {
                double d = p.texel(L, x, y);
                far = rev ? Math.min(far, d) : Math.max(far, d);
            }
        double s = v.slackAbs() + v.slackRel() * Math.abs(zn) + dz;
        return rev ? zn + s < far : zn - s > far;
    }

    static double clamp(double v) {
        return Math.max(-1e6, Math.min(1e6, v));
    }

    /**
     * Pass 1 of one record: CULLED_FRUSTUM, DRAWN_P1, FLAGGED or EMPTY. {@code prev} = the pyramid pass 1 reads (null or
     * !view.prevValid = no Hi-Z this pass).
     */
    public static void pass1(CullView v, Pyramid prev, int sx, int sy, int sz, int packed, Verdict out) {
        pass1(v, prev, sx, sy, sz, packed, SectionRecords.NO_FACING, out);
    }

    /** slice 3: pass 1 of a record with a facing code (SectionRecords.facingCode); adds CULLED_FACING and CULLED_SCREEN */
    public static void pass1(CullView v, Pyramid prev, int sx, int sy, int sz, int packed, int facing, Verdict out) {
        pass1(v, prev, null, sx, sy, sz, packed, facing, out);
    }

    /** slice 4: with this frame's horizon table ({@code horizon} = HorizonTable.keys; null = no horizon test) */
    public static void pass1(CullView v, Pyramid prev, int[] horizon, int sx, int sy, int sz, int packed, int facing, Verdict out) {
        if (SectionRecords.empty(packed)) {
            out.code = EMPTY;
            out.borderline = false;
            return;
        }
        if (v.kind == CullView.Kind.SHADOW) { // slice 4: the light box only (KEEP: the format's whole range, as the legacy cmdBox)
            boolean f = (v.techniques & CullView.T_FRUSTUM) != 0;
            boolean keep = !(f && orthoOutside(v, sx, sy, sz, packed, BIAS_BLOCKS)), cull = f && orthoOutside(v, sx, sy, sz, packed, -BIAS_BLOCKS);
            out.code = f && orthoOutside(v, sx, sy, sz, packed, 0) ? CULLED_FRUSTUM : DRAWN_P1;
            out.borderline = keep && cull; // the grown box kept, the shrunk one culled
            return;
        }
        if (SectionRecords.keep(packed)) { // slice 2: no usable box (CullBounds absent / overflow): never culled
            out.code = DRAWN_P1;
            out.borderline = false;
            return;
        }
        int keep = pass1Biased(v, prev, horizon, sx, sy, sz, packed, facing, +1), cull = pass1Biased(v, prev, horizon, sx, sy, sz, packed, facing, -1),
                mid = pass1Biased(v, prev, horizon, sx, sy, sz, packed, facing, 0);
        out.code = mid;
        out.borderline = keep != cull;
    }

    private static int pass1Biased(CullView v, Pyramid prev, int[] horizon, int sx, int sy, int sz, int packed, int facing, int bias) {
        double[] b = box(v, sx, sy, sz, packed, bias * BIAS_BLOCKS);
        if ((v.techniques & CullView.T_FACING) != 0 && v.marginBlocks <= 0 && facing >= 1 && facing <= 6 && facingCulled(b, facing - 1)) return CULLED_FACING;
        if ((v.techniques & CullView.T_FRUSTUM) != 0 && outsideFrustum(v, b, bias * BIAS_PX)) return CULLED_FRUSTUM;
        if ((v.techniques & CullView.T_SCREEN) != 0 && screenEmpty(v, b, bias * BIAS_PX)) return CULLED_SCREEN;
        if ((v.techniques & CullView.T_HORIZON) != 0 && v.marginBlocks <= 0 && horizon != null && horizonHidden(b, horizon)) return CULLED_HORIZON;
        if ((v.techniques & CullView.T_HIZ) != 0 && v.prevValid && prev != null
                && hizOccluded(v, prev, b, v.prevMvp, v.prevShiftX, v.prevShiftY, v.prevShiftZ, true, bias * BIAS_PX, bias * BIAS_DEPTH)) return FLAGGED;
        return DRAWN_P1;
    }

    /** pass 2 of a FLAGGED record against this frame's pyramid: DRAWN_P2 or CULLED_HIZ; other codes pass through */
    public static void pass2(CullView v, Pyramid cur, int sx, int sy, int sz, int packed, Verdict inOut) {
        if (inOut.code != FLAGGED) return;
        boolean keep = !hizOccluded(v, cur, box(v, sx, sy, sz, packed, BIAS_BLOCKS), v.mvp, 0, 0, 0, false, BIAS_PX, BIAS_DEPTH);
        boolean cull = hizOccluded(v, cur, box(v, sx, sy, sz, packed, -BIAS_BLOCKS), v.mvp, 0, 0, 0, false, -BIAS_PX, -BIAS_DEPTH);
        boolean mid = hizOccluded(v, cur, box(v, sx, sy, sz, packed, 0), v.mvp, 0, 0, 0, false, 0, 0);
        inOut.code = mid ? CULLED_HIZ : DRAWN_P2;
        inOut.borderline |= keep && cull; // monotone disagreement only (a non-monotone pair is a real mismatch)
    }
}
