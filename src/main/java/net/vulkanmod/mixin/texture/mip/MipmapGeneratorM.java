package net.vulkanmod.mixin.texture.mip;

import com.mojang.blaze3d.platform.NativeImage;
import dev.elemore.vulkrow.texture.MipFilter;
import net.minecraft.client.renderer.texture.MipmapGenerator;
import net.vulkanmod.mixin.texture.image.NativeImageAccessor;
import org.apache.logging.log4j.LogManager;
import org.lwjgl.system.MemoryUtil;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;

/**
 * Sprite mip generation. The maths lives in {@link MipFilter} (pure, unit-tested by mipFilterTest);
 * {@code -Dvulkrow.mip.filter=legacy|ref} picks VulkanMod's old filter or the Iris-reference behaviour (default).
 */
@Mixin(MipmapGenerator.class)
public abstract class MipmapGeneratorM {
    @Unique
    private static volatile boolean vulkrow$logged;

    /**
     * @author Vulkrow
     * @reason transparent-texel fill + sRGB-correct pairwise mip filter (see MipFilter)
     */
    @Overwrite
    public static NativeImage[] generateMipLevels(NativeImage[] nativeImages, int levels) {
        if (levels + 1 <= nativeImages.length) {
            return nativeImages;
        }
        MipFilter.Mode mode = MipFilter.MODE;
        if (!vulkrow$logged) {
            vulkrow$logged = true;
            LogManager.getLogger("Vulkrow").info("[Vulkrow] sprite mip filter: {} (-Dvulkrow.mip.filter=legacy|ref)", mode.name().toLowerCase());
        }

        NativeImage[] out = new NativeImage[levels + 1];
        NativeImage base = nativeImages[0];
        out[0] = base;

        int w = base.getWidth(), h = base.getHeight();
        int[] px = vulkrow$read(base);
        if (MipFilter.fill(px, mode)) {
            vulkrow$write(base, px);
        }

        for (int j = 1; j <= levels; ++j) {
            if (j < nativeImages.length) {
                out[j] = nativeImages[j];
                w = out[j].getWidth();
                h = out[j].getHeight();
                px = vulkrow$read(out[j]);
            } else {
                int[] dst = MipFilter.downsample(px, w, h, mode);
                w >>= 1;
                h >>= 1;
                NativeImage img = new NativeImage(w, h, false);
                vulkrow$write(img, dst);
                out[j] = img;
                px = dst;
            }
        }
        return out;
    }

    @Unique
    private static int[] vulkrow$read(NativeImage img) {
        int[] px = new int[img.getWidth() * img.getHeight()];
        long ptr = ((NativeImageAccessor) (Object) img).getPixels();
        MemoryUtil.memIntBuffer(ptr, px.length).get(px);
        return px;
    }

    @Unique
    private static void vulkrow$write(NativeImage img, int[] px) {
        long ptr = ((NativeImageAccessor) (Object) img).getPixels();
        MemoryUtil.memIntBuffer(ptr, px.length).put(px);
    }
}
