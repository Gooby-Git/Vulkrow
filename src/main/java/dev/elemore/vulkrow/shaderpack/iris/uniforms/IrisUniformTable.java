// SPDX-License-Identifier: LGPL-3.0-only
package dev.elemore.vulkrow.shaderpack.iris.uniforms;

import dev.elemore.vulkrow.shaderpack.iris.gl.state.ValueUpdateNotifier;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.DynamicUniformHolder;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.FloatSupplier;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformHolder;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformType;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformUpdateFrequency;
import org.joml.Matrix4fc;
import org.joml.Vector2f;
import org.joml.Vector2i;
import org.joml.Vector3d;
import org.joml.Vector3f;
import org.joml.Vector3i;
import org.joml.Vector4f;
import org.joml.Vector4i;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleSupplier;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * a {@link UniformHolder} that collects what Iris's uniform providers register (name -> supplier) and
 * writes the values into Vulkrow's per-frame uniform map (doubles; vec4 truncated to 3 where Iris uploads 3; mat4
 * column-major). Vulkrow-authored; the providers themselves are Iris's code. Dynamic uniforms (Iris re-uploads them when a GL
 * state notifier fires) are read once per frame like the others: Vulkrow evaluates the table once per frame, so
 * {@link #writeTo} must run exactly once per frame (MatrixUniforms' Previous suppliers advance on every read).
 */
public final class IrisUniformTable implements DynamicUniformHolder {
    private final Map<String, Supplier<double[]>> entries = new LinkedHashMap<>();

    /**
     * the uniforms Iris registers for every program (CommonUniforms.addNonDynamicUniforms, ported, minus
     * CameraUniforms and the DH values that stay Vulkrow's) plus FogUniforms in FogMode.OFF (Iris's composite / final /
     * shadowcomp programs; FogMode.PER_VERTEX gbuffer values are {@link #gbufferFog}). The game (GameInputs) and the offline
     * tests build the same table, so the name set and the formulas are Iris's by construction.
     */
    public static IrisUniformTable common(dev.elemore.vulkrow.shaderpack.iris.IrisInputs.Directives d,
                                          java.util.function.ToIntFunction<dev.elemore.vulkrow.shaderpack.iris.shaderpack.materialmap.NamespacedId> itemIds,
                                          FrameUpdateNotifier notifier) {
        IrisUniformTable t = new IrisUniformTable();
        CommonUniforms.addNonDynamicUniforms(t, itemIds, d, notifier);
        CommonUniforms.addDynamicUniforms(t, dev.elemore.vulkrow.shaderpack.iris.gl.state.FogMode.OFF);
        return t;
    }

    /** FogUniforms in FogMode.PER_VERTEX: fogMode / fogShape as Iris's gbuffer programs see them */
    public static IrisUniformTable gbufferFog() {
        IrisUniformTable t = new IrisUniformTable();
        FogUniforms.addFogUniforms(t, dev.elemore.vulkrow.shaderpack.iris.gl.state.FogMode.PER_VERTEX);
        return t;
    }

    /**
     * Iris's DH uniforms without Distant Horizons (MatrixUniforms.addDhAbsentUniforms): the game writes it
     * while no LOD session stands in for DH, the synthetic replay world always. Its dhPreviousProjection advances on every
     * {@link #writeTo}, so one write per frame.
     */
    public static IrisUniformTable dhAbsent() {
        IrisUniformTable t = new IrisUniformTable();
        MatrixUniforms.addDhAbsentUniforms(t);
        return t;
    }

    public Map<String, Supplier<double[]>> entries() {
        return entries;
    }

    /**
     * Evaluates every registered uniform into {@code out}. A provider that throws (Iris would fail the same way: no camera
     * entity for eyePosition, no level) leaves its name out of this frame.
     */
    public void writeTo(Map<String, double[]> out) {
        entries.forEach((n, s) -> {
            try {
                out.put(n, s.get());
            } catch (RuntimeException e) {
                out.remove(n);
            }
        });
    }

    private IrisUniformTable put(String n, Supplier<double[]> s) {
        entries.put(n, s);
        return this;
    }

    @Override public UniformHolder uniform1f(UniformUpdateFrequency f, String n, FloatSupplier v) { return put(n, () -> new double[]{v.getAsFloat()}); }
    @Override public UniformHolder uniform1f(UniformUpdateFrequency f, String n, IntSupplier v) { return put(n, () -> new double[]{v.getAsInt()}); }
    @Override public UniformHolder uniform1f(UniformUpdateFrequency f, String n, DoubleSupplier v) { return put(n, () -> new double[]{(float) v.getAsDouble()}); }
    @Override public UniformHolder uniform1i(UniformUpdateFrequency f, String n, IntSupplier v) { return put(n, () -> new double[]{v.getAsInt()}); }
    @Override public UniformHolder uniform1b(UniformUpdateFrequency f, String n, BooleanSupplier v) { return put(n, () -> new double[]{v.getAsBoolean() ? 1 : 0}); }
    @Override public UniformHolder uniform2f(UniformUpdateFrequency f, String n, Supplier<Vector2f> v) { return put(n, () -> { Vector2f x = v.get(); return new double[]{x.x, x.y}; }); }
    @Override public UniformHolder uniform2i(UniformUpdateFrequency f, String n, Supplier<Vector2i> v) { return put(n, () -> { Vector2i x = v.get(); return new double[]{x.x, x.y}; }); }
    @Override public UniformHolder uniform3f(UniformUpdateFrequency f, String n, Supplier<Vector3f> v) { return put(n, () -> { Vector3f x = v.get(); return new double[]{x.x, x.y, x.z}; }); }
    @Override public UniformHolder uniform3i(UniformUpdateFrequency f, String n, Supplier<Vector3i> v) { return put(n, () -> { Vector3i x = v.get(); return new double[]{x.x, x.y, x.z}; }); }
    @Override public UniformHolder uniformTruncated3f(UniformUpdateFrequency f, String n, Supplier<Vector4f> v) { return put(n, () -> { Vector4f x = v.get(); return new double[]{x.x, x.y, x.z}; }); }
    @Override public UniformHolder uniform3d(UniformUpdateFrequency f, String n, Supplier<Vector3d> v) { return put(n, () -> { Vector3d x = v.get(); return new double[]{(float) x.x, (float) x.y, (float) x.z}; }); }
    @Override public UniformHolder uniform4f(UniformUpdateFrequency f, String n, Supplier<Vector4f> v) { return put(n, () -> { Vector4f x = v.get(); return new double[]{x.x, x.y, x.z, x.w}; }); }
    @Override public UniformHolder uniform4fArray(UniformUpdateFrequency f, String n, Supplier<float[]> v) { return put(n, () -> toD(v.get())); }
    @Override public UniformHolder uniformMatrix(UniformUpdateFrequency f, String n, Supplier<Matrix4fc> v) { return put(n, () -> { float[] m = new float[16]; v.get().get(m); return toD(m); }); }
    @Override public UniformHolder uniformMatrixFromArray(UniformUpdateFrequency f, String n, Supplier<float[]> v) { return put(n, () -> toD(v.get())); }
    @Override public UniformHolder externallyManagedUniform(String n, UniformType t) { return this; }

    // DynamicUniformHolder: the notifier only tells Iris when to re-upload; the table reads every value each frame
    @Override public DynamicUniformHolder uniform1f(String n, FloatSupplier v, ValueUpdateNotifier x) { put(n, () -> new double[]{v.getAsFloat()}); return this; }
    @Override public DynamicUniformHolder uniform1f(String n, IntSupplier v, ValueUpdateNotifier x) { put(n, () -> new double[]{v.getAsInt()}); return this; }
    @Override public DynamicUniformHolder uniform1f(String n, DoubleSupplier v, ValueUpdateNotifier x) { put(n, () -> new double[]{(float) v.getAsDouble()}); return this; }
    @Override public DynamicUniformHolder uniform1i(String n, IntSupplier v, ValueUpdateNotifier x) { put(n, () -> new double[]{v.getAsInt()}); return this; }
    @Override public DynamicUniformHolder uniform2f(String n, Supplier<Vector2f> v, ValueUpdateNotifier x) { uniform2f(null, n, v); return this; }
    @Override public DynamicUniformHolder uniform2i(String n, Supplier<Vector2i> v, ValueUpdateNotifier x) { uniform2i(null, n, v); return this; }
    @Override public DynamicUniformHolder uniform3f(String n, Supplier<Vector3f> v, ValueUpdateNotifier x) { uniform3f(null, n, v); return this; }
    @Override public DynamicUniformHolder uniform4f(String n, Supplier<Vector4f> v, ValueUpdateNotifier x) { uniform4f(null, n, v); return this; }
    @Override public DynamicUniformHolder uniform4fArray(String n, Supplier<float[]> v, ValueUpdateNotifier x) { uniform4fArray(null, n, v); return this; }
    @Override public DynamicUniformHolder uniform4i(String n, Supplier<Vector4i> v, ValueUpdateNotifier x) { put(n, () -> { Vector4i a = v.get(); return new double[]{a.x, a.y, a.z, a.w}; }); return this; }
    @Override public DynamicUniformHolder uniformMatrix(String n, Supplier<Matrix4fc> v, ValueUpdateNotifier x) { uniformMatrix(null, n, v); return this; }

    private static double[] toD(float[] a) {
        double[] d = new double[a.length];
        for (int i = 0; i < a.length; i++) d[i] = a[i];
        return d;
    }
}
