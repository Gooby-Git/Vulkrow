package dev.elemore.vulkrow.shaderpack.runtime;

/**
 * the camera matrices a shader pack sees (gbufferModelView / gbufferProjection and the previous frame's), from the
 * game's world view (rotation only) and world projection. Minecraft-free (offline tests drive it with a bobbing path).
 * <p>
 * Minecraft folds view bobbing, the hurt / death tilt and the nausea warp into the PROJECTION (GameRenderer.renderLevel:
 * {@code projection = perspective * pose}). Iris moves them into gbufferModelView while a pack is on
 * (MixinModelViewBobbing: "applying these effects to the projection matrix causes severe issues with most shaderpacks"),
 * so packs always get a pure perspective. Vulkrow leaves the game's matrices alone and splits the projection here:
 * {@code G = P * M} with P a symmetric perspective and M the pose ({@link #split}); the pack gets
 * gbufferProjection = P with Minecraft's finite GL depth ({@link Mat#glFinite}) and gbufferModelView = M x view. The
 * product is the game's own (same clip x, y, w), so depth the game rasterised reconstructs to the same points.
 * Without this the bobbed G went to packs as is, and glFinite (which needs m[11] == -1) refused it on most walking frames:
 * packs got Vulkrow's infinite zero-to-one matrix on those frames and the finite one on the others (sky flicker).
 */
public final class PackCamera {
    /** this frame's and the previous frame's pack matrices (column-major, GL) */
    final double[] modelView = new double[16], projection = new double[16];
    final double[] prevModelView = new double[16], prevProjection = new double[16];
    /** this frame's game projection G and its pose part M (G = P * M); M = identity when G could not be split */
    final double[] game = new double[16], pose = new double[16];
    /** P (Vulkrow's own depth mapping: infinite, zero-to-one) this frame and last frame: the LOD projections start from it */
    final double[] pure = new double[16], prevPure = new double[16];
    private boolean have;

    /**
     * gbufferModelView as the JOML matrix Iris holds. The game builds the view with Matrix4f.rotation(quat)
     * (under Iris, MixinModelViewBobbing applies the bob translate / rotations first), which JOML flags ORTHONORMAL, so
     * Iris's gbufferModelViewInverse (MatrixUniforms.Inverted: copy.invert()) is invertOrthonormal, the transpose. Rebuilt
     * from 16 floats JOML only detects AFFINE and inverts by cofactors: 1-3 ulp off per element, enough to move
     * hash-based effects of packs that reconstruct world positions (Solas drawStars cells: fract(sin(x) * 43758.5453)).
     * The flag is restored when the matrix is affine with an orthonormal 3x3 (Iris's nausea warp scales: not orthonormal).
     */
    public static org.joml.Matrix4f irisModelView(double[] d) {
        float[] f = new float[16];
        for (int i = 0; i < 16; i++) f[i] = (float) d[i];
        org.joml.Matrix4f m = new org.joml.Matrix4f().set(f);
        if ((m.properties() & org.joml.Matrix4fc.PROPERTY_AFFINE) == 0)
            return m;
        double worst = 0;
        for (int a = 0; a < 3; a++)
            for (int b = a; b < 3; b++) {
                double dot = d[4 * a] * d[4 * b] + d[4 * a + 1] * d[4 * b + 1] + d[4 * a + 2] * d[4 * b + 2];
                worst = Math.max(worst, Math.abs(dot - (a == b ? 1 : 0)));
            }
        return worst <= 1e-5 ? m.assume(m.properties() | org.joml.Matrix4fc.PROPERTY_ORTHONORMAL) : m;
    }

    /** the camera state as named arrays (a draw log stores it; {@link #restore} rebuilds it offline) */
    public java.util.Map<String, double[]> snapshot() {
        java.util.Map<String, double[]> m = new java.util.LinkedHashMap<>();
        m.put("modelView", modelView.clone());
        m.put("projection", projection.clone());
        m.put("prevModelView", prevModelView.clone());
        m.put("prevProjection", prevProjection.clone());
        m.put("game", game.clone());
        m.put("pose", pose.clone());
        m.put("pure", pure.clone());
        m.put("prevPure", prevPure.clone());
        m.put("have", new double[]{have ? 1 : 0});
        return m;
    }

    /** a camera with the state of {@link #snapshot} */
    public static PackCamera restore(java.util.Map<String, double[]> m) {
        PackCamera c = new PackCamera();
        System.arraycopy(m.get("modelView"), 0, c.modelView, 0, 16);
        System.arraycopy(m.get("projection"), 0, c.projection, 0, 16);
        System.arraycopy(m.get("prevModelView"), 0, c.prevModelView, 0, 16);
        System.arraycopy(m.get("prevProjection"), 0, c.prevProjection, 0, 16);
        System.arraycopy(m.get("game"), 0, c.game, 0, 16);
        System.arraycopy(m.get("pose"), 0, c.pose, 0, 16);
        System.arraycopy(m.get("pure"), 0, c.pure, 0, 16);
        System.arraycopy(m.get("prevPure"), 0, c.prevPure, 0, 16);
        c.have = m.get("have")[0] != 0;
        return c;
    }

