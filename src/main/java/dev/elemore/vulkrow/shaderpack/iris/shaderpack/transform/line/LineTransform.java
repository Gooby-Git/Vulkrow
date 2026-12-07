// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/shaderpack/transform/line/LineTransform.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.shaderpack.transform.line; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.shaderpack.transform.line;

import com.google.common.collect.ImmutableList;

public interface LineTransform {
	static ImmutableList<String> apply(ImmutableList<String> lines, LineTransform transform) {
		ImmutableList.Builder<String> newLines = ImmutableList.builder();
		int index = 0;

		for (String line : lines) {
			newLines.add(transform.transform(index, line));
			index += 1;
		}

		return newLines.build();
	}

	String transform(int index, String line);
}
