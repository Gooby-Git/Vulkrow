// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) Kroppeb and the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/kroppeb/stareval/function/BasicFunctionContext.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.stareval.function; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.stareval.function;

import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import dev.elemore.vulkrow.shaderpack.iris.stareval.expression.Expression;
import dev.elemore.vulkrow.shaderpack.iris.stareval.expression.VariableExpression;

import java.util.Map;

public class BasicFunctionContext implements FunctionContext {
	final private Map<String, Expression> variables = new Object2ObjectOpenHashMap<>();

	public void setVariable(String name, Expression value) {
		variables.put(name, value);
	}

	public void setIntVariable(String name, int value) {
		setVariable(name, (VariableExpression) (c, r) -> r.intReturn = value);
	}

	public void setFloatVariable(String name, float value) {
		setVariable(name, (VariableExpression) (c, r) -> r.floatReturn = value);
	}

	@Override
	public Expression getVariable(String name) {
		Expression expression = variables.get(name);
		if (expression == null)
			throw new RuntimeException("Variable hasn't been set: " + name);
		return expression;
	}

	@Override
	public boolean hasVariable(String name) {
		return variables.containsKey(name);
	}
}
