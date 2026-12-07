package dev.elemore.vulkrow.deferred;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import net.minecraft.client.renderer.ShaderInstance;
import net.vulkanmod.vulkan.Drawer;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;

/**
 * entities and block entities as shadow casters, without a second entity render. Between AFTER_OPAQUE_TERRAIN and
 * AFTER_ENTITIES every immediate batch the game draws (BufferUploader.drawWithShader) is recorded when it is an opaque or
 * cutout entity program (blend off, depth write on, a float3 position first and a float2 uv0): the vertex / index buffer
 * ranges it was drawn from (this frame's Drawer buffers: alive until the frame ends), its texture, its model-view. The
 * shadow pass then draws the same ranges into the near cascades with mvp = cascade x inverse(view) x model-view.
 * No allocation per frame (fixed arrays); render thread only. Off: {@link #capturing} stays false (one static read).
 */
public final class ShadowCasters {
    private ShadowCasters() {}

    public static final int MAX = 4096;
    public static volatile boolean capturing;

    static int count, dropped;
    static final long[] vb = new long[MAX], vbOff = new long[MAX], ib = new long[MAX], ibOff = new long[MAX], view = new long[MAX];
    static final int[] indexType = new int[MAX], drawCount = new int[MAX], stride = new int[MAX], uvOffset = new int[MAX];
    static final boolean[] indexed = new boolean[MAX];
    static final VulkanImage[] texture = new VulkanImage[MAX];
    static final float[] modelView = new float[MAX * 16];

    static void begin() {
        begin(false);
    }

    /** {@code hash} = also fold every batch's vertex bytes into {@link #signature} (graph caster frames) */
    static void begin(boolean hash) {
        for (int i = 0; i < count; i++) texture[i] = null;
        count = dropped = 0;
        vertexSig = 0;
        hashing = hash;
        capturing = true;
    }

    private static boolean hashing;
    private static long vertexSig;

    /**
     * a signature of this frame's captured casters for the graph cascades' cache (nav.NortChain): every batch's
     * vertex positions (camera-relative: the entities' motion and animation, and the camera's translation), draw count,
     * texture and its model-view times {@code invView} quantised to 1/1024 (the camera's rotation cancels out). Equal
     * signatures = the same shadow casters. No allocation.
     */
    public static long signature(org.joml.Matrix4fc invView) {
        long h = vertexSig ^ (long) count * 0x9E3779B97F4A7C15L ^ dropped;
        for (int i = 0; i < count; i++) {
            SIG_MV.set(modelView, i * 16);
            invView.mul(SIG_MV, SIG_MV).get(SIG_F);
            for (int j = 0; j < 16; j++) h = mix(h, Math.round(SIG_F[j] * 1024f));
            h = mix(h, view[i]);
        }
        return h;
    }

    private static final org.joml.Matrix4f SIG_MV = new org.joml.Matrix4f(), DRAW_MV = new org.joml.Matrix4f();
    private static final float[] SIG_F = new float[16], DRAW_MVP = new float[16];

    private static long mix(long h, long v) {
        h ^= v * 0xC2B2AE3D27D4EB4FL;
        h = Long.rotateLeft(h, 31) * 0x9E3779B97F4A7C15L;
        return h;
    }

    /**
     * the positions of one batch (float3 at offset 0 of every {@code stride}-byte vertex; capture checks the format): about a
     * third of the vertex bytes, the part a shadow depends on (uv / colour / overlay changes do not move a shadow)
     */
    static long hashPositions(long address, int bytes, int stride) {
        long h = bytes;
        if (stride < 12) return h;
        for (int i = 0; i + 12 <= bytes; i += stride)
            h = mix(h, org.lwjgl.system.MemoryUtil.memGetLong(address + i) ^ (long) org.lwjgl.system.MemoryUtil.memGetInt(address + i + 8) << 17);
        return h;
    }

