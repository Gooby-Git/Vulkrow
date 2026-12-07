package dev.elemore.vulkrow.shaderpack.runtime;

import dev.elemore.vulkrow.shaderpack.mesh.WideTerrainVertex;
import org.lwjgl.system.MemoryUtil;

/**
 * Iris's baked-model quads carry UNSHRUNK uvs outside the terrain too. Vanilla's FaceBakery lerps every face uv toward
 * the face's uv centre by TextureAtlasSprite.uvShrinkRatio() = 4 / atlas size; the Iris gate shows neither the terrain
 * (WideTerrainVertex.unshrinkVanillaUv) nor the held item with that shrink: on gui-hand the Vulkrow diamond sword's
 * texels sit magnified about the sprite centre by 1/280 (BSL; Solas 1/416; CR the same pattern) against Iris, the shrink is
 * 1/256, geometry equal. So a pack draw of the vanilla entity / block vertex formats with
 * the block atlas bound (held items, item entities, item frames, moving / falling blocks, the invisible player's held item in
 * the shadow map) gets the same per-quad unshrink as the pack mesher, in place, right before the Drawer uploads it. Quads that
 * were never shrunk (entity model parts on their own textures, FRAPI sprite bakes) fail the quarter-texel test and stay.
 * {@code -Dvulkrow.pack.uvUnshrink=false} turns both off (A/B). Render thread only.
 */
public final class BakedUvUnshrink {
    private BakedUvUnshrink() {}

    /** the block atlas size armed for the NEXT immediate draw (0 = off); set by WorldPass.beforeDraw, consumed by the Drawer */
    public static int armedW, armedH;
    /** diagnostics: quads unshrunk since start */
    public static long quads;

    private static final float[] UV = new float[8];

    /** WorldPass: the next draw is a pack draw of an entity / block format with the block atlas ({@code w x h}) bound */
    public static void arm(int w, int h) {
        armedW = WideTerrainVertex.UNSHRINK ? w : 0;
        armedH = WideTerrainVertex.UNSHRINK ? h : 0;
    }

    /** the Drawer: the armed atlas width once (0 = nothing armed), disarming; the height stays in {@link #armedH} until re-armed */
    public static int take() {
        int w = armedW;
        armedW = 0;
        return w;
    }

    /**
     * Unshrinks every complete quad of {@code vertexCount} vertices at {@code addr} ({@code stride} bytes each, uv0 as two
     * floats at +16: NEW_ENTITY and BLOCK) in place; returns the quads changed. {@code atlasW} or {@code atlasH} 0 = off.
     */
    public static int apply(long addr, int stride, int vertexCount, int atlasW, int atlasH) {
        if (atlasW <= 0 || atlasH <= 0)
            return 0;
        int changed = 0;
        float[] uv = UV;
        for (int q = 0; q + 4 <= vertexCount; q += 4) {
            long p = addr + (long) q * stride + 16;
            for (int v = 0; v < 4; v++) {
                uv[2 * v] = MemoryUtil.memGetFloat(p + (long) v * stride);
                uv[2 * v + 1] = MemoryUtil.memGetFloat(p + (long) v * stride + 4);
            }
            if (!WideTerrainVertex.unshrinkVanillaUv(uv, atlasW, atlasH))
                continue;
            for (int v = 0; v < 4; v++) {
                MemoryUtil.memPutFloat(p + (long) v * stride, uv[2 * v]);
                MemoryUtil.memPutFloat(p + (long) v * stride + 4, uv[2 * v + 1]);
            }
            changed++;
        }
        quads += changed;
        return changed;
    }
}
