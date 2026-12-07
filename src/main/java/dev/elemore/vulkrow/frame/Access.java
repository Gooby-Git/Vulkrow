package dev.elemore.vulkrow.frame;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK13.*;

/**
 * one way a pass touches a resource. Each access fixes the synchronization2 stage and access bits,
 * the image layout it needs (buffers: -1) and whether it reads, writes, or overwrites (writes every texel without reading:
 * CLEAR / DONT_CARE load, full storage write, full copy). Only overwrites may be the first use of a transient (its memory
 * holds garbage, possibly another aliased image's texels) or follow an UNDEFINED transition.
 * <p>
 * Layouts are the Vulkan 1.0 set (DEPTH_STENCIL_* also serve depth-only formats), so the same graph runs on every
 * device; with sync2 the masks are passed as they are, without it {@link SyncMasks#toSync1} maps them down.
 */
public enum Access {
    // ---------------------------------------------------------------- images, shader reads
    SAMPLED_FRAGMENT(true, false, false, VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL),
    SAMPLED_COMPUTE(true, false, false, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL),
    SAMPLED_DEPTH_FRAGMENT(true, false, false, VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL),
    SAMPLED_DEPTH_COMPUTE(true, false, false, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL),
    /**
     * Frame API addition: a compute sampled read of an image another owner keeps in GENERAL (api 4 targets: the
     * legacy shadow cascades). The graph reads it where it rests, so no layout transition is recorded around the read and the
     * image is never in another layout when the owner's own code samples it later in the frame (the import's final barrier
     * runs only at frame end).
     */
    SAMPLED_GENERAL_COMPUTE(true, false, false, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_IMAGE_LAYOUT_GENERAL),
    // ---------------------------------------------------------------- images, storage
    STORAGE_READ_COMPUTE(true, false, false, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT, VK_IMAGE_LAYOUT_GENERAL),
    /** every texel written, none read (the pass promises full coverage) */
    STORAGE_WRITE_COMPUTE(false, true, true, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_IMAGE_LAYOUT_GENERAL),
    STORAGE_RW_COMPUTE(true, true, false, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_IMAGE_LAYOUT_GENERAL),
    // ---------------------------------------------------------------- images, attachments
    /** load CLEAR or DONT_CARE: an overwrite */
    COLOR_WRITE(false, true, true, VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL),
    /** load LOAD (blending or partial coverage onto earlier content) */
    COLOR_LOAD(true, true, false, VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL),
    /** load CLEAR, depth test + write */
    DEPTH_WRITE(false, true, true, VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT,
            VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL),
    /** load LOAD, depth test + write */
    DEPTH_LOAD(true, true, false, VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT,
            VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL),
    /** depth test without writes (read-only attachment, may be sampled in the same pass) */
    DEPTH_TEST(true, false, false, VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT,
            VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL),
    // ---------------------------------------------------------------- images, transfer
    COPY_SRC(true, false, false, VK_PIPELINE_STAGE_2_COPY_BIT, VK_ACCESS_2_TRANSFER_READ_BIT, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL),
    /** a full-image copy / blit / clear target */
    COPY_DST(false, true, true, VK_PIPELINE_STAGE_2_COPY_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL),
    /** vkCmdBlitImage source (the BLIT stage: a COPY-stage barrier does not order a blit) */
    BLIT_SRC(true, false, false, VK_PIPELINE_STAGE_2_BLIT_BIT, VK_ACCESS_2_TRANSFER_READ_BIT, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL),
    /** a full-image vkCmdBlitImage target */
    BLIT_DST(false, true, true, VK_PIPELINE_STAGE_2_BLIT_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL),
    // ---------------------------------------------------------------- images that never leave GENERAL (shader packs)
    /**
     * executors whose images stay in GENERAL for their whole life (the shader-pack backend: every owned image,
     * descriptors written with GENERAL) declare these, so the graph orders their passes without layout transitions.
     */
    SAMPLED_FRAGMENT_GENERAL(true, false, false, VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_IMAGE_LAYOUT_GENERAL),
    /** colour attachment in GENERAL, load LOAD + store (the pack's every attachment) */
    COLOR_LOAD_GENERAL(true, true, false, VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT, VK_IMAGE_LAYOUT_GENERAL),
    /** a mip chain built in place by blits (reads level m, writes m + 1; the recorder orders the levels itself) */
    MIPS_GENERAL(true, true, false, VK_PIPELINE_STAGE_2_BLIT_BIT, VK_ACCESS_2_TRANSFER_READ_BIT | VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_IMAGE_LAYOUT_GENERAL),
    // ---------------------------------------------------------------- buffers (no layout)
    BUFFER_UNIFORM(true, false, false, VK_PIPELINE_STAGE_2_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            VK_ACCESS_2_UNIFORM_READ_BIT, -1),
    BUFFER_READ_COMPUTE(true, false, false, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT, -1),
    BUFFER_READ_FRAGMENT(true, false, false, VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT, -1),
    BUFFER_READ_VERTEX(true, false, false, VK_PIPELINE_STAGE_2_VERTEX_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT, -1),
    BUFFER_WRITE_COMPUTE(false, true, true, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, -1),
    BUFFER_RW_COMPUTE(true, true, false, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, -1),
    BUFFER_INDIRECT(true, false, false, VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT, VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT, -1),
    BUFFER_COPY_DST(false, true, true, VK_PIPELINE_STAGE_2_COPY_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, -1),
    BUFFER_COPY_SRC(true, false, false, VK_PIPELINE_STAGE_2_COPY_BIT, VK_ACCESS_2_TRANSFER_READ_BIT, -1),
    // ---------------------------------------------------------------- two (appended: earlier ordinals unchanged)
    /** a pack image sampled by a compute pass (GENERAL, like every pack-owned image) */
    SAMPLED_COMPUTE_GENERAL(true, false, false, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_IMAGE_LAYOUT_GENERAL),
    /** imageLoad / imageStore from a fragment shader (a pack's fullscreen program with an image unit) */
    STORAGE_RW_FRAGMENT(true, true, false, VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_IMAGE_LAYOUT_GENERAL),
    /** an SSBO read and written by a fragment shader (a pack's fullscreen program with a shader storage buffer) */
    BUFFER_RW_FRAGMENT(true, true, false, VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, -1),
    /**
     * OPAQUE passes (a recorder that orders its own inner commands, e.g. the pack's geometry and capture passes): a read at
     * any stage of an image that stays in GENERAL. Conservative: every barrier against it is ALL_COMMANDS.
     */
    ANY_READ_GENERAL(true, false, false, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT, VK_IMAGE_LAYOUT_GENERAL),
    /** OPAQUE passes: a read-modify-write at any stage of an image that stays in GENERAL (see ANY_READ_GENERAL) */
    ANY_RW_GENERAL(true, true, false, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT, VK_IMAGE_LAYOUT_GENERAL),
    /** OPAQUE passes: a read-modify-write of a buffer at any stage */
    BUFFER_ANY_RW(true, true, false, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT, -1);

