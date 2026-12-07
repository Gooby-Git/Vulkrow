package dev.elemore.vulkrow.nav;

import dev.elemore.vulkrow.frame.Resource;
import dev.elemore.vulkrow.frame.vk.GraphExecutor;
import dev.elemore.vulkrow.frame.vk.ResourceHeap;

/**
 * an allocation-free {@code PassContext.use} for pass bodies that run every frame. {@code PassContext.use} makes a
 * new {@link ResourceHeap.Img} (and walks an unmodifiable view of the pass's uses) on every call; a body that binds the same
 * resources each frame keeps one entry per binding here instead. Each entry remembers the layout the pass declared (looked up
 * once through {@code PassContext.use}) and the last TWO views it saw: a history image alternates between two physical
 * images, an import or a transient keeps one view per build. A view not seen before costs one {@code Img} (a rebuild, a new
 * import handle); the steady state allocates nothing.
 * <p>
 * One cache per declared chain and binding index (the index stands for one (pass, resource) pair: the same resource used by
 * two passes with different layouts takes two indices).
 */
public final class ImgCache {
    private final ResourceHeap.Img[] a, b;
    private final int[] layout;

    public ImgCache(int bindings) {
        a = new ResourceHeap.Img[bindings];
        b = new ResourceHeap.Img[bindings];
        layout = new int[bindings];
        java.util.Arrays.fill(layout, Integer.MIN_VALUE);
    }

    /** the descriptor form of {@code r} as the recording step uses it; binding index {@code i} */
    public ResourceHeap.Img use(GraphExecutor.PassContext c, int i, Resource r) {
        long v = c.image(r).view;
        ResourceHeap.Img x = a[i];
        if (x != null && x.view() == v) return x;
        ResourceHeap.Img y = b[i];
        if (y != null && y.view() == v) {
            b[i] = x;
            a[i] = y;
            return y;
        }
        if (layout[i] == Integer.MIN_VALUE) layout[i] = c.use(r).layout(); // once: the layout the pass declared
        ResourceHeap.Img n = new ResourceHeap.Img(v, layout[i]);
        b[i] = x;
        a[i] = n;
        return n;
    }
}
