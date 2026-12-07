// SPDX-License-Identifier: LGPL-3.0-only
package dev.elemore.vulkrow.shaderpack.iris;

import java.nio.file.Path;
import java.util.Map;

/**
 * stands in for Iris's {@code net.irisshaders.iris.Iris} global as far as the ported pack logic uses it
 * (logger, config debug flag, option queue, shaderpacks directory). Vulkrow-authored; answers come from {@link IrisHost}.
 */
public final class Iris {
    public static final IrisLogging logger = new IrisLogging("Vulkrow/Iris");
    private static volatile IrisHost host = IrisHost.OFFLINE;

    private Iris() {}

    public static IrisHost host() { return host; }

    public static void setHost(IrisHost h) { host = h == null ? IrisHost.OFFLINE : h; }

    public static Config getIrisConfig() { return CONFIG; }

    public static Map<String, String> getShaderPackOptionQueue() { return host.optionQueue(); }

    public static Path getShaderpacksDirectory() { return host.shaderpacksDir(); }

    public static final class Config {
        public boolean areDebugOptionsEnabled() { return host.debugOptionsEnabled(); }
    }

    private static final Config CONFIG = new Config();
}
