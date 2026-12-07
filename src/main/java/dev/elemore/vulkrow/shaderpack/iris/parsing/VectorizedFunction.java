// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/parsing/VectorizedFunction.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.parsing; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.parsing;

import dev.elemore.vulkrow.shaderpack.iris.stareval.expression.Expression;
import dev.elemore.vulkrow.shaderpack.iris.stareval.expression.VariableExpression;
import dev.elemore.vulkrow.shaderpack.iris.stareval.function.FunctionContext;
import dev.elemore.vulkrow.shaderpack.iris.stareval.function.FunctionReturn;
import dev.elemore.vulkrow.shaderpack.iris.stareval.function.Type;
import dev.elemore.vulkrow.shaderpack.iris.stareval.function.TypedFunction;

import java.util.Collection;

public class VectorizedFunction implements TypedFunction {
	final TypedFunction inner;
	final int size;
	final VectorType.ArrayVector returnType;
	final Parameter[] parameters;

	private final ElementAccessExpression[] vectorAccessors;
	private int index;
	private final VectorType.ArrayVector.IntObjectObjectObjectConsumer<VectorizedFunction, FunctionContext, FunctionReturn> mapper =
		(i, self, ctx, fr) -> {
			self.index = i;
			self.inner.evaluateTo(self.vectorAccessors, ctx, fr);
		};

	public VectorizedFunction(TypedFunction inner, int size) {
		this.inner = inner;
		this.size = size;

		this.returnType = new VectorType.ArrayVector(inner.getReturnType(), size);

		Parameter[] innerTypes = inner.getParameters();
		this.parameters = new Parameter[innerTypes.length];
		this.vectorAccessors = new ElementAccessExpression[innerTypes.length];

		for (int i = 0; i < innerTypes.length; i++) {
			this.parameters[i] = new Parameter(new VectorType.ArrayVector(innerTypes[i].type(), size));
			this.vectorAccessors[i] = new ElementAccessExpression(innerTypes[i].type());
		}
	}

	@Override
	public Type getReturnType() {
		return this.returnType;
	}

	@Override
	public Parameter[] getParameters() {
		return this.parameters;
	}

	@Override
	public void evaluateTo(Expression[] params, FunctionContext context, FunctionReturn functionReturn) {
		for (int p = 0; p < params.length; p++) {
			final Expression param = params[p];
			param.evaluateTo(context, functionReturn);
			this.vectorAccessors[p].vector = functionReturn.objectReturn;
		}

		returnType.map(this, context, functionReturn, this.mapper);
	}

	class ElementAccessExpression implements Expression {
		final Type parameterType;
		Object vector;


		ElementAccessExpression(Type parameterType) {
			this.parameterType = parameterType;
		}

		@Override
		public void evaluateTo(FunctionContext context, FunctionReturn functionReturn) {
			parameterType.getValueFromArray(vector, index, functionReturn);
		}


		@Override
		public void listVariables(Collection<? super VariableExpression> variables) {
			throw new IllegalStateException();
		}
	}
}
