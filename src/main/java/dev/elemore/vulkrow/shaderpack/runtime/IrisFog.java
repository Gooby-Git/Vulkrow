// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/pipeline/
//   transform/transformer/CommonTransformer.java (gl_Fog -> iris_Fog = iris_FogParameters(iris_FogColor, iris_FogDensity,
//   iris_FogStart, iris_FogEnd, 1.0 / (iris_FogEnd - iris_FogStart))), uniforms/IrisInternalUniforms.java (iris_FogColor =
//   RenderSystem fog colour rgba, iris_FogStart / iris_FogEnd from RenderSystem, iris_FogDensity = max(0, captured density)),
//   uniforms/FogUniforms.java, gl/program/ProgramUniforms.java (PER_FRAME / dynamic update at program bind).
// Modified by Vulkrow contributors (2026-12-04): the GLSL struct initialiser became a Java function over
// doubles in float arithmetic; which fog state a program sees is modelled per stage (see class doc).
package dev.elemore.vulkrow.shaderpack.runtime;

/**
 * Iris's {@code gl_Fog} and the fog state each program reads. Iris uploads iris_FogStart / iris_FogEnd / fogStart / fogEnd
 * at the program's bind (PER_FRAME or dynamic), so the value is whatever {@code RenderSystem} holds then:
 * <ul>
 *   <li>gbuffer programs (terrain, entities, hand, particles, weather, clouds) and {@code deferred} (bound at
 *       beginTranslucents): the TERRAIN fog of this frame (LevelRenderer.renderLevel: FogRenderer.setupFog(FOG_TERRAIN)
 *       runs after the sky and stays until the end);</li>
 *   <li>begin / shadow / shadowcomp / prepare (bound before the sky fog is set) and composite / final (bound at the RETURN
 *       of renderLevel, after FogRenderer.setupNoFog): fog start = Float.MAX_VALUE, end = the last terrain end.</li>
 * </ul>
 * Vulkrow reads the frame values at WorldRenderEvents.START (= the second group, by the same setupNoFog) and the terrain
 * values at WorldRenderEvents.AFTER_SETUP (after setupFog(FOG_TERRAIN)). The sky programs (FOG_SKY state under Iris) get
 * the terrain values here: residual,
 */
public final class IrisFog {

    private IrisFog() {}

    /** frame-map key of gl_Fog (PackGlsl UNIFORM_BUILTINS: gl_Fog -> vulkrow_Fog, struct VulkrowFogParameters) */
    public static final String GL_FOG = "vulkrow_Fog";
    /** frame-map keys of the terrain fog state (gbuffer programs and deferred) */
    public static final String TERRAIN_FOG = "vulkrow_FogTerrain", TERRAIN_START = "vulkrow_FogStartTerrain",
            TERRAIN_END = "vulkrow_FogEndTerrain";
    /** the std140 member type of gl_Fog: vec4 color @0, float density @16, start @20, end @24, scale @28 = 8 floats */
    public static final String STRUCT = "VulkrowFogParameters";
    public static final int STRUCT_FLOATS = 8;

    /**
     * Iris's iris_Fog value: (color rgba, max(0, density), start, end, 1 / (end - start)), each component a float as in
     * GLSL (start = Float.MAX_VALUE gives a scale of -1 / MAX_VALUE, a tiny negative number, as on the GPU).
     */
    public static double[] glFog(float[] colorRgba, float density, float start, float end) {
        float r = colorRgba != null && colorRgba.length > 0 ? colorRgba[0] : 0, g = colorRgba != null && colorRgba.length > 1 ? colorRgba[1] : 0,
                b = colorRgba != null && colorRgba.length > 2 ? colorRgba[2] : 0, a = colorRgba != null && colorRgba.length > 3 ? colorRgba[3] : 1;
        float scale = 1.0f / (end - start);
        return new double[]{r, g, b, a, Math.max(0.0f, density), start, end, scale};
    }

    /**
     * The terrain view of the frame's fog values for a gbuffer / deferred program: puts fogStart, fogEnd and gl_Fog from
     * the terrain capture into {@code out} (nothing when the frame has no capture yet: the frame values stay).
     */
    public static void applyTerrain(java.util.Map<String, double[]> frame, java.util.Map<String, double[]> out) {
        double[] s = frame.get(TERRAIN_START), e = frame.get(TERRAIN_END), g = frame.get(TERRAIN_FOG);
        if (s == null || e == null || g == null)
            return;
        out.put("fogStart", s);
        out.put("fogEnd", e);
        out.put(GL_FOG, g);
    }

    /**
     * per-draw keys of a substituted sky draw. The sky programs are bound inside
     * renderSky after its runnable ran FogRenderer.setupFog(FOG_SKY) (start 0, end = render distance, or the water / lava /
     * blindness / foggy-biome values); the stars are drawn after setupNoFog (start MAX_VALUE). Iris reads fogStart / fogEnd
     * at EVERY bind (dynamic uniforms, {@link #DRAW_FOG_LIVE}: start, end) but iris_FogColor / iris_FogStart / iris_FogEnd
     * (gl_Fog) and fogColor PER_FRAME, at the first bind of that program (one per vanilla shader key) this frame
     * ({@link #DRAW_FOG}: a {@link #glFog} value). [0] NaN = none (the terrain view stays).
     */
    public static final String DRAW_FOG = "vulkrow_FogDraw", DRAW_FOG_LIVE = "vulkrow_FogDrawLive";

    /** the classes whose substituted draws read the sky fog: gbuffers_skybasic / gbuffers_skytextured */
    public static boolean skyClass(String cls) {
        return "sky_basic".equals(cls) || "sky_textured".equals(cls);
    }

    /** a sky draw's fog view into {@code out}: fogStart / fogEnd live, gl_Fog from the program's first bind this frame */
    public static void applyDraw(double[] glFogFirstBind, double[] live, double[] start1, double[] end1, java.util.Map<String, double[]> out) {
        if (glFogFirstBind == null || live == null || Double.isNaN(glFogFirstBind[0]) || Double.isNaN(live[0]))
            return;
        start1[0] = live[0];
        end1[0] = live[1];
        out.put("fogStart", start1);
        out.put("fogEnd", end1);
        out.put(GL_FOG, glFogFirstBind);
    }

    /** whether a program of this PassGraph stage is bound while the terrain fog is set (gbuffers, deferred) */
    public static boolean terrainFogStage(String stage) {
        return stage != null && (stage.startsWith("gbuffers") || stage.equals("deferred"));
    }
}
