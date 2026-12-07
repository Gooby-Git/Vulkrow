// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/gl/sampler/SamplerHolder.java
// Modified by Vulkrow contributors (c, 2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris; the GL texture
//   supplier (IntSupplier) became a String naming the bound resource and GlSampler is an identity-only stand-in,
//   so the holder records binding decisions as data; changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.gl.sampler;

import dev.elemore.vulkrow.shaderpack.iris.gl.state.ValueUpdateNotifier;
import dev.elemore.vulkrow.shaderpack.iris.gl.texture.TextureType;

public interface SamplerHolder {
	void addExternalSampler(int textureUnit, String... names);

	boolean hasSampler(String name);

	/**
	 * Like addDynamicSampler, but also ensures that any unrecognized / unbound samplers sample from this
	 * sampler.
	 * <p>
	 * Throws an exception if texture unit 0 is already allocated or reserved in some way. Do not call this
	 * function after calls to addDynamicSampler, it must be called before any calls to addDynamicSampler.
	 */
	default boolean addDefaultSampler(String sampler, String... names) { // VULKROW: String resource, was IntSupplier
		return addDefaultSampler(TextureType.TEXTURE_2D, sampler, null, null, names);
	}

	boolean addDefaultSampler(TextureType type, String texture, ValueUpdateNotifier notifier, GlSampler sampler, String... names);

	default boolean addDynamicSampler(String texture, String... names) {
		return addDynamicSampler(TextureType.TEXTURE_2D, texture, null, names);
	}

	boolean addDynamicSampler(TextureType type, String texture, GlSampler sampler, String... names);

	default boolean addDynamicSampler(String texture, ValueUpdateNotifier notifier, String... names) {
		return addDynamicSampler(TextureType.TEXTURE_2D, texture, notifier, null, names);
	}

	boolean addDynamicSampler(TextureType type, String texture, ValueUpdateNotifier notifier, GlSampler sampler, String... names);
}
