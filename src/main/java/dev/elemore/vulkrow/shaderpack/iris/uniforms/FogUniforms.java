// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/uniforms/FogUniforms.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris; RenderSystem /
//   CapturedRenderingState reads through the IrisInputs seam, GL11 constants inlined; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.uniforms;

import dev.elemore.vulkrow.shaderpack.iris.IrisInputs;
import dev.elemore.vulkrow.shaderpack.iris.gl.state.FogMode;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.DynamicUniformHolder;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformUpdateFrequency;
import org.joml.Vector3f;

import static dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformUpdateFrequency.PER_FRAME;

public class FogUniforms {
	private FogUniforms() {
		// no construction
	}

	public static void addFogUniforms(DynamicUniformHolder uniforms, FogMode fogMode) {
		if (fogMode == FogMode.OFF) {
			uniforms.uniform1i(UniformUpdateFrequency.ONCE, "fogMode", () -> 0);
			uniforms.uniform1i(UniformUpdateFrequency.ONCE, "fogShape", () -> -1);
		} else if (fogMode == FogMode.PER_VERTEX || fogMode == FogMode.PER_FRAGMENT) {
			uniforms.uniform1i("fogMode", () -> {
				float fogDensity = IrisInputs.current().fogDensity() /* VULKROW */;

				if (fogDensity < 0.0F) {
					return 0x2601; // VULKROW: GL11.GL_LINEAR
				} else {
					return 0x0801; // VULKROW: GL11.GL_EXP2
				}
			}, listener -> {
			});

			// To keep a stable interface, 0 is defined as spherical while 1 is defined as cylindrical, even if Mojang's index changes.
			uniforms.uniform1i(PER_FRAME, "fogShape", () -> IrisInputs.current().fogCylinder() /* VULKROW */ ? 1 : 0);
		}

		uniforms.uniform1f("fogDensity", () -> {
			// ensure that the minimum value is 0.0
			return Math.max(0.0F, IrisInputs.current().fogDensity() /* VULKROW */);
		}, notifier -> {
		});

		uniforms.uniform1f("fogStart", () -> IrisInputs.current().fogStart() /* VULKROW */, listener -> {
		});

		uniforms.uniform1f("fogEnd", () -> IrisInputs.current().fogEnd() /* VULKROW */, listener -> {
		});

		uniforms
			// TODO: Update frequency of continuous?
			.uniform3f(PER_FRAME, "fogColor", () -> {
				float[] fogColor = IrisInputs.current().fogColor(); // VULKROW: RenderSystem.getShaderFogColor
				return new Vector3f(fogColor[0], fogColor[1], fogColor[2]);
			});
	}
}
