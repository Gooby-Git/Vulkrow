// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) Kroppeb and the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/kroppeb/stareval/function/TypedFunction.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.stareval.function; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.stareval.function;

import dev.elemore.vulkrow.shaderpack.iris.stareval.expression.Expression;

import java.util.Arrays;
import java.util.Objects;
import java.util.stream.Collectors;

public interface TypedFunction {

	static String format(TypedFunction function, String name) {
		return String.format("%s %s(%s) (priority: %d, pure:%s)",
			function.getReturnType().toString(),
			name,
			Arrays.stream(function.getParameters())
				.map(param -> param.constant() ? "const " + param.type() : param.type().toString())
				.collect(Collectors.joining(", ")),
			function.priority(),
			function.isPure() ? "yes" : "no"
		);
	}

	Type getReturnType();

	Parameter[] getParameters();

	void evaluateTo(Expression[] params, FunctionContext context, FunctionReturn functionReturn);

	default boolean isPure() {
		return true;
	}

	default int priority() {
		return 0;
	}

	class Parameter {
		private final Type type;
		private final boolean isConstant;

		public Parameter(Type type, boolean isConstant) {
			this.type = type;
			this.isConstant = isConstant;
		}

		public Parameter(Type type) {
			this(type, false);
		}

		public Type type() {
			return this.type;
		}

		public boolean constant() {
			return this.isConstant;
		}

		@Override
		public boolean equals(Object obj) {
			if (obj instanceof Parameter p) {
				return Objects.equals(type, p.type) && Objects.equals(isConstant, p.isConstant);
			}
			return false;
		}

		@Override
		public int hashCode() {
			return Objects.hashCode(type) + 3192 + Objects.hashCode(isConstant);
		}
	}
}

