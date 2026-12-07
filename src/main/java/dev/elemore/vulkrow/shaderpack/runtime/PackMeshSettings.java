package dev.elemore.vulkrow.shaderpack.runtime;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.HashMap;
import java.util.Map;

/**
 * what a loaded pack changes in how the world is MESHED, as Iris's WorldRenderingSettings does when its
 * pipeline is created (IrisRenderingPipeline: setDisableDirectionalShading(!oldLighting), setUseSeparateAo(separateAo),
 * setBlockTypeIds(block.properties {@code layer.*})). Behaviour derived from Iris 1.21.1 (12ea3bf1, LGPL-3.0, read only):
 * <ul>
 *   <li>{@code oldLighting} (default FALSE): unless the pack sets it true, vanilla's directional face shade is OFF: Iris's
 *       MixinClientLevel forces {@code getShade(dir, shaded)}'s flag to false, so every face reads 1.0 (0.9 in a
 *       constant-ambient dimension, the Nether). Earlier, Vulkrow baked 0.5 / 0.6 / 0.8 into every pack's walls and
 *       ceilings (gate: End / cave / Nether frames 8-18 levels darker on walls and ceilings, floors equal).</li>
 *   <li>{@code separateAo} (default false): the vertex colour keeps the tint in rgb and carries the light pipeline's
 *       brightness (AO x face shade) in ALPHA, instead of rgb x brightness with alpha 1 (Iris XHFPTerrainVertex).
 *       Every release pack sets it (Complementary, BSL, Bliss, Photon, Solas, Navidson), and they read AO from gl_Color.a.</li>
 *   <li>{@code layer.solid|cutout|cutout_mipped|translucent = <blocks>} in block.properties: the block's chunk layer
 *       (Iris MixinItemBlockRenderTypes on getChunkRenderType). Complementary and Navidson move glass, glass panes and
 *       beacons to translucent: their connected-glass code runs only in gbuffers_water.</li>
 *   <li>{@code const float ambientOcclusionLevel} (default 1.0, Iris PackDirectives, folded
 *       per program folder): Iris's MixinBlockStateBehavior turns BlockState.getShadeBrightness's value v into
 *       {@code 1 - level x (1 - v)} (0 = no AO darkening at all). Per dimension: the folder the dimension draws with.</li>
 * </ul>
 * Pure (no Minecraft types): the mixins turn names into blocks. Active only while sections are meshed in the pack
 * format ({@link PackStartup#FULL}); installed with the block ids, before the remesh that follows a pack load.
 */
public final class PackMeshSettings {

    /** the pack's settings while a pack's ids are installed (null before the first pack load) */
    public static volatile PackMeshSettings current;

    public final boolean oldLighting;
    public final boolean separateAo;
    /** registry id ("minecraft:glass") -> layer name as Iris's BlockRenderType ("solid", "cutout", "cutout_mipped", "translucent") */
    public final Map<String, String> layers;
    /** Iris ambientOcclusionLevel of the folder in use (1 = vanilla AO) */
    public final float aoLevel;
    /**
     * Iris {@code voxelizeLightBlocks} (PackDirectives, default false; Solas sets it, Bliss with LPV_ENABLED):
     * every {@code minecraft:light} block (an invisible block, RenderShape INVISIBLE) is meshed as one DEGENERATE quad in the
     * cutout_mipped layer, so the pack's vertex shaders, the shadow pass's voxelisation above all, see the light source
     * (Iris's MixinChunkMeshBuildTask.iris$setLightBlock). See {@link #lightBlockQuad}.
     */
    public final boolean voxelizeLightBlocks;

    public PackMeshSettings(boolean oldLighting, boolean separateAo, Map<String, String> layers) {
        this(oldLighting, separateAo, layers, 1.0F, false);
    }

    public PackMeshSettings(boolean oldLighting, boolean separateAo, Map<String, String> layers, float aoLevel) {
        this(oldLighting, separateAo, layers, aoLevel, false);
    }

