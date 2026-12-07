// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.chunk;

/**
 * the distance rule that decides which terrain sections the near renderer may draw, matching the Iris
 * reference setup at the far edge. Written clean-room from a behaviour description
 * (rules 1b-3; no reference code was read). Pure: no
 * Minecraft types, so the JUnit tables of the digest's section 6 run offline.
 *
 * <p>Rule: grow the section's 16^3 box by {@link #GROW} block on every side; per axis the term is the distance from the
 * camera coordinate to that interval; the section may be drawn iff {@code tx^2 + tz^2 < R^2} (a vertical cylinder)
 * and {@code ty < R} (a slab), both strict, in single precision. R is 16 x the effective render distance, optionally
 * limited by the terrain fog ({@link #radius}).
 *
 * <p>Switches: {@code -Dvulkrow.cull.sectionShape=cylinder|square} (default cylinder; square = no distance rule, the earlier
 * selection of the whole (2 RD + 1)^2 grid), {@code -Dvulkrow.cull.fogLimit=true} (default off: the fog limit for the
 * no-pack path; a shader pack always switches it off).
 */
public final class SectionDistance {
    private SectionDistance() {}

    public enum Shape { CYLINDER, SQUARE }

    /** {@code -Dvulkrow.cull.sectionShape}: cylinder (default) or square (the old full-grid selection, for A/B). */
    public static final Shape SHAPE = parseShape(System.getProperty("vulkrow.cull.sectionShape"));
    /**
     * {@code -Dvulkrow.cull.fogLimit=true}: without a shader pack, R = min(16 RD, terrain fog end + 0.5) while the fog colour
     * is opaque (digest section 2). Default OFF. A shader pack forces it off.
     */
    public static final boolean FOG_LIMIT = Boolean.getBoolean("vulkrow.cull.fogLimit");

    /** Blocks the section box grows on every side before the distance test (digest 1b). */
    public static final int GROW = 1;
    /**
     * Digest 1b ambiguity, most literal reading: when the camera lies inside a grown interval the axis term is the camera's
     * offset to its integer part toward zero, |c - trunc(c)| (always < 1), not 0. {@code false} gives 0 (the plain box
     * distance). The LOD coverage shader (lod/coverage.glsl realCoverage) mirrors this so near terrain and LODs agree.
     */
    public static final boolean INSIDE_TRUNC = true;
    /** Entity / particle culling fringe for the cached and async filters: one section past R (digest section 4, "reached"). */
    public static final float FRINGE = 16f;
    /** Added to the fog end for the fog limit (digest 1c). */
    public static final float FOG_MARGIN = 0.5f;

    static Shape parseShape(String v) {
        return v != null && v.trim().equalsIgnoreCase("square") ? Shape.SQUARE : Shape.CYLINDER;
    }

    /**
     * The search radius in blocks for this frame. {@code Float.POSITIVE_INFINITY} with the square shape (no distance rule).
     *
     * @param effectiveRd vanilla's effective render distance (chunks)
     * @param packActive  a shader pack draws this frame (Iris forces the fog limit off)
     * @param fogLimit    the {@link #FOG_LIMIT} switch
     * @param fogEnd      vanilla's terrain fog end of this frame (after FogRenderer.setupFog(FOG_TERRAIN))
     * @param fogAlpha    the shader fog colour's alpha (the limit applies only when it is exactly 1)
     */
    public static float radius(Shape shape, int effectiveRd, boolean packActive, boolean fogLimit, float fogEnd, float fogAlpha) {
        if (shape == Shape.SQUARE) return Float.POSITIVE_INFINITY;
        float r = 16f * effectiveRd;
        if (fogLimit && !packActive && fogAlpha == 1f && !Float.isNaN(fogEnd))
            r = Math.min(r, fogEnd + FOG_MARGIN);
        return r;
    }

    /**
     * Distance from camera coordinate {@code c} to the grown interval [origin - GROW, origin + 16 + GROW], in single
     * precision as the LOD shader computes it (camera split into its floor block and fraction).
     */
    public static float axisTerm(double c, int origin) {
        int b = (int) Math.floor(c);
        float frac = (float) (c - b);
        float lo = (float) (origin - GROW - b) - frac; // (origin - 1) - c
        float hi = lo + (16 + 2 * GROW);               // (origin + 17) - c
        if (lo > 0f) return lo;
        if (hi < 0f) return -hi;
        if (!INSIDE_TRUNC || frac == 0f) return 0f;
        return b >= 0 ? frac : 1f - frac; // |c - trunc(c)|: trunc rounds toward zero
    }

