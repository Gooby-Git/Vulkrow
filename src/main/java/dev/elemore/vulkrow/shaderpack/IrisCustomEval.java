// SPDX-License-Identifier: LGPL-3.0-only
package dev.elemore.vulkrow.shaderpack;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.FloatSupplier;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformUpdateFrequency;
import dev.elemore.vulkrow.shaderpack.iris.uniforms.SystemTimeUniforms;
import dev.elemore.vulkrow.shaderpack.iris.uniforms.custom.CustomUniformFixedInputUniformsHolder;
import dev.elemore.vulkrow.shaderpack.iris.uniforms.custom.CustomUniforms;
import org.joml.Matrix4f;
import org.joml.Vector2i;
import org.joml.Vector3f;
import org.joml.Vector3i;
import org.joml.Vector4f;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * pack custom uniforms and variables ({@code uniform.<type>.<name>} / {@code variable.*}) evaluated by
 * Iris's own code (CustomUniforms + the stareval parser and IrisFunctions, ported in {@code shaderpack.iris}): parse,
 * types, dependency order, smooth() and every function behave as under Iris. Vulkrow supplies the input values (the
 * standard uniforms it computes each frame) and reads the results back. Replaces Vulkrow's own evaluator (graph/CustomEval).
 */
public final class IrisCustomEval {
    /** per-draw state Iris does not hand to custom uniforms (CommonUniforms.addNonDynamicUniforms has none of these) */
    private static final Set<String> DYNAMIC = Set.of("entityColor", "entityId", "blockEntityId", "blendFunc", "colorModulator",
            "alphaTestRef", "fogMode", "fogShape", "instanceId", "spriteBounds", "currentRenderedItemId", "renderStage", "textureMatrix",
            "modelViewMatrix", "modelViewMatrixInverse", "projectionMatrix", "projectionMatrixInverse");

    private Map<String, double[]> current = Map.of();
    private final CustomUniforms uniforms;
    /** declared names Iris could not resolve (bad type, parse or resolve error, unknown input), in declaration order */
    public final Map<String, String> dropped = new LinkedHashMap<>();
    /** resolved names in Iris's order */
    public final List<String> order = new ArrayList<>();

    public IrisCustomEval(JsonArray decls) {
        CustomUniforms.Builder b = new CustomUniforms.Builder();
        List<String> declared = new ArrayList<>();
        if (decls != null)
            for (JsonElement e : decls) {
                JsonObject o = e.getAsJsonObject();
                String name = o.get("name").getAsString();
                declared.add(name);
                b.addVariable(o.get("type").getAsString(), name, o.get("expr").getAsString(), o.get("kind").getAsString().equals("uniform"));
            }
        CustomUniformFixedInputUniformsHolder.Builder in = new CustomUniformFixedInputUniformsHolder.Builder();
        UniformUpdateFrequency pf = UniformUpdateFrequency.PER_FRAME;
        for (Map.Entry<String, UniformCatalog.Std> e : UniformCatalog.STANDARD.entrySet()) {
            String n = e.getKey();
            if (DYNAMIC.contains(n))
                continue;
            switch (e.getValue().type()) {
                case "int" -> in.uniform1i(pf, n, () -> (int) get(n, 1)[0]);
                case "float" -> in.uniform1f(pf, n, (FloatSupplier) () -> (float) get(n, 1)[0]);
                case "bool" -> in.uniform1b(pf, n, () -> get(n, 1)[0] != 0);
                case "vec3" -> in.uniform3f(pf, n, () -> {
                    double[] v = get(n, 3);
                    return new Vector3f((float) v[0], (float) v[1], (float) v[2]);
                });
                case "vec4" -> in.uniform4f(pf, n, () -> {
                    double[] v = get(n, 4);
                    return new Vector4f((float) v[0], (float) v[1], (float) v[2], (float) v[3]);
                });
                case "ivec2" -> in.uniform2i(pf, n, () -> {
                    double[] v = get(n, 2);
                    return new Vector2i((int) v[0], (int) v[1]);
                });
                case "ivec3" -> in.uniform3i(pf, n, () -> {
                    double[] v = get(n, 3);
                    return new Vector3i((int) v[0], (int) v[1], (int) v[2]);
                });
                case "mat4" -> in.uniformMatrix(pf, n, () -> {
                    double[] v = get(n, 16);
                    float[] f = new float[16];
                    for (int i = 0; i < 16; i++) f[i] = (float) v[i];
                    return new Matrix4f().set(f);
                });
                default -> {
                }
            }
        }
        uniforms = b.build(in.build());
        Set<String> ok = uniforms.vulkrowResolved();
        for (String n : declared)
            if (ok.contains(n)) {
                if (!order.contains(n)) order.add(n);
            } else {
                dropped.put(n, uniforms.vulkrowResolveErrors().getOrDefault(n, "Iris could not parse, type or resolve it (or it depends on one Iris dropped)"));
            }
    }

    private double[] get(String n, int size) {
        double[] v = current.get(n);
        return v != null && v.length >= size ? v : new double[size];
    }

    /**
     * One frame: inputs from {@code u}, Iris's frame timer advanced (smooth() reads its last frame time), every custom
     * value written back into {@code u}.
     */
    public void evaluate(Map<String, double[]> u, long frameStartNanos) {
        SystemTimeUniforms.TIMER.beginFrame(frameStartNanos);
        evaluate(u);
    }

    /** One frame whose Iris frame timer the caller already advanced (GameInputs: Iris's providers run first). */
    public void evaluate(Map<String, double[]> u) {
        current = u;
        uniforms.update();
        uniforms.vulkrowValues(u::put);
    }
}
