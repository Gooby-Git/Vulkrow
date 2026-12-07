// SPDX-License-Identifier: LGPL-3.0-only
// Vulkrow stand-in for Iris's GL sampler object (net.irisshaders.iris.gl.sampler.GlSampler): only its identity as data
// (c). Vulkrow's Vulkan backend owns the real sampler state.
package dev.elemore.vulkrow.shaderpack.iris.gl.sampler;

public record GlSampler(String name) {
}
