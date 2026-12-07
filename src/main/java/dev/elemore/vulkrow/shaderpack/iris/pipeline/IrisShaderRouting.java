// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/pipeline/programs/ShaderKey.java (program and
// alpha-test columns) and common/src/main/java/net/irisshaders/iris/mixin/MixinGameRenderer.java (which key each vanilla
// core shader getter returns under a shader pack).
// Modified by Vulkrow contributors (2026-12-04): reduced to data (no ShaderInstance, vertex format, fog or
// lighting columns); the getter overrides became one pure function of the core shader NAME and Iris' phase flags.
// the FULLBRIGHT lighting column as fullbright(Key).
package dev.elemore.vulkrow.shaderpack.iris.pipeline;

import dev.elemore.vulkrow.shaderpack.iris.shaderpack.loading.ProgramId;

/**
 * Which Iris ShaderKey (program + alpha test) draws a vanilla core shader under a shader pack, as Iris'
 * MixinGameRenderer decides it. Pure: Vulkrow's world pass supplies the phase flags it knows.
 */
public final class IrisShaderRouting {

    private IrisShaderRouting() {}

    /** Iris AlphaTests as Vulkrow's alpha member {function code (ALWAYS 0 .. GEQUAL 7), reference} */
    public static final double[] OFF = {0, 0}, NON_ZERO_ALPHA = {5, 0.0001}, ONE_TENTH_ALPHA = {5, 0.1};
    /**
     * AlphaTests.VERTEX_ALPHA (discard unless alpha > the raw vertex colour's alpha; rendertype_entity_alpha only):
     * function code 8 (PackGlsl.VERTEX_ALPHA_FN), reference Float.MAX_VALUE as Iris's alphaTestRef reads it. The translator
     * carries the raw vertex alpha to the fragment stage of the programs that can serve ProgramId.Entities.
     */
    public static final double[] VERTEX_ALPHA = {8, Float.MAX_VALUE};

