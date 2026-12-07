package dev.elemore.vulkrow.frame;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK13.*;

/**
 * synchronization2 masks are the graph's native form (the only form; the Vulkan 1.0
 * mapping is gone with the sync1 executor path). Coverage checks and names for reports. Pure.
 */
public final class SyncMasks {
    private SyncMasks() {}

    /** true when every stage of {@code need} is in {@code have} (ALL_COMMANDS covers all; ALL_GRAPHICS covers non-compute/transfer) */
    public static boolean coversStages(long have, long need) {
        if ((have & VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT) != 0) return true;
        long n = need;
        if ((have & VK_PIPELINE_STAGE_2_ALL_GRAPHICS_BIT) != 0)
            n &= ~(VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_2_VERTEX_INPUT_BIT | VK_PIPELINE_STAGE_2_VERTEX_SHADER_BIT
                    | VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT
                    | VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT);
        if ((have & VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT) != 0) // ALL_TRANSFER (= sync1 TRANSFER) holds copy, blit, resolve, clear
            n &= ~(VK_PIPELINE_STAGE_2_COPY_BIT | VK_PIPELINE_STAGE_2_BLIT_BIT | VK_PIPELINE_STAGE_2_RESOLVE_BIT | VK_PIPELINE_STAGE_2_CLEAR_BIT);
        return (n & ~have) == 0;
    }

    public static boolean coversAccess(long have, long need) {
        if ((have & VK_ACCESS_2_MEMORY_WRITE_BIT) != 0) need &= ~writeBits();
        if ((have & VK_ACCESS_2_MEMORY_READ_BIT) != 0) need &= writeBits();
        return (need & ~have) == 0;
    }

    static long writeBits() {
        return VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT | VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
                | VK_ACCESS_2_TRANSFER_WRITE_BIT | VK_ACCESS_2_SHADER_WRITE_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT | VK_ACCESS_2_HOST_WRITE_BIT;
    }

    public static String stageNames(long s) {
        if (s == 0) return "NONE";
        StringBuilder b = new StringBuilder();
        name(b, s, VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT, "INDIRECT");
        name(b, s, VK_PIPELINE_STAGE_2_VERTEX_SHADER_BIT, "VS");
        name(b, s, VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT, "FS");
        name(b, s, VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT, "EFT");
        name(b, s, VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT, "LFT");
        name(b, s, VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT, "COLOR");
        name(b, s, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, "CS");
        name(b, s, VK_PIPELINE_STAGE_2_COPY_BIT, "COPY");
        name(b, s, VK_PIPELINE_STAGE_2_BLIT_BIT, "BLIT");
        name(b, s, VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT, "XFER");
        name(b, s, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, "ALL");
        name(b, s, VK_PIPELINE_STAGE_2_HOST_BIT, "HOST");
        return b.length() == 0 ? Long.toHexString(s) : b.toString();
    }

    private static void name(StringBuilder b, long s, long bit, String n) {
        if ((s & bit) != 0) b.append(b.length() == 0 ? "" : "|").append(n);
    }

    public static String layoutName(int l) {
        return switch (l) {
            case VK_IMAGE_LAYOUT_UNDEFINED -> "UNDEF";
            case VK_IMAGE_LAYOUT_GENERAL -> "GENERAL";
            case VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL -> "COLOR";
            case VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL -> "DEPTH";
            case VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL -> "DEPTH_RO";
            case VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL -> "READ";
            case VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL -> "XSRC";
            case VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL -> "XDST";
            default -> Integer.toString(l);
        };
    }
}
