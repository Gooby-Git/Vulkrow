// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/gl/program/ProgramSamplers.java
// Modified by Vulkrow contributors (c, 2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris; only the
//   CustomTextureSamplerInterceptor is ported (the GL Builder is replaced by samplers/SamplerPlan's recording holder);
//   TextureAccess / IntSupplier became Strings naming the bound resource; changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.gl.program;

import com.google.common.collect.ImmutableSet;
import dev.elemore.vulkrow.shaderpack.iris.gl.sampler.GlSampler;
import dev.elemore.vulkrow.shaderpack.iris.gl.sampler.SamplerHolder;
import dev.elemore.vulkrow.shaderpack.iris.gl.state.ValueUpdateNotifier;
import dev.elemore.vulkrow.shaderpack.iris.gl.texture.TextureType;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.properties.PackRenderTargetDirectives;

import java.util.Map;
import java.util.Set;

public final class ProgramSamplers {
	private ProgramSamplers() {
	}

	// VULKROW: customTextureIds maps a sampler name to the resource the custom texture binds (was TextureAccess)
	public static CustomTextureSamplerInterceptor customTextureSamplerInterceptor(SamplerHolder samplerHolder, Map<String, String> customTextureIds) {
		return customTextureSamplerInterceptor(samplerHolder, customTextureIds, ImmutableSet.of());
	}

	public static CustomTextureSamplerInterceptor customTextureSamplerInterceptor(SamplerHolder samplerHolder, Map<String, String> customTextureIds, Set<Integer> flippedAtLeastOnceSnapshot) {
		return new CustomTextureSamplerInterceptor(samplerHolder, customTextureIds, flippedAtLeastOnceSnapshot);
	}

	public static final class CustomTextureSamplerInterceptor implements SamplerHolder {
		private final SamplerHolder samplerHolder;
		private final Map<String, String> customTextureIds;
		private final ImmutableSet<String> deactivatedOverrides;

		private CustomTextureSamplerInterceptor(SamplerHolder samplerHolder, Map<String, String> customTextureIds, Set<Integer> flippedAtLeastOnceSnapshot) {
			this.samplerHolder = samplerHolder;
			this.customTextureIds = customTextureIds;

			ImmutableSet.Builder<String> deactivatedOverrides = new ImmutableSet.Builder<>();

			for (int deactivatedOverride : flippedAtLeastOnceSnapshot) {
				deactivatedOverrides.add("colortex" + deactivatedOverride);

				if (deactivatedOverride < PackRenderTargetDirectives.LEGACY_RENDER_TARGETS.size()) {
					deactivatedOverrides.add(PackRenderTargetDirectives.LEGACY_RENDER_TARGETS.get(deactivatedOverride));
				}
			}

			this.deactivatedOverrides = deactivatedOverrides.build();
		}

		private String getOverride(String existing, String... names) {
			for (String name : names) {
				if (customTextureIds.containsKey(name) && !deactivatedOverrides.contains(name)) {
					return customTextureIds.get(name);
				}
			}

			return existing;
		}

		@Override
		public void addExternalSampler(int textureUnit, String... names) {
			String override = getOverride(null, names);

			if (override != null) {
				if (textureUnit == 0) {
					samplerHolder.addDefaultSampler(override, names);
				} else {
					samplerHolder.addDynamicSampler(override, names);
				}
			} else {
				samplerHolder.addExternalSampler(textureUnit, names);
			}
		}

		@Override
		public boolean hasSampler(String name) {
			return samplerHolder.hasSampler(name);
		}

		@Override
		public boolean addDefaultSampler(String sampler, String... names) {
			sampler = getOverride(sampler, names);
			return samplerHolder.addDefaultSampler(sampler, names);
		}

		@Override
		public boolean addDefaultSampler(TextureType type, String texture, ValueUpdateNotifier notifier, GlSampler sampler, String... names) {
			texture = getOverride(texture, names);
			return samplerHolder.addDefaultSampler(type, texture, notifier, sampler, names);
		}

		@Override
		public boolean addDynamicSampler(String sampler, String... names) {
			sampler = getOverride(sampler, names);
			return samplerHolder.addDynamicSampler(sampler, names);
		}

		@Override
		public boolean addDynamicSampler(TextureType type, String texture, GlSampler sampler, String... names) {
			texture = getOverride(texture, names);
			return samplerHolder.addDynamicSampler(type, texture, sampler, names);
		}

		@Override
		public boolean addDynamicSampler(String sampler, ValueUpdateNotifier notifier, String... names) {
			sampler = getOverride(sampler, names);
			return samplerHolder.addDynamicSampler(sampler, notifier, names);
		}

		@Override
		public boolean addDynamicSampler(TextureType type, String texture, ValueUpdateNotifier notifier, GlSampler sampler, String... names) {
			return false; // as in Iris: this overload binds nothing through the interceptor
		}
	}
}
