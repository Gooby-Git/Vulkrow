package dev.elemore.vulkrow.cull;

import net.vulkanmod.render.chunk.cull.SectionCullData;
import net.vulkanmod.render.chunk.cull.TerrainCull;
import org.lwjgl.system.MemoryUtil;

/**
 * the horizon table of the graph cull, built on the CPU each frame from {@link SectionCullData}'s
 * occluder flags (the legacy cull built the same table on the GPU: terrain_cull.comp HORIZON_BUILD + HORIZON_PREFIX; this is
 * that algorithm in double precision, with the same layout and the same inward margins). {@code section_cull.comp}
 * {@code horizonHidden} (binding 7) and {@link SectionCullRef#horizonHidden} read it.
 *
 * <p><b>Layout.</b> {@link #BINS} azimuth bins x {@link #RINGS} distance rings of {@link #RING_BLOCKS} blocks, one uint per
 * (ring, bin): an occluder elevation interval key {@code qHigh << 16 | 65535 - qLow} (angles quantised over [-pi/2, pi/2] to
 * 0..65535, 0 = no occluder). After the prefix pass ring r holds the best (highest top, then lowest bottom) interval of every
 * occluder column whose FAR horizontal distance is at most (r + 1) x 16 blocks.
 *
 * <p><b>Why it is conservative.</b> An occluder is a vertical run of grid sections that are compiled and OPAQUE
 * (SectionCullData F_OPAQUE: no two distinct faces connected through non-opaque blocks, so a straight segment entering one
 * face and leaving another crosses an opaque block), in a column at least two sections from the camera's column. For a bin
 * lying wholly inside the column's azimuth span and an elevation inside the run's key, a ray from the camera crosses the
 * column's footprint at horizontal distances in [dn, df] and stays inside the run's height range [Y0 + 1/16, Y1 - 1/16]
 * there (the key is the elevation range valid at BOTH dn and df, shrunk by 1e-4 rad and quantised inward), so it crosses an
 * opaque section before reaching anything whose nearest horizontal distance is >= df. The test side
 * ({@code horizonHidden}) widens the box's elevation range by one quantum each way and its azimuth range by 1e-3 rad.
 * Same assumption as the legacy technique: the occluder sections' geometry is drawn this frame (they are in the arena).
 * The radius is TerrainCull.HORIZON_RADIUS (12 sections: 625 columns).
 */
public final class HorizonTable {
    public static final int BINS = TerrainCull.BINS, RINGS = TerrainCull.RINGS, HB_MAX = TerrainCull.HB_MAX;
    public static final double RING_BLOCKS = 16.0, BIN_W = 2 * Math.PI / BINS;
    public static final int RADIUS = TerrainCull.HORIZON_RADIUS;
    /** bytes of one table on the device */
    public static final long BYTES = (long) BINS * RINGS * 4;

    /** this frame's table (prefix applied); the GPU copy is {@link #store} */
    public final int[] keys = new int[BINS * RINGS];
    /** occluder runs emitted by the last {@link #build} (tests: the scene has occluders) */
    public int runs;
    /** atan2 of every column corner of the last build ((2R + 2)^2 grid points, shared by the four columns around each) */
    private final double[] corner = new double[(2 * RADIUS + 2) * (2 * RADIUS + 2)];

    /**
     * The table for the camera of {@code v} (camSec + camFrac; any convention: the horizon is a world-space test) over
     * {@code data}'s grid. Host only, no allocation.
     */
    public void build(SectionCullData data, CullView v) {
        build(data, v, false);
    }

