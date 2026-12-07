// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/shaderpack/transform/Transformations.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.shaderpack.transform; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.shaderpack.transform;

public interface Transformations {
	boolean contains(String content);

	void injectLine(InjectionPoint at, String line);

	void replaceExact(String from, String to);

	void replaceRegex(String regex, String to);

	String getPrefix();

	void setPrefix(String prefix);

	void define(String key, String value);

	enum InjectionPoint {
		DEFINES,
		BEFORE_CODE,
		END
	}
}
