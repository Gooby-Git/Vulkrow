package dev.elemore.vulkrow.shaderpack.runtime;

/**
 * which terrain sections the pack shadow pass draws, decided as Iris 1.21.1 decides it
 * (ShadowRenderer.createShadowFrustum with its BoxCuller / AdvancedShadowCullingFrustum / SafeZoneCullingFrustum, read at
 * reference/Iris 12ea3bf and re-implemented; Iris is LGPL-3.0 like Vulkrow). Pure logic, tested offline (IrisSpecTest).
 * <p>Mode table (flag = {@code shadow.culling}, mul = {@code shadowDistanceRenderMul}, default -1):
 * <ul>
 *   <li>DISTANCE ({@code false}, or unset while the shadow program has a geometry stage = Iris' "voxelization"): a box of
 *       half extent shadowDistance x mul around the camera; none at all when that is <= 0 or beyond the render distance.</li>
 *   <li>ADVANCED ({@code true}, or unset): the camera's view frustum extruded towards the light (the planes facing the light
 *       plus edge planes along the light direction: only casters that can shadow something visible), AND a box of
 *       shadowDistance x mul, or the user's shadow render distance (Iris default 32 chunks) when mul < 0; no box once that
 *       reaches the render distance. A box of 0 is a box of 0 (Iris logs "no shadows rendered" then still builds this).</li>
 *   <li>SAFE_ZONE ({@code reversed}, mul < 0 counts as 1): outside shadowDistance x mul = culled; inside voxelDistance x mul
 *       = always drawn; between, the extruded frustum decides.</li>
 * </ul>
 * Not from the shadow camera: Iris never tests the shadow ortho box (packs distort shadow space, and voxelising packs need
 * the casters whatever the raster does). Sections are tested as their 16^3 box grown by 1.125 per side (Iris'
 * SECTION_HALF_SIZE 9.125) against camera-relative planes, and must lie within the
 * render distance as a cylinder (a circular render distance, which Iris' shadow graph search keeps: horizontal
 * distance of the box's nearest point and its vertical distance both under renderDistance x 16).
 */
public final class ShadowCull {

    public enum Mode { NONE, DISTANCE, ADVANCED, SAFE_ZONE }

    /** Iris AdvancedShadowCullingFrustum.SECTION_HALF_SIZE: 8 + 1 (model extent) + 0.125 */
    public static final double SECTION_HALF = 9.125;
    /** Iris IrisVideoSettings.shadowDistance default (maxShadowRenderDistance=32 in iris.properties) */
    public static final int DEFAULT_USER_SHADOW_CHUNKS = 32;

    public final Mode mode;
    /** BoxCuller half extent: DISTANCE box, ADVANCED box, SAFE_ZONE voxel box; < 0 = none */
    public final double box;
    /** SAFE_ZONE distance box half extent */
    public final double distanceBox;
    /** render distance in blocks (cylinder) */
    public final double renderDistance;
    private final double[][] planes; // {a, b, c, w}: inside when a x + b y + c z + w >= 0 (camera-relative)

    private ShadowCull(Mode mode, double box, double distanceBox, double renderDistance, double[][] planes) {
        this.mode = mode;
        this.box = box;
        this.distanceBox = distanceBox;
        this.renderDistance = renderDistance;
        this.planes = planes;
    }

    public int planeCount() {
        return planes == null ? 0 : planes.length;
    }

    /**
     * @param culling        the pack's {@code shadow.culling} value (null = unset)
     * @param shadowGeometry the shadow program has a geometry stage (Iris packHasVoxelization)
     * @param halfPlane      shadowDistance
     * @param voxelDistance  voxelDistance (0 when unset)
     * @param renderMul      shadowDistanceRenderMul (-1 when unset), or that times entityShadowDistanceMul for entities
     * @param userChunks     the user's shadow render distance in chunks (Iris video setting)
     * @param renderDistanceBlocks the effective render distance x 16
     * @param projView       gbufferProjection x gbufferModelView (column-major, GL clip space), camera-relative
     * @param lightDir       world direction towards the shadow light (sun by day, moon by night)
     */
    public static ShadowCull of(String culling, boolean shadowGeometry, double halfPlane, double voxelDistance, double renderMul,
                                int userChunks, double renderDistanceBlocks, double[] projView, double[] lightDir) {
        // the decision is Iris's own createShadowFrustum (iris/shadows/ShadowRenderer); this class keeps the
        // section test (Vulkrow's re-implementation of BoxCuller / Advanced / SafeZone frustum tests)
        var fr = dev.elemore.vulkrow.shaderpack.iris.shadows.ShadowRenderer.createShadowFrustum(
                dev.elemore.vulkrow.shaderpack.iris.shadows.ShadowRenderer.cullingState(culling), shadowGeometry, (float) halfPlane,
                (float) voxelDistance, (float) renderMul, (int) Math.round(renderDistanceBlocks / 16.0), userChunks);
        return switch (fr.kind()) {
            case NON_CULLING -> new ShadowCull(Mode.NONE, -1, -1, renderDistanceBlocks, null);
            case BOX -> new ShadowCull(Mode.DISTANCE, fr.box(), -1, renderDistanceBlocks, null);
            case ADVANCED -> new ShadowCull(Mode.ADVANCED, fr.box(), -1, renderDistanceBlocks, extrudedPlanes(projView, lightDir));
            case SAFE_ZONE -> new ShadowCull(Mode.SAFE_ZONE, fr.box(), fr.distanceBox(), renderDistanceBlocks, extrudedPlanes(projView, lightDir));
        };
    }