    /**
     * {@code exactSpans}: each column's azimuth span from five atan2 around its own centre (terrain_cull.comp azimuthSpan, the
     * test reference); false (the game): from the shared corner angles, unwrapped against the column's first corner (the span
     * is below pi, so any corner unwraps it; the result can differ from the centre form only by rounding or a whole turn, which
     * the 1e-3 rad inward margin and the floorMod bin index absorb). ~4x fewer atan2 per frame.
     */
    void build(SectionCullData data, CullView v, boolean exactSpans) {
        java.util.Arrays.fill(this.keys, 0);
        this.runs = 0;
        // an occluder slot: compiled + opaque and still holding that column (terrain_cull.comp HORIZON_BUILD's check)
        int R = RADIUS, W = data.width, H = data.height, G = 2 * R + 2;
        if (!exactSpans)
            for (int j = 0; j < G; j++)
                for (int i = 0; i < G; i++) this.corner[j * G + i] = Math.atan2((j - R) * 16 - (double) v.camFracZ, (i - R) * 16 - (double) v.camFracX);
        for (int dz = -R; dz <= R; dz++)
            for (int dx = -R; dx <= R; dx++) {
                if (Math.abs(dx) <= 1 && Math.abs(dz) <= 1) continue; // the camera's column and its neighbours are never occluders
                int sx = v.camSecX + dx, sz = v.camSecZ + dz;
                double x0 = dx * 16 - (double) v.camFracX, z0 = dz * 16 - (double) v.camFracZ, x1 = x0 + 16, z1 = z0 + 16;
                double dn = nearDist(x0, x1, z0, z1), df = farDist(x0, x1, z0, z1);
                int ring = Math.max((int) Math.ceil(df / RING_BLOCKS) - 1, 0);
                double s0, s1;
                if (exactSpans) {
                    s0 = spanLo(x0, x1, z0, z1);
                    s1 = spanHi(x0, x1, z0, z1);
                } else {
                    int c = (dz + R) * G + dx + R;
                    double a0 = this.corner[c], d1 = wrapPi(this.corner[c + 1] - a0), d2 = wrapPi(this.corner[c + G] - a0), d3 = wrapPi(this.corner[c + G + 1] - a0);
                    s0 = a0 + Math.min(0, Math.min(d1, Math.min(d2, d3)));
                    s1 = a0 + Math.max(0, Math.max(d1, Math.max(d2, d3)));
                }
                int bStart = (int) Math.ceil((s0 + 1e-3) / BIN_W), bEnd = (int) Math.floor((s1 - 1e-3) / BIN_W) - 1; // bins wholly inside
                if (dn < 1.0 || ring >= RINGS || bEnd < bStart) continue;
                int runStart = -1, slot0 = data.gridIndex(sx, data.minSecY, sz), xz = (sx & 0xFFF) << 8 | (sz & 0xFFF) << 20;
                for (int y = 0; y <= H; y++) {
                    int f = y < H ? data.word(slot0 + y * W, 0) : 0; // gridIndex: + width per section of y
                    boolean op = (f & 3) == 3 && (f & 0xFFFFFF00) == xz;
                    if (op && runStart < 0) runStart = y;
                    if (!op && runStart >= 0) {
                        emitRun(data.minSecY + runStart, data.minSecY + y, v, dn, df, ring, bStart, bEnd);
                        runStart = -1;
                    }
                }
            }
        for (int b = 0; b < BINS; b++) { // prefix: ring r keeps the best interval of every ring <= r
            int run = 0;
            for (int r = 0; r < RINGS; r++) {
                int k = this.keys[r * BINS + b];
                if (Integer.compareUnsigned(k, run) > 0) run = k;
                this.keys[r * BINS + b] = run;
            }
        }
    }

    /** opaque run of sections [y0, y1) (absolute section y): its elevation key into the bins inside the column's span */
    private void emitRun(int y0, int y1, CullView v, double dn, double df, int ring, int bStart, int bEnd) {
        double Y0 = (y0 - v.camSecY) * 16 - (double) v.camFracY + 0.0625, Y1 = (y1 - v.camSecY) * 16 - (double) v.camFracY - 0.0625;
        double tHigh = Math.min(Y1 / dn, Y1 / df), tLow = Math.max(Y0 / dn, Y0 / df);
        double aH = Math.atan(tHigh) - 1e-4, aL = Math.atan(tLow) + 1e-4;
        double fH = Math.floor((aH / Math.PI + 0.5) * 65535.0), fL = Math.ceil((aL / Math.PI + 0.5) * 65535.0);
        if (!(tLow < tHigh && fH >= 0 && fL <= 65535 && fL <= fH)) return;
        int key = (int) fH << 16 | (65535 - (int) fL);
        this.runs++;
        int n = Math.min(bEnd - bStart + 1, HB_MAX);
        for (int i = 0; i < n; i++) {
            int at = ring * BINS + Math.floorMod(bStart + i, BINS);
            if (Integer.compareUnsigned(key, this.keys[at]) > 0) this.keys[at] = key;
        }
    }

    /** copies the table to {@code ptr} (host-visible memory of {@link #BYTES}) */
    public void store(long ptr) {
        for (int i = 0; i < this.keys.length; i++) MemoryUtil.memPutInt(ptr + i * 4L, this.keys[i]);
    }

    // geometry shared with SectionCullRef (double precision forms of terrain_cull.comp / section_cull.comp)

    static double nearDist(double x0, double x1, double z0, double z1) {
        double nx = x0 > 0 ? x0 : (x1 < 0 ? -x1 : 0), nz = z0 > 0 ? z0 : (z1 < 0 ? -z1 : 0);
        return Math.sqrt(nx * nx + nz * nz);
    }

    static double farDist(double x0, double x1, double z0, double z1) {
        double fx = Math.max(Math.abs(x0), Math.abs(x1)), fz = Math.max(Math.abs(z0), Math.abs(z1));
        return Math.sqrt(fx * fx + fz * fz);
    }

    static double wrapPi(double a) {
        if (a > Math.PI) a -= 2 * Math.PI;
        if (a < -Math.PI) a += 2 * Math.PI;
        return a;
    }

    static double spanLo(double x0, double x1, double z0, double z1) {
        double ac = Math.atan2(0.5 * (z0 + z1), 0.5 * (x0 + x1));
        return ac + Math.min(Math.min(wrapPi(Math.atan2(z0, x0) - ac), wrapPi(Math.atan2(z0, x1) - ac)), Math.min(wrapPi(Math.atan2(z1, x0) - ac), wrapPi(Math.atan2(z1, x1) - ac)));
    }

    static double spanHi(double x0, double x1, double z0, double z1) {
        double ac = Math.atan2(0.5 * (z0 + z1), 0.5 * (x0 + x1));
        return ac + Math.max(Math.max(wrapPi(Math.atan2(z0, x0) - ac), wrapPi(Math.atan2(z0, x1) - ac)), Math.max(wrapPi(Math.atan2(z1, x0) - ac), wrapPi(Math.atan2(z1, x1) - ac)));
    }
}