    public final boolean reads, writes, overwrites;
    public final long stages, access;
    /** required image layout; -1 for buffer accesses */
    public final int layout;

    Access(boolean reads, boolean writes, boolean overwrites, long stages, long access, int layout) {
        this.reads = reads;
        this.writes = writes;
        this.overwrites = overwrites;
        this.stages = stages;
        this.access = access;
        this.layout = layout;
    }

    public boolean forBuffer() {
        return layout < 0;
    }

    public boolean attachment() {
        return this == COLOR_WRITE || this == COLOR_LOAD || this == COLOR_LOAD_GENERAL || this == DEPTH_WRITE || this == DEPTH_LOAD || this == DEPTH_TEST;
    }

    public boolean depthAttachment() {
        return this == DEPTH_WRITE || this == DEPTH_LOAD || this == DEPTH_TEST;
    }

    /** the access bits that are writes (for the source side of a dependency) */
    public long writeAccess() {
        return access & (VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT | VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT
                | VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT | VK_ACCESS_2_TRANSFER_WRITE_BIT | VK_ACCESS_2_SHADER_WRITE_BIT
                | VK_ACCESS_2_MEMORY_WRITE_BIT | VK_ACCESS_2_HOST_WRITE_BIT);
    }

    /** VkImageUsageFlags this access needs on an image */
    public int imageUsage() {
        return switch (this) {
            case SAMPLED_FRAGMENT, SAMPLED_COMPUTE, SAMPLED_FRAGMENT_GENERAL, SAMPLED_COMPUTE_GENERAL, SAMPLED_GENERAL_COMPUTE -> VK_IMAGE_USAGE_SAMPLED_BIT;
            // DEPTH_STENCIL_READ_ONLY_OPTIMAL needs the attachment usage too (VUID-VkImageMemoryBarrier2-oldLayout-01210)
            case SAMPLED_DEPTH_FRAGMENT, SAMPLED_DEPTH_COMPUTE -> VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT;
            case STORAGE_READ_COMPUTE, STORAGE_WRITE_COMPUTE, STORAGE_RW_COMPUTE, STORAGE_RW_FRAGMENT -> VK_IMAGE_USAGE_STORAGE_BIT;
            case COLOR_WRITE, COLOR_LOAD, COLOR_LOAD_GENERAL -> VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
            case MIPS_GENERAL -> VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
            case DEPTH_WRITE, DEPTH_LOAD, DEPTH_TEST -> VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT;
            case COPY_SRC, BLIT_SRC -> VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
            case COPY_DST, BLIT_DST -> VK_IMAGE_USAGE_TRANSFER_DST_BIT;
            default -> 0;
        };
    }
}
