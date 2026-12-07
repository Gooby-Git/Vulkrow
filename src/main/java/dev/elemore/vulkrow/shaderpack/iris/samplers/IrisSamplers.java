// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/samplers/IrisSamplers.java
// Modified by Vulkrow contributors (c, 2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris; GL objects
//   (RenderTargets, ShadowRenderTargets, TextureAccess, GlImage, GlSampler, white pixel, DH compat) replaced by
//   SamplerPlan.Targets and resource-name Strings, so every rule records WHICH resource a sampler name binds instead of a
//   texture id; createIfUnsure / createIfEmpty calls dropped (Vulkrow's plan creates targets from its own reads);
//   changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.samplers;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import dev.elemore.vulkrow.shaderpack.iris.gl.sampler.GlSampler;
import dev.elemore.vulkrow.shaderpack.iris.gl.sampler.SamplerHolder;
import dev.elemore.vulkrow.shaderpack.iris.gl.texture.TextureType;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.ImageInformation;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.properties.PackRenderTargetDirectives;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.properties.PackShadowDirectives;

import java.util.Collection;
import java.util.Map;
import java.util.Set;

public class IrisSamplers {
	public static final int ALBEDO_TEXTURE_UNIT = 0;
	public static final int OVERLAY_TEXTURE_UNIT = 1;
	public static final int LIGHTMAP_TEXTURE_UNIT = 2;

	public static final ImmutableSet<Integer> WORLD_RESERVED_TEXTURE_UNITS = ImmutableSet.of(0, 1, 2);
	public static final ImmutableSet<Integer> CHUNK_MESH_RESERVED_TEXTURE_UNITS = ImmutableSet.of(0, 2); // VULKROW: renamed (units the terrain mesher's program reserves)
	public static final ImmutableSet<Integer> COMPOSITE_RESERVED_TEXTURE_UNITS = ImmutableSet.of(1, 2);

	// VULKROW: resource names recorded instead of texture ids (SamplerPlan reads them back)
	public static final String WHITE_PIXEL = "white";
	public static final GlSampler SHADOW_SAMPLER_0 = new GlSampler("shadowtex0"), SHADOW_SAMPLER_1 = new GlSampler("shadowtex1"); // ShadowRenderTargets.getSamplerFor

	private IrisSamplers() {
		// no construction allowed
	}

	/** VULKROW: "colortexN:main" or "colortexN:alt" for the half a flipped set selects */
	public static String half(String base, Set<Integer> flipped, int index) {
		return base + index + (flipped != null && flipped.contains(index) ? ":alt" : ":main");
	}

	public static void addRenderTargetSamplers(SamplerHolder samplers, Set<Integer> flipped,
											   SamplerPlan.Targets renderTargets, boolean isFullscreenPass) {
		// colortex0,1,2,3 are only able to be sampled from fullscreen passes.
		// Iris could lift this restriction, though I'm not sure if it could cause issues.
		int startIndex = isFullscreenPass ? 0 : 4;

		for (int i = startIndex; i < renderTargets.renderTargetCount(); i++) {
			String texture = half("colortex", flipped, i);

			final String name = "colortex" + i;

			// TODO: How do custom textures interact with aliases?

			if (i < PackRenderTargetDirectives.LEGACY_RENDER_TARGETS.size()) {
				String legacyName = PackRenderTargetDirectives.LEGACY_RENDER_TARGETS.get(i);

				// colortex0 is the default sampler in fullscreen passes
				if (i == 0 && isFullscreenPass) {
					samplers.addDefaultSampler(TextureType.TEXTURE_2D, texture, null, null, name, legacyName);
				} else {
					samplers.addDynamicSampler(TextureType.TEXTURE_2D, texture, null, name, legacyName);
				}
			} else {
				samplers.addDynamicSampler(texture, name);
			}
		}

		// Add the DH texture here, to make sure it's always visible.
		samplers.addDynamicSampler(TextureType.TEXTURE_2D, "dhDepthTex0", null, "dhDepthTex", "dhDepthTex0");
		samplers.addDynamicSampler(TextureType.TEXTURE_2D, "dhDepthTex1", null, "dhDepthTex1");
	}

	public static void addNoiseSampler(SamplerHolder samplers) {
		samplers.addDynamicSampler("noisetex", "noisetex");
	}

	public static boolean hasShadowSamplers(SamplerHolder samplers) {
		// TODO: Keep this up to date with the actual definitions.
		// TODO: Don't query image presence using the sampler interface even though the current underlying implementation
		//       is the same.
		ImmutableList.Builder<String> shadowSamplers = ImmutableList.<String>builder().add("shadowtex0", "shadowtex0DH", "shadowtex0HW", "shadowtex1", "shadowtex1HW", "shadowtex1DH", "shadow", "watershadow",
			"shadowcolor");

		for (int i = 0; i < PackShadowDirectives.MAX_SHADOW_COLOR_BUFFERS_IRIS; i++) {
			shadowSamplers.add("shadowcolor" + i);
			shadowSamplers.add("shadowcolorimg" + i);
		}

		for (String samplerName : shadowSamplers.build()) {
			if (samplers.hasSampler(samplerName)) {
				return true;
			}
		}

		return false;
	}

