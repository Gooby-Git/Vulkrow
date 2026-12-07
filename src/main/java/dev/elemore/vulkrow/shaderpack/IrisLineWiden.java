// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1:
//   common/src/main/java/net/irisshaders/iris/pipeline/transform/transformer/VanillaTransformer.java (isNewLines:
//   iris_widen_lines and the main() wrapper that runs the pack's main at the line's far end, then at the vertex).
// Modified by Vulkrow contributors: emitted as text by Vulkrow's translator (no glsl-transformer); gl_VertexID is
// Vulkan's gl_VertexIndex, iris_LineWidth / iris_ScreenSize are one block member, the far end comes from the raw Normal
// input, the path sits behind a specialization constant (one SPIR-V serves every vertex format).
package dev.elemore.vulkrow.shaderpack;

/** Iris's "new lines" widening (rendertype_lines drawn by a program other than a real gbuffers_line), as GLSL text. */
final class IrisLineWiden {

    private IrisLineWiden() {}

    /** iris_widen_lines: the clip position moved sideways by the line width in pixels; ndc1 on both sides (as Iris) */
    static String function(String lineParams) {
        return "void vulkrow_widen_lines(vec4 linePosStart, vec4 linePosEnd) {\n"
                + "    vec2 screenSize = " + lineParams + ".yz;\n"
                + "    vec3 ndc1 = linePosStart.xyz / linePosStart.w;\n"
                + "    vec3 ndc2 = linePosEnd.xyz / linePosEnd.w;\n"
                + "    vec2 lineScreenDirection = normalize((ndc2.xy - ndc1.xy) * screenSize);\n"
                + "    vec2 lineOffset = vec2(-lineScreenDirection.y, lineScreenDirection.x) * " + lineParams + ".x / screenSize;\n"
                + "    if (lineOffset.x < 0.0) lineOffset *= -1.0;\n"
                + "    if (gl_VertexIndex % 2 == 0) gl_Position = vec4((ndc1 + vec3(lineOffset, 0.0)) * linePosStart.w, linePosStart.w);\n"
                + "    else gl_Position = vec4((ndc1 - vec3(lineOffset, 0.0)) * linePosStart.w, linePosStart.w);\n"
                + "}\n";
    }

    /**
     * the main() body part that replaces the single call of the pack's main: far end first (gl_Vertex + Normal), then the vertex
     * (its varyings are the ones kept), then the widening. {@code vertex}: the stage reads gl_Vertex (iris_Vertex is set).
     */
    static String mainCall(String flag, boolean vertex, String normal) {
        StringBuilder sb = new StringBuilder("    if (").append(flag).append(") {\n");
        if (vertex)
            sb.append("        vec4 vulkrow_lineBase = iris_Vertex;\n        iris_Vertex = vec4(vulkrow_lineBase.xyz + ").append(normal).append(", 1.0);\n");
        sb.append("        vulkrow_pack_main();\n        vec4 vulkrow_lineEnd = gl_Position;\n        gl_Position = vec4(0.0);\n");
        if (vertex)
            sb.append("        iris_Vertex = vulkrow_lineBase;\n");
        sb.append("        vulkrow_pack_main();\n        vulkrow_widen_lines(gl_Position, vulkrow_lineEnd);\n    } else\n");
        return sb.append("        vulkrow_pack_main();\n").toString();
    }
}
