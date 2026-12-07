// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/helpers/OptionalBoolean.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.helpers; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.helpers;

import java.util.function.BooleanSupplier;

public enum OptionalBoolean {
	DEFAULT,
	FALSE,
	TRUE;

	public boolean orElse(boolean defaultValue) {
		if (this == DEFAULT) {
			return defaultValue;
		}

		return this == TRUE;
	}

	public boolean orElseGet(BooleanSupplier defaultValue) {
		if (this == DEFAULT) {
			return defaultValue.getAsBoolean();
		}

		return this == TRUE;
	}
}
