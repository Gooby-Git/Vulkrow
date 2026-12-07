package net.vulkanmod.vulkan.device;

import dev.elemore.vulkrow.vk.DeviceProfile;

import static org.lwjgl.vulkan.VK10.*;

/**
 * (L9 / L10), memory POLICY half only: whether timeline semaphores, VK_EXT_memory_budget and
 * VK_EXT_memory_priority are used is decided by {@link DeviceProfile} (the one capability profile); this class keeps the
 * per-image placement rules that read it. Switches: {@code -Dvulkrow.sync.timeline=off} (binary-semaphore upload path),
 * {@code -Dvulkrow.memory.ext=off} (budget + priority), both read by DeviceProfile.Switches.
 */
public final class SyncMemCaps {
    private SyncMemCaps() {}

    /** render targets at or above this size get their own VkDeviceMemory */
    public static final long DEDICATED_MIN_BYTES = 32L << 20;

    private static int bytesPerPixel(int format) {
        return switch (format) {
            case VK_FORMAT_R32G32B32A32_SFLOAT, VK_FORMAT_R32G32B32A32_UINT, VK_FORMAT_R32G32B32A32_SINT -> 16;
            case VK_FORMAT_R16G16B16A16_SFLOAT, VK_FORMAT_R16G16B16A16_UNORM, VK_FORMAT_R16G16B16A16_SNORM, VK_FORMAT_D32_SFLOAT_S8_UINT -> 8;
            default -> 4; // RGBA8, D32_SFLOAT, D24S8, R32_SFLOAT, RG16F ...
        };
    }

    /** Render target = colour or depth/stencil attachment usage. */
    public static boolean isRenderTarget(int usage) {
        return (usage & (VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT)) != 0;
    }

    /** VMA priority for an image of {@code usage}: 1.0 for render targets when VK_EXT_memory_priority is on, else -1 (leave VMA's default). */
    public static float imagePriority(int usage) {
        return memoryPriority() && isRenderTarget(usage) ? 1.0f : -1f;
    }

    /** DEDICATED_MEMORY for a render target of at least 32 MiB (no extension needed: core Vulkan 1.1 dedicated allocation) */
    public static boolean imageDedicated(int usage, int w, int h, int format) {
        return isRenderTarget(usage) && (long) w * h * bytesPerPixel(format) >= DEDICATED_MIN_BYTES;
    }

    static boolean memoryPriority() {
        return DeviceProfile.game().memoryPriority();
    }
}
