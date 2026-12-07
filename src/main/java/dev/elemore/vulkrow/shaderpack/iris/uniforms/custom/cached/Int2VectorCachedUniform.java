// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/uniforms/custom/cached/Int2VectorCachedUniform.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.uniforms.custom.cached; GL uniform uploads routed to the Vulkrow IrisRenderSystem uniform writer; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.uniforms.custom.cached;

import dev.elemore.vulkrow.shaderpack.iris.gl.IrisRenderSystem;
import dev.elemore.vulkrow.shaderpack.iris.stareval.function.FunctionReturn;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformUpdateFrequency;
import dev.elemore.vulkrow.shaderpack.iris.parsing.VectorType;
import org.joml.Vector2i;

import java.util.function.Supplier;

public class Int2VectorCachedUniform extends VectorCachedUniform<Vector2i> {

	public Int2VectorCachedUniform(String name, UniformUpdateFrequency updateFrequency, Supplier<Vector2i> supplier) {
		super(name, updateFrequency, new Vector2i(), supplier);
	}

	@Override
	protected void setFrom(Vector2i other) {
		this.cached.set(other);
	}

	@Override
	public void push(int location) {
		IrisRenderSystem.uniform2i(location, this.cached.x, this.cached.y);
	}

	@Override
	public void writeTo(FunctionReturn functionReturn) {
		functionReturn.objectReturn = this.cached;
	}

	@Override
	public VectorType getType() {
		return VectorType.I_VEC2;
	}
}
