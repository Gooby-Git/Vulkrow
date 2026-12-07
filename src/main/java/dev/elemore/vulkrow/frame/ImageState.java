package dev.elemore.vulkrow.frame;

/**
 * the graph-owned state of one imported image across frames: its current layout and the stages / write access of the last operation not yet ordered by
 * a barrier. The executor checks it against what the cached plan assumes at frame start (one fix-up barrier when someone
 * outside the graph left the image elsewhere, counted) and sets it to the plan's exit state after the frame. Code outside
 * the graph that touches the image updates it ({@code VulkanImage.currentLayout} becomes a view of this). Mutable,
 * render thread only, never allocated per frame.
 */
public final class ImageState {
    public int layout;
    public long stages, access;

    public ImageState(int layout) {
        this.layout = layout;
    }

    public ImageState set(int layout, long stages, long access) {
        this.layout = layout;
        this.stages = stages;
        this.access = access;
        return this;
    }

    /** true when the plan's start assumption ({@code r}'s init layout and scopes) already holds */
    public boolean matches(Resource r) {
        return layout == r.initLayout && (stages == 0 || SyncMasks.coversStages(r.initStages, stages))
                && (access == 0 || SyncMasks.coversAccess(r.initAccess, access));
    }

    @Override
    public String toString() {
        return SyncMasks.layoutName(layout) + " " + SyncMasks.stageNames(stages) + "/" + Long.toHexString(access);
    }
}