    /** a section by its camera-relative centre */
    public boolean keepSection(double cx, double cy, double cz) {
        double h = SECTION_HALF;
        if (!inRenderDistance(cx - 8, cy - 8, cz - 8, cx + 8, cy + 8, cz + 8))
            return false;
        return keep(cx - h, cy - h, cz - h, cx + h, cy + h, cz + h);
    }

    /** a camera-relative box (no render-distance cylinder) */
    public boolean keep(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        switch (mode) {
            case NONE:
                return true;
            case DISTANCE:
                return !outside(box, minX, minY, minZ, maxX, maxY, maxZ);
            case ADVANCED:
                if (box >= 0 && outside(box, minX, minY, minZ, maxX, maxY, maxZ))
                    return false;
                return frustum(minX, minY, minZ, maxX, maxY, maxZ);
            default: // SAFE_ZONE
                if (outside(distanceBox, minX, minY, minZ, maxX, maxY, maxZ))
                    return false;
                if (box >= 0 && !outside(box, minX, minY, minZ, maxX, maxY, maxZ))
                    return true;
                return frustum(minX, minY, minZ, maxX, maxY, maxZ);
        }
    }

    boolean inRenderDistance(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        double dx = nearestToZero(minX, maxX), dy = nearestToZero(minY, maxY), dz = nearestToZero(minZ, maxZ);
        double r = renderDistance;
        return dx * dx + dz * dz < r * r && Math.abs(dy) < r;
    }

    private static double nearestToZero(double lo, double hi) {
        return lo > 0 ? lo : hi < 0 ? hi : 0;
    }

    static boolean outside(double d, double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        return maxX < -d || minX > d || maxY < -d || minY > d || maxZ < -d || minZ > d;
    }

    /** not OUTSIDE any plane: the box's corner furthest along each plane normal must be on the inner side */
    boolean frustum(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        for (double[] p : planes) {
            double x = p[0] < 0 ? minX : maxX, y = p[1] < 0 ? minY : maxY, z = p[2] < 0 ? minZ : maxZ;
            if (p[0] * x + p[1] * y + p[2] * z < -p[3])
                return false;
        }
        return true;
    }

    // ------------------------------------------------------------------------------------------- extruded frustum

    /**
     * The six clip planes of {@code projView} (row3 -/+ row0, row3 -/+ row1, row3 -/+ row2 in Iris' order: -x, +x, -y, +y,
     * far, near, each normalised as a 4-vector), keep those whose normal points towards the light ("back" planes, dot >= 0),
     * then for every back plane and each of its four neighbours that is not a back plane, the plane through their common
     * edge that contains the light direction (normal = cross(cross(nBack, nFront), light)).
     */
    static double[][] extrudedPlanes(double[] m, double[] light) {
        double[] l = norm3(light);
        double[][] base = new double[6][];
        double[][] signs = {{-1, 0, 0}, {1, 0, 0}, {0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}};
        for (int i = 0; i < 6; i++) {
            double[] p = new double[4];
            for (int k = 0; k < 4; k++) // (transpose(M) * (s, 1))[k] = sum_j M[j][k] s_j  -> column-major m[k*4 + j]
                p[k] = m[k * 4 + 3] + signs[i][0] * m[k * 4] + signs[i][1] * m[k * 4 + 1] + signs[i][2] * m[k * 4 + 2];
            double len = Math.sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2] + p[3] * p[3]);
            for (int k = 0; k < 4; k++)
                p[k] /= len;
            base[i] = p;
        }
        boolean[] back = new boolean[6];
        java.util.List<double[]> out = new java.util.ArrayList<>(13);
        for (int i = 0; i < 6; i++) {
            double dot = base[i][0] * l[0] + base[i][1] * l[1] + base[i][2] * l[2];
            back[i] = dot > 0;
            if (dot >= 0)
                out.add(base[i]);
        }
        for (int i = 0; i < 6; i++) {
            if (!back[i])
                continue;
            for (int n : neighbours(i))
                if (!back[n])
                    out.add(edgePlane(base[i], base[n], l));
        }
        return out.toArray(new double[0][]);
    }

    /** the four planes sharing an edge with plane i: the two other axis pairs */
    static int[] neighbours(int i) {
        return switch (i >>> 1) {
            case 0 -> new int[]{2, 3, 4, 5};
            case 1 -> new int[]{0, 1, 4, 5};
            default -> new int[]{0, 1, 2, 3};
        };
    }

    static double[] edgePlane(double[] backP, double[] frontP, double[] l) {
        double[] nb = {backP[0], backP[1], backP[2]}, nf = {frontP[0], frontP[1], frontP[2]};
        double[] dir = cross(nb, nf);
        double[] n = cross(dir, l);
        // a point on both planes: (cross(dir, nb) * -wf + cross(nf, dir) * -wb) / |dir|^2
        double[] a = cross(dir, nb), b = cross(nf, dir);
        double len2 = dir[0] * dir[0] + dir[1] * dir[1] + dir[2] * dir[2];
        double[] pt = new double[3];
        for (int k = 0; k < 3; k++)
            pt[k] = (a[k] * -frontP[3] + b[k] * -backP[3]) / len2;
        double d = n[0] * pt[0] + n[1] * pt[1] + n[2] * pt[2];
        return new double[]{n[0], n[1], n[2], -d};
    }

    private static double[] cross(double[] a, double[] b) {
        return new double[]{a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]};
    }

    private static double[] norm3(double[] v) {
        double len = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
        return len == 0 ? new double[]{0, 1, 0} : new double[]{v[0] / len, v[1] / len, v[2] / len};
    }
}
