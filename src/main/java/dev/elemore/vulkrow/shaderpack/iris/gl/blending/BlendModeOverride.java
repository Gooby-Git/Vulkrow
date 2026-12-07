// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/gl/blending/BlendModeOverride.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.gl.blending; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.gl.blending;

public class BlendModeOverride {
	public static final BlendModeOverride OFF = new BlendModeOverride(null);

	private final BlendMode blendMode;

	public BlendModeOverride(BlendMode blendMode) {
		this.blendMode = blendMode;
	}

	// VULKROW: Iris applies / restores the GL blend state here (BlendModeStorage); Vulkrow reads the mode into its pipeline state
	public BlendMode getBlendMode() {
		return blendMode;
	}
}
