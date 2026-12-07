// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/
//   gl/shader/StandardMacros.java (getOsString, getVendor, getRenderer, getGlVersion with SEMVER_PATTERN, getGlExtensions).
// Modified by Vulkrow contributors: the GL strings come from a stored profile (resources vulkrow/glenv/<id>.txt)
// chosen from the Vulkan device and os.name instead of glGetString; MC_<extension> macros only for extensions whose
// shader functionality Vulkrow's GLSL path serves (see served()).
package dev.elemore.vulkrow.shaderpack;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * the OpenGL environment Iris would see on this machine, and the macros Iris derives from it
 * (MC_OS_*, MC_GL_VENDOR_*, MC_GL_RENDERER_*, MC_GL_VERSION, MC_GLSL_VERSION, MC_&lt;extension&gt;). Vulkrow has no GL
 * context, so the strings are a stored profile of the GL driver that runs beside the Vulkan driver on that OS:
 * <ul>
 *   <li>{@code amd-linux}: radeonsi (Mesa), measured on a test PC. Iris: AMD / RADEON / "46" (the SEMVER quirk: "4.6 (Core
 *       Profile)" has no bugfix digit) / 460.</li>
 *   <li>{@code nvidia-windows} (the laptop's GTX 1650), {@code nvidia-linux}: NVIDIA / GEFORCE / 460 / 460.</li>
 *   <li>{@code amd-windows}: "ATI Technologies Inc." -> ATI / RADEON / 460.</li>
 *   <li>{@code intel-windows}: INTEL / INTEL; {@code intel-linux} (Mesa iris): INTEL / MESA (renderer "Mesa Intel(R) ...").</li>
 *   <li>{@code lavapipe}: what Iris reports on llvmpipe GL ("Mesa" / "llvmpipe ..."): OTHER / OTHER / 46 / 460, and no
 *       GL_EXT_shader_image_load_store. So an Vulkrow lavapipe run and an Iris run on the GPU can legitimately take different
 *       pack branches (Bliss coloured light, Iris's Intel/Windows checks); pin {@code -Dvulkrow.pack.env=amd-linux} to compare.</li>
 * </ul>
 * Choice: {@code -Dvulkrow.pack.env=<id>} pins a profile; otherwise {@link #forDevice} maps the Vulkan vendorID + device name and
 * os.name; offline code with no device uses {@code amd-linux} (a test PC).
 */
public record GlEnv(String id, String os, String vendor, String renderer, String version, String glsl, Set<String> extensions) {

    public static final List<String> PROFILES = List.of("amd-linux", "amd-windows", "nvidia-windows", "nvidia-linux", "intel-windows",
            "intel-linux", "lavapipe");
    public static final String DEFAULT = "amd-linux";

    private static final Map<String, GlEnv> CACHE = new ConcurrentHashMap<>();

    /** A stored profile by id (alias: llvmpipe = lavapipe). */
    public static GlEnv profile(String id) {
        String k = id.toLowerCase(Locale.ROOT).strip();
        if (k.equals("llvmpipe"))
            k = "lavapipe";
        if (!PROFILES.contains(k))
            throw new IllegalArgumentException("unknown vulkrow.pack.env '" + id + "', one of " + PROFILES);
        return CACHE.computeIfAbsent(k, GlEnv::load);
    }

    /** {@code -Dvulkrow.pack.env} when set (not "auto"), else null */
    public static String pinned() {
        String p = System.getProperty("vulkrow.pack.env", "auto").strip();
        return p.isEmpty() || p.equalsIgnoreCase("auto") ? null : p;
    }

    /** Offline / no device: the pinned profile or a test PC. */
    public static GlEnv defaults() {
        String p = pinned();
        return profile(p == null ? DEFAULT : p);
    }

    /**
     * The game: the pinned profile, else the GL driver Iris would use beside this Vulkan device on this OS. vendorID
     * 0x1002 AMD, 0x10DE NVIDIA (NVK = Mesa's open driver: no stored profile, lavapipe's generic Mesa strings would be
     * wrong too, so the proprietary profile stays: UNVERIFIED), 0x8086 Intel, 0x10005 Mesa (lavapipe / llvmpipe).
     * Unknown vendor or OS: the vendor-less lavapipe profile with the real OS (vendor/renderer OTHER, as Iris for an unknown string).
     */
    public static GlEnv forDevice(int vendorId, String deviceName, String osName) {
        String p = pinned();
        if (p != null)
            return profile(p);
        String os = osMacro(osName);
        boolean win = os.equals("WINDOWS");
        String id = switch (vendorId) {
            case 0x1002 -> win ? "amd-windows" : "amd-linux";
            case 0x10DE -> win ? "nvidia-windows" : "nvidia-linux";
            case 0x8086 -> win ? "intel-windows" : "intel-linux";
            default -> "lavapipe";
        };
        GlEnv g = profile(id);
        return g.os.equals(os) ? g : new GlEnv(g.id + "@" + os, os, g.vendor, g.renderer, g.version, g.glsl, g.extensions);
    }

    /** Iris getOsString over Minecraft's Util.getPlatform (which reads os.name: "win" -> WINDOWS, "mac" -> OSX, "linux"/"unix" -> LINUX). */
    public static String osMacro(String osName) {
        String n = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        if (n.contains("win"))
            return "WINDOWS";
        if (n.contains("mac"))
            return "MAC";
        if (n.contains("solaris") || n.contains("sunos"))
            return "UNKNOWN"; // Util.OS.SOLARIS -> Iris "MC_OS_UNKNOWN"
        if (n.contains("linux") || n.contains("unix"))
            return "LINUX";
        return "UNKNOWN";
    }

    /** Iris getVendor: the suffix of MC_GL_VENDOR_ */
    public String vendorMacro() {
        String v = vendor.toLowerCase(Locale.ROOT);
        if (v.startsWith("ati")) return "ATI";
        if (v.startsWith("intel")) return "INTEL";
        if (v.startsWith("nvidia")) return "NVIDIA";
        if (v.startsWith("amd")) return "AMD";
        if (v.startsWith("x.org")) return "XORG";
        return "OTHER";
    }

    /** Iris getRenderer: the suffix of MC_GL_RENDERER_ */
    public String rendererMacro() {
        String r = renderer.toLowerCase(Locale.ROOT);
        if (r.startsWith("amd") || r.startsWith("ati") || r.startsWith("radeon")) return "RADEON";
        if (r.startsWith("gallium")) return "GALLIUM";
        if (r.startsWith("intel")) return "INTEL";
        if (r.startsWith("geforce") || r.startsWith("nvidia")) return "GEFORCE";
        if (r.startsWith("quadro") || r.startsWith("nvs")) return "QUADRO";
        if (r.startsWith("mesa")) return "MESA";
        if (r.startsWith("apple")) return "APPLE";
        return "OTHER";
    }

    // Iris StandardMacros.SEMVER_PATTERN: "\\.*" may match no dot, so "4.6 (Core Profile)" gives bugfix "" -> "46"
    private static final Pattern SEMVER = Pattern.compile("(?<major>\\d+)\\.(?<minor>\\d+)\\.*(?<bugfix>\\d*)(.*)");

    /** Iris getGlVersion: major + minor + bugfix of the version string (bugfix "" when absent, as the regex gives it) */
    public static String versionMacro(String s) {
        Matcher m = SEMVER.matcher(s);
        if (!m.matches())
            throw new IllegalStateException("Could not parse GL version from \"" + s + "\"");
        String bug = m.group("bugfix");
        return m.group("major") + m.group("minor") + (bug == null ? "0" : bug);
    }

    public String glVersionMacro() {
        return versionMacro(version);
    }

    public String glslVersionMacro() {
        return versionMacro(glsl);
    }

    /**
     * Iris defines MC_&lt;ext&gt; for every GL extension of the driver. Vulkrow defines it only when its GLSL path serves what a
     * pack does under that test: PackGlsl drops #extension lines of GL_ARB_*, GL_NV_*, GL_AMD_*, GL_EXT_gpu_shader4 (4.60 core
     * serves them) and emits the rest as "enable" for glslang. Not served, so the macro stays undefined and the pack takes the
     * branch it takes under Iris on a driver without the extension:
     * vendor extensions (NV, NVX, AMD, ATI, INTEL, MESA, ARM, 3DFX, IBM, ANGLE, EXTX: their GLSL needs the dropped line or
     * Vulkan extensions Vulkrow does not enable), ARB extensions that are not core in 4.60 or not in Vulkan GLSL (bindless, int64,
     * ballot, clock, sparse, interlock, variable group size, stencil export, viewport layer array, post depth coverage,
     * #include, subroutines, atomic counters), and the EXT / KHR ones listed in NOT_SERVED.
     * API-only extensions (texture formats, DSA, debug ...) have nothing a shader can use: defined as under Iris.
     */
    public static boolean served(String ext) {
        int a = ext.indexOf('_'), b = a < 0 ? -1 : ext.indexOf('_', a + 1);
        String vendor = b < 0 ? "" : ext.substring(a + 1, b);
        if (!(vendor.equals("ARB") || vendor.equals("EXT") || vendor.equals("KHR") || vendor.equals("OES")))
            return false;
        return !NOT_SERVED.contains(ext);
    }

    static final Set<String> NOT_SERVED = Set.of("GL_ARB_bindless_texture", "GL_ARB_gpu_shader_int64", "GL_ARB_shader_ballot",
            "GL_ARB_shader_clock", "GL_ARB_sparse_texture", "GL_ARB_sparse_texture2", "GL_ARB_sparse_texture_clamp", "GL_ARB_sparse_buffer",
            "GL_ARB_fragment_shader_interlock", "GL_ARB_compute_variable_group_size", "GL_ARB_shader_stencil_export",
            "GL_ARB_shader_viewport_layer_array", "GL_ARB_post_depth_coverage", "GL_ARB_shading_language_include",
            "GL_ARB_shader_subroutine", "GL_ARB_shader_atomic_counters", "GL_ARB_shader_atomic_counter_ops", "GL_ARB_gl_spirv",
            "GL_ARB_spirv_extensions", "GL_ARB_fragment_program", "GL_ARB_fragment_program_shadow", "GL_ARB_vertex_program",
            "GL_ARB_geometry_shader4", "GL_ARB_compatibility", "GL_ARB_cl_event",
            "GL_EXT_shader_framebuffer_fetch", "GL_EXT_shader_framebuffer_fetch_non_coherent", "GL_EXT_shader_image_load_formatted",
            "GL_EXT_mesh_shader", "GL_EXT_shader_clock", "GL_EXT_sparse_texture2", "GL_EXT_shader_samples_identical",
            "GL_EXT_post_depth_coverage", "GL_EXT_geometry_shader4", "GL_EXT_bindable_uniform", "GL_EXT_Cg_shader",
            "GL_EXT_gpu_program_parameters", "GL_EXT_raster_multisample", "GL_EXT_multiview_tessellation_geometry_shader",
            "GL_KHR_blend_equation_advanced", "GL_KHR_blend_equation_advanced_coherent", "GL_KHR_shader_subgroup_extended_types_float16");
    // GL_EXT_shader_image_load_store is served again (it was withheld until Vulkrow created 1D custom
    // images: Bliss's LPV coloured light, gated on the macro, samples texBlockData, the sampler of a 1D image)

    /** MC_&lt;ext&gt; macro names Vulkrow defines for this environment (sorted) */
    public Set<String> extensionMacros() {
        Set<String> s = new TreeSet<>();
        for (String e : extensions)
            if (served(e))
                s.add("MC_" + e);
        return s;
    }

    /** MC_&lt;ext&gt; macros Iris defines here and Vulkrow does not (reported by the option matrix / audit) */
    public Set<String> withheldMacros() {
        Set<String> s = new TreeSet<>();
        for (String e : extensions)
            if (!served(e))
                s.add("MC_" + e);
        return s;
    }

    /** one line for the log: id, the macros, extension counts */
    public String describe() {
        return id + ": MC_OS_" + os + " MC_GL_VENDOR_" + vendorMacro() + " MC_GL_RENDERER_" + rendererMacro() + " MC_GL_VERSION "
                + glVersionMacro() + " MC_GLSL_VERSION " + glslVersionMacro() + ", " + extensionMacros().size() + "/" + extensions.size()
                + " MC_<ext>";
    }

    private static GlEnv load(String id) {
        String res = "/vulkrow/glenv/" + id + ".txt";
        try (InputStream in = GlEnv.class.getResourceAsStream(res)) {
            if (in == null)
                throw new IllegalStateException("missing resource " + res);
            Map<String, String> kv = new LinkedHashMap<>();
            Set<String> ext = new TreeSet<>();
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                String l = line.strip();
                if (l.isEmpty() || l.startsWith("#"))
                    continue;
                if (l.startsWith("GL_"))
                    ext.add(l);
                else {
                    int eq = l.indexOf('=');
                    kv.put(l.substring(0, eq), l.substring(eq + 1));
                }
            }
            return new GlEnv(id, kv.get("os"), kv.get("vendor"), kv.get("renderer"), kv.get("version"), kv.get("glsl"), Set.copyOf(ext));
        } catch (IOException e) {
            throw new IllegalStateException(res, e);
        }
    }
}
