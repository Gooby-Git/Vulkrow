// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) Kroppeb and the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/kroppeb/stareval/element/tree/partial/UnfinishedArgsExpression.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.stareval.element.tree.partial; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.stareval.element.tree.partial;

import dev.elemore.vulkrow.shaderpack.iris.stareval.element.ExpressionElement;

import java.util.ArrayList;
import java.util.List;

public class UnfinishedArgsExpression extends PartialExpression {
	public final List<ExpressionElement> tokens = new ArrayList<>();

	@Override
	public String toString() {
		return "UnfinishedArgs{" + this.tokens + "}";
	}
}
