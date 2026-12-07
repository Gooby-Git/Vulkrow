package dev.elemore.vulkrow.frame;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * one pass of the render graph: what it reads and writes (declared before anything is recorded) and the body that
 * records it. Order of {@link #uses} is the attachment order for scope passes (colour attachments in declaration order,
 * at most one depth attachment). A pass that is not {@link #enabled} (a shipped option is off: the permutation does not
 * contain it) or whose results nobody needs is not compiled at all.
 * <p>
 * kinds:
 * <ul>
 *   <li>{@link Kind#IMMEDIATE}: a rendering scope that a FOREIGN recorder fills while it is open (Blaze3D: vanilla and
 *       mod draws as they arrive). Its attachments and the images it may sample are declared like any pass; the executor
 *       opens the scope and hands control back ({@code GraphExecutor.advance}). Sampling an undeclared image inside it
 *       closes the scope, records one barrier outside it and reopens it with LOAD ops: the one sanctioned scope break,
 *       counted.</li>
 *   <li>{@link Kind#EXTENSION}: a pass contributed through the mod api. It declares its resources and gets a recording
 *       context; it never opens scopes or records barriers itself. With attachment uses the graph opens a scope for it.</li>
 * </ul>
 * Queue tag ({@link #queue}): {@link Queue#ASYNC} work (streaming: LOD page copies, BLAS builds) runs on the async
 * compute+transfer queue when the plan is compiled with one, else in its place on the graphics queue.
 * Runtime skip ({@link #skippable}): a compiled plan stays valid when the pass records nothing this frame (its barriers
 * are still recorded); see {@link RenderGraph#compile} for the rules that make that safe.
 */
public final class Pass {
    public enum Kind { RASTER, COMPUTE, TRANSFER, IMMEDIATE, EXTENSION }

    /** the queue a pass belongs to; ASYNC degrades to the graphics queue when the device has no async family */
    public enum Queue { GRAPHICS, ASYNC }

    /** the largest skip group id + 1 (one bit of a frame's skip mask each) */
    public static final int SKIP_GROUPS = 64;

    /** what a pass body records; {@code ctx} is executor-specific (the Vulkan recorder's PassContext) */
    @FunctionalInterface
    public interface Body {
        void record(Object ctx);
    }

    public record Use(Resource resource, Access access) {}

    public final String name;
    public final Kind kind;
    final List<Use> uses = new ArrayList<>();
    /** one read-only view (a live view of {@link #uses}); a new wrapper per call was 16 B on every PassContext.use */
    private final List<Use> usesView = Collections.unmodifiableList(uses);
    final boolean enabled;
    /** writes something outside the graph (a host readback, an api hook): never culled */
    boolean sideEffect;
    Body body;
    /** RASTER: clear colour per colour attachment / clear depth (used when the access is an overwrite) */
    float[] clearColor = {0, 0, 0, 0};
    float clearDepth = 1f;
    Queue queue = Queue.GRAPHICS;
    /** runtime skip group (bit of the frame's skip mask), -1: never skipped */
    int skipGroup = -1;
    /** SNAPSHOT copy pass: source and destination (the executor records the copy itself) */
    Resource snapshotSrc, snapshotDst;
    /** an IMMEDIATE segment that opens no scope (see {@link #span()}) */
    boolean span;
    /** depth conventions this pass assumes ({@link #expect}), checked by compile */
    final java.util.Map<Resource, DepthConvention> expects = new java.util.IdentityHashMap<>();

    Pass(String name, Kind kind, boolean enabled) {
        this.name = name;
        this.kind = kind;
        this.enabled = enabled;
    }

    public Pass use(Resource r, Access a) {
        if (r.image() == a.forBuffer())
            throw new IllegalArgumentException(name + ": " + a + " is not a " + (r.image() ? "image" : "buffer") + " access (" + r.name + ")");
        if (a.attachment() && !(kind == Kind.RASTER || kind == Kind.IMMEDIATE || kind == Kind.EXTENSION))
            throw new IllegalArgumentException(name + ": attachment access " + a + " in a " + kind + " pass");
        if (a.depthAttachment() && !r.depthFormat())
            throw new IllegalArgumentException(name + ": depth access on colour format " + r.name);
        if (span && a.overwrites)
            throw new IllegalArgumentException(name + ": a span opens no scope and cannot clear " + r.name + " (" + a + ")");
        for (Use u : uses)
            if (u.resource == r && !compatible(u.access, a))
                throw new IllegalArgumentException(name + ": " + r.name + " used twice (" + u.access + ", " + a + ")");
        uses.add(new Use(r, a));
        return this;
    }

    /** two uses of one image in one pass are only fine when they agree on the layout and neither writes */
    private static boolean compatible(Access a, Access b) {
        return a.layout == b.layout && !a.writes && !b.writes;
    }

    public Pass reads(Resource r, Access a) {
        return use(r, a);
    }

    /** runs on the async queue where the device has one (streaming work that must not cost frame time) */
    public Pass queue(Queue q) {
        if (q == Queue.ASYNC && (kind == Kind.IMMEDIATE || kind == Kind.RASTER))
            throw new IllegalArgumentException(name + ": a " + kind + " pass cannot run on the async queue");
        queue = q;
        return this;
    }

    public Queue queue() {
        return queue;
    }

    /**
     * May record nothing on some frames (nothing to draw); the frame's skip mask bit {@code group} (0..63) says which.
     * Passes that must be skipped together share a group. IMMEDIATE passes cannot be skipped (the foreign recorder decides
     * what they contain).
     */
    public Pass skippable(int group) {
        if (group < 0 || group >= SKIP_GROUPS) throw new IllegalArgumentException(name + ": skip group " + group + " outside 0.." + (SKIP_GROUPS - 1));
        if (kind == Kind.IMMEDIATE) throw new IllegalArgumentException(name + ": an IMMEDIATE pass cannot be skipped");
        skipGroup = group;
        return this;
    }

    public int skipGroup() {
        return skipGroup;
    }

    /**
     * true when the pass opens a rendering scope (RASTER, IMMEDIATE, or an EXTENSION with attachments). A
     * {@link #span()} with no attachment use is a pure segment boundary (its foreign recorder runs outside every graph scope,
     * e.g. a gap of the pack frame between two runs of graph steps): no scope to build; with attachments it is as before.
     */
    public boolean scope() {
        if (kind == Kind.RASTER) return true;
        if (kind == Kind.IMMEDIATE && !span) return true;
        if (kind != Kind.EXTENSION && kind != Kind.IMMEDIATE) return false;
        for (Use u : uses) if (u.access.attachment()) return true;
        return false;
    }

    /** SNAPSHOT copy pass: the image copied (null for every other pass) */
    public Resource snapshotSource() {
        return snapshotSrc;
    }

    public Resource snapshotTarget() {
        return snapshotDst;
    }

    /**
     * , "span" immediate: an IMMEDIATE segment after the first one of a frame. The executor records its
     * barriers but opens NO rendering scope: the foreign recorder resumes whatever scope it had bound before the segment
     * boundary (VulkanMod's render-scale world set, a G-buffer phase, a mod target), so one segment boundary costs exactly
     * one suspend / resume of that scope. A span cannot clear (no scope opens a load op): every attachment use must load.
     */
    public Pass span() {
        if (kind != Kind.IMMEDIATE) throw new IllegalArgumentException(name + ": only an IMMEDIATE pass can be a span");
        for (Use u : uses)
            if (u.access.overwrites) throw new IllegalArgumentException(name + ": a span opens no scope and cannot clear " + u.resource.name);
        span = true;
        return this;
    }

    /** true for a span IMMEDIATE ({@link #span()}) */
    public boolean isSpan() {
        return span;
    }

    public Pass sideEffect() {
        sideEffect = true;
        return this;
    }

    public Pass body(Body b) {
        body = b;
        return this;
    }

    public Pass clear(float r, float g, float b, float a) {
        clearColor = new float[]{r, g, b, a};
        return this;
    }

    /**
     * this pass assumes {@code depth} has convention {@code c} (its shaders linearise, compare or write depth
     * that way). {@link RenderGraph#compile} throws when the resource's {@link Resource#convention()} differs.
     */
    public Pass expect(Resource depth, DepthConvention c) {
        if (!depth.depthFormat()) throw new IllegalArgumentException("expect(" + depth.name + "): not a depth image");
        expects.put(depth, c);
        return this;
    }

    public Pass clearDepth(float d) {
        clearDepth = d;
        return this;
    }

    public List<Use> uses() {
        return usesView;
    }

    public Body body() {
        return body;
    }

    public float[] clearColor() {
        return clearColor;
    }

    public float clearDepthValue() {
        return clearDepth;
    }

    Access accessOf(Resource r) {
        for (Use u : uses) if (u.resource == r) return u.access;
        return null;
    }

    @Override
    public String toString() {
        return name;
    }
}