    /** Iris ShaderKey (the rows a vanilla 1.21.1 core shader can reach), with its program and alpha test */
    public enum Key {
        BASIC(ProgramId.Basic, OFF), BASIC_COLOR(ProgramId.Basic, NON_ZERO_ALPHA),
        TEXTURED(ProgramId.Textured, NON_ZERO_ALPHA), TEXTURED_COLOR(ProgramId.Textured, ONE_TENTH_ALPHA),
        SKY_BASIC(ProgramId.SkyBasic, OFF), SKY_BASIC_COLOR(ProgramId.SkyBasic, NON_ZERO_ALPHA),
        SKY_TEXTURED(ProgramId.SkyTextured, OFF), SKY_TEXTURED_COLOR(ProgramId.SkyTextured, OFF),
        CLOUDS(ProgramId.Clouds, ONE_TENTH_ALPHA),
        MOVING_BLOCK(ProgramId.Block, ONE_TENTH_ALPHA),
        ENTITIES_ALPHA(ProgramId.Entities, VERTEX_ALPHA),
        ENTITIES_SOLID(ProgramId.Entities, OFF), ENTITIES_SOLID_DIFFUSE(ProgramId.Entities, OFF),
        ENTITIES_CUTOUT(ProgramId.Entities, ONE_TENTH_ALPHA), ENTITIES_CUTOUT_DIFFUSE(ProgramId.Entities, ONE_TENTH_ALPHA),
        ENTITIES_TRANSLUCENT(ProgramId.EntitiesTrans, ONE_TENTH_ALPHA),
        ENTITIES_EYES(ProgramId.SpiderEyes, NON_ZERO_ALPHA), ENTITIES_EYES_TRANS(ProgramId.SpiderEyes, ONE_TENTH_ALPHA),
        HAND_CUTOUT(ProgramId.Hand, ONE_TENTH_ALPHA), HAND_CUTOUT_DIFFUSE(ProgramId.Hand, ONE_TENTH_ALPHA),
        HAND_TEXT(ProgramId.Hand, NON_ZERO_ALPHA), HAND_TEXT_INTENSITY(ProgramId.Hand, NON_ZERO_ALPHA),
        HAND_TRANSLUCENT(ProgramId.HandWater, ONE_TENTH_ALPHA), HAND_WATER_DIFFUSE(ProgramId.HandWater, ONE_TENTH_ALPHA),
        LIGHTNING(ProgramId.Lightning, OFF), LEASH(ProgramId.Basic, OFF),
        TEXT_BG(ProgramId.EntitiesTrans, ONE_TENTH_ALPHA),
        PARTICLES(ProgramId.Particles, ONE_TENTH_ALPHA), WEATHER(ProgramId.Weather, ONE_TENTH_ALPHA),
        CRUMBLING(ProgramId.DamagedBlock, ONE_TENTH_ALPHA),
        TEXT(ProgramId.EntitiesTrans, ONE_TENTH_ALPHA), TEXT_INTENSITY(ProgramId.EntitiesTrans, ONE_TENTH_ALPHA),
        TEXT_BE(ProgramId.BlockTrans, ONE_TENTH_ALPHA), TEXT_INTENSITY_BE(ProgramId.BlockTrans, ONE_TENTH_ALPHA),
        BLOCK_ENTITY(ProgramId.Block, ONE_TENTH_ALPHA), BLOCK_ENTITY_DIFFUSE(ProgramId.Block, ONE_TENTH_ALPHA),
        BE_TRANSLUCENT(ProgramId.BlockTrans, ONE_TENTH_ALPHA),
        BEACON(ProgramId.BeaconBeam, OFF), GLINT(ProgramId.ArmorGlint, NON_ZERO_ALPHA), LINES(ProgramId.Line, OFF),
        SHADOW_TERRAIN_CUTOUT(ProgramId.ShadowCutout, ONE_TENTH_ALPHA), SHADOW_TRANSLUCENT(ProgramId.ShadowWater, ONE_TENTH_ALPHA),
        SHADOW_ENTITIES_CUTOUT(ProgramId.ShadowEntities, ONE_TENTH_ALPHA), SHADOW_BLOCK(ProgramId.ShadowBlock, ONE_TENTH_ALPHA),
        SHADOW_BEACON_BEAM(ProgramId.ShadowEntities, OFF), SHADOW_BASIC(ProgramId.Shadow, OFF),
        SHADOW_BASIC_COLOR(ProgramId.Shadow, NON_ZERO_ALPHA), SHADOW_TEX(ProgramId.Shadow, NON_ZERO_ALPHA),
        SHADOW_TEX_COLOR(ProgramId.Shadow, ONE_TENTH_ALPHA), SHADOW_CLOUDS(ProgramId.Shadow, ONE_TENTH_ALPHA),
        SHADOW_LINES(ProgramId.Shadow, OFF), SHADOW_LEASH(ProgramId.Shadow, OFF),
        SHADOW_LIGHTNING(ProgramId.ShadowLightning, OFF), SHADOW_PARTICLES(ProgramId.Shadow, ONE_TENTH_ALPHA),
        SHADOW_TEXT(ProgramId.ShadowEntities, NON_ZERO_ALPHA), SHADOW_TEXT_BG(ProgramId.ShadowEntities, NON_ZERO_ALPHA),
        SHADOW_TEXT_INTENSITY(ProgramId.ShadowEntities, NON_ZERO_ALPHA);

        public final ProgramId program;
        public final double[] alpha;

        Key(ProgramId program, double[] alpha) {
            this.program = program;
            this.alpha = alpha;
        }
    }

    /**
     * the keys whose Iris LightingModel is FULLBRIGHT (ShaderKey.shouldIgnoreLightmap: the program is compiled
     * without the light input, gl_MultiTexCoord1 = (240, 240, 0, 1) whatever the vertices carry). No vanilla key is DIFFUSE.
     */
    public static boolean fullbright(Key k) {
        return k != null && switch (k) {
            case SKY_BASIC, ENTITIES_EYES, ENTITIES_EYES_TRANS, LIGHTNING, CRUMBLING, BEACON, SHADOW_BEACON_BEAM, SHADOW_LIGHTNING -> true;
            default -> false;
        };
    }

    /** Iris phase flags: a sky phase (CUSTOM_SKY .. MOON), ShadowRenderer.ACTIVE, HandRenderer active, BLOCK_ENTITIES / ENTITIES phase, RAIN_SNOW */
    public static final int SKY = 1, SHADOW = 2, HAND = 4, HAND_SOLID = 8, BLOCK_ENTITIES = 16, ENTITIES = 32, RAIN_SNOW = 64;

