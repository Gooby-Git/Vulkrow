package net.vulkanmod;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.renderer.v1.RendererAccess;
import net.fabricmc.loader.api.FabricLoader;
import dev.elemore.vulkrow.config.VulkrowOptions;
import net.vulkanmod.config.Config;
import net.vulkanmod.config.Platform;
import net.vulkanmod.config.video.VideoModeManager;
import net.vulkanmod.render.chunk.build.frapi.VulkanModRenderer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

public class Initializer implements ClientModInitializer {
	public static final Logger LOGGER = LogManager.getLogger("Vulkrow");

	private static String VERSION;
	public static Config CONFIG;

	@Override
	public void onInitializeClient() {

		VERSION = FabricLoader.getInstance()
				.getModContainer("vulkrow")
				.get()
				.getMetadata()
				.getVersion().getFriendlyString();

		LOGGER.info("== Vulkrow {} (a fork of VulkanMod by xCollateral; Vulkrow is LGPL-3.0-only) ==", VERSION);

		Platform.init();
		// Vulkrow: GL safety net (installed when LWJGL's GL class initialises; idempotent; after Platform.init so
		// LWJGL's core natives are loaded before ThreadLocalUtil is touched). GL.create is forced here, on the
		// render thread and before Vulkan loads, and the render thread's GL table pointer is checked and repaired
		// (Windows crashed with EXCEPTION_ACCESS_VIOLATION at the first GL call otherwise).
		dev.elemore.vulkrow.glshim.GlNet.bootstrap("render thread");
		VideoModeManager.init();

		// config/vulkrow.json (first run: migrates vulkanmod_settings.json, then the pack's older renderer / shader-loader config files)
		CONFIG = new Config();
		CONFIG.videoMode = VideoModeManager.getFirstAvailable().getVideoMode();
		for (String line : VulkrowOptions.load(CONFIG, FabricLoader.getInstance().getConfigDir()))
			LOGGER.info("config: {}", line);
		dev.elemore.vulkrow.memory.MemoryGuard.configure(CONFIG.maxDeviceMemoryMiB);
		dev.elemore.vulkrow.lod.LodFeature.init(); // Distant Terrain skeleton (inert, one log line)

		RendererAccess.INSTANCE.registerRenderer(VulkanModRenderer.INSTANCE);
		// Vulkrow: world frame stages for dev.elemore.vulkrow.api.VulkrowFrame
		dev.elemore.vulkrow.apiimpl.WorldStages.register();
		// B: scripted self-test of the Windows test pack (inert without config/vulkrow-selftest.properties)
		dev.elemore.vulkrow.selftest.SelfTest.installIfRequested(FabricLoader.getInstance().getConfigDir(), FabricLoader.getInstance().getGameDir());
	}

	public static String getVersion() {
		return VERSION;
	}
}