    /**
     * The captured batches into one open cascade scope of {@code r} (alpha cutout 0.1), mvp = {@code vpInvView} (cascade
     * viewProj x inverse view) x each batch's model-view. Returns the draws recorded. Shared by deferred.ShadowFrame (legacy
     * cascades) and nav.NortWorld (graph cascades). Render thread only.
     */
    public static int drawInto(ShadowRaster r, org.lwjgl.vulkan.VkCommandBuffer cb, org.joml.Matrix4fc vpInvView) {
        int n = count, drawn = 0;
        for (int i = 0; i < n; i++) {
            VulkanImage t = texture[i];
            if (t == null || t.getCurrentLayout() != org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) continue;
            if (!r.bindEntity(cb, stride[i], uvOffset[i], view[i], org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)) continue;
            DRAW_MV.set(modelView, i * 16);
            vpInvView.mul(DRAW_MV, DRAW_MV).get(DRAW_MVP);
            r.push(cb, DRAW_MVP, 0, 0, 0, 0.1f);
            ShadowRaster.bindBuffers(cb, vb[i], vbOff[i], indexed[i] ? ib[i] : 0L, ibOff[i], indexType[i]);
            if (indexed[i]) org.lwjgl.vulkan.VK10.vkCmdDrawIndexed(cb, drawCount[i], 1, 0, 0, 0);
            else org.lwjgl.vulkan.VK10.vkCmdDraw(cb, drawCount[i], 1, 0, 0);
            drawn++;
        }
        return drawn;
    }

    static void end() {
        capturing = false;
    }

    private static final String[] NOT_CASTERS = {"shadow", "glint", "eyes", "emissive", "decal", "beacon", "energy", "lightning", "leash", "outline", "alpha"};

    /** the program is a shadow caster by its name (cutout / solid entity types; not shadows, glints, eyes, beams, outlines) */
    static boolean casterProgram(String name) {
        if (name == null) return false;
        boolean family = name.startsWith("rendertype_entity_") || name.startsWith("rendertype_armor_cutout") || name.startsWith("rendertype_item_entity");
        if (!family) return false;
        for (String no : NOT_CASTERS)
            if (name.contains(no)) return false;
        return true;
    }

    public static void capture(ShaderInstance shader, VertexFormat format, VertexFormat.Mode mode) {
        capture(shader, format, mode, null);
    }

    /** {@code vertices} = the batch's vertex bytes (MeshData.vertexBuffer), hashed when the frame asks for it */
    public static void capture(ShaderInstance shader, VertexFormat format, VertexFormat.Mode mode, java.nio.ByteBuffer vertices) {
        if (!Drawer.lastDrawn) return;
        if (mode != VertexFormat.Mode.QUADS && mode != VertexFormat.Mode.TRIANGLES) return;
        if (net.vulkanmod.vulkan.shader.PipelineState.blendInfo.enabled || !net.vulkanmod.vulkan.VRenderSystem.depthMask) return;
        if (!casterProgram(shader.getName())) return;
        if (format.getElements().isEmpty() || format.getElements().get(0) != VertexFormatElement.POSITION || !format.contains(VertexFormatElement.UV0))
            return;
        VulkanImage tex = VTextureSelector.getBoundTexture(0);
        if (tex == null) return;
        if (count >= MAX) {
            dropped++;
            return;
        }
        int i = count++;
        vb[i] = Drawer.lastVb;
        vbOff[i] = Drawer.lastVbOffset;
        indexed[i] = Drawer.lastIndexed;
        ib[i] = Drawer.lastIb;
        ibOff[i] = Drawer.lastIbOffset;
        indexType[i] = Drawer.lastIndexType;
        drawCount[i] = Drawer.lastCount;
        stride[i] = format.getVertexSize();
        uvOffset[i] = format.getOffset(VertexFormatElement.UV0);
        texture[i] = tex;
        view[i] = tex.getImageView();
        RenderSystem.getModelViewMatrix().get(modelView, i * 16);
        if (hashing && vertices != null)
            vertexSig = mix(vertexSig, hashPositions(org.lwjgl.system.MemoryUtil.memAddress0(vertices), vertices.limit(), stride[i]) ^ drawCount[i]);
    }
}
