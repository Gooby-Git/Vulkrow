package dev.elemore.vulkrow.gpu.depth;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * the GLSL side of the Blaze3D depth boundary (5). Pure
 * text transforms of Vulkan GLSL (VulkanMod core shaders, translated mod / resource-pack / PostChain programs, GL-shim
 * programs), applied once at compile time and only on a reversed launch, so the legacy oracle compiles byte-identical
 * sources. Every rewrite is guarded by ONE boolean specialization constant ({@link #SPEC_ID}); GraphicsPipeline sets it from
 * the pipeline state's reversed bit, so the same SPIR-V serves the standard GUI and the reversed world.
 * <ul>
 *   <li>vertex, when the shader does not take the GPU {@code MVP} uniform (that one is reversed exactly by VRenderSystem):
 *       {@code gl_Position.z = gl_Position.w - gl_Position.z / S} after main, S = DepthMath.GAME_STD_SCALE: for the game's JOML
 *       projection {@code z = S (w - n)}, so this is {@code n} in exact arithmetic, the value MVP draws write (ordering
 *       consistent with them; the rounding of the standard z stays).</li>
 *   <li>fragment {@code gl_FragCoord.z} reads see the game's standard value; {@code gl_FragDepth} writes are game standard
 *       values (converted with DepthMath.fromGameStandard); unwritten paths keep the fixed-function depth.</li>
 *   <li>fragment reads of a sampler named {@code *DepthSampler*} (PostChain's depth bindings: Fabulous transparency) return
 *       standard depth: every GLSL lookup taking the sampler first ({@link #READS}: texture / textureLod / textureOffset /
 *       textureGrad / textureProj* / texelFetch* and the GLSL 1.x texture2D* names; red channel converted) and the gathers
 *       (textureGather*: all four components are red values of four texels, all converted). Multi-declarations
 *       ({@code uniform sampler2D a, bDepthSampler;}) and arrays are found. Size / LOD queries are left alone..</li>
 *   <li>{@code gl_FragCoord} is wrapped whenever a use can carry z: a {@code .z / .b / .p} swizzle or a bare use
 *       ({@code vec4 p = gl_FragCoord;}); x / y / w only uses keep the builtin..</li>
 * </ul>
 */
public final class DepthEpilogue {
    private DepthEpilogue() {}

    /** the specialization constant id (bool) shared by both stages */
    public static final int SPEC_ID = 464;
    public static final String SPEC_NAME = "VULKROW_DEPTH_REV";
    static final String DECL = "layout(constant_id = " + SPEC_ID + ") const bool " + SPEC_NAME + " = false;\n";
    /** DepthMath.GAME_STD_SCALE as a GLSL literal (rounds to the same float; DepthContractTest checks it) */
    public static final String S = "0.999999";
    /** DepthMath.toGameStandard / fromGameStandard (the game's JOML standard depth <-> exact reversed n/z, far <-> far) */
    static final String CONV = "float vulkrow_gameStd(float r) { return r <= 0.0 ? 1.0 : " + S + " * (1.0 - min(r, 1.0)); }\n"
            + "float vulkrow_gameRev(float s) { return s >= 1.0 ? 0.0 : max(0.0, 1.0 - max(s, 0.0) / " + S + "); }\n";

    private static final Pattern MAIN = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*(?:void\\s*)?\\)");
    private static final Pattern MVP = Pattern.compile("\\bMVP\\b");
    private static final Pattern FRAGCOORD = Pattern.compile("\\bgl_FragCoord\\b");
    private static final Pattern FRAGDEPTH = Pattern.compile("\\bgl_FragDepth\\b");
    /** PostChain's naming for framebuffer depth bindings ("use_depth": DiffuseDepthSampler, TranslucentDepthSampler, ...); a
     *  mod's own depth texture with another name (a shadow map in its own standard space) is left alone */
    private static final Pattern SAMPLER_DECL = Pattern.compile("\\bsampler2D\\s+([^;{}()]*);");
    private static final Pattern DEPTH_SAMPLER_NAME = Pattern.compile("\\w*DepthSampler\\w*");
    /** the lookups returning texel values with the sampler as the first argument (GLSL 4.60 8.9.2 / 8.9.3, GLSL 1.x names) */
    public static final java.util.List<String> READS = java.util.List.of("texture", "textureOffset", "textureLod", "textureLodOffset",
            "textureGrad", "textureGradOffset", "textureProj", "textureProjOffset", "textureProjLod", "textureProjLodOffset",
            "textureProjGrad", "textureProjGradOffset", "texelFetch", "texelFetchOffset", "texture2D", "texture2DLod", "texture2DProj",
            "texture2DProjLod", "texture2DGradARB", "texture2DLodEXT");
    /** gathers: four texels' red values in xyzw */
    public static final java.util.List<String> GATHERS = java.util.List.of("textureGather", "textureGatherOffset", "textureGatherOffsets");
    private static final Pattern FRAGCOORD_USE = Pattern.compile("\\bgl_FragCoord\\b(\\s*\\.\\s*([A-Za-z]+))?");
    private static final Pattern FRAGCOORD_REDECL = Pattern.compile("\\bin\\s+vec4\\s+gl_FragCoord\\b");
    private static final Pattern COMMENTS = Pattern.compile("//[^\\n]*|/\\*.*?\\*/", Pattern.DOTALL);

    /** {@link #vertex} on a reversed launch, the source unchanged otherwise (legacy oracle) */
    public static String vertexForLaunch(String src) {
        return DepthContract.REVERSED ? vertex(src) : src;
    }

    /** {@link #fragment} on a reversed launch, the source unchanged otherwise (legacy oracle) */
    public static String fragmentForLaunch(String src) {
        return DepthContract.REVERSED ? fragment(src) : src;
    }

    /** the rewritten source with the boundary constant baked TRUE (pipelines without Blaze3D specialization: api-4 variants) */
    public static String specOn(String rewritten) {
        return rewritten.replace("const bool " + SPEC_NAME + " = false;", "const bool " + SPEC_NAME + " = true;");
    }

    /** the shader computes its position from the GPU MVP uniform (reversed exactly in the reversed phase: no epilogue) */
    public static boolean usesMvp(String vertexSrc) {
        return MVP.matcher(strip(vertexSrc)).find();
    }

    /** vertex stage: the clip epilogue unless the shader takes MVP; unchanged when it has no main */
    public static String vertex(String src) {
        return usesMvp(src) ? src : vertexAlways(src);
    }

    /** the clip epilogue even when the shader names an MVP (api-4: its MVP is the mod's own standard matrix, not Vulkrow's GPU MVP) */
    public static String vertexAlways(String src) {
        if (src.contains(SPEC_NAME)) return src;
        Matcher m = MAIN.matcher(src);
        if (!m.find()) return src;
        String body = src.substring(0, m.start()) + "void vulkrow_main_()" + src.substring(m.end());
        return insertDecl(body, DECL) + "\nvoid main() {\n    vulkrow_main_();\n    if (" + SPEC_NAME
                + ") gl_Position.z = gl_Position.w - gl_Position.z / " + S + ";\n}\n";
    }

    /** fragment stage: FragCoord.z / FragDepth / depth-sampler conversions (only those the shader has); unchanged otherwise */
    public static String fragment(String src) {
        if (src.contains(SPEC_NAME)) return src;
        String code = strip(src);
        // a shader that redeclares gl_FragCoord (layout qualifiers) keeps it: the rename would break the declaration
        boolean fragZ = fragCoordZUse(code) && !FRAGCOORD_REDECL.matcher(code).find();
        boolean fragDepth = FRAGDEPTH.matcher(code).find();
        Set<String> samplers = depthSamplers(code);
        if (!fragZ && !fragDepth && samplers.isEmpty()) return src;

        String s = src;
        StringBuilder helpers = new StringBuilder(DECL).append(CONV);
        if (fragDepth) {
            s = FRAGDEPTH.matcher(s).replaceAll("vulkrow_FragDepth");
            helpers.append("float vulkrow_FragDepth;\n");
        }
        if (fragZ) {
            s = FRAGCOORD.matcher(s).replaceAll("vulkrow_FragCoord()");
            helpers.append("vec4 vulkrow_FragCoord() { return ").append(SPEC_NAME)
                    .append(" ? vec4(gl_FragCoord.xy, vulkrow_gameStd(gl_FragCoord.z), gl_FragCoord.w) : gl_FragCoord; }\n");
        }
        if (!samplers.isEmpty()) {
            helpers.append("vec4 vulkrow_depthStd(vec4 v) { if (").append(SPEC_NAME).append(") v.r = vulkrow_gameStd(v.r); return v; }\n");
            helpers.append("vec4 vulkrow_depthStd4(vec4 v) { if (").append(SPEC_NAME)
                    .append(") v = vec4(vulkrow_gameStd(v.x), vulkrow_gameStd(v.y), vulkrow_gameStd(v.z), vulkrow_gameStd(v.w)); return v; }\n");
            String reads = String.join("|", READS), gathers = String.join("|", GATHERS);
            for (String n : samplers) {
                String q = Pattern.quote(n);
                s = s.replaceAll("\\b(" + reads + ")\\s*\\(\\s*" + q + "\\b", "vulkrow_depthStd($1(" + n);
                s = closeWrapped(s, n, "vulkrow_depthStd(");
                s = s.replaceAll("\\b(" + gathers + ")\\s*\\(\\s*" + q + "\\b", "vulkrow_depthStd4($1(" + n);
                s = closeWrapped(s, n, "vulkrow_depthStd4(");
            }
        }
        if (fragDepth) {
            Matcher m = MAIN.matcher(s);
            if (!m.find()) return src;
            s = s.substring(0, m.start()) + "void vulkrow_main_()" + s.substring(m.end());
            s += "\nvoid main() {\n    vulkrow_FragDepth = " + SPEC_NAME + " ? vulkrow_gameStd(gl_FragCoord.z) : gl_FragCoord.z;\n    vulkrow_main_();\n"
                    + "    gl_FragDepth = " + SPEC_NAME + " ? vulkrow_gameRev(vulkrow_FragDepth) : vulkrow_FragDepth;\n}\n";
        }
        return insertDecl(s, helpers.toString());
    }

    /** the {@code sampler2D} names matching {@code *DepthSampler*} in every declaration, multi-declarations and arrays included */
    public static Set<String> depthSamplers(String code) {
        Set<String> out = new LinkedHashSet<>();
        for (Matcher m = SAMPLER_DECL.matcher(code); m.find(); )
            for (String part : m.group(1).split(",")) {
                Matcher n = Pattern.compile("^\\s*(\\w+)").matcher(part);
                if (n.find() && DEPTH_SAMPLER_NAME.matcher(n.group(1)).matches()) out.add(n.group(1));
            }
        return out;
    }

    /** some use of gl_FragCoord can carry z: a swizzle naming z (z / b / p) or a bare use (copied, passed, indexed) */
    public static boolean fragCoordZUse(String code) {
        for (Matcher m = FRAGCOORD_USE.matcher(code); m.find(); ) {
            String sw = m.group(2);
            if (sw == null || sw.indexOf('z') >= 0 || sw.indexOf('b') >= 0 || sw.indexOf('p') >= 0) return true;
        }
        return false;
    }

    /** close every {@code open + fn(NAME ...)} opened for sampler {@code n}: find the matching paren of fn's call */
    private static String closeWrapped(String s, String n, String open) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (true) {
            int k = s.indexOf(open, i);
            if (k < 0) break;
            int call = s.indexOf('(', k + open.length()); // fn(
            int at = skipWs(s, call + 1);
            boolean mine = call >= 0 && s.startsWith(n, at) && (at + n.length() >= s.length() || !Character.isJavaIdentifierPart(s.charAt(at + n.length())));
            if (!mine) { out.append(s, i, k + open.length()); i = k + open.length(); continue; }
            int depth = 0, j = call;
            for (; j < s.length(); j++) {
                char c = s.charAt(j);
                if (c == '(') depth++;
                else if (c == ')' && --depth == 0) break;
            }
            if (j >= s.length()) return s; // unbalanced: leave the source as the compiler will report it
            out.append(s, i, j + 1).append(')');
            i = j + 1;
        }
        return out.append(s.substring(i)).toString();
    }

    private static int skipWs(String s, int i) {
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        return i;
    }

    /** after the leading #version / #extension block (GLSL: #extension before any other token) */
    static String insertDecl(String src, String decl) {
        int at = 0, pos = 0;
        for (String line : src.split("\n", -1)) {
            String t = line.trim();
            if (t.startsWith("#version") || t.startsWith("#extension")) at = pos + line.length() + 1;
            else if (!(t.isEmpty() || t.startsWith("//") || t.startsWith("#"))) break;
            pos += line.length() + 1;
        }
        if (at > src.length()) at = src.length();
        return src.substring(0, at) + decl + src.substring(at);
    }

    private static String strip(String s) {
        return COMMENTS.matcher(s).replaceAll(" ");
    }
}