    /** The rule of digest 1b for the section with block origin (ox, oy, oz) and the exact camera position. */
    public static boolean inRange(double cx, double cy, double cz, int ox, int oy, int oz, float radius) {
        if (radius == Float.POSITIVE_INFINITY) return true;
        float tx = axisTerm(cx, ox), tz = axisTerm(cz, oz), ty = axisTerm(cy, oy);
        return tx * tx + tz * tz < radius * radius && ty < radius;
    }

    /** Horizontal half of {@link #inRange} only (a whole column at once). */
    public static boolean columnInRange(double cx, double cz, int ox, int oz, float radius) {
        if (radius == Float.POSITIVE_INFINITY) return true;
        float tx = axisTerm(cx, ox), tz = axisTerm(cz, oz);
        return tx * tx + tz * tz < radius * radius;
    }

    /**
     * The 26 neighbours of the camera's section (and the section itself) skip the distance test (digest section 4: they
     * are always added with no distance test). Only matters for a tiny fog-limited radius (lava); no effect at the edge.
     */
    public static boolean nearCamera(int camSecX, int camSecY, int camSecZ, int secX, int secY, int secZ) {
        return Math.abs(secX - camSecX) <= 1 && Math.abs(secY - camSecY) <= 1 && Math.abs(secZ - camSecZ) <= 1;
    }

    /** The walk's admission by distance: near the camera, or inside the rule. */
    public static boolean admits(double cx, double cy, double cz, int ox, int oy, int oz, float radius) {
        if (radius == Float.POSITIVE_INFINITY) return true;
        int csx = Math.floorDiv((int) Math.floor(cx), 16), csy = Math.floorDiv((int) Math.floor(cy), 16), csz = Math.floorDiv((int) Math.floor(cz), 16);
        return nearCamera(csx, csy, csz, ox >> 4, oy >> 4, oz >> 4) || inRange(cx, cy, cz, ox, oy, oz, radius);
    }


    /**
     * The rule against one camera position, split once per update into floor block + float fraction (the per-section test is
     * then integer subtraction and float maths, no floor). Same arithmetic as {@link #axisTerm}, so the answers are identical.
     */
    public static final class Cam {
        private int bx, by, bz, sx, sy, sz;
        private float fx, fy, fz, ix, iy, iz;

        public Cam set(double x, double y, double z) {
            bx = (int) Math.floor(x);
            by = (int) Math.floor(y);
            bz = (int) Math.floor(z);
            fx = (float) (x - bx);
            fy = (float) (y - by);
            fz = (float) (z - bz);
            ix = inside(bx, fx);
            iy = inside(by, fy);
            iz = inside(bz, fz);
            sx = bx >> 4;
            sy = by >> 4;
            sz = bz >> 4;
            return this;
        }

        private static float inside(int b, float frac) {
            if (!INSIDE_TRUNC || frac == 0f) return 0f;
            return b >= 0 ? frac : 1f - frac;
        }

        private static float term(int origin, int b, float frac, float in) {
            float lo = (float) (origin - GROW - b) - frac;
            if (lo > 0f) return lo;
            float hi = lo + (16 + 2 * GROW);
            return hi < 0f ? -hi : in;
        }

        /** {@link SectionDistance#inRange} for this camera. */
        public boolean inRange(int ox, int oy, int oz, float radius) {
            if (radius == Float.POSITIVE_INFINITY) return true;
            float tx = term(ox, bx, fx, ix), tz = term(oz, bz, fz, iz);
            if (!(tx * tx + tz * tz < radius * radius)) return false;
            return term(oy, by, fy, iy) < radius;
        }

        /** {@link SectionDistance#admits} for this camera. */
        public boolean admits(int ox, int oy, int oz, float radius) {
            if (radius == Float.POSITIVE_INFINITY) return true;
            return nearCamera(sx, sy, sz, ox >> 4, oy >> 4, oz >> 4) || inRange(ox, oy, oz, radius);
        }

        public boolean columnInRange(int ox, int oz, float radius) {
            if (radius == Float.POSITIVE_INFINITY) return true;
            float tx = term(ox, bx, fx, ix), tz = term(oz, bz, fz, iz);
            return tx * tx + tz * tz < radius * radius;
        }
    }

    // ------------------------------------------------------------------------------------------------ frame state

    /**
     * The near terrain's radius of the current frame (set by WorldRenderer.setupRenderer); +inf with the square shape or
     * before the first frame. The LOD coverage test steps aside only inside min(render distance, this), so a fog-limited
     * radius leaves no ring between the near terrain and the LODs.
     */
    public static volatile float frameRadius = Float.POSITIVE_INFINITY;

    /** realRadius for the LOD coverage test: the render distance in blocks, or the near terrain's smaller radius. */
    public static float lodRealRadius(float renderDistanceBlocks) {
        return Math.min(renderDistanceBlocks, frameRadius);
    }
}
