// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/shaderpack/texture/TextureFilteringData.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.shaderpack.texture; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.shaderpack.texture;

public final class TextureFilteringData {
	private final boolean blur;
	private final boolean clamp;

	public TextureFilteringData(boolean blur, boolean clamp) {
		this.blur = blur;
		this.clamp = clamp;
	}

	public boolean shouldBlur() {
		return blur;
	}

	public boolean shouldClamp() {
		return clamp;
	}
}
