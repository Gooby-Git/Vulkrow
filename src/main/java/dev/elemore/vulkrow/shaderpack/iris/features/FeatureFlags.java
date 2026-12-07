// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/features/FeatureFlags.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.features; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.features;

import dev.elemore.vulkrow.shaderpack.iris.gl.IrisRenderSystem;
import org.apache.commons.lang3.StringUtils;

import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;

public enum FeatureFlags {
	SEPARATE_HARDWARE_SAMPLERS(() -> true, () -> true),
	HIGHER_SHADOWCOLOR(() -> true, () -> true),
	CUSTOM_IMAGES(() -> true, () -> true /* VULKROW: device answer in isUsable via IrisHost */),
	PER_BUFFER_BLENDING(() -> true, () -> true /* VULKROW: device answer in isUsable via IrisHost */),
	COMPUTE_SHADERS(() -> true, () -> true /* VULKROW: device answer in isUsable via IrisHost */),
	TESSELLATION_SHADERS(() -> true, () -> true /* VULKROW: device answer in isUsable via IrisHost */),
	ENTITY_TRANSLUCENT(() -> true, () -> true),
	REVERSED_CULLING(() -> true, () -> true),
	BLOCK_EMISSION_ATTRIBUTE(() -> true, () -> true),
	CAN_DISABLE_WEATHER(() -> true, () -> true),
	SSBO(() -> true, () -> true /* VULKROW: device answer in isUsable via IrisHost */),
	UNKNOWN(() -> false, () -> false);

	private final BooleanSupplier irisRequirement;
	private final BooleanSupplier hardwareRequirement;

	FeatureFlags(BooleanSupplier irisRequirement, BooleanSupplier hardwareRequirement) {
		this.irisRequirement = irisRequirement;
		this.hardwareRequirement = hardwareRequirement;
	}

	public static String getInvalidStatus(List<FeatureFlags> invalidFeatureFlags) {
		boolean unsupportedHardware = false, unsupportedIris = false;
		FeatureFlags[] flags = invalidFeatureFlags.toArray(new FeatureFlags[0]);
		for (FeatureFlags flag : flags) {
			unsupportedIris |= !flag.irisRequirement.getAsBoolean();
			unsupportedHardware |= !flag.hardware(); // VULKROW: device answer
		}

		if (unsupportedIris) {
			if (unsupportedHardware) {
				return "This shader pack needs features this Iris version and this device do not support" /* VULKROW: was I18n iris.unsupported.irisorpc */;
			}

			return "This shader pack needs a newer Iris" /* VULKROW: was I18n iris.unsupported.iris */;
		} else if (unsupportedHardware) {
			return "This shader pack needs features this device does not support" /* VULKROW: was I18n iris.unsupported.pc */;
		} else {
			return null;
		}
	}

	public static boolean isInvalid(String name) {
		try {
			return !FeatureFlags.valueOf(name.toUpperCase(Locale.US)).isUsable();
		} catch (IllegalArgumentException e) {
			return true;
		}
	}

	public static FeatureFlags getValue(String value) {
		if (value.equalsIgnoreCase("TESSELATION_SHADERS")) {
			// fix the sins of the past
			value = "TESSELLATION_SHADERS";
		}

		try {
			return FeatureFlags.valueOf(value.toUpperCase(Locale.US));
		} catch (IllegalArgumentException e) {
			return FeatureFlags.UNKNOWN;
		}
	}

	public String getHumanReadableName() {
		return StringUtils.capitalize(name().replace("_", " ").toLowerCase());
	}

	public boolean isUsable() {
		return irisRequirement.getAsBoolean() && hardware();
	}

	// VULKROW: Iris asks GL capabilities (IrisRenderSystem.supports*); Vulkrow asks the Vulkan device through IrisHost
	private boolean hardware() {
		return hardwareRequirement.getAsBoolean() && this != UNKNOWN
			&& dev.elemore.vulkrow.shaderpack.iris.Iris.host().usableFeatures().contains(name());
	}
}
