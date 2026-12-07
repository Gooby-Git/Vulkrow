// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) Kroppeb and the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/kroppeb/stareval/element/token/NumberToken.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.stareval.element.token; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.stareval.element.token;

import dev.elemore.vulkrow.shaderpack.iris.stareval.element.ExpressionElement;

public class NumberToken extends Token implements ExpressionElement {
	private final String number;

	public NumberToken(String number) {
		this.number = number;
	}

	public String getNumber() {
		return number;
	}

	@Override
	public String toString() {
		return "Number{" + this.number + "}";
	}
}
