package dev.elemore.vulkrow.boot;

import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

/**
 * Fabric preLaunch: runs before Minecraft's classes load, so before LWJGL's {@code MemoryStack} class initialises
 * (it reads {@code Configuration.STACK_SIZE} once into a static final).
 */
public final class VulkrowPreLaunch implements PreLaunchEntrypoint {
    @Override
    public void onPreLaunch() {
        // RENAME: old-name config files copied once, -Diroh.* read as -Dvulkrow.* (both sides; before anything reads either) rename:keep
        LegacyNames.preLaunch(net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir());
        // integration/lod: fabric.mod.json is environment "*" (the LOD server side); LWJGL is a client library
        if (net.fabricmc.loader.api.FabricLoader.getInstance().getEnvironmentType() != net.fabricmc.api.EnvType.CLIENT) return;
        StackSize.ensure();
        // B: Windows test pack: "jvm.vulkrow.*" entries of config/vulkrow-selftest.properties become system properties (inert without the file)
        dev.elemore.vulkrow.selftest.SelfTestPlan.applyJvmProps(net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir());
        LegacyNames.aliasSystemProperties(); // an old self-test file's jvm.* entries may name old keys
    }
}
