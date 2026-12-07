package dev.elemore.vulkrow.shaderpack.runtime;

import java.util.HashMap;
import java.util.Map;

/**
 * a vanilla vertex format ("vanilla:Position,Color,UV0,UV1,UV2,Normal" = the element names of
 * com.mojang.blaze3d.vertex.VertexFormat in order) as vertex attributes for a translated pack program, by Iris
 * attribute location. The SAME SPIR-V serves every format: only the pipeline's vertex-input state differs. Element
 * sizes/encodings are vanilla 1.21.1's (Position float x3, Color ubyte x4 normalized, UV0 float x2, UV1 overlay
 * short x2, UV2 light short x2 (0..240 like the 16-byte terrain vertex), Normal byte x3 normalized + 1 pad).
 * Inputs the format lacks read binding 1, a stride-0 buffer of constants ({@link #DEFAULTS}). The constants
 * are Iris's (VanillaTransformer, compatibility profile) for an input its ShaderAttributeInputs lack: gl_Normal (0, 0, 1),
 * gl_Color the colour modulator alone (vertex white, the shader multiplies by vulkrow_ColorModulator), gl_MultiTexCoord0
 * (0.5, 0.5, 0, 1), gl_MultiTexCoord1/2 (240, 240, 0, 1); everything else (at_tangent, mc_midTexCoord, mc_Entity, the
 * core-profile va* inputs) GL's generic attribute default (0, 0, 0, 1): Iris binds nothing there. Spec flags after '|':
 * {@code fullbright} = the Iris key's LightingModel ignores the lightmap (FULLBRIGHT: eyes, beacon, crumbling: the
 * light input reads 240 although the format has UV2), {@code flatnormal} = Iris "new lines" (rendertype_lines drawn by a
 * program other than gbuffers_line: gl_Normal = (0, 0, 1) although the format has a Normal).
 */
public final class VanillaLayout {

    /** binding 0 (the draw's vertices) or 1 (the constants), offset in it, VkFormat */
    public record Attr(int binding, int offset, int format) {}

    public final int stride;
    final Map<String, Integer> offsets = new HashMap<>();
    /** spec flags (see the class comment) */
    public final boolean fullbright, flatNormal;
    /**
     * Iris extends this format ({@link ExtendedVertexData#kind}: NEW_ENTITY, text, BLOCK): mc_midTexCoord
     * (8), at_tangent (9) and, for text, the normal (6, core 17) read vertex binding 2, the per-vertex aux stream
     */
    public final int auxKind;

    private VanillaLayout(String spec) {
        int bar = spec.indexOf('|');
        String flags = bar < 0 ? "" : spec.substring(bar + 1);
        fullbright = java.util.Arrays.asList(flags.split(",")).contains("fullbright");
        flatNormal = java.util.Arrays.asList(flags.split(",")).contains("flatnormal");
        int off = 0;
        java.util.List<String> names = new java.util.ArrayList<>();
        for (String e : (bar < 0 ? spec : spec.substring(0, bar)).substring("vanilla:".length()).split(",")) {
            offsets.put(e.trim(), off);
            off += size(e.trim());
            names.add(e.trim());
        }
        stride = off;
        auxKind = ExtendedVertexData.kind(names);
    }

    private static final Map<String, VanillaLayout> CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    public static VanillaLayout of(String spec) {
        return CACHE.computeIfAbsent(spec, VanillaLayout::new);
    }

    public static boolean is(String layout) {
        return layout != null && layout.startsWith("vanilla:");
    }

    /** {@code layout} with spec flags (null / empty flags = unchanged) */
    public static String withFlags(String layout, boolean fullbright, boolean flatNormal) {
        if (layout == null || !fullbright && !flatNormal)
            return layout;
        return layout + "|" + (fullbright ? "fullbright" : "") + (fullbright && flatNormal ? "," : "") + (flatNormal ? "flatnormal" : "");
    }

    /** offsets of the constants in {@link #DEFAULTS} */
    /** the real VK_FORMAT_R16G16_SSCALED (signed: TERRAIN mc_Entity reads -1) */
    static final int VK_R16G16_SSCALED = 80;
    static final int D_ZERO = 0, D_NORMAL = 16, D_COLOR = 20, D_UV0 = 24, D_LIGHT = 32;

    /**
     * binding 1's bytes (64): zeros at 0 (generic (0, 0, 0, 1) through formats), snorm8 (0, 0, 127, 0) at
     * 16, unorm8 white at 20, float (0.5, 0.5) at 24, int16 (240, 240) at 32.
     */
    public static byte[] defaults() {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(64).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put(D_NORMAL + 2, (byte) 127);
        for (int i = 0; i < 4; i++)
            b.put(D_COLOR + i, (byte) 0xFF);
        b.putFloat(D_UV0, 0.5f).putFloat(D_UV0 + 4, 0.5f);
        b.putShort(D_LIGHT, (short) 240).putShort(D_LIGHT + 2, (short) 240);
        return b.array();
    }

