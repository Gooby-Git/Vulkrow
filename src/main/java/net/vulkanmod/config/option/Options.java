package net.vulkanmod.config.option;

import dev.elemore.vulkrow.config.Availability;
import dev.elemore.vulkrow.config.VulkrowOptions;
import dev.elemore.vulkrow.config.VulkrowOptions.Opt;
import dev.elemore.vulkrow.ui.CapabilityReport;
import dev.elemore.vulkrow.tier.RenderTier;
import net.minecraft.ChatFormatting;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.vulkanmod.Initializer;
import net.vulkanmod.config.gui.OptionBlock;
import net.vulkanmod.config.video.VideoModeManager;
import net.vulkanmod.config.video.VideoModeSet;
import net.vulkanmod.vulkan.device.DeviceManager;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * Builds the screen's option pages from {@link VulkrowOptions}. Every row is a registry entry turned into a widget model by
 * {@link #toOption(Opt)}; the only hand-built rows are the resolution / refresh rate pair (they depend on each other)
 * and the read-only Shaders and About rows.
 */
public abstract class Options {
    public static boolean fullscreenDirty = false;

    private static Minecraft mc() {
        return Minecraft.getInstance();
    }

    // =====================================================================================================
    // Registry entry -> widget model
    // =====================================================================================================

    @SuppressWarnings("unchecked")
    public static <T> Option<?> toOption(Opt<T> o) {
        Component name = o.displayName();
        Option<?> option;
        if (o.type == Boolean.class) {
            Opt<Boolean> b = (Opt<Boolean>) o;
            option = new SwitchOption(name, b::apply, b::get);
        } else if (o.type == Integer.class && o.choices == null) {
            Opt<Integer> i = (Opt<Integer>) o;
            option = new RangeOption(name, i.min, i.maxValue(), i.step,
                    v -> i.label != null ? i.label.apply(v) : Component.literal(String.valueOf(v)),
                    i::apply, i::get);
        } else {
            T[] values = o.choices.toArray((T[]) Array.newInstance(o.type, o.choices.size()));
            CyclingOption<T> c = new CyclingOption<>(name, values, o::apply, o::get);
            c.setTranslator(v -> o.label != null ? o.label.apply(v) : Component.literal(String.valueOf(v)));
            if (o.choiceUnavailable != null) c.setValueReason(o.choiceUnavailable);
            option = c;
        }
        option.setUnavailable(o::unavailableReason);
        option.setTooltipSupplier(tooltipOf(o));
        return option;
    }

    /** Main tooltip, then the option's note, what applying costs, and the reason when it is greyed. */
    private static Supplier<Component> tooltipOf(Opt<?> o) {
        return () -> {
            MutableComponent out = Component.empty().append(Component.translatable(o.tooltipKey));
            if (o.noteKey != null)
                out.append("\n").append(Component.translatable(o.noteKey).withStyle(ChatFormatting.GRAY));
            String cost = switch (o.reload) {
                case RESTART -> "vulkrow.screen.needsRestart";
                case RELOAD_CHUNKS -> "vulkrow.screen.reloadsChunks";
                case RELOAD_RESOURCES -> "vulkrow.screen.reloadsResources";
                default -> null;
            };
            if (cost != null) out.append("\n").append(Component.translatable(cost).withStyle(ChatFormatting.YELLOW));
            Component why = o.unavailableReason();
            if (why != null)
                out.append("\n").append(Component.translatable("vulkrow.screen.unavailable", why).withStyle(ChatFormatting.RED));
            return out;
        };
    }

    private static Option<?>[] rows(Opt<?>... opts) {
        Option<?>[] out = new Option<?>[opts.length];
        for (int i = 0; i < opts.length; i++) out[i] = toOption(opts[i]);
        return out;
    }

    private static OptionBlock block(Opt<?>... opts) {
        return new OptionBlock("", rows(opts));
    }

    // =====================================================================================================
    // Pages
    // =====================================================================================================

    public static OptionBlock[] getVideoOpts() {
        var config = Initializer.CONFIG;
        var videoMode = config.videoMode;
        var videoModeSet = VideoModeManager.getFromVideoMode(videoMode);

        if (videoModeSet == null) {
            videoModeSet = VideoModeSet.getDummy();
            videoMode = videoModeSet.getVideoMode(-1);
        }

        VideoModeManager.selectedVideoMode = videoMode;
        var refreshRates = videoModeSet.getRefreshRates();

        CyclingOption<Integer> refreshRate = (CyclingOption<Integer>) new CyclingOption<>(
                Component.translatable("vulkanmod.options.refreshRate"),
                refreshRates.toArray(new Integer[0]),
                (value) -> {
                    VideoModeManager.selectedVideoMode.refreshRate = value;
                    VideoModeManager.applySelectedVideoMode();

                    if (mc().options.fullscreen().get())
                        fullscreenDirty = true;
                },
                () -> VideoModeManager.selectedVideoMode.refreshRate)
                .setTranslator(rr -> Component.nullToEmpty(rr.toString()))
                .setTooltip(Component.translatable("vulkrow.options.refreshRate.tooltip"));

        Option<VideoModeSet> resolutionOption = new CyclingOption<>(
                Component.translatable("options.fullscreen.resolution"),
                VideoModeManager.getVideoResolutions(),
                (value) -> {
                    VideoModeManager.selectedVideoMode = value.getVideoMode(refreshRate.getNewValue());
                    VideoModeManager.applySelectedVideoMode();

                    if (mc().options.fullscreen().get())
                        fullscreenDirty = true;
                },
                () -> {
                    var selectedVideoMode = VideoModeManager.selectedVideoMode;
                    var selectedVideoModeSet = VideoModeManager.getFromVideoMode(selectedVideoMode);

                    return selectedVideoModeSet != null ? selectedVideoModeSet : VideoModeSet.getDummy();
                })
                .setTranslator(resolution -> Component.nullToEmpty(resolution.toString()))
                .setTooltip(Component.translatable("vulkrow.options.resolution.tooltip"));

        resolutionOption.setOnChange(() -> {
            var newVideoMode = resolutionOption.getNewValue();
            var newRefreshRates = newVideoMode.getRefreshRates().toArray(new Integer[0]);

            refreshRate.setValues(newRefreshRates);
            refreshRate.setNewValue(newRefreshRates[newRefreshRates.length - 1]);
        });

        return new OptionBlock[]{
                new OptionBlock("", concat(new Option<?>[]{resolutionOption, refreshRate},
                        rows(VulkrowOptions.WINDOW_MODE, VulkrowOptions.FRAMERATE_LIMIT, VulkrowOptions.VSYNC))),
                block(VulkrowOptions.GUI_SCALE, VulkrowOptions.GAMMA),
                block(VulkrowOptions.VIEW_BOBBING, VulkrowOptions.ATTACK_INDICATOR, VulkrowOptions.AUTOSAVE_INDICATOR)
        };
    }

    public static OptionBlock[] getQualityOpts() {
        return new OptionBlock[]{
                block(VulkrowOptions.RENDER_DISTANCE, VulkrowOptions.SIMULATION_DISTANCE, VulkrowOptions.PRIORITIZE_CHUNK_UPDATES),
                block(VulkrowOptions.GRAPHICS, VulkrowOptions.PARTICLES, VulkrowOptions.CLOUDS, VulkrowOptions.AMBIENT_OCCLUSION,
                        VulkrowOptions.BIOME_BLEND, VulkrowOptions.LEAVES_QUALITY),
                block(VulkrowOptions.ENTITY_SHADOWS, VulkrowOptions.ENTITY_DISTANCE_SCALING, VulkrowOptions.MIPMAPS),
                block(VulkrowOptions.DISTORTION_EFFECTS, VulkrowOptions.FOV_EFFECTS, VulkrowOptions.GLINT_SPEED, VulkrowOptions.GLINT_STRENGTH,
                        VulkrowOptions.MENU_BLURRINESS),
                block(VulkrowOptions.ENABLE_VIGNETTE, VulkrowOptions.FOG_DISTANCE_CHUNKS, VulkrowOptions.LEAF_CULLING, VulkrowOptions.LEAF_CULLING_DEPTH,
                        VulkrowOptions.LEAF_CULLING_REJECTION)
        };
    }

    public static OptionBlock[] getDistantTerrainOpts() { return dev.elemore.vulkrow.lod.config.LodOptions.page(); }

    public static OptionBlock[] getPerformanceOpts() {
        return new OptionBlock[]{
                block(VulkrowOptions.ADV_CULLING, VulkrowOptions.ENTITY_CULLING, VulkrowOptions.UNIQUE_OPAQUE_LAYER,
                        VulkrowOptions.BACKFACE_CULLING, VulkrowOptions.INDIRECT_DRAW),
                block(VulkrowOptions.BUILDER_THREADS, VulkrowOptions.CHUNK_BUILD_DEFER_MODE, VulkrowOptions.FRAME_QUEUE_SIZE,
                        dev.elemore.vulkrow.perf.PerfOptions.PRESENT_MODE),
                // chunk streaming switches (defaults, all on)
                block(dev.elemore.vulkrow.perf.PerfOptions.BLOCK_GEOMETRY_CACHE, dev.elemore.vulkrow.perf.PerfOptions.BULK_CHUNK_UPDATES,
                        dev.elemore.vulkrow.perf.PerfOptions.INTAKE_BUDGET, dev.elemore.vulkrow.perf.PerfOptions.MEMORY_POOL),
                // shader and pipeline pre-compiling, with progress
                new OptionBlock("", concat(rows(dev.elemore.vulkrow.perf.PerfOptions.PIPELINE_PREWARM, dev.elemore.vulkrow.perf.PerfOptions.PIPELINE_DISK_CACHE,
                        dev.elemore.vulkrow.perf.PerfOptions.SPIRV_DISK_CACHE), new Option<?>[]{
                        info("performance.precompile", () -> Component.literal(net.vulkanmod.vulkan.shader.PipelinePrewarm.progressLine())),
                        info("performance.memoryPool", () -> Component.literal(dev.elemore.vulkrow.perf.AreaArena.statsLine()))}))
        };
    }

    /**
     * the Culling page (every GPU culling technique a player option). The CPU culling rows
     * stay on the Performance page; these need the world terrain arena on an indirect-draw device and are greyed with
     * the reason otherwise. Hi-Z occlusion (opaque two-pass) and translucent Hi-Z, a block of their own.
     */
    public static OptionBlock[] getCullingOpts() {
        return new OptionBlock[]{
                block(VulkrowOptions.CULL_GPU_FRUSTUM, VulkrowOptions.CULL_GPU_FACING, VulkrowOptions.CULL_GPU_SCREEN_SIZE, VulkrowOptions.CULL_GPU_HORIZON),
                block(VulkrowOptions.CULL_GPU_HIZ, VulkrowOptions.CULL_GPU_HIZ_TRANSLUCENT)
        };
    }

    /**
     * The Vulkrow section: no shader selection screen. ONE look switch (ray
     * tracing <-> Navidson; greyed until both exist), the upscaler rows (live, wired to the runtime switches by
     * UpscaleSettings, unavailable choices name their reason) and frame generation (greyed until Phase 8). Navidson's
     * own options get no screen.
     */
    public static OptionBlock[] getShadersOpts() {
        Option<?> tier = toOption(VulkrowOptions.RENDER_TIER); // the seven tiers; unavailable ones name their reason
        InfoOption tierButton = tierButton(tier);
        Option<?> fg = toOption(VulkrowOptions.FRAME_GENERATION); // a real switch now (greyed with its reason)
        return new OptionBlock[]{
                new OptionBlock("", new Option<?>[]{tier, tierButton}),
                new OptionBlock("", new Option<?>[]{toOption(VulkrowOptions.NO_RT_PRESET)}), // the quality preset over the rows below
                new OptionBlock("", new Option<?>[]{toOption(VulkrowOptions.NO_RT_SHADOWS), toOption(VulkrowOptions.NO_RT_SHADOW_DISTANCE),
                        toOption(VulkrowOptions.NO_RT_SHADOW_SOFTNESS), toOption(VulkrowOptions.NO_RT_AO)}),
                new OptionBlock("", new Option<?>[]{toOption(VulkrowOptions.NO_RT_BLOOM), toOption(VulkrowOptions.NO_RT_BLOOM_RADIUS),
                        toOption(VulkrowOptions.NO_RT_BLOOM_THRESHOLD), toOption(VulkrowOptions.NO_RT_GLOW)}),
                new OptionBlock("", new Option<?>[]{toOption(VulkrowOptions.NO_RT_TONE_MAP), toOption(VulkrowOptions.NO_RT_EXPOSURE),
                        toOption(VulkrowOptions.NO_RT_EXPOSURE_BIAS), toOption(VulkrowOptions.NO_RT_SHARPNESS),
                        toOption(VulkrowOptions.NO_RT_GI), toOption(VulkrowOptions.NO_RT_LIGHT_SATURATION)}),
                new OptionBlock("", new Option<?>[]{toOption(VulkrowOptions.NO_RT_REFLECTIONS), toOption(VulkrowOptions.NO_RT_WATER_WAVES)}),
                new OptionBlock("", new Option<?>[]{toOption(VulkrowOptions.NO_RT_SHAFTS), toOption(VulkrowOptions.NO_RT_LIGHT_FOG),
                        toOption(VulkrowOptions.NO_RT_FOG_WALL)}),
                new OptionBlock("", new Option<?>[]{toOption(VulkrowOptions.UPSCALER), toOption(VulkrowOptions.UPSCALE_QUALITY),
                        toOption(VulkrowOptions.UPSCALE_SHARPNESS), toOption(VulkrowOptions.UPSCALE_MIP_MODE),
                        toOption(VulkrowOptions.UPSCALE_MIP_BIAS), toOption(VulkrowOptions.UPSCALE_REACTIVE), fg})};
    }

    /**
     * button rule: one row under the tier row. OFF/GLSL: "Shader Settings"; NO_RT..CRAZY: "Advanced Options".
     * The label follows the tier as picked on the screen (before Apply). Shader Settings opens the pack screen;
     * Advanced Options is greyed (its options are on this tab).
     */
    private static InfoOption tierButton(Option<?> tierRow) {
        java.util.function.Supplier<RenderTier> picked = () -> tierRow.getNewValue() instanceof RenderTier t ? t : RenderTier.OFF;
        InfoOption b = new InfoOption(Component.translatable(RenderTier.OFF.buttonKey()), () -> Component.literal(">"));
        b.setNameSupplier(() -> Component.translatable(picked.get().buttonKey()));
        b.setTooltip(Component.translatable("vulkrow.shaders.button.tooltip"));
        // NO_RT..CRAZY options live on this tab, so "Advanced Options" has no screen: greyed with a pointer
        b.setUnavailable(() -> picked.get().advancedOptionsButton() ? Component.translatable("vulkrow.shaders.advancedOptions.below") : null);
        b.setOnClick(() -> {
            if (picked.get().advancedOptionsButton()) return;
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            mc.setScreen(dev.elemore.vulkrow.ui.TierScreens.shaderSettings(mc.screen));
        });
        return b;
    }

    /** The Telemetry tab: what the overlay shows, how it looks, the toggle key and the CSV recording. */
    public static OptionBlock[] getTelemetryOpts() {
        return new OptionBlock[]{
                block(VulkrowOptions.TEL_OVERLAY, VulkrowOptions.TEL_HOTKEY),
                block(VulkrowOptions.TEL_FPS, VulkrowOptions.TEL_AVG, VulkrowOptions.TEL_LOW1, VulkrowOptions.TEL_LOW01,
                        VulkrowOptions.TEL_FRAME_TIME, VulkrowOptions.TEL_GRAPH, VulkrowOptions.TEL_GEN_FPS),
                block(VulkrowOptions.TEL_GPU_BUSY, VulkrowOptions.TEL_VRAM, VulkrowOptions.TEL_RAM),
                block(VulkrowOptions.TEL_PING, VulkrowOptions.TEL_TPS, VulkrowOptions.TEL_CHUNKS, VulkrowOptions.TEL_ENTITIES,
                        VulkrowOptions.TEL_RENDER_DIST, VulkrowOptions.TEL_FEATURES),
                block(VulkrowOptions.TEL_POSITION, VulkrowOptions.TEL_SCALE, VulkrowOptions.TEL_OPACITY, VulkrowOptions.TEL_COLOR),
                block(VulkrowOptions.TEL_RECORD)
        };
    }

    /** The Animations tab: master switch and radii, per-feature toggles, swing and easing. */
    public static OptionBlock[] getAnimationOpts() {
        String noteKey = dev.elemore.vulkrow.anim.AnimCompat.noteKey(dev.elemore.vulkrow.anim.AnimRuntime.fwaLoaded(), dev.elemore.vulkrow.anim.ber.BerGate.ebe());
        OptionBlock[] rows = animationRows();
        if (noteKey == null) return rows;
        InfoOption note = new InfoOption(Component.translatable("vulkrow.anim.note.name"), () -> Component.translatable(noteKey));
        note.setTooltip(Component.translatable(noteKey + ".tooltip"));
        OptionBlock[] out = new OptionBlock[rows.length + 1];
        out[0] = new OptionBlock("", new Option<?>[]{note});
        System.arraycopy(rows, 0, out, 1, rows.length);
        return out;
    }

    private static OptionBlock[] animationRows() {
        return new OptionBlock[]{
                block(VulkrowOptions.ANIM_ENABLED, VulkrowOptions.ANIM_DISTANCE, VulkrowOptions.ANIM_PERMANENT_DISTANCE, VulkrowOptions.ANIM_SPEED,
                        VulkrowOptions.ANIM_EASING, VulkrowOptions.ANIM_REDSTONE),
                block(VulkrowOptions.ANIM_DOORS, VulkrowOptions.ANIM_TRAPDOORS, VulkrowOptions.ANIM_FENCE_GATES, VulkrowOptions.ANIM_LEVERS,
                        VulkrowOptions.ANIM_BUTTONS, VulkrowOptions.ANIM_REPEATERS),
                block(VulkrowOptions.ANIM_CAULDRON, VulkrowOptions.ANIM_COMPOSTER, VulkrowOptions.ANIM_DRIPLEAF, VulkrowOptions.ANIM_REDSTONE_DUST,
                        VulkrowOptions.ANIM_BOOKSHELF, VulkrowOptions.ANIM_CAMPFIRE),
                block(VulkrowOptions.ANIM_CHEST, VulkrowOptions.ANIM_SHULKER, VulkrowOptions.ANIM_LECTERN,
                        VulkrowOptions.ANIM_BELL, VulkrowOptions.ANIM_END_FRAME),
                block(VulkrowOptions.ANIM_LANTERN, VulkrowOptions.ANIM_CHAIN, VulkrowOptions.ANIM_SWING_INTENSITY, VulkrowOptions.ANIM_SWING_WEATHER)
        };
    }

    public static OptionBlock[] getAdvancedOpts() {
        var devices = IntStream.range(-1, DeviceManager.suitableDevices.size()).boxed().toArray(Integer[]::new);
        Opt<Integer> dev = VulkrowOptions.DEVICE;
        CyclingOption<Integer> device = new CyclingOption<>(dev.displayName(), devices, dev::apply, dev::get);
        device.setTranslator(v -> v == -1 ? Component.translatable("vulkanmod.options.deviceSelector.auto")
                : Component.literal(DeviceManager.suitableDevices.get(v).deviceName));
        device.setTooltipSupplier(() -> Component.empty()
                .append(Component.translatable("vulkrow.options.device.tooltip", DeviceManager.device.deviceName))
                .append("\n").append(Component.translatable("vulkrow.screen.needsRestart").withStyle(ChatFormatting.YELLOW)));

        InfoOption file = info("advanced.configFile", () -> Component.literal("config/" + VulkrowOptions.FILE));
        InfoOption threads = info("advanced.cpus", () -> Component.literal(String.valueOf(Runtime.getRuntime().availableProcessors())));
        return new OptionBlock[]{
                new OptionBlock("", concat(new Option<?>[]{device}, rows(VulkrowOptions.MAX_DEVICE_MEMORY))),
                new OptionBlock("", new Option<?>[]{
                        info("advanced.gpu", () -> Component.literal(DeviceManager.device.deviceName)),
                        info("advanced.vram", Options::vramText)}),
                new OptionBlock("", new Option<?>[]{file, threads})
        };
    }

    public static OptionBlock[] getAboutOpts() {
        String version = Initializer.getVersion() == null ? "dev" : Initializer.getVersion();
        InfoOption name = info("about.vulkrow", () -> Component.literal("Vulkrow " + version));
        InfoOption fork = info("about.fork", () -> Component.translatable("vulkrow.about.fork.value"));
        InfoOption upstream = info("about.upstream", () -> Component.literal("https://github.com/xCollateral/VulkanMod"))
                .setOnClick(() -> Util.getPlatform().openUri("https://github.com/xCollateral/VulkanMod"));
        InfoOption licence = info("about.licence", () -> Component.literal("LGPL-3.0-only"))
                .setOnClick(() -> Util.getPlatform().openUri("https://www.gnu.org/licenses/lgpl-3.0.html"));

        CapabilityReport r = CapabilityReport.get();
        List<Option<?>> caps = new ArrayList<>();
        caps.add(info("about.gpu", () -> Component.literal(r.gpu)));
        caps.add(info("about.driver", () -> Component.literal(r.driver)));
        caps.add(info("about.vulkan", () -> Component.literal(r.vulkan)));
        for (CapabilityReport.Item item : r.items.values()) {
            caps.add(new InfoOption(Component.literal(item.label()),
                    () -> Component.translatable(item.found() ? "vulkrow.about.cap.yes" : "vulkrow.about.cap.no"))
                    .setTooltip(Component.translatable("vulkrow.about.cap." + item.id() + ".tooltip", item.detail())));
        }
        return new OptionBlock[]{
                new OptionBlock("", new Option<?>[]{name, fork, upstream, licence}),
                new OptionBlock("", caps.toArray(new Option<?>[0]))
        };
    }

    // =====================================================================================================
    // helpers
    // =====================================================================================================

    private static Component vramText() {
        var b = dev.elemore.vulkrow.memory.MemoryGuard.BUDGET;
        return Component.literal(dev.elemore.vulkrow.perf.PerfOptions.vramLine(b.driverUsage(), b.driverBudget(), b.vulkrowUsage()));
    }

    private static InfoOption info(String key, Supplier<Component> value) {
        InfoOption o = new InfoOption(Component.translatable("vulkrow." + key), value);
        o.setTooltip(Component.translatable("vulkrow." + key + ".tooltip"));
        return o;
    }

    private static Component reasonOr(Component reason, String okKey) {
        return reason != null ? reason : Component.translatable(okKey);
    }

    private static Option<?>[] concat(Option<?>[] a, Option<?>[] b) {
        Option<?>[] out = new Option<?>[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
