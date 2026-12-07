// SPDX-License-Identifier: LGPL-3.0-only
package dev.elemore.vulkrow.shaderpack.iris;

import dev.elemore.vulkrow.shaderpack.iris.helpers.StringPair;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * seam: everything the ported Iris pack logic used to ask Iris's globals, GL
 * capability queries, the platform helper or Minecraft for. Vulkrow installs one with {@link Iris#setHost}; the default
 * is the offline host of the harnesses (no game dir, debug output off, every feature usable).
 */
public interface IrisHost {
    /** IRIS_FEATURE_* flags this device / build serves (Iris FeatureFlags.isUsable: GL caps there, Vulkan device here). */
    Set<String> usableFeatures();

    default boolean debugOptionsEnabled() { return false; }

    default Path gameDir() { return Path.of("."); }

    default Path shaderpacksDir() { return gameDir().resolve("shaderpacks"); }

    /** Iris.getShaderPackOptionQueue: option changes pending in the GUI (Vulkrow: none offline). */
    default Map<String, String> optionQueue() { return Map.of(); }

    /** Iris {@code IrisRenderSystem.supportsBufferBlending()}: per-attachment blend (Vulkan independentBlend). */
    default boolean supportsBufferBlending() { return true; }

    /** Iris IrisDefines.createIrisReplacements(): standard environment macros plus BIOME_*, CAT_*, PPT_* (added by ShaderPack). */
    default List<StringPair> irisReplacements() { return List.of(); }

    /** Iris checks {@code FabricLoader.isModLoaded("distanthorizons")} for the DH program set. */
    default boolean distantHorizonsLoaded() { return false; }

    IrisHost OFFLINE = () -> Set.of("SEPARATE_HARDWARE_SAMPLERS", "PER_BUFFER_BLENDING", "COMPUTE_SHADERS", "ENTITY_TRANSLUCENT",
            "SSBO", "CUSTOM_IMAGES", "HIGHER_SHADOWCOLOR", "BLOCK_EMISSION_ATTRIBUTE", "CAN_DISABLE_WEATHER", "REVERSED_CULLING",
            "TESSELLATION_SHADERS");
}