    static int size(String element) {
        return switch (element) {
            case "Position" -> 12;
            case "Color", "UV1", "UV2", "Normal" -> 4;
            case "UV0" -> 8;
            case "Padding" -> 1;
            default -> throw new IllegalArgumentException("unknown vanilla vertex element " + element);
        };
    }

    // VkFormat values (VK10)
    static final int R32G32B32_SFLOAT = 106, R8G8B8A8_UNORM = 37, R32G32_SFLOAT = 103, R16G16_SSCALED = 79 /* = VK USCALED (79; SSCALED is 80): 0..240 reads the same */, R16G16_SINT = 82, R8G8B8A8_SNORM = 38, R8G8B8A8_SSCALED = 40,
            R8_UNORM = 9, R8_UINT = 13, R8_SINT = 14;

    /**
     * the attribute for an Iris input location: binding 0 at the element's offset when the format has it, else (and for
     * integer inputs, which Vulkrow never feeds here) binding 1 at Iris's constant for that input (see the class comment)
     */
    public Attr attribute(int location, String glslType) {
        boolean integer = glslType.startsWith("i") || glslType.startsWith("u") || glslType.startsWith("b");
        if (integer) { // core ivec2 vaUV1 / vaUV2 (Iris: the SHORT elements as integers); any other integer input reads 0
            Integer io = location == 15 ? offsets.get("UV1") : location == 16 ? offsets.get("UV2") : null;
            return io != null && glslType.startsWith("i") ? new Attr(0, io, R16G16_SINT) : new Attr(1, D_ZERO, zeroFormat(glslType));
        }
        if (auxKind != ExtendedVertexData.NONE) { // Iris's extended elements, binding 2 (ExtendedVertexData layout)
            if (location == 8)
                return new Attr(2, 0, R32G32_SFLOAT);
            if (location == 9) // TANGENT is a GENERIC BYTE element: GL reads it unnormalized (-127..127)
                return new Attr(2, 8, R8G8B8A8_SSCALED);
            if (auxKind == ExtendedVertexData.GLYPH && (location == 6 || location == 17)) // GLYPH's Normal (face normal per quad)
                return new Attr(2, 12, R8G8B8A8_SNORM);
            if (auxKind == ExtendedVertexData.TERRAIN && location == 7) // TERRAIN mc_Entity, GENERIC SHORT x2 (unnormalized)
                return new Attr(2, 12, glslType.startsWith("i") || glslType.startsWith("u") ? R16G16_SINT : VK_R16G16_SSCALED);
        }
        Integer o;
        int fmt;
        switch (location) {
            case 0, 12 -> { o = offsets.get("Position"); fmt = R32G32B32_SFLOAT; }
            case 1, 13 -> { o = offsets.get("Color"); fmt = R8G8B8A8_UNORM; }
            case 2, 14 -> { o = offsets.get("UV0"); fmt = R32G32_SFLOAT; }
            case 3, 4 -> { o = fullbright ? null : offsets.get("UV2"); fmt = R16G16_SSCALED; } // Iris hasLight() = UV2 && !fullbright
            case 16 -> { o = offsets.get("UV2"); fmt = R16G16_SSCALED; } // core vaUV2: the raw input even when fullbright
            case 15 -> { o = offsets.get("UV1"); fmt = R16G16_SSCALED; }
            case 6 -> { o = flatNormal ? null : offsets.get("Normal"); fmt = R8G8B8A8_SNORM; }
            case 17 -> { o = offsets.get("Normal"); fmt = R8G8B8A8_SNORM; }
            default -> { o = null; fmt = 0; }
        }
        if (o != null)
            return new Attr(0, o, fmt);
        return switch (location) { // Iris's constants for a missing compatibility input; core va* read GL's default
            case 6 -> new Attr(1, D_NORMAL, R8G8B8A8_SNORM);
            case 1, 13 -> new Attr(1, D_COLOR, R8G8B8A8_UNORM); // x vulkrow_ColorModulator in the shader (core vaColor too)
            case 2 -> new Attr(1, D_UV0, R32G32_SFLOAT);
            case 3, 4 -> new Attr(1, D_LIGHT, R16G16_SSCALED);
            default -> new Attr(1, D_ZERO, zeroFormat(glslType));
        };
    }

    /** zero-binding format for an input the layout lacks */
    public static int zeroFormat(String glslType) {
        return glslType.startsWith("u") ? R8_UINT : glslType.startsWith("i") ? R8_SINT : R8_UNORM;
    }
}
