package net.vulkanmod.config;

import dev.elemore.vulkrow.config.VulkrowOptions;
import net.vulkanmod.config.video.VideoModeSet;

/**
 * Live values of Vulkrow's options, read directly by the renderer ({@code Initializer.CONFIG.field}).
 * The registry that owns defaults, ranges, serialisation and the screen is
 * {@link VulkrowOptions}; the file is {@code config/vulkrow.json}. Field names of the original VulkanMod options are kept
 * because other code reads them. Constructing a Config touches no GLFW or Minecraft class; {@code videoMode} is
 * filled in by Initializer once the monitor is known.
 */
public class Config {
    // ---- ported VulkanMod options (defaults unchanged) ----
    public VideoModeSet.VideoMode videoMode = null;
    public int windowMode = 0;

    public int advCulling = 2;
    public boolean indirectDraw = true;

    public boolean uniqueOpaqueLayer = true;
    public boolean entityCulling = true;
    public int device = -1;
    /** Vulkrow's own device-memory cap in MiB; 0 = automatic (min(60% of the largest VRAM heap, 8 GiB)). */
    public int maxDeviceMemoryMiB = 0;

    public int ambientOcclusion = 1;
    public int frameQueueSize = 2;
    public int builderThreads = 0;

    public boolean backFaceCulling = true;

    // ---- GPU terrain culling techniques (Culling page). Each its own option; ON by default
    // (vulkrow.json files saved before get them once, VulkrowOptions CULL_DEFAULTS_KEY); active only with
    // the world terrain arena (vulkrow.terrain.mdi, DEFAULT_ON) on an indirect-draw device, without RT or a shader pack.
    /** compute frustum test per command against the frame's MVP (sections the async walk kept from the last frame) */
    public boolean cullGpuFrustum = true;
    /** compute horizon test: hidden below opaque section columns near the camera */
    public boolean cullGpuHorizon = true;
    /** compute screen-size test: sections whose box covers no pixel sample */
    public boolean cullGpuScreenSize = true;
    /** compute facing test: per-facing buckets against the section's geometry box (replaces the CPU facing mask) */
    public boolean cullGpuFacing = true;
    /**
     * two-pass Hi-Z occlusion of the opaque layers (previous frame's depth pyramid, then a retest of what only that
     * culled against this frame's pyramid: nothing visible goes missing on fast turns)
     */
    public boolean cullGpuHiZ = true;
    /** the translucent layer through the GPU cull with Hi-Z against the depth it is drawn against (order kept) */
    public boolean cullGpuHiZTranslucent = true;

