// SPDX-License-Identifier: LGPL-3.0-only
package dev.elemore.vulkrow.shaderpack.iris.platform;

import dev.elemore.vulkrow.shaderpack.iris.Iris;

import java.nio.file.Path;

/** the part of Iris's platform helper the ported pack logic calls, answered by the {@link dev.elemore.vulkrow.shaderpack.iris.IrisHost}. */
public final class IrisPlatformHelpers {
    private static final IrisPlatformHelpers INSTANCE = new IrisPlatformHelpers();

    public static IrisPlatformHelpers getInstance() { return INSTANCE; }

    public Path getGameDir() { return Iris.host().gameDir(); }

    public boolean isDevelopmentEnvironment() { return false; }
}