    public PackMeshSettings(boolean oldLighting, boolean separateAo, Map<String, String> layers, float aoLevel, boolean voxelizeLightBlocks) {
        this.oldLighting = oldLighting;
        this.separateAo = separateAo;
        this.layers = Map.copyOf(layers);
        this.aoLevel = aoLevel;
        this.voxelizeLightBlocks = voxelizeLightBlocks;
    }

    /** the same settings with another folder's ambientOcclusionLevel */
    public PackMeshSettings withAoLevel(float level) {
        return level == aoLevel ? this : new PackMeshSettings(oldLighting, separateAo, layers, level, voxelizeLightBlocks);
    }

    /** the mesher emits the light-block quad now (a pack with voxelizeLightBlocks=true, sections in the pack format) */
    public static boolean voxelizeLightBlocksNow() {
        PackMeshSettings s = active();
        return s != null && s.voxelizeLightBlocks;
    }

    /**
     * the quad Iris meshes for a {@code minecraft:light} block (MixinChunkMeshBuildTask, LGPL-3.0, logic ported):
     * all four vertices at the block's section-local position + 0.25 (a degenerate quad: no fragment anywhere, vertex
     * stages only), uv 0, colour 0 and AO 0 (so alpha 0 with or without separateAo), lightmap block = sky = emission x 16, mc_Entity.x = the state's block.properties id,
     * mc_Entity.y = 0, at_midBlock xyz = 0 (Iris ignoresMidBlock) with the emission in at_midBlock.w. Iris computes the
     * normal of a degenerate quad as zero. The block origin is set so that WideTerrainVertex's midBlock comes out 0.
     */
    public static dev.elemore.vulkrow.shaderpack.mesh.WideTerrainVertex.Quad lightBlockQuad(int lx, int ly, int lz, int emission, int blockId) {
        float x = lx + 0.25f, y = ly + 0.25f, z = lz + 0.25f;
        int light = emission << 4 | emission << 20;
        return new dev.elemore.vulkrow.shaderpack.mesh.WideTerrainVertex.Quad(
                new float[]{x, y, z, x, y, z, x, y, z, x, y, z}, new int[4], new float[4], new float[8], // ao 0: Iris's uninitialised vertex
                new int[]{light, light, light, light}, new float[3], new float[4], new float[]{x - 0.5f, y - 0.5f, z - 0.5f},
                emission, blockId, 0);
    }

    /**
     * Iris PackDirectives: {@code ambientOcclusionLevel} from a folder's folded directives (the plan's frame directives,
     * pack.json iris.folders.*.directives, Iris's value already clamped to 0..1 by PackDirectives); 1 when absent.
     */
    public static float aoLevel(Map<String, String> directives) {
        String v = directives == null ? null : directives.get("ambientOcclusionLevel");
        if (v == null)
            return 1.0F;
        try {
            return Float.parseFloat(v.trim());
        } catch (NumberFormatException e) {
            return 1.0F;
        }
    }

    /** Iris MixinBlockStateBehavior.getShadeBrightness: the value the mesher's AO reads, with a pack's settings active */
    public static float shadeBrightness(float original) {
        PackMeshSettings s = active();
        return s == null ? original : aoApplied(original, s.aoLevel);
    }

    /** {@code 1 - level x (1 - v)}, Iris's formula (float arithmetic as Iris) */
    public static float aoApplied(float original, float level) {
        return 1.0F - level * (1.0F - original);
    }

    /** the settings in effect for meshing now: null without a pack or outside the pack section format */
    public static PackMeshSettings active() {
        PackMeshSettings s = current;
        // RT never runs with FULL (PackStartup.decideFull refuses the RAY_TRACED look), so FULL alone isolates RT meshing
        return s != null && PackStartup.FULL ? s : null;
    }

    /** Iris MixinClientLevel: the {@code shaded} flag getShade really sees */
    public static boolean shaded(boolean shaded) {
        PackMeshSettings s = active();
        return s != null && !s.oldLighting ? false : shaded;
    }

    /** Iris shouldUseSeparateAo, for a mesher that writes the pack section format */
    public static boolean separateAoNow() {
        PackMeshSettings s = active();
        return s != null && s.separateAo;
    }