	public static boolean addShadowSamplers(SamplerHolder samplers, SamplerPlan.Targets shadowRenderTargets, Set<Integer> flipped, boolean separateHardwareSamplers) {
		boolean usesShadows;

		// TODO: figure this out from parsing the shader source code to be 100% compatible with the legacy
		// shader packs that rely on this behavior.
		boolean waterShadowEnabled = samplers.hasSampler("watershadow");

		if (waterShadowEnabled) {
			usesShadows = true;
			samplers.addDynamicSampler(TextureType.TEXTURE_2D, "shadowtex0", separateHardwareSamplers ? null : SHADOW_SAMPLER_0, "shadowtex0", "watershadow");
			samplers.addDynamicSampler(TextureType.TEXTURE_2D, "shadowtex1", separateHardwareSamplers ? null : SHADOW_SAMPLER_1,
				"shadowtex1", "shadow");
		} else {
			usesShadows = samplers.addDynamicSampler(TextureType.TEXTURE_2D, "shadowtex0", separateHardwareSamplers ? null : SHADOW_SAMPLER_0, "shadowtex0", "shadow");
			usesShadows |= samplers.addDynamicSampler(TextureType.TEXTURE_2D, "shadowtex1", separateHardwareSamplers ? null : SHADOW_SAMPLER_1, "shadowtex1");
		}

		// VULKROW: Iris's two branches (flipped == null: getColorTextureId, else main / alt by flipped) are one call here,
		// half() reads "main" for a null set
		samplers.addDynamicSampler(half("shadowcolor", flipped, 0), "shadowcolor");

		for (int i = 0; i < shadowRenderTargets.shadowColorCount(); i++) {
			samplers.addDynamicSampler(half("shadowcolor", flipped, i), "shadowcolor" + i);
		}

		if (shadowRenderTargets.isHardwareFiltered(0) && separateHardwareSamplers) {
			samplers.addDynamicSampler(TextureType.TEXTURE_2D, "shadowtex0", SHADOW_SAMPLER_0, "shadowtex0HW");
		}

		if (shadowRenderTargets.isHardwareFiltered(1) && separateHardwareSamplers) {
			samplers.addDynamicSampler(TextureType.TEXTURE_2D, "shadowtex1", SHADOW_SAMPLER_1, "shadowtex1HW");
		}

		return usesShadows;
	}

	public static boolean hasPBRSamplers(SamplerHolder samplers) {
		return samplers.hasSampler("normals") || samplers.hasSampler("specular");
	}

	public static void addLevelSamplers(SamplerHolder samplers, boolean hasTexture, boolean hasLightmap, boolean hasOverlay) {
		if (hasTexture) {
			samplers.addExternalSampler(ALBEDO_TEXTURE_UNIT, "tex", "texture", "gtexture");
		} else {
			// TODO: Rebind unbound sampler IDs instead of hardcoding a list...
			samplers.addDynamicSampler(WHITE_PIXEL, "tex", "texture", "gtexture",
				"gcolor", "colortex0");
		}

		if (hasLightmap) {
			samplers.addExternalSampler(LIGHTMAP_TEXTURE_UNIT, "lightmap");
		} else {
			samplers.addDynamicSampler(WHITE_PIXEL, "lightmap");
		}

		if (hasOverlay) {
			samplers.addExternalSampler(OVERLAY_TEXTURE_UNIT, "iris_overlay");
		} else {
			samplers.addDynamicSampler(WHITE_PIXEL, "iris_overlay");
		}

		samplers.addDynamicSampler("normals", (dev.elemore.vulkrow.shaderpack.iris.gl.state.ValueUpdateNotifier) null, "normals");
		samplers.addDynamicSampler("specular", (dev.elemore.vulkrow.shaderpack.iris.gl.state.ValueUpdateNotifier) null, "specular");
	}

	public static void addWorldDepthSamplers(SamplerHolder samplers) {
		samplers.addDynamicSampler("depthtex0", "depthtex0");
		samplers.addDynamicSampler("depthtex1", "depthtex1");
		samplers.addDynamicSampler("depthtex2",
			"depthtex2");
	}

	public static void addCompositeSamplers(SamplerHolder samplers) {
		samplers.addDynamicSampler("depthtex0",
			"gdepthtex", "depthtex0");
		samplers.addDynamicSampler("depthtex1",
			"depthtex1");
		samplers.addDynamicSampler("depthtex2",
			"depthtex2");
	}

	/** VULKROW: irisCustomTextures maps customTexture.&lt;name&gt; to its type (the resource is "customTexture:&lt;name&gt;") */
	public static void addCustomTextures(SamplerHolder samplers, Map<String, TextureType> irisCustomTextures) {
		irisCustomTextures.forEach((name, type) -> samplers.addDynamicSampler(type, "customTexture:" + name, null, name));
	}

	public static void addCustomImages(SamplerHolder samplers, Collection<ImageInformation> customImages) {
		customImages.forEach(image -> {
			if (image.samplerName() != null) {
				samplers.addDynamicSampler(image.target(), "image:" + image.name(), null, image.samplerName());
			}
		});
	}
}
