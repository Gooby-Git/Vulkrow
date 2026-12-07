// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/uniforms/custom/CustomUniforms.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.uniforms.custom; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.uniforms.custom;

import com.google.common.collect.ImmutableMap;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import dev.elemore.vulkrow.shaderpack.iris.stareval.element.ExpressionElement;
import dev.elemore.vulkrow.shaderpack.iris.stareval.expression.Expression;
import dev.elemore.vulkrow.shaderpack.iris.stareval.expression.VariableExpression;
import dev.elemore.vulkrow.shaderpack.iris.stareval.function.FunctionContext;
import dev.elemore.vulkrow.shaderpack.iris.stareval.function.FunctionReturn;
import dev.elemore.vulkrow.shaderpack.iris.stareval.function.Type;
import dev.elemore.vulkrow.shaderpack.iris.stareval.parser.Parser;
import dev.elemore.vulkrow.shaderpack.iris.stareval.resolver.ExpressionResolver;
import dev.elemore.vulkrow.shaderpack.iris.Iris;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.LocationalUniformHolder;
import dev.elemore.vulkrow.shaderpack.iris.gl.uniform.UniformHolder;
import dev.elemore.vulkrow.shaderpack.iris.parsing.IrisFunctions;
import dev.elemore.vulkrow.shaderpack.iris.parsing.IrisOptions;
import dev.elemore.vulkrow.shaderpack.iris.parsing.VectorType;
import dev.elemore.vulkrow.shaderpack.iris.uniforms.custom.cached.CachedUniform;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;


public class CustomUniforms implements FunctionContext {
	private final Map<String, CachedUniform> variables = new Object2ObjectLinkedOpenHashMap<>();
	private final Map<String, Expression> variablesExpressions = new Object2ObjectLinkedOpenHashMap<>();
	private final CustomUniformFixedInputUniformsHolder inputHolder;
	private final List<CachedUniform> uniformOrder;
	private final Map<Object, Object2IntMap<CachedUniform>> locationMap = new Object2ObjectOpenHashMap<>();
	private final Map<CachedUniform, List<CachedUniform>> dependsOn;

