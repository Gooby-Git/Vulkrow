// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/gl/state/FogMode.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.gl.state;

public enum FogMode {
	/**
	 * Fog is disabled.
	 */
	OFF,

	/**
	 * Per-vertex fog, applicable to most geometry.
	 */
	PER_VERTEX,

	/**
	 * Per-fragment fog, for extra-long geometry like beacon beams.
	 */
	PER_FRAGMENT
}
