package dev.elemore.vulkrow.deferred;

import dev.elemore.vulkrow.gpu.Glsl;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/**
 * loads the deferred shaders ({@code /assets/vulkrow/shaders/deferred/}) and expands {@code #include "x"} once each, so the
 * compose pass runs the SAME code as the forward terrain shader and the RT look instead of copies:
 * <ul>
 *   <li>{@code "rt/<file>"}: the RT core's {@code /vulkrow/rt/<file>} (rt_frame.glsl, rt_look.glsl);</li>
 *   <li>{@code "rt/post.comp#functions"}: the function block of post.comp (luma .. grade, between {@link #POST_BEGIN} and
 *       {@link #POST_END}); post.comp itself stays untouched;</li>
 *   <li>{@code "vk/<file>"}: VulkanMod's shader include folder (fog.glsl: the forward terrain's linear_fog / fog_distance);</li>
 *   <li>{@code "nav/<file>"}: the nav render graph's shader folder (sky_common.glsl for the water reflection);</li>
 *   <li>anything else: this folder.</li>
 * </ul>
 * Minecraft-free (the lavapipe replay compiles through it too).
 */
public final class DeferredShaders {
    private DeferredShaders() {}

    public static final String POST_BEGIN = "float luma(", POST_END = "void main()";

    public static String source(String name) {
        String s = expand(name, new HashSet<>());
        // the No-RT readers of world depth snapshots convert with depth/depth_convention.glsl (No-RT never runs
        // with a shader pack, so the world convention of a reversed launch is reversed for every frame these passes see)
        if (!dev.elemore.vulkrow.gpu.depth.DepthContract.REVERSED) return s;
        int eol = s.indexOf('\n');
        if (!s.startsWith("#version") || eol < 0) return s;
        return s.substring(0, eol + 1) + "#define VULKROW_DEPTH_REVERSED 1\n" + s.substring(eol + 1);
    }

    /** {@link #source} with {@code #define <d>} lines right after the {@code #version} line (variants of one file) */
    public static String source(String name, String... defines) {
        String s = source(name);
        if (defines.length == 0) return s;
        int eol = s.indexOf('\n');
        if (!s.startsWith("#version") || eol < 0) throw new IllegalStateException(name + " does not start with #version");
        StringBuilder b = new StringBuilder(s.substring(0, eol + 1));
        for (String d : defines) b.append("#define ").append(d).append('\n');
        return b.append(s, eol + 1, s.length()).toString();
    }

    private static String expand(String name, Set<String> seen) {
        if (!seen.add(name)) return "";
        StringBuilder out = new StringBuilder();
        for (String line : read(name).split("\n", -1)) {
            String t = line.trim();
            if (t.startsWith("#include \"")) out.append(expand(t.substring(10, t.lastIndexOf('"')), seen)).append('\n');
            else out.append(line).append('\n');
        }
        return out.toString();
    }

    static String read(String name) {
        if (name.equals("rt/post.comp#functions")) {
            String post = resource("/vulkrow/rt/post.comp");
            int a = post.indexOf(POST_BEGIN), b = post.indexOf(POST_END);
            if (a < 0 || b < a) throw new IllegalStateException("post.comp no longer has its function block (" + POST_BEGIN + " .. " + POST_END + ")");
            return post.substring(a, b);
        }
        if (name.startsWith("rt/")) return resource("/vulkrow/rt/" + name.substring(3));
        if (name.startsWith("vk/")) return resource("/assets/vulkanmod/shaders/include/" + name.substring(3));
        if (name.startsWith("depth/")) return resource("/assets/vulkrow/shaders/depth/" + name.substring(6));
        if (name.startsWith("nav/")) return resource("/assets/vulkrow/shaders/nav/" + name.substring(4)); // shared nav maths (sky_common.glsl)
        return resource("/assets/vulkrow/shaders/deferred/" + name);
    }

    private static String resource(String path) {
        try (InputStream in = DeferredShaders.class.getResourceAsStream(path)) {
            if (in == null) throw new IllegalArgumentException("no shader " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** SPIR-V (caller frees with MemoryUtil.memFree); kind from the extension (.vert / .frag). */
    public static ByteBuffer spirv(String name) {
        return Glsl.compile("vulkrow_deferred_" + name, source(name), name.endsWith(".vert") ? Glsl.VERTEX : Glsl.FRAGMENT);
    }
}