	private CustomUniforms(CustomUniformFixedInputUniformsHolder inputHolder, Map<String, Builder.Variable> variables) {
		this.inputHolder = inputHolder;
		ExpressionResolver resolver = new ExpressionResolver(
			IrisFunctions.functions,
			(name) -> {
				Type type = this.inputHolder.getType(name);
				if (type != null)
					return type;
				Builder.Variable variable = variables.get(name);
				if (variable != null)
					return variable.type;
				return null;
			},
			true);

		for (Builder.Variable variable : variables.values()) {
			try {
				Expression expression = resolver.resolveExpression(variable.type, variable.expression);
				CachedUniform cachedUniform = CachedUniform
					.forExpression(variable.name, variable.type, expression, this);
				this.addVariable(expression, cachedUniform);
				if (variable.uniform) {
					List<CachedUniform> uniforms = new ArrayList<>();
					uniforms.add(cachedUniform);
				}
				//Iris.logger.info("Was able to resolve uniform " + variable.name + " = " + variable.expression);
			} catch (Exception e) {
				Iris.logger
					.warn("Failed to resolve uniform " + variable.name + ", reason: " + e
						.getMessage() + " ( = " + variable.expression + ")", e);
				vulkrowResolveErrors.put(variable.name, vulkrowShort(e.getMessage())); // VULKROW
			}
		}

		{
			// toposort

			this.dependsOn = new Object2ObjectOpenHashMap<>();
			Map<CachedUniform, List<CachedUniform>> requiredBy = new Object2ObjectOpenHashMap<>();
			Object2IntMap<CachedUniform> dependsOnCount = new Object2IntOpenHashMap<>();

			for (CachedUniform input : this.inputHolder.getAll()) {
				requiredBy.put(input, new ObjectArrayList<>());
			}

			for (CachedUniform input : this.variables.values()) {
				requiredBy.put(input, new ObjectArrayList<>());
			}

			FunctionReturn functionReturn = new FunctionReturn();
			Set<VariableExpression> requires = new ObjectOpenHashSet<>();
			Set<CachedUniform> brokenUniforms = new ObjectOpenHashSet<>();

			for (Map.Entry<String, Expression> entry : this.variablesExpressions.entrySet()) {
				requires.clear();

				entry.getValue().listVariables(requires);
				if (requires.isEmpty()) {
					continue;
				}

				CachedUniform uniform = this.variables.get(entry.getKey());

				List<CachedUniform> dependencies = new ArrayList<>();
				for (VariableExpression v : requires) {
					Expression evaluated = v.partialEval(this, functionReturn);
					if (evaluated instanceof CachedUniform) {
						dependencies.add((CachedUniform) evaluated);
					} else {
						// we are depending on a broken uniform
						brokenUniforms.add(uniform);
					}
				}

				if (dependencies.isEmpty()) {
					// can be empty if we rely on broken uniforms
					continue;
				}

				dependsOn.put(uniform, dependencies);
				dependsOnCount.put(uniform, dependencies.size());

				for (CachedUniform dependency : dependencies) {
					requiredBy.get(dependency).add(uniform);
				}
			}

			// actual toposort:
			List<CachedUniform> ordered = new ObjectArrayList<>();
			List<CachedUniform> free = new ObjectArrayList<>();

			// init
			for (CachedUniform entry : requiredBy.keySet()) {
				if (!dependsOnCount.containsKey(entry)) {
					free.add(entry);
				}
			}

			while (!free.isEmpty()) {
				CachedUniform pop = free.removeLast();
				if (!brokenUniforms.contains(pop)) {
					// only add those that aren't broken
					ordered.add(pop);
				} else {
					// mark all those that rely on use as broken too
					brokenUniforms.addAll(requiredBy.get(pop));
				}
				for (CachedUniform dependent : requiredBy.get(pop)) {
					int count = dependsOnCount.mergeInt(dependent, -1, Integer::sum);
					assert count >= 0;
					if (count == 0) {
						free.add(dependent);
						dependsOnCount.removeInt(dependent);
					}
				}
			}

			if (!brokenUniforms.isEmpty()) {
				Iris.logger.warn(
					"The following uniforms won't work, either because they are broken, or reference a broken uniform: \n" +
						brokenUniforms.stream().map(CachedUniform::getName).collect(Collectors.joining(", ")));
			}

			if (!dependsOnCount.isEmpty()) {
				throw new IllegalStateException("Circular reference detected between: " +
					dependsOnCount.object2IntEntrySet()
						.stream()
						.map(entry -> entry.getKey().getName() + " (" + entry.getIntValue() + ")")
						.collect(Collectors.joining(", "))
				);
			}

			this.uniformOrder = ordered;
		}
	}

	private void addVariable(Expression expression, CachedUniform uniform) throws Exception {
		String name = uniform.getName();
		if (this.variables.containsKey(name))
			throw new Exception("Duplicated variable: " + name);
		if (this.inputHolder.containsKey(name))
			throw new Exception("Variable shadows build in uniform: " + name);

		this.variables.put(name, uniform);
		this.variablesExpressions.put(name, expression);
	}

	public void assignTo(LocationalUniformHolder targetHolder) {
		Object2IntMap<CachedUniform> locations = new Object2IntOpenHashMap<>();
		for (CachedUniform uniform : this.uniformOrder) {
			try {
				OptionalInt location = targetHolder.location(uniform.getName(), Type.convert(uniform.getType()));
				if (location.isPresent()) {
					locations.put(uniform, location.getAsInt());
				}
			} catch (Exception e) {
				throw new RuntimeException(uniform.getName(), e);
			}
		}
		this.locationMap.put(targetHolder, locations);
	}

	public void mapholderToPass(LocationalUniformHolder holder, Object pass) {
		locationMap.put(pass, locationMap.remove(holder));
	}


	public void update() {
		for (CachedUniform value : this.uniformOrder) {
			value.update();
		}
	}

