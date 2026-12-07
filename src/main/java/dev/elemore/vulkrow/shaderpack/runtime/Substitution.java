package dev.elemore.vulkrow.shaderpack.runtime;

import dev.elemore.vulkrow.shaderpack.iris.pipeline.IrisShaderRouting;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * (S) program substitution, decision layer (pure, tested offline): which pack geometry class a world-pass draw
 * belongs to (by the core shader of the bound pipeline, then by its vertex format), which vanilla layout its vertex
 * format maps to, what stays raster, and the permutation key of the pack pipeline variant.
 * <p>In game this runs in OBSERVE mode for now (no rendering change): {@link #observe} counts what the world pass
 * would substitute, published as VulkrowDebug {@code vulkrow.pack.substitution}; binding the pack pipelines needs the MRT
 * world pass (next step, iris-loader.md section 13).
 */
public final class Substitution {

    private Substitution() {}

    /**
     * one draw's routing: the Iris ShaderKey (null = a mod shader routed by vertex format, or Iris leaves the
     * vanilla shader alone), Vulkrow's geometry class (null = raster / not substituted) and the alpha test Iris gives the key.
     */
    public record Route(IrisShaderRouting.Key key, String cls, double[] alpha) {}

    /** context flags of {@link #route}: Iris' phase flags (IrisShaderRouting.SKY, SHADOW, HAND, HAND_SOLID, RAIN_SNOW ...) */
    public static final int SKY = IrisShaderRouting.SKY, SHADOW = IrisShaderRouting.SHADOW, HAND = IrisShaderRouting.HAND,
            HAND_SOLID = IrisShaderRouting.HAND_SOLID, RAIN_SNOW = IrisShaderRouting.RAIN_SNOW,
            BLOCK_ENTITIES = IrisShaderRouting.BLOCK_ENTITIES, ENTITIES = IrisShaderRouting.ENTITIES;

    /**
     * the Vulkrow geometry class serving an Iris ShaderKey: the class whose PassGraph program is
     * the key's ProgramId (so the plan's Iris fallback chain applies unchanged). "basic" (BASIC, BASIC_COLOR,
     * LEASH: gbuffers_basic) and "shadow" (Iris' generic shadow program) are PassGraph classes now.
     */
    public static String classOf(IrisShaderRouting.Key k) {
        if (k == null)
            return null;
        return switch (k) {
            case BASIC, BASIC_COLOR, LEASH -> "basic";
            case TEXTURED, TEXTURED_COLOR -> "world_border"; // gbuffers_textured (the world border's program in Iris)
            case SKY_BASIC, SKY_BASIC_COLOR -> "sky_basic";
            case SKY_TEXTURED, SKY_TEXTURED_COLOR -> "sky_textured";
            case CLOUDS -> "clouds";
            case MOVING_BLOCK, BLOCK_ENTITY, BLOCK_ENTITY_DIFFUSE -> "block_entities";
            case TEXT_BE, TEXT_INTENSITY_BE, BE_TRANSLUCENT -> "block_entities_translucent";
            case ENTITIES_ALPHA, ENTITIES_SOLID, ENTITIES_SOLID_DIFFUSE, ENTITIES_CUTOUT, ENTITIES_CUTOUT_DIFFUSE -> "entities";
            case ENTITIES_TRANSLUCENT, TEXT, TEXT_INTENSITY, TEXT_BG -> "entities_translucent";
            case ENTITIES_EYES, ENTITIES_EYES_TRANS -> "spider_eyes";
            case HAND_CUTOUT, HAND_CUTOUT_DIFFUSE, HAND_TEXT, HAND_TEXT_INTENSITY -> "hand_solid";
            case HAND_TRANSLUCENT, HAND_WATER_DIFFUSE -> "hand_translucent";
            case LIGHTNING -> "lightning";
            case PARTICLES -> "particles_opaque";
            case WEATHER -> "weather";
            case CRUMBLING -> "damaged_block";
            case BEACON -> "beacon_beam";
            case GLINT -> "armor_glint";
            case LINES -> "outline";
            case SHADOW_ENTITIES_CUTOUT, SHADOW_BEACON_BEAM, SHADOW_TEXT, SHADOW_TEXT_BG, SHADOW_TEXT_INTENSITY -> "shadow_entities";
            case SHADOW_BLOCK -> "shadow_block_entities";
            case SHADOW_LIGHTNING -> "shadow_lightning";
            case SHADOW_TERRAIN_CUTOUT, SHADOW_TRANSLUCENT -> null; // terrain sections: never substituted per draw
            case SHADOW_BASIC, SHADOW_BASIC_COLOR, SHADOW_TEX, SHADOW_TEX_COLOR, SHADOW_CLOUDS, SHADOW_LINES, SHADOW_LEASH,
                 SHADOW_PARTICLES -> "shadow";
        };
    }

    /**
     * the routing of one bind: vanilla core shaders through Iris' ShaderKey table ({@link IrisShaderRouting}),
     * Vulkrow's own shader names (terrain lists, "vulkrow:weather") and mod shaders (nearest class by vertex format, alpha by
     * class) as before. {@code ctx}: {@link #SKY} etc.
     */
    /** a chunk-layer core shader (drawn per draw only for moving blocks: pistons, falling blocks) */
    public static boolean chunkLayer(String shader) {
        String s = shader == null ? "" : shader;
        String base = s.substring(s.indexOf(':') + 1);
        return switch (base) {
            case "rendertype_solid", "rendertype_cutout", "rendertype_cutout_mipped", "rendertype_translucent", "rendertype_tripwire",
                 "rendertype_translucent_moving_block" -> true;
            default -> false;
        };
    }

    public static Route route(String shader, List<String> elements, int ctx) {
        String s = shader == null ? "" : shader;
        int colon = s.indexOf(':');
        String base = colon >= 0 ? s.substring(colon + 1) : s;
        switch (base) {
            case "rendertype_solid", "rendertype_cutout", "rendertype_cutout_mipped", "rendertype_translucent", "rendertype_tripwire" -> {
                // a chunk-layer type drawn inside the BLOCK_ENTITIES / ENTITIES phase is an immediate
                // draw (moving pistons, falling blocks): Iris MOVING_BLOCK -> gbuffers_block. Terrain sections never carry a phase.
                if ((ctx & (IrisShaderRouting.BLOCK_ENTITIES | IrisShaderRouting.ENTITIES)) == 0 || (ctx & SHADOW) != 0)
                    return NONE; // terrain: section lists, never substituted per draw
            }
            case "terrain", "terrain_early_z", "anim_inst" -> { // anim_inst: swinging blocks (own vertex layout)
                return NONE;
            }
            case "weather" -> { // "vulkrow:weather": the particle shader inside renderSnowAndRain
                return new Route(IrisShaderRouting.Key.WEATHER, "weather", IrisShaderRouting.Key.WEATHER.alpha);
            }
            case "clouds" -> { // Vulkrow's own cloud renderer
                return new Route(IrisShaderRouting.Key.CLOUDS, "clouds", IrisShaderRouting.Key.CLOUDS.alpha);
            }
            default -> {
            }
        }
        if (IrisShaderRouting.NOT_OVERRIDDEN.contains(base))
            return NONE;
        IrisShaderRouting.Key k = IrisShaderRouting.keyFor(base, ctx);
        if (k != null)
            return new Route(k, classOf(k), k.alpha);
        if (IrisShaderRouting.VANILLA.contains(base))
            return NONE; // a vanilla shader Iris does not override in this phase (crumbling / entity alpha in the shadow pass)
        // unknown (mod) shader: nearest by vertex format; alpha test by class (FrameExecutor.alphaTest)
        String cls = null;
        if (elements != null) {
            if (elements.contains("Normal") && elements.contains("UV2"))
                cls = "entities";
            else if (elements.contains("UV2") && elements.contains("UV0"))
                cls = "particles_opaque"; // textured_lit
            else if (elements.contains("UV0"))
                cls = "world_border"; // gbuffers_textured
        }
        return cls == null ? NONE : new Route(null, cls, null);
    }

    static final Route NONE = new Route(null, null, null);

    /**
     * core shader name (vanilla "rendertype_*" names, mod "ns:name") -> geometry class; null = not a world draw we map.
     * Context-free form of {@link #route} (sky shaders as in the sky phase).
     */
    public static String classFor(String shader, List<String> elements) {
        return route(shader, elements, SKY).cls();
    }

    /** GUI/HUD/screen draws and the given mod namespaces stay raster */
    public static boolean rasterOnly(String shader, boolean inWorldPass, Set<String> rasterMods) {
        if (!inWorldPass)
            return true;
        String s = shader == null ? "" : shader;
        if (s.startsWith("rendertype_gui") || s.startsWith("rendertype_text") && !inWorldPass || s.equals("blit_screen") || s.startsWith("blit"))
            return true;
        int colon = s.indexOf(':');
        return colon > 0 && rasterMods.contains(s.substring(0, colon));
    }

    /** vanilla layout spec for a vertex format's element names, or null when an element cannot be placed */
    public static String layout(List<String> elements) {
        StringBuilder sb = new StringBuilder("vanilla:");
        for (int i = 0; i < elements.size(); i++) {
            String e = elements.get(i);
            switch (e) {
                case "Position", "Color", "UV0", "UV1", "UV2", "Normal", "Padding" -> {
                }
                default -> {
                    return null;
                }
            }
            sb.append(i == 0 ? "" : ",").append(e);
        }
        return sb.toString();
    }

    /** a pack pipeline variant: program x vertex layout x render state (blend/depth/cull/colour mask packed by Vulkrow) */
    public record Key(String program, String layout, long state) {}

    // ---- the renderer's ONE volatile read per bind and per draw: bit OBS = observe, bit WORLD = world pass live
    public static final int OBS = 1, WORLD = 2;
    public static volatile int HOOK;
    /** observe mode, kept as a plain mirror of HOOK bit OBS for readers */
    public static boolean OBSERVE;

    public static synchronized void setBit(int bit, boolean on) {
        HOOK = on ? HOOK | bit : HOOK & ~bit;
        OBSERVE = (HOOK & OBS) != 0;
    }
    private static final Map<String, long[]> SEEN = new ConcurrentHashMap<>();

    /** counts one bind: shader -> class/layout (or raster) */
    public static void observe(String shader, List<String> elements, boolean inWorld, Set<String> rasterMods) {
        String cls = rasterOnly(shader, inWorld, rasterMods) ? "raster" : classFor(shader, elements);
        String lay = elements == null ? "?" : layout(elements);
        SEEN.computeIfAbsent(shader + " -> " + (cls == null ? "unmapped" : cls) + " [" + (lay == null ? "unplaceable" : lay) + "]", k -> new long[1])[0]++;
    }

    public static String report() {
        StringBuilder sb = new StringBuilder();
        new TreeMap<>(SEEN).forEach((k, v) -> sb.append(k).append(" x").append(v[0]).append('\n'));
        return sb.toString();
    }

    public static void reset() {
        SEEN.clear();
    }
}