    /**
     * The key Iris returns from GameRenderer's getter for vanilla core shader {@code shader} (its ShaderInstance name, e.g.
     * "rendertype_entity_cutout"), under phase flags {@code ctx}; null = Iris does not override it (the vanilla shader
     * draws: end portal / gateway, outline, GUI, blit, position_color_lightmap, position_tex_lightmap_color, crumbling in
     * the shadow pass) or the name is not a vanilla core shader. HAND_SOLID only matters with HAND.
     */
    public static Key keyFor(String shader, int ctx) {
        boolean sky = (ctx & SKY) != 0, shadow = (ctx & SHADOW) != 0, hand = (ctx & HAND) != 0, solid = (ctx & HAND_SOLID) != 0,
                be = (ctx & BLOCK_ENTITIES) != 0, ent = (ctx & ENTITIES) != 0;
        return switch (shader) {
            case "position" -> sky ? Key.SKY_BASIC : shadow ? Key.SHADOW_BASIC : Key.BASIC;
            case "position_color" -> sky ? Key.SKY_BASIC_COLOR : shadow ? Key.SHADOW_BASIC_COLOR : Key.BASIC_COLOR;
            case "position_tex" -> sky ? Key.SKY_TEXTURED : shadow ? Key.SHADOW_TEX : Key.TEXTURED;
            case "position_tex_color" -> sky ? Key.SKY_TEXTURED_COLOR : shadow ? Key.SHADOW_TEX_COLOR : Key.TEXTURED_COLOR;
            case "particle" -> (ctx & RAIN_SNOW) != 0 ? Key.WEATHER : shadow ? Key.SHADOW_PARTICLES : Key.PARTICLES;
            case "rendertype_clouds" -> shadow ? Key.SHADOW_CLOUDS : Key.CLOUDS;
            case "rendertype_solid" -> shadow ? Key.SHADOW_TERRAIN_CUTOUT : be || ent ? Key.MOVING_BLOCK : null; // TERRAIN_SOLID: sections
            case "rendertype_cutout", "rendertype_cutout_mipped" -> shadow ? Key.SHADOW_TERRAIN_CUTOUT : be || ent ? Key.MOVING_BLOCK : null;
            case "rendertype_translucent", "rendertype_translucent_moving_block", "rendertype_tripwire" ->
                    shadow ? Key.SHADOW_TRANSLUCENT : be || ent ? Key.MOVING_BLOCK : null;
            case "rendertype_entity_cutout", "rendertype_entity_cutout_no_cull", "rendertype_entity_cutout_no_cull_z_offset",
                 "rendertype_entity_decal", "rendertype_entity_smooth_cutout", "rendertype_armor_cutout_no_cull" ->
                    shadow ? (be ? Key.SHADOW_BLOCK : Key.SHADOW_ENTITIES_CUTOUT) : hand ? (solid ? Key.HAND_CUTOUT_DIFFUSE : Key.HAND_WATER_DIFFUSE)
                            : be ? Key.BLOCK_ENTITY_DIFFUSE : Key.ENTITIES_CUTOUT_DIFFUSE;
            case "rendertype_entity_translucent", "rendertype_entity_translucent_cull", "rendertype_item_entity_translucent_cull",
                 "rendertype_breeze_wind", "rendertype_entity_no_outline" ->
                    shadow ? (be ? Key.SHADOW_BLOCK : Key.SHADOW_ENTITIES_CUTOUT) : hand ? (solid ? Key.HAND_CUTOUT_DIFFUSE : Key.HAND_WATER_DIFFUSE)
                            : be ? Key.BE_TRANSLUCENT : Key.ENTITIES_TRANSLUCENT;
            case "rendertype_energy_swirl", "rendertype_entity_shadow" ->
                    shadow ? Key.SHADOW_ENTITIES_CUTOUT : hand ? (solid ? Key.HAND_CUTOUT : Key.HAND_TRANSLUCENT)
                            : be ? Key.BLOCK_ENTITY : Key.ENTITIES_CUTOUT;
            case "rendertype_glint", "rendertype_glint_direct", "rendertype_glint_translucent", "rendertype_armor_glint",
                 "rendertype_entity_glint_direct", "rendertype_entity_glint", "rendertype_armor_entity_glint" -> Key.GLINT;
            case "rendertype_entity_solid" ->
                    shadow ? (be ? Key.SHADOW_BLOCK : Key.SHADOW_ENTITIES_CUTOUT) : hand ? (solid ? Key.HAND_CUTOUT_DIFFUSE : Key.HAND_WATER_DIFFUSE)
                            : be ? Key.BLOCK_ENTITY_DIFFUSE : Key.ENTITIES_SOLID_DIFFUSE;
            case "rendertype_water_mask" ->
                    shadow ? Key.SHADOW_ENTITIES_CUTOUT : hand ? (solid ? Key.HAND_CUTOUT : Key.HAND_TRANSLUCENT)
                            : be ? Key.BLOCK_ENTITY : Key.ENTITIES_SOLID;
            case "rendertype_beacon_beam" -> shadow ? Key.SHADOW_BEACON_BEAM : Key.BEACON;
            case "rendertype_entity_alpha" -> shadow ? null : Key.ENTITIES_ALPHA;
            case "rendertype_eyes" -> shadow ? Key.SHADOW_ENTITIES_CUTOUT : be ? Key.BLOCK_ENTITY : Key.ENTITIES_EYES;
            case "rendertype_entity_translucent_emissive" ->
                    shadow ? (be ? Key.SHADOW_BLOCK : Key.SHADOW_ENTITIES_CUTOUT) : be ? Key.BLOCK_ENTITY : Key.ENTITIES_EYES_TRANS;
            case "rendertype_leash" -> shadow ? Key.SHADOW_LEASH : Key.LEASH;
            case "rendertype_lightning" -> shadow ? Key.SHADOW_LIGHTNING : Key.LIGHTNING;
            case "rendertype_crumbling" -> shadow ? null : Key.CRUMBLING;
            case "rendertype_text", "rendertype_text_see_through", "position_color_tex_lightmap" ->
                    shadow ? Key.SHADOW_TEXT : hand ? Key.HAND_TEXT : be ? Key.TEXT_BE : Key.TEXT;
            case "rendertype_text_background", "rendertype_text_background_see_through" -> shadow ? Key.SHADOW_TEXT_BG : Key.TEXT_BG;
            case "rendertype_text_intensity", "rendertype_text_intensity_see_through" ->
                    shadow ? Key.SHADOW_TEXT_INTENSITY : hand ? Key.HAND_TEXT_INTENSITY : be ? Key.TEXT_INTENSITY_BE : Key.TEXT_INTENSITY;
            case "rendertype_lines" -> shadow ? Key.SHADOW_LINES : Key.LINES;
            default -> null;
        };
    }