	// VULKROW: Vulkrow writes the values into its own std140 blocks: every resolved custom variable and uniform as doubles
	// (vectors and mat4 column-major), in Iris's evaluation order
	public void vulkrowValues(java.util.function.BiConsumer<String, double[]> out) {
		FunctionReturn r = new FunctionReturn();
		for (CachedUniform u : this.uniformOrder) {
			if (!this.variables.containsKey(u.getName()) || this.variables.get(u.getName()) != u) {
				continue;
			}
			u.writeTo(r);
			Type t = u.getType();
			double[] v;
			if (t == Type.Float) {
				v = new double[]{r.floatReturn};
			} else if (t == Type.Int) {
				v = new double[]{r.intReturn};
			} else if (t == Type.Boolean) {
				v = new double[]{r.booleanReturn ? 1 : 0};
			} else if (r.objectReturn instanceof org.joml.Vector2f x) {
				v = new double[]{x.x, x.y};
			} else if (r.objectReturn instanceof org.joml.Vector3f x) {
				v = new double[]{x.x, x.y, x.z};
			} else if (r.objectReturn instanceof org.joml.Vector4f x) {
				v = new double[]{x.x, x.y, x.z, x.w};
			} else if (r.objectReturn instanceof org.joml.Vector2i x) {
				v = new double[]{x.x, x.y};
			} else if (r.objectReturn instanceof org.joml.Vector3i x) {
				v = new double[]{x.x, x.y, x.z};
			} else if (r.objectReturn instanceof org.joml.Vector4i x) {
				v = new double[]{x.x, x.y, x.z, x.w};
			} else if (r.objectReturn instanceof org.joml.Matrix4fc m) {
				float[] f = new float[16];
				m.get(f);
				v = new double[16];
				for (int i = 0; i < 16; i++) v[i] = f[i];
			} else {
				continue;
			}
			out.accept(u.getName(), v);
		}
	}

	// VULKROW: Iris's reason per variable it could not resolve (the warning it logs), for Vulkrow's dump
	private final Map<String, String> vulkrowResolveErrors = new java.util.LinkedHashMap<>();

	// VULKROW: the resolver's message is a debug trace; its first and last lines name the failure
	private static String vulkrowShort(String m) {
		if (m == null)
			return "Failed to resolve uniform";
		String[] l = m.strip().split("\n");
		String last = l[l.length - 1].replace("[DEBUG] ", "").strip();
		return "Failed to resolve uniform: " + (l.length > 1 ? l[0].strip() + " " + last : last);
	}

	public Map<String, String> vulkrowResolveErrors() {
		return java.util.Collections.unmodifiableMap(vulkrowResolveErrors);
	}

	// VULKROW: names of the custom variables/uniforms Iris resolved (the rest were dropped with a warning)
	public java.util.Set<String> vulkrowResolved() {
		return java.util.Collections.unmodifiableSet(this.variables.keySet());
	}

	public void push(Object pass) {
		Object2IntMap<CachedUniform> uniforms = this.locationMap.get(pass);
		if (uniforms != null) {
			uniforms.forEach(CachedUniform::pushIfChanged);
		}
	}

	/**
	 * This function will do the following:
	 * <ul>
	 *     <li>
	 *         Remove unused uniforms
	 *     </li>
	 *     <li>
	 *         TODO: Create separate push lists for each renderpass
	 *     </li>
	 *     <li>
	 *         TODO: Sort the others in the correct execution line <p/>
	 *               note: that if a `EVERY_FRAME` depends on a `EVERY_TICK`, it has to correctly now that it's
	 *               dependency hasn't updated <br/>
	 *                  suggestion: set a boolean in the `EVERY_TICK` execution line saying this is a tick
	 *                  and have it set to false in the `EVERY_FRAME`. Depending on the value, `frameDependencies` or
	 *                  `allDependencies` lists are used
	 *     </li>
	 * </ul>
	 */
	public void optimise() {

		Object2IntMap<CachedUniform> dependedByCount = new Object2IntOpenHashMap<>();

		// Count the times a uniform is depended on
		for (List<CachedUniform> dependencies : this.dependsOn.values()) {
			for (CachedUniform dependency : dependencies) {
				dependedByCount.mergeInt(dependency, 1, Integer::sum);
			}
		}

		// Count the times a pass depends on a uniform
		// ensures they wont ever be removed
		for (Object2IntMap<CachedUniform> map : this.locationMap.values()) {
			for (CachedUniform cachedUniform : map.keySet()) {
				dependedByCount.mergeInt(cachedUniform, 1, Integer::sum);
			}
		}


		Set<CachedUniform> unused = new ObjectOpenHashSet<>();
		for (int i = this.uniformOrder.size() - 1; i >= 0; i--) {
			CachedUniform uniform = this.uniformOrder.get(i);
			if (!dependedByCount.containsKey(uniform)) {
				// not used
				unused.add(uniform);
				// remove dependencies
				List<CachedUniform> dependencies = this.dependsOn.get(uniform);
				if (dependencies != null) {
					for (CachedUniform dependency : dependencies) {
						// reduce count by 1
						dependedByCount.computeIntIfPresent(dependency, (key, value) -> value - 1);
					}
				}
			}
		}

		this.uniformOrder.removeAll(unused);
	}