    // ---- options the pack relied on (seeded from older config files by PackMigration), see VulkrowOptions ----
    /** DEFAULT follows the vanilla Graphics setting, FAST / FANCY override it. */
    public String leavesQuality = "DEFAULT";
    public boolean enableVignette = true;
    // ---- Telemetry tab (replaces the old showFps flag, which vulkrow.json migrates, see VulkrowOptions) ----
    /** Master switch of the on-screen overlay. */
    public boolean telemetryOverlay = false;
    public boolean telFps = true, telAvg = true, telLow1 = true, telLow01 = false, telFrameTime = false, telGraph = false;
    public boolean telGpuBusy = false, telVram = false, telRam = false, telPing = false, telTps = false, telChunks = false;
    public boolean telEntities = false, telRenderDist = false, telFeatures = false, telGenFps = false;
    /** TOP_LEFT / TOP_RIGHT / BOTTOM_LEFT / BOTTOM_RIGHT */
    public String telPosition = "TOP_LEFT";
    /** WHITE / GREEN / CYAN / YELLOW / ORANGE / PINK */
    public String telColor = "WHITE";
    /** F9 / F7 / F12 / PAUSE / SCROLL_LOCK / INSERT / HOME / END / NONE */
    public String telHotkey = "F9";
    /** 50..200 percent */
    public int telScale = 100;
    /** 10..100 percent */
    public int telOpacity = 100;
    /** -1 terrain fog off, 0 vanilla, n > 0 chunks (not verified, treated as vanilla). */
    public int fogDistanceChunks = 0;
    /** Vulkrow leaf culling (Cull Fewer Leaves behaviour) on/off. Off unless migrated from cull-fewer-leaves.toml. */
    public boolean leafCulling = false;
    /** 0..100: share of partly covered inner leaf faces hidden anyway, at random (Cull Fewer Leaves randomRejection). */
    public int leafCullingRejection = 0;
    /** 1..4: layers of leaves before the inside is culled (Cull Fewer Leaves depth). */
    public int leafCullingDepth = 2;
    /** ALWAYS / ONE_FRAME / ZERO_FRAMES (chunk_build_defer_mode in older config files). */
    public String chunkBuildDeferMode = "ALWAYS";
    /** Intent carried over from iris.properties; read-only until the shader pack loader exists. */
    public String shaderPack = "";
    public boolean shadersEnabled = false;
    /** OFF / FSR3 / FSR4 (Vulkrow section of the video settings). OFF = the path. */
    public String upscaler = "OFF";
    /**
     * the ONE render setting (OFF | GLSL | NO_RT | LOW | MEDIUM | HIGH | CRAZY); read before device creation
     * (RtSwitch.configTier). "" = not saved yet: VulkrowOptions.load migrates the old keys (look, rtPreset, renderingLevel,
     * shadersEnabled + shaderPack) once and saves this one.
     */
    public String renderTier = "";
    /** No-RT quality preset LOW | MEDIUM | HIGH | ULTRA (nav.NortPreset: the passes' cost knobs; per-knob options stay at or below it) */
    public String noRtPreset = "HIGH";
    /** No-RT sun shadows OFF | LOW | MEDIUM | HIGH (cascade size 1024 / 2048 / 2048 + PCSS); only the No-RT tier reads it */
    public String noRtShadows = "HIGH"; // the cascaded, contact-shadowed, PCSS preset is the default; NAVIDSON = opt-in Navidson look (one pixelated map)
    /** end of the near shadow cascades in blocks (64..256); the fourth cascade reaches Distant Terrain */
    public int noRtShadowDistance = 128;
    /** No-RT bloom strength in % (0 = off), level-weight radius in % (0 tight .. 100 wide), threshold x 100 (0..400) */
    public int noRtBloom = 100, noRtBloomRadius = 50, noRtBloomThreshold = dev.elemore.vulkrow.nav.post.BloomModel.THRESHOLD_DEFAULT_PCT;
    /** No-RT whole-picture glow in % (the share of the light above the threshold the glow moves; 0 = halos only) */
    public int noRtGlow = dev.elemore.vulkrow.nav.post.BloomModel.GLOW_DEFAULT_PCT;
    /** No-RT light shafts and coloured light fog strength in % (0 = off); fog wall distance in blocks (0 = off) */
    public int noRtShafts = 100, noRtLightFog = 100, noRtFogWall = 0;
    /** No-RT tone map AGX | CLASSIC, exposure AUTO | FIXED, exposure bias in tenths of an EV (-20..20) */
    public String noRtToneMap = "AGX", noRtExposure = "AUTO";
    public int noRtExposureBias = 0;
    /** No-RT RCAS sharpening strength in % (0 = off) */
    public int noRtSharpness = 50;
    /** GI strength in % (0 = the GI passes are not declared) and coloured-light saturation in % */
    public int noRtGi = 100;
    public int noRtLightSaturation = 85;
    /** PCSS penumbra size in % of the default sun disc (0 = hard edges) and screen-space AO strength in % (0 = off) */
    public int noRtShadowSoftness = 100, noRtAo = 60;
    /** screen-space reflection quality in % (0 = sky reflections only) and water wave strength in % (0 = flat) */
    public int noRtReflections = 75, noRtWaterWaves = 100;
    /** NATIVE_AA / QUALITY / BALANCED / PERFORMANCE / ULTRA_PERFORMANCE */
    public String upscaleQuality = "QUALITY";
    /** render scale of a GLSL shader pack (bicubic upscale, never FSR): NATIVE_AA = 1.0 = no pass (default), QUALITY .. ULTRA_PERFORMANCE */
    public String packRenderScale = "NATIVE_AA";
    /** RCAS strength: below 0 = Auto (per mode, Rcas.forRatio), 0 = off, 10..100 = percent. Missing from an old vulkrow.json = Auto. */
    public int upscaleSharpness = -10;
    /** PIXEL_ART (default) | FORMULA | MANUAL | OFF: how the world texture LOD bias is derived */
    public String upscaleMipMode = "PIXEL_ART";
    /** reactive mask source: BASIC (own colour diff) | AUTO (FSR auto-generated) | VOXEL (voxel-aware layers) */
    public String upscaleReactiveMask = "BASIC";
    /** FSR 3.1.6 frame generation (Vulkrow presenter), default off; -Dvulkrow.rw.fg=graph|off overrides */
    public boolean frameGeneration = false;
    /** the bias of MANUAL in tenths of a level, -50 .. 0 */
    public int upscaleMipBias = -10;

    // ---- Animations tab (FancyWorldAnimations features) ----
    public boolean animEnabled = true;
    /** one-shot radius, blocks 8..128 */
    public int animDistance = 32;
    /** permanent layer radius, blocks 8..128 */
    public int animPermanentDistance = 64;
    /** 50..200 percent */
    public int animSpeed = 100;
    public boolean animRedstone = true;
    public boolean animDoors = true, animTrapdoors = true, animFenceGates = true, animLevers = true, animButtons = true, animRepeaters = true;
    public boolean animCauldron = true, animComposter = true, animDripleaf = true, animRedstoneDust = true, animBookshelf = true,
            animCampfire = true;
    public boolean animChest = true, animShulker = true, animLectern = true, animBell = true, animEndFrame = true;
    /** swinging lanterns and chains default ON (an imported config/fwa.json can still switch them off) */
    public boolean animLantern = true, animChain = true;
    /** 0..200 percent */
    public int animSwingIntensity = 100;
    public boolean animSwingWeather = true;
    /** DEFAULT / LINEAR / BOUNCE */
    public String animEasing = "DEFAULT";

    public void write() {
        VulkrowOptions.save();
    }
}
