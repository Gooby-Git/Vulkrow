package dev.elemore.vulkrow.rt.game;

import dev.elemore.vulkrow.rt.RtCapabilities;
import dev.elemore.vulkrow.vk.DeviceProfile;

/**
 * , RT side of device creation. The probe, the feature chain and the retry live in {@link DeviceProfile}
 * (RT features are chained only when RT was requested at launch AND the device has everything; a refused vkCreateDevice is
 * retried once without them). What stays here: the pure "why not" rule, the RT start after the device exists, and the
 * self-check fragment.
 */
public final class RtDeviceFeatures {
    private RtDeviceFeatures() {}

    /** why the device cannot run Vulkrow's RT, or null. Pure (tested offline in firstLaunchTest: a device lacking it). */
    public static String unavailableReason(boolean extensions, RtCapabilities c, boolean snormVertex) {
        java.util.List<String> m = new java.util.ArrayList<>();
        if (!extensions) m.add("VK_KHR_acceleration_structure + VK_KHR_ray_query + VK_KHR_deferred_host_operations");
        else {
            if (!c.accelerationStructure()) m.add("accelerationStructure");
            if (!c.rayQuery()) m.add("rayQuery");
        }
        if (!c.bufferDeviceAddress()) m.add("bufferDeviceAddress");
        // the terrain BLAS reads the raster arena in place as R16G16B16A16_SNORM: without it every build
        // would be invalid, so RT stays off ("unavailable") until a decode pass exists
        if (!snormVertex) m.add("R16G16B16A16_SNORM as acceleration-structure vertex format");
        return m.isEmpty() ? null : String.join(", ", m);
    }

    static void log(String line) {
        try {
            net.vulkanmod.Initializer.LOGGER.warn(line);
        } catch (Throwable ignored) {
            System.out.println(line); // offline (no game logger)
        }
    }

    /** After vkCreateDevice succeeded: RT may run when the profile enabled it (the session itself starts lazily at the first frame). */
    public static void deviceCreated() {
        DeviceProfile p = DeviceProfile.game();
        if (p.switches.rtRequested() && !p.rt() && p.rtUnavailable() != null && !p.rtUnavailable().startsWith("failed") && !p.rtUnavailable().startsWith("refused"))
            log("Vulkrow: ray tracing unavailable on this GPU (missing: " + p.rtUnavailable() + "); RT features not requested, the Look falls back to raster");
        if (!p.rt()) return;
        RtSwitch.ON = true;
        RtFrameHooks.install();
        log("Vulkrow: ray tracing: " + RtSwitch.STAGE); // say what this build does with RT, once
    }

    /** Appended to the self-check device{..} bits; empty when RT was not requested. */
    public static String selfCheckBits() {
        if (!RtSwitch.requestedAtLaunch()) return "";
        DeviceProfile p = DeviceProfile.game();
        RtCapabilities c = p.rtCaps();
        return " rt=" + (p.rt() ? "[accelerationStructure rayQuery bufferDeviceAddress snormAsVertex=" + p.snormAsVertex() + "]"
                : "unavailable(as=" + c.accelerationStructure() + " rq=" + c.rayQuery() + " bda=" + c.bufferDeviceAddress()
                + " snormAsVertex=" + p.snormAsVertex() + (RtFailures.reason() != null ? " failed" : "") + ")");
    }

    public static void resetForTest() {
        DeviceProfile.setGame(null);
    }
}
