package dev.elemore.vulkrow.tier;

import java.util.Locale;

/**
 * The ONE user-facing render setting {@code renderTier}.
 * Minecraft-free and RT-free on purpose: the RT classes and the game read this enum, never the other way round.
 * <p>
 * {@link #implemented}: whether the ladder rung that builds this tier has landed. A tier that is not implemented is
 * listed as "in development" and can only be picked with {@code -Dvulkrow.dev=true} ({@link TierGate}). Each rung
 * flips the one boolean of its tier below; nothing else changes.
 */
public enum RenderTier {
    /** plain Vulkrow raster, no shader effects */
    OFF(true, false),
    /** the Iris-compatible shader pack path (Navidson or the user's pack) */
    GLSL(true, false),
    /** Vulkrow's own Vulkan deferred shader, no ray tracing (..); any Vulkan 1.2 GPU */
    NO_RT(true, false), // deferred base landed (G-buffer, look passes);..5 add shadows, AO/SSR, materials, fog
    /** RT sun/moon shadows + RTAO (2) */
    LOW(false, true),
    /** + roughness-gated RT reflections */
    MEDIUM(false, true),
    /** + ReSTIR DI, 1-bounce GI, soft sun */
    HIGH(false, true),
    /** full path tracing */
    CRAZY(false, true);

    /** The rung landed: flip this (the constructor's first argument) when the rung is done. */
    public final boolean implemented;
    /** Needs ray query + acceleration structures. */
    public final boolean needsRayQuery;

    RenderTier(boolean implemented, boolean needsRayQuery) {
        this.implemented = implemented;
        this.needsRayQuery = needsRayQuery;
    }

    /** Vulkrow's own ray tracer runs (LOW..CRAZY). */
    public boolean rt() {
        return needsRayQuery;
    }

    /** NO_RT..CRAZY: Vulkrow's own render path (its Advanced Options); OFF/GLSL use the shader pack screen. */
    public boolean ownShader() {
        return this.ordinal() >= NO_RT.ordinal();
    }

    /** The options button for this tier: "Shader Settings" on OFF/GLSL, "Advanced Options" on NO_RT..CRAZY. */
    public boolean advancedOptionsButton() {
        return ownShader();
    }

    /** Lang key of the context button: "Shader Settings" (OFF/GLSL) or "Advanced Options" (NO_RT..CRAZY). */
    public String buttonKey() {
        return advancedOptionsButton() ? "vulkrow.shaders.advancedOptions" : "vulkrow.shaders.shaderSettings";
    }

    /** Resource-bundle key of the tier's name: {@code vulkrow.options.renderTier.<lower>}. */
    public String labelKey() {
        return "vulkrow.options.renderTier." + name().toLowerCase(Locale.ROOT);
    }

    /** Parse a stored / typed value: any case, '-' or ' ' as '_' ("No-RT", "no rt"); null when unknown. */
    public static RenderTier parse(String s) {
        if (s == null) return null;
        String k = s.trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        if (k.equals("NORT")) k = "NO_RT";
        for (RenderTier t : values()) if (t.name().equals(k)) return t;
        return null;
    }
}
