// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/uniforms/custom/cached/BooleanCachedUniform.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.uniforms.custom.cached; GL uniform uploads routed to the Vulkrow IrisRenderSystem uniform writer; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.uniforms.custom.cached;

import dev.elemore.vulkrow.shaderpack.iris.gl.IrisRenderSystem;
import dev.elemore.vulkrow.shaderpack.iris.stareval.function.FunctionReturn;
import dev.elemore.vulkrow.shaderpack.iris.stareval.function.Type;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformUpdateFrequency;

import java.util.function.BooleanSupplier;

public class BooleanCachedUniform extends CachedUniform {

	final private BooleanSupplier supplier;
	private boolean cached;

	public BooleanCachedUniform(String name, UniformUpdateFrequency updateFrequency, BooleanSupplier supplier) {
		super(name, updateFrequency);
		this.supplier = supplier;
	}

	@Override
	protected boolean doUpdate() {
		boolean prev = this.cached;
		this.cached = this.supplier.getAsBoolean();
		return prev != cached;
	}

	@Override
	public void push(int location) {
		IrisRenderSystem.uniform1i(location, this.cached ? 1 : 0);
	}

	@Override
	public void writeTo(FunctionReturn functionReturn) {
		functionReturn.booleanReturn = this.cached;
	}

	@Override
	public Type getType() {
		return Type.Boolean;
	}
}
