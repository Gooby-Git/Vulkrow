// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/samplers/IrisImages.java
// Modified by Vulkrow contributors (c, 2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris; RenderTargets /
//   ShadowRenderTargets / GlImage replaced by SamplerPlan.Targets, ImageInformation and resource-name Strings (the image
//   binding decision as data); createIfUnsure dropped; changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.samplers;

import dev.elemore.vulkrow.shaderpack.iris.gl.image.ImageHolder;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.ImageInformation;

import java.util.Collection;
import java.util.Set;

public class IrisImages {
	public static void addRenderTargetImages(ImageHolder images, Set<Integer> flipped,
											 SamplerPlan.Targets renderTargets) {
		for (int i = 0; i < renderTargets.renderTargetCount(); i++) {
			final String name = "colorimg" + i;

			if (!images.hasImage(name)) continue;

			// Note: image bindings *are* impacted by buffer flips.
			images.addTextureImage(IrisSamplers.half("colortex", flipped, i), renderTargets.format(i), name);
		}
	}

	public static boolean hasShadowImages(ImageHolder images) {
		// TODO: Generalize
		if (images == null) {
			return false;
		}

		return images.hasImage("shadowcolorimg0") || images.hasImage("shadowcolorimg1");
	}

	public static boolean hasRenderTargetImages(ImageHolder images, SamplerPlan.Targets targets) {
		for (int i = 0; i < targets.renderTargetCount(); i++) {
			if (images != null && images.hasImage("colorimg" + i)) {
				return true;
			}
		}

		return false;
	}

	public static void addShadowColorImages(ImageHolder images, SamplerPlan.Targets shadowRenderTargets, Set<Integer> flipped) {
		if (images == null) {
			return;
		}

		for (int i = 0; i < shadowRenderTargets.shadowColorCount(); i++) {
			// VULKROW: flipped == null reads the main half (getColorTextureId), as in Iris
			images.addTextureImage(IrisSamplers.half("shadowcolor", flipped, i), shadowRenderTargets.shadowFormat(i), "shadowcolorimg" + i);
		}
	}

	public static void addCustomImages(ImageHolder images, Collection<ImageInformation> customImages) {
		customImages.forEach(image -> images.addTextureImage("image:" + image.name(), image.internalTextureFormat(), image.name()));
	}
}
