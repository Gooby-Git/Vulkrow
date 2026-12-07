// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/gl/blending/BlendModeFunction.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.gl.blending; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.gl.blending;

import dev.elemore.vulkrow.shaderpack.iris.Iris;
import org.lwjgl.opengl.GL11;

import java.util.Optional;

public enum BlendModeFunction {
	ZERO(GL11.GL_ZERO),
	ONE(GL11.GL_ONE),
	SRC_COLOR(GL11.GL_SRC_COLOR),
	ONE_MINUS_SRC_COLOR(GL11.GL_ONE_MINUS_SRC_COLOR),
	DST_COLOR(GL11.GL_DST_COLOR),
	ONE_MINUS_DST_COLOR(GL11.GL_ONE_MINUS_DST_COLOR),
	SRC_ALPHA(GL11.GL_SRC_ALPHA),
	ONE_MINUS_SRC_ALPHA(GL11.GL_ONE_MINUS_SRC_ALPHA),
	DST_ALPHA(GL11.GL_DST_ALPHA),
	ONE_MINUS_DST_ALPHA(GL11.GL_ONE_MINUS_DST_ALPHA),
	SRC_ALPHA_SATURATE(GL11.GL_SRC_ALPHA_SATURATE);

	private final int glId;

	BlendModeFunction(int glFormat) {
		this.glId = glFormat;
	}

	public static Optional<BlendModeFunction> fromString(String name) {
		try {
			return Optional.of(BlendModeFunction.valueOf(name));
		} catch (IllegalArgumentException e) {
			Iris.logger.warn("Invalid blend mode! " + name);
			return Optional.empty();
		}
	}

	public int getGlId() {
		return glId;
	}
}
