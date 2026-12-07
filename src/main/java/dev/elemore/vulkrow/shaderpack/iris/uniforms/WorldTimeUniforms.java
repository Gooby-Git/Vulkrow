// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/uniforms/WorldTimeUniforms.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.uniforms; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.uniforms;

import dev.elemore.vulkrow.shaderpack.iris.Iris;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformHolder;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.DimensionId;

import java.util.Objects;

import static dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformUpdateFrequency.PER_TICK;

public final class WorldTimeUniforms {
	private WorldTimeUniforms() {
	}

	/**
	 * Makes world time uniforms available to the given program
	 *
	 * @param uniforms the program to make the uniforms available to
	 */
	public static void addWorldTimeUniforms(UniformHolder uniforms) {
		uniforms
			.uniform1i(PER_TICK, "worldTime", WorldTimeUniforms::getWorldDayTime)
			.uniform1i(PER_TICK, "worldDay", WorldTimeUniforms::getWorldDay)
			.uniform1i(PER_TICK, "moonPhase", () -> dev.elemore.vulkrow.shaderpack.iris.IrisInputs.current().moonPhase() /* VULKROW: input seam */);
	}

	static int getWorldDayTime() {
		long timeOfDay = dev.elemore.vulkrow.shaderpack.iris.IrisInputs.current().dayTime() /* VULKROW: input seam */;

		if (dev.elemore.vulkrow.shaderpack.iris.IrisInputs.current().dimension() /* VULKROW */ == DimensionId.END || dev.elemore.vulkrow.shaderpack.iris.IrisInputs.current().dimension() /* VULKROW */ == DimensionId.NETHER) {
			// If the dimension is the nether or the end, don't override the fixed time.
			// This was an oversight in versions before and including 1.2.5 causing inconsistencies, such as Complementary's ender beams not moving.
			return (int) (timeOfDay % 24000L);
		}

		long dayTime = dev.elemore.vulkrow.shaderpack.iris.IrisInputs.current().fixedTime() /* VULKROW: input seam */
			.orElse(timeOfDay % 24000L);

		return (int) dayTime;
	}

	private static int getWorldDay() {
		long timeOfDay = dev.elemore.vulkrow.shaderpack.iris.IrisInputs.current().dayTime() /* VULKROW: input seam */;
		long day = timeOfDay / 24000L;

		return (int) day;
	}

}