    /** the vanilla 1.21.1 core shaders (GameRenderer.reloadShaders) Iris leaves alone: drawn with the vanilla shader */
    public static final java.util.Set<String> NOT_OVERRIDDEN = java.util.Set.of("blit_screen", "position_color_lightmap",
            "rendertype_outline", "rendertype_end_portal", "rendertype_end_gateway", "rendertype_gui", "rendertype_gui_overlay",
            "rendertype_gui_text_highlight", "rendertype_gui_ghost_recipe_overlay");

    /** every vanilla 1.21.1 core shader (GameRenderer.reloadShaders, in its order) */
    public static final java.util.List<String> VANILLA = java.util.List.of(
            "blit_screen", "particle", "position", "position_color", "position_color_lightmap", "position_color_tex_lightmap",
            "position_tex", "position_tex_color", "rendertype_solid", "rendertype_cutout_mipped", "rendertype_cutout",
            "rendertype_translucent", "rendertype_translucent_moving_block", "rendertype_armor_cutout_no_cull",
            "rendertype_entity_solid", "rendertype_entity_cutout", "rendertype_entity_cutout_no_cull",
            "rendertype_entity_cutout_no_cull_z_offset", "rendertype_item_entity_translucent_cull",
            "rendertype_entity_translucent_cull", "rendertype_entity_translucent", "rendertype_entity_translucent_emissive",
            "rendertype_entity_smooth_cutout", "rendertype_beacon_beam", "rendertype_entity_decal",
            "rendertype_entity_no_outline", "rendertype_entity_shadow", "rendertype_entity_alpha", "rendertype_eyes",
            "rendertype_energy_swirl", "rendertype_leash", "rendertype_water_mask", "rendertype_outline",
            "rendertype_armor_entity_glint", "rendertype_glint_translucent", "rendertype_glint", "rendertype_entity_glint",
            "rendertype_entity_glint_direct", "rendertype_text", "rendertype_text_background", "rendertype_text_intensity",
            "rendertype_text_see_through", "rendertype_text_background_see_through", "rendertype_text_intensity_see_through",
            "rendertype_lightning", "rendertype_tripwire", "rendertype_end_portal", "rendertype_end_gateway",
            "rendertype_clouds", "rendertype_lines", "rendertype_crumbling", "rendertype_gui", "rendertype_gui_overlay",
            "rendertype_gui_text_highlight", "rendertype_gui_ghost_recipe_overlay", "rendertype_breeze_wind");
}
