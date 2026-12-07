// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/gl/uniform/MatrixUniform.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.gl.uniform; GL uniform uploads routed to the Vulkrow IrisRenderSystem uniform writer; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.gl.uniform;

import dev.elemore.vulkrow.shaderpack.iris.gl.IrisRenderSystem;
import dev.elemore.vulkrow.shaderpack.iris.gl.state.ValueUpdateNotifier;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.BufferUtils;

import java.nio.FloatBuffer;
import java.util.function.Supplier;

public class MatrixUniform extends Uniform {
	private final FloatBuffer buffer = BufferUtils.createFloatBuffer(16);
	private final Supplier<Matrix4fc> value;
	private final Matrix4f cachedValue;

	MatrixUniform(int location, Supplier<Matrix4fc> value) {
		super(location);

		this.cachedValue = new Matrix4f();
		this.value = value;
	}

	MatrixUniform(int location, Supplier<Matrix4fc> value, ValueUpdateNotifier notifier) {
		super(location, notifier);

		this.cachedValue = new Matrix4f();
		this.value = value;
	}

	@Override
	public void update() {
		updateValue();

		if (notifier != null) {
			notifier.setListener(this::updateValue);
		}
	}

	public void updateValue() {
		Matrix4fc newValue = value.get();

		if (!cachedValue.equals(newValue)) {
			cachedValue.set(newValue);

			cachedValue.get(buffer);
			buffer.rewind();

			IrisRenderSystem.uniformMatrix4(location, false, buffer);
		}
	}
}
