// SPDX-License-Identifier: LGPL-3.0-only
package dev.elemore.vulkrow.shaderpack;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Vulkrow refuses exactly what Iris refuses, and every refusal names the pack
 * file and the Iris rule. These texts go into the front end's pack errors, which the pack list shows and the pack
 * runtime logs ("pack refused (...)").
 */
public final class IrisRefusal {
    public static final String PREFIX = "Iris refuses the pack: ";
    private static final Pattern WHERE = Pattern.compile("^ --> (\\S+):(\\d+)$", Pattern.MULTILINE);
    private static final Pattern HEAD = Pattern.compile("^(?:error|warning): (.+)$", Pattern.MULTILINE);

    private IrisRefusal() {}

    /** One line for an exception thrown by Iris's loader (ShaderPack constructor and what it calls). */
    public static String describe(Throwable e) {
        String m = e.getMessage() == null ? e.toString() : e.getMessage();
        if (m.startsWith("An SSBO is being used"))
            return PREFIX + "shaders.properties declares bufferObject.* but iris.features.required/optional does not list SSBO"
                    + " [Iris rule: ShaderPack refuses shader storage buffers without the SSBO feature flag]";
        if (m.startsWith("Custom images are being used"))
            return PREFIX + "shaders.properties declares image.* but iris.features.required/optional does not list CUSTOM_IMAGES"
                    + " [Iris rule: ShaderPack refuses custom images without the CUSTOM_IMAGES feature flag]";
        if (m.contains("Custom texture was")) // VULKROW-wrapped in ShaderPack: "<path>: <n>D Custom texture was a bytes; expected b"
            return PREFIX + m + " [Iris rule: CustomTextureData refuses a raw texture shorter than its declared size]";
        Matcher head = HEAD.matcher(m);
        Matcher where = WHERE.matcher(m);
        if (head.find() && where.find()) {
            Set<String> files = new LinkedHashSet<>();
            files.add(strip(where.group(1)) + ":" + where.group(2));
            while (where.find())
                files.add(strip(where.group(1)) + ":" + where.group(2));
            String what = head.group(1);
            String rule = what.contains("cycle")
                    ? "Iris resolves every #include before preprocessing, so includes must not form a cycle (an #ifndef guard does not help)"
                    : "Iris reads every #include by its exact path before preprocessing (case-sensitive in zips and on Linux)";
            return PREFIX + what + " in " + String.join(", ", files) + " [Iris rule: " + rule + "]";
        }
        return PREFIX + m;
    }

    /** A custom uniform failure from Iris's CustomUniforms (dependency cycle). */
    public static String customUniforms(Throwable e) {
        return PREFIX + "shaders.properties custom uniforms: " + e.getMessage()
                + " [Iris rule: CustomUniforms refuses uniforms that depend on each other; Iris's pipeline is not created]";
    }

    /** Required feature flags Iris cannot use. */
    public static String requiredFeatures(List<String> flags, String irisStatus) {
        return PREFIX + "shaders.properties iris.features.required names " + String.join(", ", flags) + " (" + irisStatus + ")"
                + " [Iris rule: ShaderPack refuses a pack whose required feature flags are unknown or unusable]";
    }

    /** Draw buffers beyond colortex15. */
    public static String colorBuffers(List<String> programsAndBuffers) {
        return PREFIX + String.join(", ", programsAndBuffers) + " [Iris rule: only colortex0..15 exist"
                + " (IrisLimits.MAX_COLOR_BUFFERS); RenderTargets.createColorFramebuffer throws for a higher index]";
    }

    private static String strip(String p) {
        return p.startsWith("/") ? p.substring(1) : p;
    }

    static List<String> list(String... s) {
        return new ArrayList<>(List.of(s));
    }
}
