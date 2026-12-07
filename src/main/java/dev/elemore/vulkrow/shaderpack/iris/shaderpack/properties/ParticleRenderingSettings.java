// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/shaderpack/properties/ParticleRenderingSettings.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.shaderpack.properties; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.shaderpack.properties;

import dev.elemore.vulkrow.shaderpack.iris.Iris;

public enum ParticleRenderingSettings {
	UNSET,
	BEFORE,
	MIXED,
	AFTER;

	public static ParticleRenderingSettings fromString(String name) {
		try {
			return ParticleRenderingSettings.valueOf(name);
		} catch (IllegalArgumentException e) {
			Iris.logger.error("Invalid particle rendering settings! " + name);
			return ParticleRenderingSettings.UNSET;
		}
	}
}
