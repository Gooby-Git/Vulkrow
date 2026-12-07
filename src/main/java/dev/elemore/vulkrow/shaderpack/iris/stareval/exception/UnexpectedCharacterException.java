// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) Kroppeb and the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/kroppeb/stareval/exception/UnexpectedCharacterException.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.stareval.exception; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.stareval.exception;

public class UnexpectedCharacterException extends ParseException {
	public UnexpectedCharacterException(char expected, char actual, int index) {
		this("Expected to read '" + expected + "' but got '" + actual + "' at index " + index);
	}

	public UnexpectedCharacterException(char actual, int index) {
		this("Read an unexpected character '" + actual + "' at index " + index);
	}

	public UnexpectedCharacterException(String expected, char actual, int index) {
		this("Expected to read " + expected + " but got '" + actual + "' at index " + index);
	}

	private UnexpectedCharacterException(String message) {
		super(message);
	}
}
