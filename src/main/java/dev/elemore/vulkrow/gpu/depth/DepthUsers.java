package dev.elemore.vulkrow.gpu.depth;

import java.util.EnumSet;
import java.util.regex.Pattern;

/**
 * classifies GLSL by how it touches depth, for the Blaze3D boundary (a translated foreign shader with a
 * FRAGCOORD_Z or FRAG_DEPTH use needs the {@code 1 - x} rewrite on a reversed buffer, a DEPTH_SAMPLER needs a converted
 * standard copy or a converted read) and for DepthContractTest's scan, which fails on any bundled shader that touches
 * depth and is not in its known table. Pure (no game classes). Comments are stripped first.
 */
public final class DepthUsers {
    private DepthUsers() {}

    public enum Use {
        /** writes gl_FragDepth */
        FRAG_DEPTH,
        /** reads gl_FragCoord.z (directly or as gl_FragCoord.xyz / .zw ...) */
        FRAGCOORD_Z,
        /** declares a sampler whose name says depth (or a shadow sampler), or a Hi-Z pyramid */
        DEPTH_SAMPLER,
        /** mentions depth in code (a linearisation, a depth constant, a sky test) */
        MENTIONS
    }

    private static final Pattern COMMENTS = Pattern.compile("//[^\\n]*|/\\*.*?\\*/", Pattern.DOTALL);
    private static final Pattern FRAG_DEPTH = Pattern.compile("\\bgl_FragDepth\\b");
    private static final Pattern FRAGCOORD_Z = Pattern.compile("\\bgl_FragCoord\\s*\\.\\s*[xyzw]*z");
    private static final Pattern SAMPLER = Pattern.compile("\\b(?:sampler2D|sampler2DShadow|sampler2DArrayShadow|texture2D|sampler2DMS|usampler2D)\\s+\\w*(?i:depth|hiz|shadowtex|depthtex)\\w*");
    private static final Pattern MENTION = Pattern.compile("(?i)depth");

    public static EnumSet<Use> classify(String glsl) {
        String s = COMMENTS.matcher(glsl).replaceAll(" ");
        EnumSet<Use> u = EnumSet.noneOf(Use.class);
        if (FRAG_DEPTH.matcher(s).find()) u.add(Use.FRAG_DEPTH);
        if (FRAGCOORD_Z.matcher(s).find()) u.add(Use.FRAGCOORD_Z);
        if (SAMPLER.matcher(s).find()) u.add(Use.DEPTH_SAMPLER);
        if (MENTION.matcher(s).find()) u.add(Use.MENTIONS);
        return u;
    }

    /** true when a translated shader needs anything beyond the clip epilogue on a reversed buffer */
    public static boolean needsBoundaryWork(EnumSet<Use> u) {
        return u.contains(Use.FRAG_DEPTH) || u.contains(Use.FRAGCOORD_Z) || u.contains(Use.DEPTH_SAMPLER);
    }
}