    /**
     * Vanilla ClientLevel.getShade(direction, shaded) (1.21.1) with the flag as above; {@code face} 0..5 = DOWN, UP,
     * NORTH, SOUTH, WEST, EAST. Offline check of the mixin's effect.
     */
    public static float vanillaShade(int face, boolean shaded, boolean constantAmbientLight) {
        if (!shaded)
            return constantAmbientLight ? 0.9F : 1.0F;
        return switch (face) {
            case 0 -> constantAmbientLight ? 0.9F : 0.5F;
            case 1 -> constantAmbientLight ? 0.9F : 1.0F;
            case 2, 3 -> 0.8F;
            default -> 0.6F;
        };
    }

    /**
     * The vertex colour as Iris writes it (XHFPTerrainVertex): ARGB {@code tint} (alpha as the model gave it) and the
     * light pipeline's brightness {@code br}; separateAo: rgb = tint, alpha = br; else rgb x br, alpha kept.
     */
    public static int vertexArgb(int tint, float br, boolean separateAo) {
        if (separateAo)
            return (tint & 0x00FFFFFF) | (unit8(br) << 24);
        int r = (int) (((tint >>> 16) & 0xFF) * br), g = (int) (((tint >>> 8) & 0xFF) * br), b = (int) ((tint & 0xFF) * br);
        return (tint & 0xFF000000) | clamp8(r) << 16 | clamp8(g) << 8 | clamp8(b);
    }

    /** float to byte by truncation, as Iris's ColorABGR.withAlpha converts */
    private static int unit8(float v) {
        return clamp8((int) (v * 255.0F));
    }

    private static int clamp8(int v) {
        return v < 0 ? 0 : Math.min(v, 255);
    }

    /**
     * Iris ShaderProperties.handleBooleanDirective: "true" / "1" -> TRUE, "false" / "0" -> FALSE, anything else is
     * ignored (warning) and the default applies. The value is the jcpp-preprocessed shaders.properties value exactly as
     * java.util.Properties read it (the dump's properties.flatKeys keep it unchanged).
     */
    static boolean irisBoolean(String value, boolean dflt) {
        if (value == null)
            return dflt;
        if ("true".equals(value) || "1".equals(value))
            return true;
        if ("false".equals(value) || "0".equals(value))
            return false;
        return dflt;
    }

    /** from the front end's dump (pack.json): properties.flatKeys and idMaps.block.layers */
    public static PackMeshSettings of(JsonObject pack) {
        JsonObject flat = pack.has("properties") && pack.getAsJsonObject("properties").has("flatKeys")
                ? pack.getAsJsonObject("properties").getAsJsonObject("flatKeys") : new JsonObject();
        boolean oldLighting = irisBoolean(str(flat, "oldLighting"), false);
        boolean separateAo = irisBoolean(str(flat, "separateAo"), false);
        Map<String, String> layers = new HashMap<>();
        JsonObject block = pack.has("idMaps") && pack.getAsJsonObject("idMaps").has("block")
                ? pack.getAsJsonObject("idMaps").getAsJsonObject("block") : null;
        if (block != null && block.has("layers"))
            for (Map.Entry<String, JsonElement> e : block.getAsJsonObject("layers").entrySet()) {
                JsonArray a = e.getValue().getAsJsonArray();
                for (JsonElement n : a) {
                    String id = n.getAsString();
                    // the dump comes from Iris's own map (one layer per id already)
                    layers.put(id.contains(":") ? id : "minecraft:" + id, e.getKey());
                }
            }
        JsonObject flags = pack.has("properties") && pack.getAsJsonObject("properties").has("flags")
                ? pack.getAsJsonObject("properties").getAsJsonObject("flags") : new JsonObject();
        boolean voxelize = irisBoolean(str(flags, "voxelizeLightBlocks"), false); // Iris PackDirectives orElse(false)
        return new PackMeshSettings(oldLighting, separateAo, layers, 1.0F, voxelize);
    }

    private static String str(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : null;
    }

    @Override
    public String toString() {
        return "oldLighting=" + oldLighting + " separateAo=" + separateAo + " layers=" + layers.size() + " aoLevel=" + aoLevel
                + " voxelizeLightBlocks=" + voxelizeLightBlocks;
    }
}
