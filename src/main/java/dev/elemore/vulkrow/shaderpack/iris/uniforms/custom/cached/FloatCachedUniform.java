// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/uniforms/custom/cached/FloatCachedUniform.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.uniforms.custom.cached; GL uniform uploads routed to the Vulkrow IrisRenderSystem uniform writer; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.uniforms.custom.cached;

import dev.elemore.vulkrow.shaderpack.iris.gl.IrisRenderSystem;
import dev.elemore.vulkrow.shaderpack.iris.stareval.function.FunctionReturn;
import dev.elemore.vulkrow.shaderpack.iris.stareval.function.Type;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.FloatSupplier;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformUpdateFrequency;

public class FloatCachedUniform extends CachedUniform {

	final private FloatSupplier supplier;
	private float cached;

	public FloatCachedUniform(String name, UniformUpdateFrequency updateFrequency, FloatSupplier supplier) {
		super(name, updateFrequency);
		this.supplier = supplier;
	}

	@Override
	protected boolean doUpdate() {
		float prev = this.cached;
		this.cached = this.supplier.getAsFloat();
		return prev != cached;
	}

	@Override
	public void push(int location) {
		IrisRenderSystem.uniform1f(location, this.cached);
	}

	@Override
	public void writeTo(FunctionReturn functionReturn) {
		functionReturn.floatReturn = this.cached;
	}

	@Override
	public Type getType() {
		return Type.Float;
	}
}
