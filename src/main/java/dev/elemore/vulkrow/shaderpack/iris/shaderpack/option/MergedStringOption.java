// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/shaderpack/option/MergedStringOption.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.shaderpack.option; jetbrains annotations dropped; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.shaderpack.option;

import com.google.common.collect.ImmutableSet;

public class MergedStringOption {
	private final StringOption option;
	private final ImmutableSet<OptionLocation> locations;

	MergedStringOption(StringOption option, ImmutableSet<OptionLocation> locations) {
		this.option = option;
		this.locations = locations;
	}

	public MergedStringOption(OptionLocation location, StringOption option) {
		this.option = option;
		this.locations = ImmutableSet.of(location);
	}

	public MergedStringOption merge(MergedStringOption other) {
		if (!this.option.getDefaultValue().equals(other.option.getDefaultValue())) {
			return null;
		}

		StringOption option;

		// TODO: Collect all known comments
		if (this.option.getComment().isPresent()) {
			option = this.option;
		} else {
			option = other.option;
		}

		ImmutableSet.Builder<OptionLocation> mergedLocations = ImmutableSet.builder();

		mergedLocations.addAll(this.locations);
		mergedLocations.addAll(other.locations);

		return new MergedStringOption(option, mergedLocations.build());
	}

	public StringOption getOption() {
		return option;
	}

	public ImmutableSet<OptionLocation> getLocations() {
		return locations;
	}
}
