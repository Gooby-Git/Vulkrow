package dev.elemore.vulkrow.shaderpack.runtime;

import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;

/**
 * the frustum the main pass's entity test gets while a pack says {@code frustum.culling=false}: every box is
 * visible (Iris shadows/frustum/fallback/NonCullingFrustum.isVisible, which Iris's MixinLevelRenderer puts in
 * cullingFrustum). The entity's own distance check (Entity.shouldRender) and Vulkrow's section-based entity culling still apply.
 * Render thread only.
 */
public final class NonCullingFrustum extends Frustum {
    private static NonCullingFrustum instance;

    private NonCullingFrustum() {
        super(new Matrix4f(), new Matrix4f());
    }

    public static Frustum of(Frustum frustum) {
        if (!PackRuntime.skipFrustumCulling())
            return frustum;
        if (instance == null)
            instance = new NonCullingFrustum();
        return instance;
    }

    @Override
    public boolean isVisible(AABB box) {
        return true;
    }
}
