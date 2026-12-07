package net.vulkanmod.render.vertex;

import net.minecraft.client.renderer.RenderType;
import net.vulkanmod.Initializer;
import net.vulkanmod.interfaces.ExtendedRenderType;
import net.vulkanmod.vulkan.VRenderSystem;

import java.util.EnumSet;
import java.util.function.Function;

public enum TerrainRenderType {
    SOLID(0.0f),
    CUTOUT_MIPPED(0.5f),
    CUTOUT(0.1f),
    TRANSLUCENT(0.0f),
    TRIPWIRE(0.1f);

    public static final TerrainRenderType[] VALUES = TerrainRenderType.values();

    public static final EnumSet<TerrainRenderType> COMPACT_RENDER_TYPES = EnumSet.of(CUTOUT_MIPPED, TRANSLUCENT);
    public static final EnumSet<TerrainRenderType> SEMI_COMPACT_RENDER_TYPES = EnumSet.of(CUTOUT_MIPPED, CUTOUT, TRANSLUCENT);

    private static Function<TerrainRenderType, TerrainRenderType> remapper;

    static {
        SEMI_COMPACT_RENDER_TYPES.add(CUTOUT);
        SEMI_COMPACT_RENDER_TYPES.add(CUTOUT_MIPPED);
        SEMI_COMPACT_RENDER_TYPES.add(TRANSLUCENT);

        COMPACT_RENDER_TYPES.add(CUTOUT_MIPPED);
        COMPACT_RENDER_TYPES.add(TRANSLUCENT);
    }

    public final float alphaCutout;

    TerrainRenderType(float alphaCutout) {
        this.alphaCutout = alphaCutout;
    }

    public void setCutoutUniform() {
        VRenderSystem.alphaCutout = this.alphaCutout;
    }

    public static TerrainRenderType get(RenderType renderType) {
        return ((ExtendedRenderType)renderType).getTerrainRenderType();
    }

    public static TerrainRenderType get(String name) {
        return switch (name) {
            case "solid" -> TerrainRenderType.SOLID;
            case "cutout" -> TerrainRenderType.CUTOUT;
            case "cutout_mipped" -> TerrainRenderType.CUTOUT_MIPPED;
            case "translucent" -> TerrainRenderType.TRANSLUCENT;
            case "tripwire" -> TerrainRenderType.TRIPWIRE;
            default -> null;
        };
    }

    public static RenderType getRenderType(TerrainRenderType renderType) {
        return switch (renderType) {
            case SOLID -> RenderType.solid();
            case CUTOUT -> RenderType.cutout();
            case CUTOUT_MIPPED -> RenderType.cutoutMipped();
            case TRANSLUCENT -> RenderType.translucent();
            case TRIPWIRE -> RenderType.tripwire();
        };
    }

    public static void updateMapping() {
        if (Initializer.CONFIG.uniqueOpaqueLayer) {
            remapper = (renderType) -> switch (renderType) {
                case SOLID, CUTOUT, CUTOUT_MIPPED -> TerrainRenderType.CUTOUT_MIPPED;
                case TRANSLUCENT, TRIPWIRE -> TerrainRenderType.TRANSLUCENT;
            };
        } else {
            remapper = (renderType) -> switch (renderType) {
                case SOLID, CUTOUT_MIPPED -> TerrainRenderType.CUTOUT_MIPPED;
                case CUTOUT -> TerrainRenderType.CUTOUT;
                case TRANSLUCENT, TRIPWIRE -> TerrainRenderType.TRANSLUCENT;
            };
        }
    }

    /**
     * The section layer a block of {@code renderType} is meshed into. While the sections use the
     * shader-pack format (PackStartup.FULL) SOLID keeps its own layer, so the pack draws it with gbuffers_terrain_solid and
     * no alpha test as Iris does (merged into CUTOUT_MIPPED it took the cutout class: alpha test 0.1, holes in Fast leaves).
     * The vanilla (compressed) format keeps the merge. FULL changes only with a format switch, which remeshes every section.
     */
    public static TerrainRenderType getRemapped(TerrainRenderType renderType) {
        if (renderType == SOLID && dev.elemore.vulkrow.shaderpack.runtime.PackStartup.FULL)
            return SOLID;
        return remapper.apply(renderType);
    }

    private static final EnumSet<TerrainRenderType> COMPACT_PACK = EnumSet.of(SOLID, CUTOUT_MIPPED, TRANSLUCENT),
            SEMI_COMPACT_PACK = EnumSet.of(SOLID, CUTOUT_MIPPED, CUTOUT, TRANSLUCENT);

    /** the layers that hold geometry now (and are drawn): {@link #getRemapped}'s targets for the current option and format */
    public static java.util.Set<TerrainRenderType> drawnLayers() {
        boolean pack = dev.elemore.vulkrow.shaderpack.runtime.PackStartup.FULL;
        return Initializer.CONFIG.uniqueOpaqueLayer ? (pack ? COMPACT_PACK : COMPACT_RENDER_TYPES)
                : (pack ? SEMI_COMPACT_PACK : SEMI_COMPACT_RENDER_TYPES);
    }
}
