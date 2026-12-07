// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) Kroppeb and the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/kroppeb/stareval/exception/UnexpectedEndingException.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.stareval.exception; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.stareval.exception;

public class UnexpectedEndingException extends ParseException {
	public UnexpectedEndingException() {
		this("Expected to read more text, but the string has ended");
	}

	public UnexpectedEndingException(String message) {
		super(message);
	}
}
