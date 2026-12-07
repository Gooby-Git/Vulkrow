package dev.elemore.vulkrow.frame.vk;

import dev.elemore.vulkrow.gpu.Glsl;
import org.lwjgl.system.MemoryUtil;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * the No-RT graph's shaders are GLSL 450 under {@code /assets/vulkrow/shaders/nav/}, compiled to SPIR-V AT
 * BUILD TIME by the {@code navShaderBake} Gradle task (this class's {@link #main}: the same shaderc the game would use, so
 * no external tool is needed on any build machine) into {@code /assets/vulkrow/shaders/nav/spv/<name>.<variant>.spv}, one per
 * binding backend ({@code bindless} / {@code classic}), plus the SHA-256 of the expanded source. At run time
 * {@link #spirv} takes the baked module when its hash matches the source in the jar, and compiles from source only when it
 * does not (dev reload, a hand-edited shader) with one log line. Includes: {@code "rt/<file>"} and
 * {@code "rt/post.comp#functions"} resolve as in deferred.DeferredShaders (the RT look's own code), anything else from
 * this folder. Discrete options are specialization constants, never #defines, so one module serves every permutation.
 */
public final class NavShaders {
    private NavShaders() {}

    public static final String DIR = "/assets/vulkrow/shaders/nav/";
    /** every shader of the graph (baked at build time) */
    public static final List<String> ALL = List.of("post_grade.comp", "post_sharpen.comp", "nav_fullscreen.vert", "post_resolve.frag",
            "bloom_down.comp", "bloom_up.comp", // pyramid
            "exposure_hist.comp", "exposure_adapt.comp", "post_tone.comp",
            "sky_octa.comp", "sky_celestial.comp", "sky_compose.frag", // sky segment
            "light_resolve.comp", "gi_trace.comp", "gi_filter.comp", // (WIDE binding)
            "shadow_resolve.comp", "shadow_up.comp",
            "ssr_hiz.comp", "ssr_trace.comp",
            "nort_encode.comp", // wiring v1
            "ui_composite.frag", // UI composite
            "atmos_march.comp", "atmos_up.comp", "atmos_over.frag");
    public enum Variant { BINDLESS, CLASSIC }

    /** last load: how many modules came baked / compiled at run time (logs, tests) */
    public static volatile int baked, compiled;

    public static String source(String name, Variant v) {
        String body = expand(name, new HashSet<>());
        int nl = body.indexOf('\n');
        if (!body.startsWith("#version")) throw new IllegalStateException(name + ": first line must be #version");
        String def = v == Variant.BINDLESS ? "#extension GL_EXT_nonuniform_qualifier : enable\n#define NAV_BINDLESS 1\n" : "";
        return body.substring(0, nl + 1) + def + body.substring(nl + 1);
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
        if (name.startsWith("rt/")) return dev.elemore.vulkrow.deferred.DeferredShaders.source(name); // rt/ files + the post.comp function block
        return text(DIR + name);
    }

    private static String text(String path) {
        try (InputStream in = NavShaders.class.getResourceAsStream(path)) {
            if (in == null) throw new IllegalArgumentException("no shader " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static int kind(String name) {
        if (name.endsWith(".vert")) return Glsl.VERTEX;
        if (name.endsWith(".frag")) return Glsl.FRAGMENT;
        if (name.endsWith(".comp")) return Glsl.COMPUTE;
        throw new IllegalArgumentException(name);
    }

    static String spvName(String name, Variant v) {
        return name + "." + v.name().toLowerCase(java.util.Locale.ROOT) + ".spv";
    }

    static String sha(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** SPIR-V of {@code name} for a backend (direct buffer; caller frees with MemoryUtil.memFree). */
    public static ByteBuffer spirv(String name, Variant v) {
        String src = source(name, v);
        String path = DIR + "spv/" + spvName(name, v);
        try (InputStream in = NavShaders.class.getResourceAsStream(path); InputStream h = NavShaders.class.getResourceAsStream(path + ".sha256")) {
            if (in != null && h != null && new String(h.readAllBytes(), StandardCharsets.UTF_8).trim().equals(sha(src))) {
                byte[] b = in.readAllBytes();
                ByteBuffer out = MemoryUtil.memAlloc(b.length);
                out.put(b).flip();
                baked++;
                return out;
            }
        } catch (IOException ignored) {
            // fall through to a run-time compile
        }
        compiled++;
        return Glsl.compile("vulkrow_nav_" + name + "_" + v, src, kind(name));
    }

    /** True when the baked module of every shader/variant is in the jar and current. */
    public static boolean allBaked() {
        for (String n : ALL)
            for (Variant v : Variant.values()) {
                String path = DIR + "spv/" + spvName(n, v);
                try (InputStream h = NavShaders.class.getResourceAsStream(path + ".sha256")) {
                    if (h == null || !new String(h.readAllBytes(), StandardCharsets.UTF_8).trim().equals(sha(source(n, v)))) return false;
                } catch (IOException e) {
                    return false;
                }
            }
        return true;
    }

    /** Build-time bake: {@code navShaderBake} runs this with the output folder (…/assets/vulkrow/shaders/nav/spv). */
    public static void main(String[] args) throws IOException {
        Path out = Path.of(args[0]);
        Files.createDirectories(out);
        int n = 0;
        for (String name : ALL)
            for (Variant v : Variant.values()) {
                String src = source(name, v);
                ByteBuffer spv = Glsl.compile("vulkrow_nav_" + name + "_" + v, src, kind(name)); // throws with the compiler log
                byte[] b = new byte[spv.remaining()];
                spv.get(b);
                MemoryUtil.memFree(spv);
                Files.write(out.resolve(spvName(name, v)), b);
                Files.writeString(out.resolve(spvName(name, v) + ".sha256"), sha(src) + "\n");
                n++;
            }
        System.out.println("navShaderBake: " + n + " SPIR-V modules -> " + out);
    }
}