	@Override
	public boolean hasVariable(String name) {
		return this.inputHolder.containsKey(name) || this.variables.containsKey(name);
	}

	@Override
	public Expression getVariable(String name) {
		// TODO: Make the simplify just return these ones
		final CachedUniform inputUniform = this.inputHolder.getUniform(name);
		if (inputUniform != null)
			return inputUniform;
		final CachedUniform customUniform = this.variables.get(name);
		if (customUniform != null)
			return customUniform;
		throw new RuntimeException("Unknown variable: " + name);
	}

	public static class Builder {
		final private static Map<String, Type> types = new ImmutableMap.Builder<String, Type>()
			.put("bool", Type.Boolean)
			.put("float", Type.Float)
			.put("int", Type.Int)
			.put("vec2", VectorType.VEC2)
			.put("vec3", VectorType.VEC3)
			.put("vec4", VectorType.VEC4)
			.build();
		final Map<String, Variable> variables = new Object2ObjectLinkedOpenHashMap<>();

		// VULKROW: every declaration in the order Iris reads it, with the reason Iris dropped it here (null = parsed); Vulkrow's
		// dump of the pack's custom uniforms is this list (Vulkrow's own parser is gone)
		public record VulkrowDecl(String type, String name, String expression, boolean uniform, String dropped) {
		}

		private final java.util.List<VulkrowDecl> vulkrowDecls = new java.util.ArrayList<>();

		public java.util.List<VulkrowDecl> vulkrowDecls() {
			return java.util.Collections.unmodifiableList(vulkrowDecls);
		}

		public void addVariable(String type, String name, String expression, boolean isUniform) {
			if (variables.containsKey(name)) {
				Iris.logger.warn("Ignoring duplicated custom uniform name: " + name);
				vulkrowDecls.add(new VulkrowDecl(type, name, expression, isUniform, "Ignoring duplicated custom uniform name")); // VULKROW
				return;
			}

			Type parsedType = types.get(type);
			if (parsedType == null) {
				Iris.logger.warn("Ignoring invalid uniform type: " + type + " of " + name);
				vulkrowDecls.add(new VulkrowDecl(type, name, expression, isUniform, "Ignoring invalid uniform type: " + type)); // VULKROW
				return;
			}

			try {
				ExpressionElement ast = Parser.parse(expression, IrisOptions.options);
				variables.put(name, new Variable(parsedType, name, ast, isUniform));
				vulkrowDecls.add(new VulkrowDecl(type, name, expression, isUniform, null)); // VULKROW
			} catch (Exception e) {
				Iris.logger.warn("Failed to parse custom variable/uniform " + name + " with expression " + expression, e);
				vulkrowDecls.add(new VulkrowDecl(type, name, expression, isUniform, "Failed to parse: " + e.getMessage())); // VULKROW
			}
		}

		public CustomUniforms build(
			CustomUniformFixedInputUniformsHolder inputHolder
		) {
			return new CustomUniforms(inputHolder, this.variables);
		}

		@SafeVarargs
		public final CustomUniforms build(
			Consumer<UniformHolder>... uniforms
		) {
			CustomUniformFixedInputUniformsHolder.Builder inputs = new CustomUniformFixedInputUniformsHolder.Builder();
			for (Consumer<UniformHolder> uniform : uniforms) {
				uniform.accept(inputs);
			}
			return this.build(inputs.build());
		}

		// VULKROW: read access for Vulkrow's uniform plan and the conformance check: name -> {glsl type, "uniform"|"variable"},
		// in declaration order (the order Iris resolves dependencies from)
		public java.util.LinkedHashMap<String, String[]> describe() {
			java.util.LinkedHashMap<String, String[]> m = new java.util.LinkedHashMap<>();
			variables.forEach((n, v) -> {
				String t = types.entrySet().stream().filter(e -> e.getValue().equals(v.type())).map(Map.Entry::getKey).findFirst().orElse(String.valueOf(v.type()));
				m.put(n, new String[]{t, v.uniform() ? "uniform" : "variable"});
			});
			return m;
		}

		private record Variable(Type type, String name, ExpressionElement expression, boolean uniform) {
		}


	}
}
