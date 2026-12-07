// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/uniforms/MatrixUniforms.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris; CapturedRenderingState /
//   DHCompat reads through the IrisInputs seam; PackDirectives -> IrisInputs.Directives; dh* matrices stay with Vulkrow's LOD
//   session, Iris's DH-absent values in addDhAbsentUniforms; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.uniforms;

import dev.elemore.vulkrow.shaderpack.iris.IrisInputs;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformHolder;
import dev.elemore.vulkrow.shaderpack.iris.shadows.ShadowMatrices;
import dev.elemore.vulkrow.shaderpack.iris.shadows.ShadowRenderer;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

import java.util.function.Supplier;

import static dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformUpdateFrequency.PER_FRAME;

public final class MatrixUniforms {
	private MatrixUniforms() {
	}

	public static void addMatrixUniforms(UniformHolder uniforms, IrisInputs.Directives directives) {
		addMatrix(uniforms, "ModelView", () -> IrisInputs.current().gbufferModelView() /* VULKROW: input seam */);
		addMatrix(uniforms, "Projection", () -> IrisInputs.current().gbufferProjection() /* VULKROW: input seam */);
		// VULKROW: dhProjection / Inverse / Previous come from Vulkrow's LOD session (PackLod.frameUniforms), not DHCompat
		addShadowMatrix(uniforms, "ModelView", () ->
			new Matrix4f(ShadowRenderer.createShadowModelView(directives.getSunPathRotation(), directives.getShadowIntervalSize(),
				equal(directives.getShadowNearPlane(), -1.0f) ? -IrisInputs.current().dhRenderDistance() /* VULKROW */ * 16 : directives.getShadowNearPlane(),
				equal(directives.getShadowFarPlane(), -1.0f) ? IrisInputs.current().dhRenderDistance() /* VULKROW */ * 16 : directives.getShadowFarPlane()
			).last().pose()));
		addShadowMatrix(uniforms, "Projection", () -> ShadowMatrices.createOrthoMatrix(directives.getShadowDistance(),
			equal(directives.getShadowNearPlane(), -1.0f) ? -IrisInputs.current().dhRenderDistance() /* VULKROW */ * 16 : directives.getShadowNearPlane(),
			equal(directives.getShadowFarPlane(), -1.0f) ? IrisInputs.current().dhRenderDistance() /* VULKROW */ * 16 : directives.getShadowFarPlane()));
	}

	/**
	 * VULKROW: the DH uniforms exactly as Iris registers them when Distant Horizons is absent (DHCompat with
	 * dhPresent false): CommonUniforms' dhFarPlane / dhNearPlane = 0.01, dhRenderDistance = the effective render distance
	 * in CHUNKS (IrisInputs.dhRenderDistance carries it), and addDHMatrix("Projection", DHCompat::getProjection) where
	 * getProjection = a copy of gbufferProjection. Vulkrow registers these only while no LOD session stands in for DH.
	 */
	public static void addDhAbsentUniforms(UniformHolder uniforms) {
		uniforms
			.uniform1f(PER_FRAME, "dhFarPlane", (dev.elemore.vulkrow.shaderpack.iris.gl.uniform.FloatSupplier) () -> 0.01f)
			.uniform1f(PER_FRAME, "dhNearPlane", (dev.elemore.vulkrow.shaderpack.iris.gl.uniform.FloatSupplier) () -> 0.01f)
			.uniform1i(PER_FRAME, "dhRenderDistance", () -> IrisInputs.current().dhRenderDistance());
		addDHMatrix(uniforms, "Projection", () -> new Matrix4f(IrisInputs.current().gbufferProjection()));
	}

	/** VULKROW: Mth.equal (|a - b| < 1.0E-5) */
	private static boolean equal(float a, float b) {
		return Math.abs(b - a) < 1.0E-5F;
	}

	private static void addMatrix(UniformHolder uniforms, String name, Supplier<Matrix4fc> supplier) {
		uniforms
			.uniformMatrix(PER_FRAME, "gbuffer" + name, supplier)
			.uniformMatrix(PER_FRAME, "gbuffer" + name + "Inverse", new Inverted(supplier))
			.uniformMatrix(PER_FRAME, "gbufferPrevious" + name, new Previous(supplier));
	}

	private static void addDHMatrix(UniformHolder uniforms, String name, Supplier<Matrix4fc> supplier) {
		uniforms
			.uniformMatrix(PER_FRAME, "dh" + name, supplier)
			.uniformMatrix(PER_FRAME, "dh" + name + "Inverse", new Inverted(supplier))
			.uniformMatrix(PER_FRAME, "dhPrevious" + name, new Previous(supplier));
	}

	private static void addShadowMatrix(UniformHolder uniforms, String name, Supplier<Matrix4fc> supplier) {
		uniforms
			.uniformMatrix(PER_FRAME, "shadow" + name, supplier)
			.uniformMatrix(PER_FRAME, "shadow" + name + "Inverse", new Inverted(supplier));
	}

	private record Inverted(Supplier<Matrix4fc> parent) implements Supplier<Matrix4fc> {
		@Override
		public Matrix4fc get() {
			// PERF: Don't copy + allocate this matrix every time?
			Matrix4f copy = new Matrix4f(parent.get());

			copy.invert();

			return copy;
		}
	}

	private static class Previous implements Supplier<Matrix4fc> {
		private final Supplier<Matrix4fc> parent;
		private Matrix4f previous;

		Previous(Supplier<Matrix4fc> parent) {
			this.parent = parent;
			this.previous = new Matrix4f();
		}

		@Override
		public Matrix4fc get() {
			// PERF: Don't copy + allocate these matrices every time?
			Matrix4f copy = new Matrix4f(parent.get());
			Matrix4f previous = new Matrix4f(this.previous);

			this.previous = copy;

			return previous;
		}
	}
}
