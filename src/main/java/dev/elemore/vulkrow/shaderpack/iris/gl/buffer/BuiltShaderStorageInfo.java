// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/gl/buffer/BuiltShaderStorageInfo.java
// Modified by Vulkrow contributors (2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris.gl.buffer; Vulkrow changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.gl.buffer;

public record BuiltShaderStorageInfo(long size, boolean relative, float scaleX, float scaleY, byte[] content) {
}