    /**
     * One frame: {@code view} = the game's rotation-only view, {@code gameProjection} = the projection the game draws the
     * world with, {@code near} / {@code glFar} = Minecraft's planes for the GL projection packs expect.
     */
    void update(double[] view, double[] gameProjection, double near, double glFar) {
        if (have) {
            System.arraycopy(modelView, 0, prevModelView, 0, 16);
            System.arraycopy(projection, 0, prevProjection, 0, 16);
            System.arraycopy(pure, 0, prevPure, 0, 16);
        }
        System.arraycopy(gameProjection, 0, game, 0, 16);
        if (!split(gameProjection, pure, pose)) {
            System.arraycopy(gameProjection, 0, pure, 0, 16);
            System.arraycopy(Mat.identity(), 0, pose, 0, 16);
        }
        System.arraycopy(Mat.mul(pose, view), 0, modelView, 0, 16);
        System.arraycopy(Mat.glFinite(pure, near, glFar), 0, projection, 0, 16);
        if (!have) {
            System.arraycopy(modelView, 0, prevModelView, 0, 16);
            System.arraycopy(projection, 0, prevProjection, 0, 16);
            System.arraycopy(pure, 0, prevPure, 0, 16);
            have = true;
        }
    }

    /**
     * Splits a perspective {@code g} (column-major) into {@code p * m}: p = [sx 0 0 0; 0 sy 0 0; 0 0 a b; 0 0 -1 0], m
     * affine. Row 3 of g is -row 2 of m; rows 0 and 1 are sx, sy times rows 0, 1 of m (unit rotation rows: exact for a
     * rigid pose such as bobbing and the hurt tilt); row 2 is a row2(m) + b e3. For a non-rigid pose (nausea warp) the
     * split moves a scale between p and m, the product stays g. False (outputs untouched) when g is no perspective.
     */
    static boolean split(double[] g, double[] p, double[] m) {
        double r3x = -g[3], r3y = -g[7], r3z = -g[11], r3w = -g[15]; // row 2 of m
        double n3 = r3x * r3x + r3y * r3y + r3z * r3z;
        double sx = Math.sqrt(g[0] * g[0] + g[4] * g[4] + g[8] * g[8]), sy = Math.sqrt(g[1] * g[1] + g[5] * g[5] + g[9] * g[9]);
        if (!(n3 > 0.25 && n3 < 4) || !(sx > 1e-6) || !(sy > 1e-6) || !Double.isFinite(sx + sy + n3) || Math.abs(r3w) > 1)
            return false;
        double a = (g[2] * r3x + g[6] * r3y + g[10] * r3z) / n3, b = g[14] - a * r3w;
        if (!Double.isFinite(a) || !Double.isFinite(b))
            return false;
        java.util.Arrays.fill(p, 0);
        p[0] = sx;
        p[5] = sy;
        p[10] = a;
        p[11] = -1;
        p[14] = b;
        for (int c = 0; c < 4; c++) {
            m[c * 4] = g[c * 4] / sx;
            m[c * 4 + 1] = g[c * 4 + 1] / sy;
            m[c * 4 + 2] = -g[c * 4 + 3];
            m[c * 4 + 3] = c == 3 ? 1 : 0;
        }
        return true;
    }

    /** a direction in camera-relative world space (w = 0) into the pack's view space: sunPosition, moonPosition, upPosition */
    double[] celestial(double x, double y, double z) {
        double[] m = modelView;
        return new double[]{m[0] * x + m[4] * y + m[8] * z, m[1] * x + m[5] * y + m[9] * z, m[2] * x + m[6] * y + m[10] * z};
    }

    /**
     * A substituted world-pass draw's matrices (in place): {@code pj} the projection the draw was recorded with, {@code mv}
     * its model-view. A draw recorded with the game's world projection (entities, block entities, sky, particles: Iris
     * draws them with the bob in the model-view) gets the pack projection and the pose moved into its model-view; any
     * other perspective draw (the hand: own projection, bob already in its model-view) only gets the pack's GL depth
     * mapping (Vulkrow's own matrices are infinite, zero-to-one).
     */
    void forDraw(double[] pj, double[] mv) {
        if (have && sameXYW(pj, game)) {
            System.arraycopy(projection, 0, pj, 0, 16);
            System.arraycopy(Mat.mul(pose, mv), 0, mv, 0, 16);
            return;
        }
        glDepth(pj, projection);
    }

    /** rows 0, 1 and 3 equal (float precision): the same camera, whatever depth mapping */
    private static boolean sameXYW(double[] a, double[] b) {
        for (int c = 0; c < 4; c++)
            for (int r : new int[]{0, 1, 3}) {
                double x = a[c * 4 + r], y = b[c * 4 + r];
                if (Math.abs(x - y) > 1e-6 * Math.max(1, Math.abs(y)))
                    return false;
            }
        return true;
    }

    /** a perspective {@code pj} takes the depth mapping of {@code packProjection} (no-op for others or when null) */
    static void glDepth(double[] pj, double[] packProjection) {
        if (packProjection != null && pj[15] == 0 && pj[11] == -1) {
            pj[10] = packProjection[10];
            pj[14] = packProjection[14];
        }
    }
}
