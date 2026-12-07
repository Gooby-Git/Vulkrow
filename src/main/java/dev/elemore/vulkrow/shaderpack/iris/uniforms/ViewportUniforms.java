// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/uniforms/ViewportUniforms.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.uniforms; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.uniforms;

import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformHolder;

import static dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformUpdateFrequency.PER_FRAME;

/**
 * Implements uniforms relating the current viewport
 *
 * @see <a href="https://github.com/IrisShaders/ShaderDoc/blob/master/uniforms.md#viewport">Uniforms: Viewport</a>
 */
public final class ViewportUniforms {
	// cannot be constructed
	private ViewportUniforms() {
	}

	/**
	 * Makes the viewport uniforms available to the given program
	 *
	 * @param uniforms the program to make the uniforms available to
	 */
	public static void addViewportUniforms(UniformHolder uniforms) {
		// TODO: What about the custom scale.composite3 property?
		// NB: It is not safe to cache the render target due to mods like Resolution Control modifying the render target field.
		uniforms
			.uniform1f(PER_FRAME, "viewHeight", () -> dev.elemore.vulkrow.shaderpack.iris.IrisInputs.current().mainTargetHeight() /* VULKROW */)
			.uniform1f(PER_FRAME, "viewWidth", () -> dev.elemore.vulkrow.shaderpack.iris.IrisInputs.current().mainTargetWidth() /* VULKROW */)
			.uniform1f(PER_FRAME, "aspectRatio", ViewportUniforms::getAspectRatio);
	}

	/**
	 * @return the current viewport aspect ratio, calculated from the current Minecraft window size
	 */
	private static float getAspectRatio() {
		return ((float) dev.elemore.vulkrow.shaderpack.iris.IrisInputs.current().mainTargetWidth() /* VULKROW */) / ((float) dev.elemore.vulkrow.shaderpack.iris.IrisInputs.current().mainTargetHeight() /* VULKROW */);
	}
}
