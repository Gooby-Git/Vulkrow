// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/shaderpack/option/BooleanOption.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.shaderpack.option; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.shaderpack.option;

public final class BooleanOption extends BaseOption {
	private final boolean defaultValue;

	public BooleanOption(OptionType type, String name, String comment, boolean defaultValue) {
		super(type, name, comment);

		this.defaultValue = defaultValue;
	}

	public boolean getDefaultValue() {
		return defaultValue;
	}

	@Override
	public String toString() {
		return "BooleanDefineOption{" +
			"name=" + getName() +
			", comment=" + getComment() +
			", defaultValue=" + defaultValue +
			'}';
	}
}
