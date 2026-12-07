// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/gl/image/ImageHolder.java
// Modified by Vulkrow contributors (c, 2026-12-03): package moved to dev.elemore.vulkrow.shaderpack.iris; the texture id
//   supplier became a String naming the bound resource (binding decisions recorded as data); changes marked "VULKROW:"
package dev.elemore.vulkrow.shaderpack.iris.gl.image;

import dev.elemore.vulkrow.shaderpack.iris.gl.texture.InternalTextureFormat;

public interface ImageHolder {
	boolean hasImage(String name);

	void addTextureImage(String textureID, InternalTextureFormat internalFormat, String name); // VULKROW: String, was IntSupplier
}
