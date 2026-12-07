package dev.elemore.vulkrow.shaderpack;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The macros Vulkrow defines for every pack source and for the properties files (OptiFine "Standard Macros",
 * Iris additions). Packs gate whole features on these, so what Vulkrow reports is a decision, recorded here:
 * <ul>
 *   <li>{@code MC_VERSION 12101}; {@code MC_GL_VERSION} / {@code MC_GLSL_VERSION} as Iris parses the GL driver's strings
 *       ({@link GlEnv}: "46" / 460 on Mesa, 460 / 460 on NVIDIA); the translated code itself is always GLSL 4.60 through SPIR-V.</li>
 *   <li>{@code IS_IRIS} and {@code IRIS_VERSION 10814}: packs (Complementary) refuse to run or show "install
 *       Iris" overlays without them, and select Iris-only code paths (Iris 1.8.14 is what the OpenGL pack runs).
 *       Vulkrow behaves as Iris does for every pack-visible contract, so claiming Iris is accurate in effect.</li>
 *   <li>{@code IRIS_FEATURE_*} only for features Vulkrow will serve (see {@link #SERVED_FEATURES}); a feature
 *       flag defined but not served sends every program down a branch that cannot work.</li>
 *   <li>vendor / renderer / OS / MC_&lt;extension&gt; from the {@link Env}'s {@link GlEnv} (the GL driver Iris
 *       would run on beside the game's Vulkan device and OS; {@code -Dvulkrow.pack.env=<profile>} pins it), MC_MIPMAP_LEVEL
 *       from Minecraft's mipmap option.</li>
 *   <li>{@code MC_RENDER_STAGE_*} constants: values in the order of the OptiFine list, NONE = 0.</li>
 *   <li>LODs: with Vulkrow's LOD renderer on ({@link Env#vista}), a pack with {@code vista_*} programs gets
 *       {@code VISTA} (Navidson's contract), else a pack with {@code dh_*} programs gets {@code DISTANT_HORIZONS} and
 *       its {@code dh_*} programs draw Vulkrow's LODs (the Distant Horizons program set as Iris exposes it to packs;
 *       interface names only, no DH or Iris code). {@link #lodPath} decides; neither macro without LODs.</li>
 * </ul>
 */
public final class StandardMacros {

    /** Iris feature flags Vulkrow serves (plan). Not served: see {@link #KNOWN_FEATURES}. */
    public static final Set<String> SERVED_FEATURES = Set.of("SEPARATE_HARDWARE_SAMPLERS", "PER_BUFFER_BLENDING",
            "COMPUTE_SHADERS", "ENTITY_TRANSLUCENT", "SSBO", "CUSTOM_IMAGES", "HIGHER_SHADOWCOLOR",
            "BLOCK_EMISSION_ATTRIBUTE", "REVERSED_CULLING", "CAN_DISABLE_WEATHER");

    /**
     * TESS: the flags served on this machine: {@link #SERVED_FEATURES} plus TESSELLATION_SHADERS when the device has
     * {@code tessellationShader} ({@link dev.elemore.vulkrow.vk.DeviceProfile#tessellationServed}).
     * Iris serves it on every GL 4.0 driver (FeatureFlags: supportsTesselation).
     */
    public static Set<String> served() {
        return served(dev.elemore.vulkrow.vk.DeviceProfile.tessellationServed());
    }

    public static Set<String> served(boolean tessellation) {
        if (!tessellation)
            return SERVED_FEATURES;
        Set<String> s = new java.util.HashSet<>(SERVED_FEATURES);
        s.add("TESSELLATION_SHADERS");
        return Set.copyOf(s);
    }

    /** Iris FeatureFlags.getValue: the old spelling TESSELATION_SHADERS names the same flag (for reading the stages only) */
    public static String canonical(String flag) {
        String f = flag.toUpperCase(java.util.Locale.ROOT);
        return f.equals("TESSELATION_SHADERS") ? "TESSELLATION_SHADERS" : f;
    }

    /**
     * the macros GLSL sources (and block.properties etc.) see. Iris defines IRIS_FEATURE_&lt;flag&gt;
     * for every usable flag only while preprocessing shaders.properties (ShaderPack:170-173); the program sources get
     * the environment defines plus IRIS_FEATURE_&lt;flag&gt; for each valid flag of {@code iris.features.optional}, spelled
     * as the pack wrote it (ShaderPack:246-252). Required flags are NOT defined in the sources.
     */
    public static Map<String, String> sourceView(Map<String, String> std, java.util.Collection<String> optional, Set<String> served) {
        Map<String, String> m = new LinkedHashMap<>();
        std.forEach((k, v) -> {
            if (!k.startsWith("IRIS_FEATURE_"))
                m.put(k, v);
        });
        for (String f : optional)
            if (served.contains(f.toUpperCase(java.util.Locale.ROOT)))
                m.put("IRIS_FEATURE_" + f, "");
        return m;
    }

    /**
     * Every flag the public Iris pack-format docs define (iris-loader.md section 19), served or not. A required
     * flag outside SERVED_FEATURES is a hard error either way; the split only changes the message and pack.json
     * ("unknown" = no such Iris flag, probably a typo). Served: CAN_DISABLE_WEATHER (the pack's
     * {@code weather} property switches rain/snow and rain particles off as in Iris) and REVERSED_CULLING
     * ({@code shadow.culling=reversed} selects Iris' safe-zone shadow section culling). Not served, deliberately:
     * FADE_VARIABLE (no chunk fade), TEXTURE_FILTERING. TESSELLATION_SHADERS is served by device ({@link #served()}, TESS);
     * the old spelling TESSELATION_SHADERS is never served (Iris: FeatureFlags.isInvalid), it only selects the stages.
     */
    public static final Set<String> KNOWN_FEATURES = Set.of("BLOCK_EMISSION_ATTRIBUTE", "CAN_DISABLE_WEATHER",
            "COMPUTE_SHADERS", "ENTITY_TRANSLUCENT", "PER_BUFFER_BLENDING", "REVERSED_CULLING", "CUSTOM_IMAGES",
            "HIGHER_SHADOWCOLOR", "SEPARATE_HARDWARE_SAMPLERS", "SSBO", "TESSELLATION_SHADERS", "TESSELATION_SHADERS",
            "FADE_VARIABLE", "TEXTURE_FILTERING");

    /** why a flag is refused: null = served */
    public static String featureProblem(String f, Set<String> served) {
        if (served.contains(f))
            return null;
        return KNOWN_FEATURES.contains(f) ? "an Iris feature flag Vulkrow does not serve" : "not an Iris feature flag";
    }

    public static final List<String> RENDER_STAGES = List.of("NONE", "SKY", "SUNSET", "CUSTOM_SKY", "SUN", "MOON",
            "STARS", "VOID", "TERRAIN_SOLID", "TERRAIN_CUTOUT_MIPPED", "TERRAIN_CUTOUT", "ENTITIES", "BLOCK_ENTITIES",
            "DESTROY", "OUTLINE", "DEBUG", "HAND_SOLID", "TERRAIN_TRANSLUCENT", "TRIPWIRE", "PARTICLES", "CLOUDS",
            "RAIN_SNOW", "WORLD_BORDER", "HAND_TRANSLUCENT");

    /** GL extensions a 4.60 core driver exposes that packs test with #ifdef; all are core in 4.60 / Vulkan. */
    public static final List<String> EXTENSION_MACROS = List.of("GL_ARB_shader_image_load_store",
            "GL_ARB_shader_storage_buffer_object", "GL_ARB_compute_shader", "GL_ARB_gpu_shader5",
            "GL_ARB_shading_language_packing", "GL_ARB_explicit_attrib_location", "GL_ARB_shader_texture_lod",
            "GL_ARB_texture_gather", "GL_ARB_shader_bit_encoding", "GL_ARB_separate_shader_objects",
            "GL_ARB_conservative_depth", "GL_ARB_derivative_control", "GL_ARB_texture_query_levels",
            "GL_ARB_texture_query_lod", "GL_ARB_shading_language_420pack", "GL_ARB_arrays_of_arrays",
            "GL_ARB_shader_atomic_counters", "GL_ARB_texture_cube_map_array", "GL_ARB_gpu_shader_fp64",
            "GL_ARB_shader_draw_parameters", "GL_ARB_enhanced_layouts", "GL_EXT_gpu_shader4",
            "GL_KHR_shader_subgroup_basic", "GL_KHR_shader_subgroup_vote", "GL_KHR_shader_subgroup_arithmetic",
            "GL_KHR_shader_subgroup_ballot", "GL_KHR_shader_subgroup_shuffle");

    /**
     * What the macros describe. {@code vista}: Vulkrow's LOD renderer draws far terrain (the name predates; it means
     * "LODs present" for every LOD program set). {@code lodPrefer}: which program set serves the LODs when a pack has
     * both ("auto" = vista_* first, "dh", "vista", "none").
     */
    public record Env(GlEnv gl, boolean vista, boolean labPbr, Set<String> features, String lodPrefer, int mipmapLevel) {
        /** Minecraft's default mipmapLevels (4): offline runs */
        public static final int DEFAULT_MIPMAP = 4;

        /**
         * Offline / tests: {@code -Dvulkrow.pack.env} when set, else a test PC ({@code amd-linux}). The game uses {@link #current()}.
         */
        public static Env defaults() {
            return new Env(GlEnv.defaults(), true, true, served(), "auto", DEFAULT_MIPMAP);
        }

        /**
         * the game's environment: the GL profile for the Vulkan device in use and this OS (or the pinned
         * {@code -Dvulkrow.pack.env}), Minecraft's mipmap level (set by the runtime before a load, {@link #gameMipmap}).
         */
        public static Env current() {
            var p = dev.elemore.vulkrow.vk.DeviceProfile.game();
            GlEnv g = p == dev.elemore.vulkrow.vk.DeviceProfile.NONE ? GlEnv.defaults()
                    : GlEnv.forDevice(p.offered.vendorId, p.offered.name, System.getProperty("os.name"));
            return new Env(g, true, true, served(), "auto", gameMipmap);
        }

        /** Minecraft options.mipmapLevels() as the runtime last saw it (Iris reads it when it builds the pipeline) */
        public static volatile int gameMipmap = DEFAULT_MIPMAP;

        public String vendor() {
            return gl.vendorMacro();
        }

        public String renderer() {
            return gl.rendererMacro();
        }

        public String os() {
            return gl.os();
        }

        public Env withLod(boolean on, String prefer) {
            return new Env(gl, on, labPbr, features, prefer == null ? "auto" : prefer, mipmapLevel);
        }

        public Env withVista(boolean on) {
            return new Env(gl, on, labPbr, features, lodPrefer, mipmapLevel);
        }

        public Env withFeatures(Set<String> f) {
            return new Env(gl, vista, labPbr, f, lodPrefer, mipmapLevel);
        }

        public Env withGl(GlEnv g) {
            return new Env(g, vista, labPbr, features, lodPrefer, mipmapLevel);
        }

        public Env withMipmap(int levels) {
            return new Env(gl, vista, labPbr, features, lodPrefer, levels);
        }
    }

    /** which program set draws Vulkrow's LODs for one pack. */
    public enum LodPath { NONE, VISTA, DH }

    /** {@code hasVista} / {@code hasDh}: the pack ships vista_terrain / dh_terrain in some program folder. */
    public static LodPath lodPath(Env env, boolean hasVista, boolean hasDh) {
        if (!env.vista())
            return LodPath.NONE;
        return switch (env.lodPrefer()) {
            case "none" -> LodPath.NONE;
            case "dh" -> hasDh ? LodPath.DH : hasVista ? LodPath.VISTA : LodPath.NONE;
            default -> hasVista ? LodPath.VISTA : hasDh ? LodPath.DH : LodPath.NONE;
        };
    }

    /** the pack's LOD path from its files (any program folder: root, worldN, dimension folders). */
    public static LodPath lodPath(Env env, PackSource pack) {
        boolean v = false, d = false;
        for (String p : pack.paths()) {
            String f = p.substring(p.lastIndexOf('/') + 1).toLowerCase(java.util.Locale.ROOT);
            if (f.equals("vista_terrain.vsh") || f.equals("vista_terrain.fsh"))
                v = true;
            if (f.equals("dh_terrain.vsh") || f.equals("dh_terrain.fsh"))
                d = true;
        }
        return lodPath(env, v, d);
    }

    private StandardMacros() {}

    /** Macros for GLSL sources and for the properties files (Cpp-ready: name -> body); VISTA when LODs are on. */
    public static Map<String, String> of(Env env) {
        return of(env, env.vista() ? LodPath.VISTA : LodPath.NONE);
    }

    /** macros with the pack's LOD path: VISTA (vista_* programs) or DISTANT_HORIZONS (dh_* programs) or neither. */
    public static Map<String, String> of(Env env, LodPath lod) {
        Map<String, String> m = new LinkedHashMap<>();
        // Iris's order (StandardMacros.createStandardEnvironmentDefines 46-56) with the values Iris derives from
        // the GL strings of the environment's driver (GlEnv): on Mesa MC_GL_VERSION is "46" (Iris's SEMVER quirk), NVIDIA 460
        m.put("MC_VERSION", "12101");
        m.put("MC_MIPMAP_LEVEL", String.valueOf(env.mipmapLevel()));
        m.put("MC_GL_VERSION", env.gl().glVersionMacro());
        m.put("MC_GLSL_VERSION", env.gl().glslVersionMacro());
        m.put("MC_OS_" + env.os(), "");
        // exactly one vendor and one renderer macro, as Iris (StandardMacros.getVendor / getRenderer):
        // an AMD card under Iris reports "OpenGL Vendor: AMD" -> MC_GL_VENDOR_AMD only (no _ATI, which only an
        // "ATI..." vendor string gives); no MC_FXAA_LEVEL (OptiFine only, Iris never defines it)
        m.put("MC_GL_VENDOR_" + env.vendor(), "");
        m.put("MC_GL_RENDERER_" + env.renderer(), "");
        for (String e : env.gl().extensionMacros()) // Iris getGlExtensions: "MC_" + every driver extension; Vulkrow: the served ones
            m.put(e, "");
        m.put("MC_NORMAL_MAP", "");
        m.put("MC_SPECULAR_MAP", "");
        m.put("MC_RENDER_QUALITY", "1.0");
        m.put("MC_SHADOW_QUALITY", "1.0");
        m.put("MC_HAND_DEPTH", "0.125");
        if (env.labPbr()) {
            m.put("MC_TEXTURE_FORMAT_LAB_PBR", "");
            m.put("MC_TEXTURE_FORMAT_LAB_PBR_1_3", "");
        }
        for (int i = 0; i < RENDER_STAGES.size(); i++)
            m.put("MC_RENDER_STAGE_" + RENDER_STAGES.get(i), String.valueOf(i));
        m.put("IS_IRIS", "");
        m.put("IRIS_VERSION", "10814"); // the Iris the OpenGL pack runs: iris-fabric-1.8.14-beta.1+mc1.21.1
        // Iris defines both unconditionally (StandardMacros.createStandardEnvironmentDefines 56-57).
        // Without the first, Complementary / Navidson #undef FANCY_GLASS (common.glsl "IS_IRIS && !IRIS_HAS_TRANSLUCENCY_SORTING");
        // Vulkrow sorts translucent quads per section (SortTransparencyTask). Without the second, Photon's block.properties
        // skips its whole %tag block (#if IRIS_TAG_SUPPORT > 1); tag entries resolve in PackIdMaps (Iris BlockMaterialMapping.addTag).
        m.put("IRIS_HAS_TRANSLUCENCY_SORTING", "");
        m.put("IRIS_TAG_SUPPORT", "2");
        for (String f : new java.util.TreeSet<>(env.features())) // sorted: Set.of order is random per JVM
            m.put("IRIS_FEATURE_" + f, "");
        // Distant Horizons material classes (DH public API enum order, UNVERIFIED against Iris): Navidson's
        // dh_* and vista_* programs compare against them; Vista writes them in its vertex half.
        String[] dh = {"UNKNOWN", "LEAVES", "STONE", "WOOD", "METAL", "DIRT", "LAVA", "DEEPSLATE", "SNOW", "SAND",
                "TERRACOTTA", "NETHER_STONE", "WATER", "GRASS", "AIR", "ILLUMINATED"};
        for (int i = 0; i < dh.length; i++)
            m.put("DH_BLOCK_" + dh[i], String.valueOf(i));
        m.putAll(IrisDefines.defines()); // BIOME_* / CAT_* / PPT_* like Iris (programs and shaders.properties)
        if (lod == LodPath.VISTA)
            m.put("VISTA", "");
        else if (lod == LodPath.DH)
            m.put("DISTANT_HORIZONS", "");
        return m;
    }

    /**
     * the environment defines Iris's own loader receives (Iris StandardMacros / IrisDefines): the standard
     * macros without IRIS_FEATURE_&lt;flag&gt;, which Iris's ShaderPack adds itself (every usable flag for shaders.properties,
     * only the pack's valid optional flags for GLSL, ShaderPack 186-189 / 259-262).
     */
    public static Map<String, String> irisEnvironment(Map<String, String> std) {
        Map<String, String> m = new LinkedHashMap<>(std);
        m.keySet().removeIf(k -> k.startsWith("IRIS_FEATURE_"));
        return m;
    }

    /** Extension macros the GLSL compiler defines before the first line (not visible to properties files). */
    public static Map<String, String> glslOnly() {
        Map<String, String> m = new LinkedHashMap<>();
        for (String e : EXTENSION_MACROS)
            m.put(e, "1");
        return m;
    }
}
