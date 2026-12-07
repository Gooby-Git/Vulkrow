package dev.elemore.vulkrow.frame.vk;

import dev.elemore.vulkrow.apiimpl.FrameCounters;
import dev.elemore.vulkrow.frame.Access;
import dev.elemore.vulkrow.frame.CompiledGraph;
import dev.elemore.vulkrow.frame.ImageState;
import dev.elemore.vulkrow.frame.Pass;
import dev.elemore.vulkrow.frame.Resource;
import dev.elemore.vulkrow.frame.SyncMasks;
import dev.elemore.vulkrow.gpu.DynRendering;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

import static dev.elemore.vulkrow.frame.vk.NavDevice.check;
import static org.lwjgl.system.MemoryUtil.memPutFloat;
import static org.lwjgl.system.MemoryUtil.memPutInt;
import static org.lwjgl.system.MemoryUtil.memPutLong;
import static org.lwjgl.vulkan.VK10.*;

/**
 * records a {@link CompiledGraph} into a command buffer (game: Vulkrow's frame command buffer outside the
 * main pass; offline: the lavapipe harnesses).
 * <ul>
 *   <li>Transients: one VkDeviceMemory per aliasing slot (size and alignment = max of its members, memory type = the common
 *       one), every member image/buffer bound at offset 0. A slot whose members share no memory type falls back to one
 *       allocation per member (counted in {@link #unaliasedFallbacks}). History images: two physical images each, own
 *       memory, cleared and moved to the rest layout once after every build; "current" and "@prev" swap every frame.</li>
 *   <li>Everything a frame records is BUILT ONCE per plan ({@link #build}): one VkDependencyInfo per step with barriers
 *       (global first, then the image barriers: one vkCmdPipelineBarrier2 per step, no call for a step without barriers),
 *       one VkRenderingInfo + viewport + scissor per scope, one copy region per snapshot. Resources live in arrays indexed by
 *       resource id. Per frame only the handles of imported / history images are patched into those structs (a list of
 *       native addresses). So {@link #record} does no allocation and no hashing (allocation micro-benchmark:
 *       frameGraphReplay).</li>
 *   <li>Imported images bound with an {@link ImageState} have graph-owned layouts: at frame start one fix-up barrier brings
 *       an image someone else left elsewhere to what the plan assumes ({@link #statFixups}); after the frame the state is
 *       the plan's exit state.</li>
 *   <li>IMMEDIATE passes without a body pause the recording with their scope open ({@link #advance}); the foreign recorder
 *       draws, may break the scope once per undeclared sampled image ({@link PassContext#breakScope}, counted), and the next
 *       {@link #advance} closes it and goes on. Runtime skips: a step whose skip group bit is set records its barriers only.</li>
 *   <li>Async plans: {@link #recordAsync} records the async list (+ its end barriers) into the async queue's command buffer;
 *       the graphics recording starts after it. The caller submits async first and makes the graphics submit wait at
 *       {@link CompiledGraph#asyncWaitStages}.</li>
 *   <li>Timing: every recorded step is a scope of the one {@link TimestampService}.</li>
 * </ul>
 * Raster steps use dynamic rendering; barriers and timestamps are synchronization2 core entry points (the
 * baseline).
 */
public final class GraphExecutor implements AutoCloseable {

    /** an image the executor knows (transient, history or imported) */
    public static final class Img {
        public long image, view;
        public int format, aspect, width, height, usage;
    }

    public interface MemoryReport {
        void bytes(long delta);
    }

    /** what a step records, built once per plan */
    private static final class Pre {
        VkDependencyInfo dep;
        VkRenderingInfo ri, resume;
        VkViewport.Buffer viewport;
        VkRect2D.Buffer scissor;
        /** resource whose extent the scope takes (imported/history: patched per frame), else -1 */
        int extentRes = -1;
        long extentAddr, resumeExtentAddr;
        int width, height;
        int[] attachRes;
        VkImageCopy.Buffer copy;
        int copySrc = -1, copyDst = -1, copySrcLayout, copyDstLayout;
        int scope = -1;
    }

    private final NavDevice dev;
    public final ResourceHeap heap;
    private final int framesInFlight;
    private final TimestampService ts;
    private final boolean ownTs;
    private CompiledGraph graph;
    private Img[] imgs = new Img[0];
    private long[] bufs = new long[0];
    private ImageState[] states = new ImageState[0];
    private Img[][] hist = new Img[0][];
    /** history pairs owned across plans (not in ownedImages: a rebuild keeps those whose key is unchanged) */
    private List<HistPair> histPairs = new ArrayList<>();
    /** per resource id: this plan created the pair (cleared at its first frame; its contents are not a real frame yet) */
    private boolean[] histFresh = new boolean[0];
    private HistPair[] histOf = new HistPair[0];
    /** every history of this plan was carried over from the previous plan */
    private boolean histSurvived;

    private static final class HistPair {
        final String name;
        final int format, width, height, restLayout, usage;
        final Img[] pair = new Img[2];
        final long[] mems = new long[2];
        long bytes;
        /** cleared by initHistory (a pair carried over before its first frame ran is still fresh) */
        boolean inited;

        HistPair(String name, int format, int width, int height, int restLayout, int usage) {
            this.name = name;
            this.format = format;
            this.width = width;
            this.height = height;
            this.restLayout = restLayout;
            this.usage = usage;
        }
    }

    private void freeHistory(HistPair hp) {
        for (Img im : hp.pair) if (im != null) heap.forget(im.view);
        if (report != null) report.bytes(-hp.bytes);
        VkDevice d = dev.device;
        dev.deferFree(() -> {
            for (int k = 0; k < 2; k++) {
                Img im = hp.pair[k];
                if (im == null) continue;
                if (im.view != 0) vkDestroyImageView(d, im.view, null);
                vkDestroyImage(d, im.image, null);
                if (hp.mems[k] != 0) vkFreeMemory(d, hp.mems[k], null);
            }
        });
    }
    private final List<Long> memories = new ArrayList<>();
    private final List<Img> ownedImages = new ArrayList<>();
    private final List<Long> ownedBuffers = new ArrayList<>();
    private final List<Runnable> nativeFrees = new ArrayList<>();
    private long transientBytes;
    public int unaliasedFallbacks;
    private final MemoryReport report;
    private final PassContext ctx;
    private Pre[] pre = new Pre[0];
    private Pre preFinal, preAsyncFinal, prologue;
    private int prologueCapacity;
    private VkImageMemoryBarrier2.Buffer prologueImages;
    private int[] importedImages = new int[0];
    /** native addresses of image / view handles that follow imported and history images, and the resource each follows */
    private long[] patchAddr = new long[0];
    private int[] patchRes = new int[0];
    private boolean[] patchView = new boolean[0];
    private int patchCount;
    private boolean historyInitPending;
    private long framesSinceBuild, frameCounter;
    /**
     * Frame API addition: {@link #dropAllHistories} bumps {@link #DROP_GEN}; each executor reads it once
     * per frame ({@link #prepareFrame}) and, when it moved, reports {@code historyValid() == false} for that one frame, exactly
     * as on the first frame after a build (exposure snaps to its metered target, gi.filter / ssr skip their {@code @prev}).
     * Nothing is cleared or reallocated. Default: never bumped, so no behaviour change.
     */
    private static volatile long DROP_GEN;
    private long seenDropGen = DROP_GEN;
    private boolean droppedThisFrame;
    // per-frame cursor
    private VkCommandBuffer cb;
    private int slot, cursor, end;
    private long skipMask;
    private CompiledGraph.Step open;
    private boolean prepared;

    /** stats: frames recorded, prologue fix-ups (an import left elsewhere), scope breaks, steps skipped at runtime */
    public long statFrames, statFixups, statScopeBreaks, statSkippedSteps;
    /**
     * imported images a foreign recorder left in another state than its IMMEDIATE pass declares (one barrier
     * each at the pass's close, {@link #advance}); and IMMEDIATE scopes handed to the foreign recorder ({@link #handOffScope})
     */
    public long statForeignFixups, statHandOffs;
    /** span segments opened (no scope of their own), steps passed over by {@link #advanceTo} */
    public long statSpans, statPassedOver;

    /**
     * per IMMEDIATE step (by step index; null otherwise), the state each imported image with graph-owned state
     * is in right after the step's uses, in the order of {@link #importedImages}. Set into the ImageStates when the scope
     * opens (the foreign recorder sees the truth while it records) and enforced when it closes.
     */
    /** review: imports some step samples or binds as storage (only those views can be in the heap) */
    private boolean[] heapBound = new boolean[0];
    private int[][] immLayout = new int[0][];
    private long[][] immStages = new long[0][], immAccess = new long[0][];
    private VkImageMemoryBarrier2.Buffer fixupImages;
    private VkDependencyInfo fixupDep;
    /** the open IMMEDIATE scope belongs to the foreign recorder (it ends it; advance does not) */
    private boolean scopeHandedOff;

    public GraphExecutor(NavDevice dev, int framesInFlight, MemoryReport report) {
        this(dev, framesInFlight, report, null);
    }

    /** {@code timestamps}: the shared timestamp service (null: this executor owns one) */
    public GraphExecutor(NavDevice dev, int framesInFlight, MemoryReport report, TimestampService timestamps) {
        this.dev = dev;
        this.framesInFlight = Math.max(1, framesInFlight);
        this.heap = ResourceHeap.create(dev, this.framesInFlight);
        this.report = report;
        this.ownTs = timestamps == null;
        this.ts = timestamps != null ? timestamps : new TimestampService(dev, this.framesInFlight);
        this.ctx = new PassContext(this);
    }

    public NavDevice device() {
        return dev;
    }

    public CompiledGraph graph() {
        return graph;
    }

    public long transientBytes() {
        return transientBytes;
    }

    public TimestampService timestamps() {
        return ts;
    }

    // ------------------------------------------------------------------------------------------------ build

    /** Takes a new plan: frees the old transients (after frames in flight), allocates the new ones, builds every struct. */
    public void build(CompiledGraph g) {
        releaseTransients();
        Img[] oldImgs = imgs;
        ImageState[] oldStates = states;
        CompiledGraph prev = graph;
        graph = g;
        int n = g.resources.size();
        imgs = new Img[n];
        bufs = new long[n];
        states = new ImageState[n];
        // imports keep their binding across a rebuild (rebound per frame anyway), matched by NAME to an import of the old plan:
        // ids shift between plans, and the old Img at the same id can be a transient of the old plan (bindImport
        // then wrote the import's handles into it and its deferred free destroyed the import's image and view)
        if (prev != null)
            for (Resource r : g.resources) {
                if (!r.imported || r.history() || !r.image()) continue;
                Resource o = r.id < prev.resources.size() ? prev.resources.get(r.id) : null;
                if (o == null || !o.imported || o.history() || !o.name.equals(r.name)) {
                    o = null;
                    for (Resource q : prev.resources)
                        if (q.imported && !q.history() && q.image() && q.name.equals(r.name)) {
                            o = q;
                            break;
                        }
                }
                if (o == null || o.id >= oldImgs.length || oldImgs[o.id] == null) continue;
                imgs[r.id] = oldImgs[o.id];
                states[r.id] = oldStates[o.id];
            }
        int[] usage = new int[n];
        boolean[] oldHeapBound = heapBound;
        heapBound = new boolean[n];
        for (CompiledGraph.Step st : g.steps)
            for (Pass.Use u : st.pass.uses())
                if ((u.access().imageUsage() & (VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT)) != 0) heapBound[u.resource().id] = true;
        // an old plan's import that the new plan drops, or keeps without heap use, would hold its
        // descriptor slot for the session (bindImport forgets a view only when a heap-using plan rebinds it); its image usually
        // dies with the switch (upscale mode: the render-size world set), so the slot leaked. Forgotten here (deferred free).
        if (prev != null)
            for (Resource q : prev.resources) {
                if (!q.imported || q.history() || !q.image() || q.id >= oldImgs.length || q.id >= oldHeapBound.length || !oldHeapBound[q.id]) continue;
                Img old = oldImgs[q.id];
                if (old == null || old.view == 0) continue;
                boolean kept = false;
                for (int i = 0; i < n && !kept; i++) kept = imgs[i] == old && heapBound[i];
                if (!kept) heap.forget(old.view);
            }
        for (CompiledGraph.Step st : g.steps)
            for (Pass.Use u : st.pass.uses()) usage[u.resource().id] |= u.resource().image() ? u.access().imageUsage() : bufferUsage(u.access());
        { // one MemoryStack frame per slot / per history: a big graph must not run out of stack
            for (CompiledGraph.Slot slot : g.slots) try (MemoryStack s = MemoryStack.stackPush()) {
                List<Object> objs = new ArrayList<>();
                long size = 0, align = 1;
                int bits = -1;
                VkMemoryRequirements req = VkMemoryRequirements.malloc(s);
                for (Resource r : slot.members) {
                    if (r.image()) {
                        Img img = createImage(s, r, usage[r.id], r.widthAt(g.width), r.heightAt(g.height));
                        imgs[r.id] = img;
                        ownedImages.add(img);
                        vkGetImageMemoryRequirements(dev.device, img.image, req);
                        objs.add(img);
                    } else {
                        long b = createBuffer(s, r, usage[r.id]);
                        bufs[r.id] = b;
                        ownedBuffers.add(b);
                        vkGetBufferMemoryRequirements(dev.device, b, req);
                        objs.add(b);
                    }
                    size = Math.max(size, req.size());
                    align = Math.max(align, req.alignment());
                    bits &= req.memoryTypeBits();
                }
                int type = dev.memoryType(bits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
                if (type >= 0) {
                    long mem = allocate(s, size, type, slot.members.get(0).name);
                    for (Object o : objs) bind(o, mem);
                } else { // no common type: own memory each (still correct, just no saving)
                    unaliasedFallbacks++;
                    for (int i = 0; i < objs.size(); i++) ownMemory(s, objs.get(i), req, slot.members.get(i).name);
                }
                for (Object o : objs) if (o instanceof Img im && viewable(im)) im.view = view(s, im);
            }
            // history: two physical images per history, own memory, cleared at the first frame. A pair whose key (name,
            // format, size, rest layout, usage covered) is unchanged since the previous plan is carried over with its
            // contents (frame API addition: history survives plan switch; main plans switch on layout changes)
            hist = new Img[n][];
            histFresh = new boolean[n];
            histOf = new HistPair[n];
            List<HistPair> old = histPairs;
            histPairs = new ArrayList<>();
            for (Resource r : g.resources) try (MemoryStack s = MemoryStack.stackPush()) {
                if (!r.history() || r.isPrev()) continue;
                int u = usage[r.id] | usage[r.prev().id] | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
                if (r.initLayout() == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) u |= VK_IMAGE_USAGE_SAMPLED_BIT; // the rest layout needs it
                if (r.initLayout() == VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL) u |= VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT;
                int w = r.widthAt(g.width), h = r.heightAt(g.height);
                HistPair hp = null;
                for (int i = 0; i < old.size(); i++) {
                    HistPair o = old.get(i);
                    if (o.name.equals(r.name) && o.format == r.format && o.width == w && o.height == h && o.restLayout == r.initLayout() && (o.usage & u) == u) {
                        hp = old.remove(i);
                        break;
                    }
                }
                if (hp == null) {
                    hp = new HistPair(r.name, r.format, w, h, r.initLayout(), u);
                    VkMemoryRequirements req = VkMemoryRequirements.malloc(s);
                    for (int k = 0; k < 2; k++) {
                        hp.pair[k] = createImage(s, r, u, w, h);
                        vkGetImageMemoryRequirements(dev.device, hp.pair[k].image, req);
                        var p = s.mallocLong(1);
                        check(vkAllocateMemory(dev.device, VkMemoryAllocateInfo.calloc(s).sType$Default().allocationSize(req.size())
                                .memoryTypeIndex(dev.memoryType(req.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)), null, p), "graph history " + r.name + "#" + k);
                        hp.mems[k] = p.get(0);
                        hp.bytes += req.size();
                        bind(hp.pair[k], hp.mems[k]);
                        if (viewable(hp.pair[k])) hp.pair[k].view = view(s, hp.pair[k]);
                    }
                    if (report != null) report.bytes(hp.bytes);
                    histFresh[r.id] = true;
                }
                histFresh[r.id] = !hp.inited;
                histPairs.add(hp);
                histOf[r.id] = hp;
                hist[r.id] = hp.pair;
            }
            for (HistPair o : old) freeHistory(o); // keys the new plan does not have
        }
        historyInitPending = false;
        histSurvived = true;
        for (boolean f : histFresh) {
            historyInitPending |= f;
            histSurvived &= !f;
        }
        framesSinceBuild = 0;
        prepared = false; // a frame abandoned before advance() finished must not leave stale handles bound
        open = null;
        buildStructs(g);
    }

    private static boolean viewable(Img im) {
        // transfer-only images get no view (a view needs a sampled/storage/attachment usage, VUID-VkImageViewCreateInfo-image-04441)
        return (im.usage & (VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
                | VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT)) != 0;
    }

    private void ownMemory(MemoryStack s, Object o, VkMemoryRequirements req, String name) {
        if (o instanceof Img im) vkGetImageMemoryRequirements(dev.device, im.image, req);
        else vkGetBufferMemoryRequirements(dev.device, (Long) o, req);
        int t = dev.memoryType(req.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        if (t < 0) t = dev.memoryType(req.memoryTypeBits(), 0);
        bind(o, allocate(s, req.size(), t, name));
    }

    private static int bufferUsage(Access a) {
        return switch (a) {
            case BUFFER_UNIFORM -> VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT;
            case BUFFER_INDIRECT -> VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT;
            case BUFFER_COPY_DST -> VK_BUFFER_USAGE_TRANSFER_DST_BIT;
            case BUFFER_COPY_SRC -> VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
            default -> VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
        };
    }

    private long createBuffer(MemoryStack s, Resource r, int usage) {
        var p = s.mallocLong(1);
        check(vkCreateBuffer(dev.device, VkBufferCreateInfo.calloc(s).sType$Default().size(Math.max(16, r.bufferBytes))
                .usage(usage == 0 ? VK_BUFFER_USAGE_STORAGE_BUFFER_BIT : usage).sharingMode(VK_SHARING_MODE_EXCLUSIVE), null, p), "graph buffer " + r.name);
        return p.get(0);
    }

    private Img createImage(MemoryStack s, Resource r, int usage, int w, int h) {
        Img img = new Img();
        img.format = r.format;
        img.width = w;
        img.height = h;
        img.aspect = aspect(r.format);
        img.usage = usage == 0 ? VK_IMAGE_USAGE_SAMPLED_BIT : usage;
        var p = s.mallocLong(1);
        VkImageCreateInfo ci = VkImageCreateInfo.calloc(s).sType$Default().imageType(VK_IMAGE_TYPE_2D).format(r.format).mipLevels(1).arrayLayers(1)
                .samples(VK_SAMPLE_COUNT_1_BIT).tiling(VK_IMAGE_TILING_OPTIMAL).usage(img.usage)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE).initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
        ci.extent().width(w).height(h).depth(1);
        check(vkCreateImage(dev.device, ci, null, p), "graph image " + r.name);
        img.image = p.get(0);
        return img;
    }

    public static int aspect(int format) {
        if (format == VK_FORMAT_D24_UNORM_S8_UINT || format == VK_FORMAT_D32_SFLOAT_S8_UINT) return VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT;
        return Resource.isDepth(format) ? VK_IMAGE_ASPECT_DEPTH_BIT : VK_IMAGE_ASPECT_COLOR_BIT;
    }

    private long view(MemoryStack s, Img img) {
        var p = s.mallocLong(1);
        VkImageViewCreateInfo vi = VkImageViewCreateInfo.calloc(s).sType$Default().image(img.image).viewType(VK_IMAGE_VIEW_TYPE_2D).format(img.format);
        vi.subresourceRange().aspectMask(img.aspect & ~VK_IMAGE_ASPECT_STENCIL_BIT).levelCount(1).layerCount(1);
        check(vkCreateImageView(dev.device, vi, null, p), "graph image view");
        return p.get(0);
    }

    private long allocate(MemoryStack s, long size, int type, String name) {
        var p = s.mallocLong(1);
        check(vkAllocateMemory(dev.device, VkMemoryAllocateInfo.calloc(s).sType$Default().allocationSize(size).memoryTypeIndex(type), null, p),
                "graph memory (" + name + ", " + (size >> 10) + " KiB)");
        memories.add(p.get(0));
        transientBytes += size;
        if (report != null) report.bytes(size);
        return p.get(0);
    }

    private void bind(Object o, long mem) {
        if (o instanceof Img im) check(vkBindImageMemory(dev.device, im.image, mem, 0), "graph bind image");
        else check(vkBindBufferMemory(dev.device, (Long) o, mem, 0), "graph bind buffer");
    }

    private void releaseTransients() {
        for (Img im : ownedImages) heap.forget(im.view);
        // the handles NOW: an Img object outlives this call, its fields must never redirect the deferred free
        long[] imgsF = new long[ownedImages.size() * 2];
        for (int i = 0; i < ownedImages.size(); i++) {
            imgsF[2 * i] = ownedImages.get(i).image;
            imgsF[2 * i + 1] = ownedImages.get(i).view;
        }
        List<Long> bufsF = new ArrayList<>(ownedBuffers), memsF = new ArrayList<>(memories);
        List<Runnable> natives = new ArrayList<>(nativeFrees);
        long bytes = transientBytes;
        ownedImages.clear();
        ownedBuffers.clear();
        memories.clear();
        nativeFrees.clear();
        transientBytes = 0;
        for (Runnable r : natives) r.run(); // host structs: no GPU use after recording
        if (imgsF.length == 0 && bufsF.isEmpty() && memsF.isEmpty()) return;
        VkDevice d = dev.device;
        dev.deferFree(() -> {
            for (int i = 0; i < imgsF.length; i += 2) {
                if (imgsF[i + 1] != 0) vkDestroyImageView(d, imgsF[i + 1], null);
                vkDestroyImage(d, imgsF[i], null);
            }
            for (long b : bufsF) vkDestroyBuffer(d, b, null);
            for (long m : memsF) vkFreeMemory(d, m, null);
        });
        if (report != null && bytes != 0) report.bytes(-bytes);
    }

    // ------------------------------------------------------------------------------------------------ prebuilt structs

    private void buildStructs(CompiledGraph g) {
        int n = g.steps.size();
        pre = new Pre[n];
        List<long[]> patches = new ArrayList<>(); // {addr, res, view?1:0}
        for (CompiledGraph.Step st : g.steps) {
            Pre p = new Pre();
            pre[st.index] = p;
            p.dep = dependency(st.memory, st.images, patches);
            p.scope = ts.scope(st.pass.name);
            if (st.pass.scope()) scope(g, st, p, patches);
            if (st.pass.snapshotSource() != null) {
                Resource src = st.pass.snapshotSource(), dst = st.pass.snapshotTarget();
                p.copy = VkImageCopy.calloc(1);
                VkImageCopy.Buffer c = p.copy;
                nativeFrees.add(c::free);
                int asp = aspect(src.format) & ~VK_IMAGE_ASPECT_STENCIL_BIT;
                c.srcSubresource().aspectMask(asp).layerCount(1);
                c.dstSubresource().aspectMask(asp).layerCount(1);
                c.extent().set(dst.widthAt(g.width), dst.heightAt(g.height), 1);
                p.copySrc = src.id;
                p.copyDst = dst.id;
                p.copySrcLayout = Access.COPY_SRC.layout;
                p.copyDstLayout = Access.COPY_DST.layout;
            }
        }
        preFinal = new Pre();
        preFinal.dep = dependency(g.finalMemory, g.finalImages, patches);
        preAsyncFinal = new Pre();
        preAsyncFinal.dep = dependency(g.asyncFinalMemory, g.asyncFinalImages, patches);
        patchCount = patches.size();
        patchAddr = new long[patchCount];
        patchRes = new int[patchCount];
        patchView = new boolean[patchCount];
        for (int i = 0; i < patchCount; i++) {
            patchAddr[i] = patches.get(i)[0];
            patchRes[i] = (int) patches.get(i)[1];
            patchView[i] = patches.get(i)[2] != 0;
        }
        // prologue: one image barrier slot per imported (non-history) image, filled only for images found elsewhere
        List<Integer> imported = new ArrayList<>();
        for (Resource r : g.resources) if (r.imported && !r.history() && r.image()) imported.add(r.id);
        importedImages = imported.stream().mapToInt(Integer::intValue).toArray();
        prologueCapacity = Math.max(1, importedImages.length);
        prologue = new Pre();
        prologueImages = VkImageMemoryBarrier2.calloc(prologueCapacity);
        VkImageMemoryBarrier2.Buffer pib = prologueImages;
        nativeFrees.add(pib::free);
        for (int i = 0; i < prologueCapacity; i++)
            pib.get(i).sType$Default().srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .subresourceRange(r -> r.levelCount(1).layerCount(1));
        prologue.dep = VkDependencyInfo.calloc().sType$Default().pImageMemoryBarriers(pib);
        VkDependencyInfo pd = prologue.dep;
        nativeFrees.add(pd::free);
        // foreign fix-ups at the close of an IMMEDIATE pass (same shape as the prologue)
        fixupImages = VkImageMemoryBarrier2.calloc(prologueCapacity);
        VkImageMemoryBarrier2.Buffer fib = fixupImages;
        nativeFrees.add(fib::free);
        for (int i = 0; i < prologueCapacity; i++)
            fib.get(i).sType$Default().srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .subresourceRange(r -> r.levelCount(1).layerCount(1));
        fixupDep = VkDependencyInfo.calloc().sType$Default().pImageMemoryBarriers(fib);
        VkDependencyInfo fd = fixupDep;
        nativeFrees.add(fd::free);
        immediateStates(g);
    }

    /** walks the plan once (a CPU model of the imports' states) and keeps the state after each IMMEDIATE step */
    private void immediateStates(CompiledGraph g) {
        int n = g.steps.size(), k = importedImages.length;
        immLayout = new int[n][];
        immStages = new long[n][];
        immAccess = new long[n][];
        int[] lay = new int[k];
        long[] stg = new long[k], acc = new long[k];
        int[] slotOf = new int[g.resources.size()];
        java.util.Arrays.fill(slotOf, -1);
        for (int i = 0; i < k; i++) {
            Resource r = g.resources.get(importedImages[i]);
            slotOf[r.id] = i;
            lay[i] = r.initLayout();
            stg[i] = r.initStages();
            acc[i] = r.initAccess();
        }
        for (CompiledGraph.Step st : g.steps) {
            for (CompiledGraph.ImageBarrier b : st.images) {
                int i = slotOf[b.resource().id];
                if (i < 0) continue;
                lay[i] = b.newLayout();
                stg[i] = b.dstStages();
                acc[i] = 0;
            }
            for (Pass.Use u : st.pass.uses()) {
                int i = slotOf[u.resource().id];
                if (i < 0) continue;
                lay[i] = u.access().layout;
                if (u.access().writes) {
                    stg[i] = u.access().stages;
                    acc[i] = u.access().writeAccess();
                } else stg[i] |= u.access().stages;
            }
            // EXTENSION bodies are foreign recorders too (ext@<slot> hosts api-4 / legacy out-of-pass work): the state
            // after them is kept so step() can sync what they did to tracked imports back to the plan (foreignFixups)
            if (st.pass.kind == Pass.Kind.IMMEDIATE || st.pass.kind == Pass.Kind.EXTENSION) {
                immLayout[st.index] = lay.clone();
                immStages[st.index] = stg.clone();
                immAccess[st.index] = acc.clone();
            }
        }
    }

    /** one prebuilt VkDependencyInfo (null when there is nothing to record); image handles of imports are patched per frame */
    private VkDependencyInfo dependency(CompiledGraph.MemoryBarrier mem, List<CompiledGraph.ImageBarrier> images, List<long[]> patches) {
        if (mem == null && images.isEmpty()) return null;
        VkDependencyInfo dep = VkDependencyInfo.calloc().sType$Default();
        nativeFrees.add(dep::free);
        if (mem != null) {
            VkMemoryBarrier2.Buffer mb = VkMemoryBarrier2.calloc(1);
            nativeFrees.add(mb::free);
            mb.get(0).sType$Default().srcStageMask(mem.srcStages()).srcAccessMask(mem.srcAccess()).dstStageMask(mem.dstStages()).dstAccessMask(mem.dstAccess());
            dep.pMemoryBarriers(mb);
        }
        if (!images.isEmpty()) {
            VkImageMemoryBarrier2.Buffer ib = VkImageMemoryBarrier2.calloc(images.size());
            nativeFrees.add(ib::free);
            for (int i = 0; i < images.size(); i++) {
                CompiledGraph.ImageBarrier b = images.get(i);
                Resource r = b.resource();
                Img im = imgs[r.id];
                int asp = aspect(r.format);
                ib.get(i).sType$Default().srcStageMask(b.srcStages()).srcAccessMask(b.srcAccess()).dstStageMask(b.dstStages())
                        .dstAccessMask(b.dstAccess()).oldLayout(b.oldLayout()).newLayout(b.newLayout())
                        .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).image(im != null ? im.image : 0)
                        .subresourceRange(rr -> rr.aspectMask(asp).levelCount(Math.max(1, r.mips)).layerCount(1)); // mips > 1: imports with a chain
                if (r.imported) patches.add(new long[]{ib.address() + (long) i * VkImageMemoryBarrier2.SIZEOF + VkImageMemoryBarrier2.IMAGE, r.id, 0});
            }
            dep.pImageMemoryBarriers(ib);
        }
        return dep;
    }

    private void scope(CompiledGraph g, CompiledGraph.Step st, Pre p, List<long[]> patches) {
        List<Pass.Use> color = new ArrayList<>();
        Pass.Use depth = null;
        for (Pass.Use u : st.pass.uses())
            if (u.access().attachment()) {
                if (u.access().depthAttachment()) depth = u;
                else color.add(u);
            }
        if (color.isEmpty() && depth == null) throw new IllegalStateException(st.pass.name + ": a " + st.pass.kind + " pass needs at least one attachment");
        Resource first = color.isEmpty() ? depth.resource() : color.get(0).resource();
        p.width = imgs[first.id] != null ? imgs[first.id].width : first.widthAt(g.width);
        p.height = imgs[first.id] != null ? imgs[first.id].height : first.heightAt(g.height);
        if (first.imported) p.extentRes = first.id;
        p.attachRes = new int[color.size() + (depth != null ? 1 : 0)];
        for (int i = 0; i < color.size(); i++) p.attachRes[i] = color.get(i).resource().id;
        if (depth != null) p.attachRes[color.size()] = depth.resource().id;
        float[] cc = st.pass.clearColor();
        for (int variant = 0; variant < 2; variant++) {
            boolean resume = variant == 1;
            VkRenderingAttachmentInfo.Buffer ca = null;
            if (!color.isEmpty()) {
                ca = VkRenderingAttachmentInfo.calloc(color.size());
                VkRenderingAttachmentInfo.Buffer caF = ca;
                nativeFrees.add(caF::free);
                for (int i = 0; i < color.size(); i++) {
                    Pass.Use u = color.get(i);
                    Img im = imgs[u.resource().id];
                    DynRendering.color(ca.get(i), im != null ? im.view : 0, u.access().layout,
                            u.access().overwrites && !resume ? VK_ATTACHMENT_LOAD_OP_CLEAR : VK_ATTACHMENT_LOAD_OP_LOAD, storeOp(u.access()),
                            cc[0], cc[1], cc[2], cc[3]);
                    if (u.resource().imported)
                        patches.add(new long[]{ca.address() + (long) i * VkRenderingAttachmentInfo.SIZEOF + VkRenderingAttachmentInfo.IMAGEVIEW, u.resource().id, 1});
                }
            }
            VkRenderingInfo ri = VkRenderingInfo.calloc().sType$Default().layerCount(1).viewMask(0);
            nativeFrees.add(ri::free);
            ri.renderArea().offset().set(0, 0);
            ri.renderArea().extent().set(p.width, p.height);
            if (ca != null) ri.pColorAttachments(ca);
            if (depth != null) {
                Resource dr = depth.resource();
                Img im = imgs[dr.id];
                VkRenderingAttachmentInfo da = VkRenderingAttachmentInfo.calloc().sType$Default().imageView(im != null ? im.view : 0)
                        .imageLayout(depth.access().layout).resolveMode(0)
                        .loadOp(depth.access().overwrites && !resume ? VK_ATTACHMENT_LOAD_OP_CLEAR : VK_ATTACHMENT_LOAD_OP_LOAD).storeOp(storeOp(depth.access()));
                da.clearValue().depthStencil().depth(st.pass.clearDepthValue()).stencil(0);
                nativeFrees.add(da::free);
                ri.pDepthAttachment(da);
                if (dr.imported) patches.add(new long[]{da.address() + VkRenderingAttachmentInfo.IMAGEVIEW, dr.id, 1});
                if (DynRendering.hasStencil(dr.format)) { // the class rule of DynRendering: same view, the depth attachment's ops
                    VkRenderingAttachmentInfo sa = VkRenderingAttachmentInfo.calloc().sType$Default().imageView(da.imageView())
                            .imageLayout(depth.access().layout).resolveMode(0).loadOp(da.loadOp()).storeOp(da.storeOp());
                    nativeFrees.add(sa::free);
                    ri.pStencilAttachment(sa);
                    if (dr.imported) patches.add(new long[]{sa.address() + VkRenderingAttachmentInfo.IMAGEVIEW, dr.id, 1});
                }
            }
            long extentAddr = ri.address() + VkRenderingInfo.RENDERAREA + VkRect2D.EXTENT;
            if (resume) {
                p.resume = ri;
                p.resumeExtentAddr = extentAddr;
            } else {
                p.ri = ri;
                p.extentAddr = extentAddr;
            }
        }
        p.viewport = VkViewport.calloc(1);
        p.viewport.get(0).x(0).y(0).width(p.width).height(p.height).minDepth(0).maxDepth(1);
        p.scissor = VkRect2D.calloc(1);
        p.scissor.get(0).extent().set(p.width, p.height);
        VkViewport.Buffer vp = p.viewport;
        VkRect2D.Buffer sc = p.scissor;
        nativeFrees.add(vp::free);
        nativeFrees.add(sc::free);
    }

    /**
     * STORE for attachments the pass writes; NONE (core 1.3 / VK_KHR_dynamic_rendering) for read-only ones (DEPTH_TEST):
     * a STORE is a write at the end of the scope, which the plan (a read) does not order, and costs bandwidth for nothing.
     */
    static int storeOp(Access a) {
        return a.writes ? VK_ATTACHMENT_STORE_OP_STORE : VK13.VK_ATTACHMENT_STORE_OP_NONE;
    }

    // ------------------------------------------------------------------------------------------------ per-frame binding

    /** an imported image for this frame (its view must stay valid until the frame is done); no graph-owned state */
    public void bindImport(Resource r, long image, long view, int width, int height) {
        bindImport(r, image, view, width, height, null);
    }

    /**
     * An imported image for this frame. With {@code state} its layout is graph-owned: the frame starts with a fix-up barrier
     * when the state differs from what the plan assumes, and ends with the state set to the plan's exit state.
     */
    public void bindImport(Resource r, long image, long view, int width, int height, ImageState state) {
        if (!r.imported || r.history()) throw new IllegalArgumentException(r.name + " is not an imported image");
        // the prologue / foreign fix-ups transition level 0 only: an import with a mip chain has no graph-owned layout
        if (state != null && r.mips > 1) throw new IllegalArgumentException(r.name + ": an import with " + r.mips + " mip levels cannot have a graph-owned state");
        if (r.id >= imgs.length) throw new IllegalStateException("bindImport before build");
        Img im = imgs[r.id];
        if (im == null) imgs[r.id] = im = new Img();
        // a view no step samples or binds as storage is never in the heap: no walk (the swapchain view rotates every frame)
        if (im.view != view && im.view != 0 && heapBound[r.id]) heap.forget(im.view);
        im.image = image;
        im.view = view;
        im.format = r.format;
        im.aspect = aspect(r.format);
        im.width = width;
        im.height = height;
        states[r.id] = state;
    }

    /** an imported buffer for this frame */
    public void bindBuffer(Resource r, long buffer) {
        if (!r.imported || r.image()) throw new IllegalArgumentException(r.name + " is not an imported buffer");
        bufs[r.id] = buffer;
    }

    public Img image(Resource r) {
        return r.id < imgs.length ? imgs[r.id] : null;
    }

    public long buffer(Resource r) {
        return r.id < bufs.length ? bufs[r.id] : 0;
    }

    // ------------------------------------------------------------------------------------------------ record

    /** Records the whole plan (immediate passes without a body are opened and closed empty). Outside any rendering scope. */
    public void record(VkCommandBuffer cb, int frameSlot) {
        if (graph != null && graph.asyncSteps > 0) throw new IllegalStateException("an async plan records with recordAsync + begin/advance");
        begin(cb, frameSlot, 0L);
        while (advance() != null) {
            // nothing to fill offline
        }
    }

    /**
     * Async plans only: records the async steps and the async-end barriers into {@code acb} (the async queue's command
     * buffer for this frame), before {@link #begin} of the same frame; submit it first and make the graphics submit wait at
     * {@link CompiledGraph#asyncWaitStages}. Async steps get no timestamps yet (the service's ranges are per graphics slot).
     */
    public void recordAsync(VkCommandBuffer acb, int frameSlot, long skipMask) {
        if (graph.asyncSteps == 0) return;
        prepareFrame(acb, frameSlot);
        for (int i = 0; i < graph.asyncSteps; i++) step(acb, graph.steps.get(i), skipMask, false);
        if (preAsyncFinal.dep != null) barrier(acb, preAsyncFinal.dep);
    }

    /**
     * Frame API addition: every executor's next frame treats its histories as invalid (one frame, like the first
     * frame after a build). Any thread; the test converge switch (debug.VulkrowTestHooks.converge) and a camera cut may call it.
     */
    public static void dropAllHistories() {
        DROP_GEN++;
    }

    /** binds this frame's history versions and patches imported handles into the prebuilt structs (once per frame) */
    private void prepareFrame(VkCommandBuffer first, int frameSlot) {
        if (prepared) return;
        prepared = true;
        long dg = DROP_GEN;
        droppedThisFrame = dg != seenDropGen;
        seenDropGen = dg;
        this.slot = Math.floorMod(frameSlot, framesInFlight);
        heap.beginFrame(slot);
        heap.beginFrameWide(slot);
        if (heap instanceof ResourceHeap.Bindless b) b.invalidateBinding();
        ctx.frameSlot = slot;
        int k = (int) (frameCounter & 1); // "current" alternates between the two physical images
        for (int r = 0; r < hist.length; r++) {
            Img[] pair = hist[r];
            if (pair == null) continue;
            Resource cur = graph.resources.get(r);
            imgs[r] = pair[k];
            imgs[cur.prev().id] = pair[k ^ 1];
        }
        for (int i = 0; i < patchCount; i++) {
            Img im = imgs[patchRes[i]];
            memPutLong(patchAddr[i], patchView[i] ? im.view : im.image);
        }
    }

    /**
     * Frame start on the graphics command buffer: binds history versions, patches imported handles, records the prologue
     * (history init after a build, fix-ups of imports found elsewhere). {@code frameSlot}'s earlier submission is finished.
     */
    public void begin(VkCommandBuffer cb, int frameSlot, long skipMask) {
        if (graph == null) throw new IllegalStateException("no graph built");
        if (open != null) throw new IllegalStateException("previous frame still has an open immediate pass " + open.pass.name);
        this.cb = cb;
        this.skipMask = skipMask;
        prepareFrame(cb, frameSlot);
        if (historyInitPending) initHistory(cb); // graphics queue (clears + read layouts); the compiler keeps history off async
        ts.beginFrame(cb, slot);
        ctx.cb = cb;
        prologue(cb);
        cursor = graph.asyncSteps;
        end = graph.steps.size();
    }

    /**
     * Frame API addition: ORs {@code groups} into this frame's runtime skip mask (the one {@link #begin}
     * set; default 0 = nothing skipped). Steps already recorded are unaffected; a later step of the frame whose skip group bit
     * is set records its barriers only, exactly as if the bit had been in the begin mask (the compiler's skip rules make every
     * mask valid). For a pass body that learns while recording that later passes of the same frame have nothing to do (cached
     * shadow cascades). The next {@link #begin} resets it.
     */
    public void skip(long groups) {
        skipMask |= groups;
    }

    /** this frame's runtime skip mask (the begin mask plus every {@link #skip} so far) */
    public long skipMask() {
        return skipMask;
    }

    /**
     * Records steps until an IMMEDIATE pass without a body is open (returned: the foreign recorder fills it, then calls
     * advance again) or the frame's steps are done (null; the final barriers are recorded and imported states updated).
     */
    public Pass advance() {
        closeOpen();
        while (cursor < end) {
            CompiledGraph.Step st = graph.steps.get(cursor);
            if (CompiledGraph.segment(st) && !CompiledGraph.skippedAt(st, skipMask)) {
                Pre p = pre[st.index];
                if (p.dep != null) barrier(cb, p.dep);
                ts.begin(p.scope);
                ctx.step = st;
                open = st;
                heap.invalidateBinding(); // foreign draws since the last step; a bind in the open segment rebinds
                publishImmediateStates(st);
                if (st.pass.isSpan()) {
                    // no scope opens; the foreign recorder resumes its own (it owns it from the start)
                    scopeHandedOff = true;
                    ctx.immediateOpen = false;
                    statSpans++;
                } else {
                    openScope(cb, p, false);
                    ctx.immediateOpen = true;
                    scopeHandedOff = false;
                }
                return st.pass;
            }
            step(cb, st, skipMask, true);
            cursor++;
        }
        if (preFinal.dep != null) barrier(cb, preFinal.dep);
        for (int id : importedImages) {
            ImageState s = states[id];
            if (s != null) {
                Resource r = graph.resources.get(id);
                s.set(graph.exitLayout(r), graph.exitStages(r), graph.exitAccess(r));
            }
        }
        framesSinceBuild++;
        frameCounter++;
        statFrames++;
        prepared = false;
        ctx.step = null;
        return null;
    }

    private void closeOpen() {
        if (open == null) return;
        closeScope(cb, open);
        foreignFixups(cb, open);
        open = null;
        cursor++;
    }

    /**
     * like {@link #advance}, but the next segment opened is {@code target} (null: run to the end of the
     * frame). Segments before it that the frame never reached, and the passes of their slots, are PASSED OVER: their barriers
     * are recorded, their bodies are not (the runtime-skip rule, so one compiled plan serves every reached-slot pattern;
     * a menu frame never runs a world pass body at frame end). A passed-over non-segment pass must be skippable (declared with
     * a skip group: the compiler's skip rules then keep the plan valid without it); a passed-over segment's imports are
     * left in its declared state. The open segment (if any) is closed first, as {@link #advance} does; no rendering scope may
     * be open. Allocation free. Returns {@code target}, or null at the end of the frame.
     */
    public Pass advanceTo(Pass target) {
        // validated before anything is recorded or the cursor moves (a refused call leaves the frame as it was)
        int t = target == null ? end : graph.indexOf(target, open != null ? cursor + 1 : cursor);
        if (t < 0) throw new IllegalStateException("advanceTo: " + target + " is not ahead in the plan (culled or already passed)");
        if (target != null && !CompiledGraph.segment(graph.steps.get(t)))
            throw new IllegalStateException("advanceTo: " + target + " is not a segment (an IMMEDIATE pass without a body)");
        closeOpen();
        int over = graph.passOverEnd(cursor, t);
        while (cursor < over) passOver(graph.steps.get(cursor++));
        Pass p = advance();
        if (p != target) throw new IllegalStateException("advanceTo: reached " + p + " instead of " + target);
        return p;
    }

    private void passOver(CompiledGraph.Step st) {
        boolean seg = CompiledGraph.segment(st);
        if (!seg && st.pass.skipGroup() < 0)
            throw new IllegalStateException("advanceTo: cannot pass over " + st.pass.name + " (not skippable: declare it with a skip group)");
        Pre p = pre[st.index];
        if (p.dep != null) barrier(cb, p.dep);
        if (seg) publishImmediateStates(st);
        statPassedOver++;
    }

    /** the context of the open immediate pass (null when none is open) */
    public PassContext openContext() {
        return open != null ? ctx : null;
    }

    private void step(VkCommandBuffer cb, CompiledGraph.Step st, long skipMask, boolean timed) {
        Pre p = pre[st.index];
        if (p.dep != null) barrier(cb, p.dep);
        if (CompiledGraph.skippedAt(st, skipMask)) {
            statSkippedSteps++;
            return;
        }
        if (timed) ts.begin(p.scope);
        ctx.cb = cb;
        ctx.step = st;
        // each pass body binds the heap's set 0 again (once per bind point, then cached within the pass). The
        // command buffer is shared with recorders the heap cannot see: the main frame's foreign draws between the slots
        // (VulkanMod's pipelines, api-4 draws such as BloomSource, VulkanMod's compute culls), ext@ bodies, contributor bodies
        // that bind their own layouts (ShadowRaster, LOD casters), another executor on the same buffer. Any of them leaves an
        // incompatible set 0 bound, and a cache that lives for the whole command buffer then skipped the bind: in game the first
        // plan with NAV_SKY + the water composite drew with the api-4 bloom layout's set 0 (VUID-vkCmdDraw-None-08600, then a
        // lavapipe SIGSEGV). One vkCmdBindDescriptorSets per heap pass and bind point is the whole cost.
        heap.invalidateBinding();
        if (p.ri != null) {
            openScope(cb, p, false);
            if (st.pass.body() != null) st.pass.body().record(ctx);
            DynRendering.end(cb);
        } else if (p.copy != null) {
            Img src = imgs[p.copySrc], dst = imgs[p.copyDst];
            VkImageCopy.Buffer c = p.copy;
            long ext = c.address() + VkImageCopy.EXTENT;
            memPutInt(ext + VkExtent3D.WIDTH, Math.min(src.width, dst.width));
            memPutInt(ext + VkExtent3D.HEIGHT, Math.min(src.height, dst.height));
            vkCmdCopyImage(cb, src.image, p.copySrcLayout, dst.image, p.copyDstLayout, c);
        } else if (st.pass.body() != null) {
            st.pass.body().record(ctx);
        }
        if (timed) ts.end(p.scope);
        ctx.cb = this.cb;
        // an EXTENSION body may move tracked imports through their ImageStates (deferred.ShadowFrame's G-buffer words to
        // SHADER_READ_ONLY at ext@AFTER_ENTITIES); the plan's next barriers assume its own layouts: one fix-up barrier when they differ
        // (nortMainReplay "ext@AFTER_ENTITIES moves the G-buffer words": 3 x VUID-VkImageMemoryBarrier2-oldLayout-01197 per frame without)
        if (st.pass.kind == Pass.Kind.EXTENSION && immLayout[st.index] != null) foreignFixups(cb, st);
    }

    private void openScope(VkCommandBuffer cb, Pre p, boolean resume) {
        int w = p.width, h = p.height;
        if (p.extentRes >= 0) {
            Img im = imgs[p.extentRes];
            w = im.width;
            h = im.height;
            long ea = resume ? p.resumeExtentAddr : p.extentAddr;
            memPutInt(ea + VkExtent2D.WIDTH, w);
            memPutInt(ea + VkExtent2D.HEIGHT, h);
            long vp = p.viewport.address();
            memPutFloat(vp + VkViewport.WIDTH, w);
            memPutFloat(vp + VkViewport.HEIGHT, h);
            long sc = p.scissor.address() + VkRect2D.EXTENT;
            memPutInt(sc + VkExtent2D.WIDTH, w);
            memPutInt(sc + VkExtent2D.HEIGHT, h);
        }
        FrameCounters.pass(FrameCounters.NAV);
        DynRendering.begin(cb, resume ? p.resume : p.ri);
        vkCmdSetViewport(cb, 0, p.viewport);
        vkCmdSetScissor(cb, 0, p.scissor);
        ctx.rasterWidth = w;
        ctx.rasterHeight = h;
    }

    private void closeScope(VkCommandBuffer cb, CompiledGraph.Step st) {
        if (!scopeHandedOff) DynRendering.end(cb); // a handed-off scope was ended by its foreign owner
        scopeHandedOff = false;
        ts.end(pre[st.index].scope);
        ctx.immediateOpen = false;
    }

    /**
     * the open IMMEDIATE scope now belongs to the foreign recorder (VulkanMod's main pass): it draws into it, may
     * end it and open its own scopes (mod render targets, the render-scale world set) and resume it, and MUST have ended
     * whatever scope it has open before the next {@link #advance}. Whatever it does to the pass's declared images is
     * tracked through their ImageStates and fixed up at the close ({@link #statForeignFixups}).
     */
    public void handOffScope() {
        if (open == null || !ctx.immediateOpen) throw new IllegalStateException("handOffScope without an open immediate scope");
        scopeHandedOff = true;
        ctx.immediateOpen = false; // breakScope is the owner's business now
        statHandOffs++;
    }

    /**
     * drops the frame being recorded without recording anything (its command buffer was reset or abandoned:
     * swapchain recreate, an exception before the submit). Imported states are left as their trackers say.
     */
    public void abandon() {
        open = null;
        prepared = false;
        scopeHandedOff = false;
        ctx.immediateOpen = false;
        ctx.step = null;
    }

    /** true while an IMMEDIATE pass is open (between the advance that opened it and the next one) */
    public boolean immediateOpen() {
        return open != null;
    }

    private void publishImmediateStates(CompiledGraph.Step st) {
        int[] l = immLayout[st.index];
        long[] sg = immStages[st.index], ac = immAccess[st.index];
        for (int i = 0; i < importedImages.length; i++) {
            ImageState s = states[importedImages[i]];
            if (s != null) s.set(l[i], sg[i], ac[i]);
        }
    }

    /** every import a foreign recorder left elsewhere goes back to what the plan says follows the immediate pass */
    private void foreignFixups(VkCommandBuffer cb, CompiledGraph.Step st) {
        int[] l = immLayout[st.index];
        long[] sg = immStages[st.index], ac = immAccess[st.index];
        long base = fixupImages.address();
        int k = 0;
        for (int i = 0; i < importedImages.length; i++) {
            int id = importedImages[i];
            ImageState s = states[id];
            if (s == null) continue;
            // an import the plan has not used yet at this segment (declared UNDEFINED: its next use discards it,
            // e.g. ui.color / ui.depth before the UI split) needs no fix-up; a barrier TO UNDEFINED is invalid (VUID-01198)
            if (l[i] == VK_IMAGE_LAYOUT_UNDEFINED) continue;
            if (s.layout == l[i] && (s.stages == 0 || SyncMasks.coversStages(sg[i], s.stages)) && (s.access == 0 || SyncMasks.coversAccess(ac[i], s.access)))
                continue;
            Resource r = graph.resources.get(id);
            long a = base + (long) k * VkImageMemoryBarrier2.SIZEOF;
            memPutLong(a + VkImageMemoryBarrier2.SRCSTAGEMASK, s.stages != 0 ? s.stages : VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT);
            memPutLong(a + VkImageMemoryBarrier2.SRCACCESSMASK, s.access);
            memPutLong(a + VkImageMemoryBarrier2.DSTSTAGEMASK, sg[i] != 0 ? sg[i] : VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT);
            memPutLong(a + VkImageMemoryBarrier2.DSTACCESSMASK, sg[i] != 0 ? (ac[i] | readAccessOf(l[i])) : VK13.VK_ACCESS_2_MEMORY_READ_BIT | VK13.VK_ACCESS_2_MEMORY_WRITE_BIT);
            memPutInt(a + VkImageMemoryBarrier2.OLDLAYOUT, s.layout);
            memPutInt(a + VkImageMemoryBarrier2.NEWLAYOUT, l[i]);
            memPutLong(a + VkImageMemoryBarrier2.IMAGE, imgs[id].image);
            memPutInt(a + VkImageMemoryBarrier2.SUBRESOURCERANGE + VkImageSubresourceRange.ASPECTMASK, aspect(r.format));
            s.set(l[i], sg[i], ac[i]);
            k++;
        }
        if (k == 0) return;
        memPutInt(fixupDep.address() + VkDependencyInfo.IMAGEMEMORYBARRIERCOUNT, k);
        barrier(cb, fixupDep);
        statForeignFixups += k;
    }

    /** the read access an image in {@code layout} is used with (destination side of a fix-up) */
    private static long readAccessOf(int layout) {
        return switch (layout) {
            case VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL -> VK13.VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT;
            case VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL -> VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT;
            case VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL -> VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT;
            case VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL -> VK13.VK_ACCESS_2_TRANSFER_READ_BIT;
            default -> 0;
        };
    }

    /** synchronization2 is the baseline (core 1.3 entry point; the Vulkan 1.0 path is gone) */
    private static void barrier(VkCommandBuffer cb, VkDependencyInfo dep) {
        VK13.vkCmdPipelineBarrier2(cb, dep);
    }

    /** imports bound with a state that is not what the plan assumes: one barrier brings them there (rare, counted) */
    private void prologue(VkCommandBuffer cb) {
        int k = 0;
        long base = prologueImages.address();
        for (int id : importedImages) {
            ImageState s = states[id];
            if (s == null) continue;
            Resource r = graph.resources.get(id);
            if (s.matches(r)) continue;
            // an import declared to start UNDEFINED is discarded by its first use (whose barrier waits for the
            // declared init stages); a barrier TO UNDEFINED is invalid (VUID-VkImageMemoryBarrier2-newLayout-01198)
            if (r.initLayout() == VK_IMAGE_LAYOUT_UNDEFINED) continue;
            long a = base + (long) k * VkImageMemoryBarrier2.SIZEOF;
            boolean known = r.initStages() != 0;
            memPutLong(a + VkImageMemoryBarrier2.SRCSTAGEMASK, s.stages != 0 ? s.stages : VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT);
            memPutLong(a + VkImageMemoryBarrier2.SRCACCESSMASK, s.access);
            memPutLong(a + VkImageMemoryBarrier2.DSTSTAGEMASK, known ? r.initStages() : VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT);
            memPutLong(a + VkImageMemoryBarrier2.DSTACCESSMASK, known ? 0 : VK13.VK_ACCESS_2_MEMORY_READ_BIT | VK13.VK_ACCESS_2_MEMORY_WRITE_BIT);
            memPutInt(a + VkImageMemoryBarrier2.OLDLAYOUT, s.layout);
            memPutInt(a + VkImageMemoryBarrier2.NEWLAYOUT, r.initLayout());
            memPutLong(a + VkImageMemoryBarrier2.IMAGE, imgs[id].image);
            memPutInt(a + VkImageMemoryBarrier2.SUBRESOURCERANGE + VkImageSubresourceRange.ASPECTMASK, aspect(r.format));
            s.set(r.initLayout(), 0, 0);
            k++;
        }
        if (k == 0) return;
        memPutInt(prologue.dep.address() + VkDependencyInfo.IMAGEMEMORYBARRIERCOUNT, k);
        barrier(cb, prologue.dep);
        statFixups += k;
    }

    /** once after a build: both versions of every history image cleared to zero and put in the rest layout */
    private void initHistory(VkCommandBuffer cb) {
        historyInitPending = false;
        try (MemoryStack s = MemoryStack.stackPush()) {
            for (int r = 0; r < hist.length; r++) {
                if (hist[r] == null || !histFresh[r]) continue; // carried-over pairs keep their contents
                histOf[r].inited = true;
                Resource res = graph.resources.get(r);
                for (Img im : hist[r]) {
                    oneBarrier(s, cb, im, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 0, 0, VK13.VK_PIPELINE_STAGE_2_CLEAR_BIT,
                            VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT);
                    VkImageSubresourceRange.Buffer range = VkImageSubresourceRange.calloc(1, s).aspectMask(im.aspect).levelCount(1).layerCount(1);
                    if (Resource.isDepth(im.format))
                        vkCmdClearDepthStencilImage(cb, im.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VkClearDepthStencilValue.calloc(s), range);
                    else vkCmdClearColorImage(cb, im.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VkClearColorValue.calloc(s), range);
                    oneBarrier(s, cb, im, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, res.initLayout(), VK13.VK_PIPELINE_STAGE_2_CLEAR_BIT,
                            VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT, VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
                            VK13.VK_ACCESS_2_MEMORY_READ_BIT | VK13.VK_ACCESS_2_MEMORY_WRITE_BIT);
                }
            }
        }
    }

    private static void oneBarrier(MemoryStack s, VkCommandBuffer cb, Img im, int oldL, int newL, long srcS, long srcA, long dstS, long dstA) {
        VkImageMemoryBarrier2.Buffer ib = VkImageMemoryBarrier2.calloc(1, s);
        ib.get(0).sType$Default().srcStageMask(srcS).srcAccessMask(srcA).dstStageMask(dstS).dstAccessMask(dstA).oldLayout(oldL).newLayout(newL)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).image(im.image)
                .subresourceRange(r -> r.aspectMask(im.aspect).levelCount(1).layerCount(1));
        barrier(cb, VkDependencyInfo.calloc(s).sType$Default().pImageMemoryBarriers(ib));
    }

    // ------------------------------------------------------------------------------------------------ timing

    /** Per-step GPU ns of the last completed frame that recorded the step (-1 unknown). Allocates (logs only). */
    public long[] passNanos(int frameSlot) {
        long[] out = new long[graph.steps.size()];
        for (int i = 0; i < out.length; i++) out[i] = ts.gpuNanos(pre[i].scope);
        return out;
    }

    /** offline harnesses: the submission of {@code frameSlot} has been waited for, read its results now */
    public long[] passNanosAfterWait(int frameSlot) {
        ts.collectNow(frameSlot);
        return passNanos(frameSlot);
    }

    /** one log line per pass: "[vulkrow-nav-pass] <pass> gpu_us=<n>" (compare by pass name) */
    public String timingLine(int frameSlot) {
        long[] ns = passNanos(frameSlot);
        StringBuilder b = new StringBuilder("[vulkrow-nav-pass]");
        long sum = 0;
        for (int i = 0; i < ns.length; i++) {
            b.append(' ').append(graph.steps.get(i).pass.name).append("=").append(ns[i] < 0 ? "?" : String.format(java.util.Locale.ROOT, "%.1f", ns[i] / 1000.0)).append("us");
            if (ns[i] > 0) sum += ns[i];
        }
        return b.append(" total=").append(String.format(java.util.Locale.ROOT, "%.1f", sum / 1000.0)).append("us").toString();
    }

    @Override
    public void close() {
        releaseTransients();
        for (HistPair hp : histPairs) freeHistory(hp);
        histPairs.clear();
        if (ownTs) ts.close();
        MemoryUtil.memFree(ctx.push);
        ctx.free();
        ResourceHeap h = heap;
        dev.deferFree(h::close);
    }

    /** what a pass body gets while it records (IMMEDIATE and EXTENSION passes get the same context) */
    public static final class PassContext {
        public final GraphExecutor exec;
        public VkCommandBuffer cb;
        public CompiledGraph.Step step;
        public int frameSlot, rasterWidth, rasterHeight;
        public final ByteBuffer push = MemoryUtil.memCalloc(ResourceHeap.PUSH_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        boolean immediateOpen;
        private final VkImageMemoryBarrier2.Buffer breakImage = VkImageMemoryBarrier2.calloc(1);
        private final VkMemoryBarrier2.Buffer breakMemory = VkMemoryBarrier2.calloc(1);
        private final VkDependencyInfo breakDep = VkDependencyInfo.calloc().sType$Default();

        PassContext(GraphExecutor e) {
            this.exec = e;
            breakImage.get(0).sType$Default().srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .subresourceRange(r -> r.levelCount(1).layerCount(1));
            // the scope's attachments: writes before the break ordered and visible to the reopened scope's LOAD and writes
            // (two rendering instances, no implicit dependency between them)
            long att = VK13.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT | VK13.VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT
                    | VK13.VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT;
            breakMemory.get(0).sType$Default().srcStageMask(att)
                    .srcAccessMask(VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT | VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT).dstStageMask(att)
                    .dstAccessMask(VK13.VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT | VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT
                            | VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
            breakDep.pImageMemoryBarriers(breakImage).pMemoryBarriers(breakMemory);
        }

        public Img image(Resource r) {
            return exec.imgs[r.id];
        }

        public long buffer(Resource r) {
            return exec.bufs[r.id];
        }

        /** false on the first frame after a build: {@code name@prev} holds the cleared image, not a real frame */
        public boolean historyValid() {
            if (exec.droppedThisFrame) return false; // dropAllHistories
            return exec.framesSinceBuild > 0 || exec.histSurvived;
        }

        /** {@code r} (a history or its prev) holds a real earlier frame: false on the first frame after the plan created its pair */
        public boolean historyValid(Resource r) {
            Resource cur = r.isPrev() ? r.current() : r;
            if (exec.droppedThisFrame) return false; // dropAllHistories
            return exec.framesSinceBuild > 0 || cur.id < exec.histFresh.length && !exec.histFresh[cur.id];
        }

        /** the descriptor form of {@code r} as this step uses it (its layout) */
        public ResourceHeap.Img use(Resource r) {
            List<Pass.Use> us = step.pass.uses();
            for (int i = 0, n = us.size(); i < n; i++) { // indexed: no iterator per call
                Pass.Use u = us.get(i);
                if (u.resource() != r) continue;
                long v = exec.imgs[r.id].view;
                int l = u.access().layout;
                // the same (view, layout) every frame hands back the same immutable record: no allocation in the
                // steady state (direct-mapped by a hash; a collision only costs one new record)
                // 4-way linear probe (direct mapping thrashed: ~30 (view, layout) pairs of a frame collide in 256
                // slots with ~80 % odds, a pair used alternately then allocated its record every frame)
                int k = (int) ((v * 0x9E3779B97F4A7C15L + l * 0xC2B2AE3D27D4EB4FL) >>> (64 - USE_CACHE_BITS)), empty = -1;
                for (int j = 0; j < 4; j++) {
                    int at = (k + j) & (USE_CACHE_SIZE - 1);
                    ResourceHeap.Img c = useCache[at];
                    if (c == null) {
                        if (empty < 0) empty = at;
                    } else if (c.view() == v && c.layout() == l) return c;
                }
                return useCache[empty >= 0 ? empty : k] = new ResourceHeap.Img(v, l);
            }
            throw new IllegalArgumentException(step.pass.name + " does not use " + r.name);
        }

        private static final int USE_CACHE_BITS = 10, USE_CACHE_SIZE = 1 << USE_CACHE_BITS;
        private final ResourceHeap.Img[] useCache = new ResourceHeap.Img[USE_CACHE_SIZE];

        /** binds the step's images and fills push bytes 0..15; the caller writes the rest of {@link #push} and pushes */
        public void bind(int bindPoint, ResourceHeap.Img[] sampled, ResourceHeap.Img[] storage) {
            exec.heap.bind(cb, bindPoint, frameSlot, sampled, storage, push);
        }

        public void pushConstants(int bytes) {
            push.position(0).limit(bytes);
            vkCmdPushConstants(cb, exec.heap.pipelineLayout(), ResourceHeap.PUSH_STAGES, 0, push);
            push.clear();
        }

        /**
         * Frame API addition (proposed): binds one WIDE set ({@link WideBinding}) for a pipeline from
         * {@link NavPipelines#computeWide}; the push block is the pass's own from byte 0. The next {@link #bind} re-binds the heap.
         */
        public void bindWide(int bindPoint, ResourceHeap.Img[] sampled, ResourceHeap.Img[] usampled, ResourceHeap.Img[] storage, long[] buffers, long ubo) {
            exec.heap.wide().bind(cb, bindPoint, frameSlot, sampled, usampled, storage, buffers, ubo);
            exec.heap.invalidateBinding();
        }

        public void pushConstantsWide(int bytes) {
            push.position(0).limit(bytes);
            vkCmdPushConstants(cb, exec.heap.wide().pipelineLayout(), ResourceHeap.PUSH_STAGES, 0, push);
            push.clear();
        }

        /**
         * The one sanctioned scope break: inside an open IMMEDIATE pass, an image the pass
         * did not declare is about to be sampled. Ends the scope, records one barrier that moves {@code image} from its
         * tracked state to {@code want}, updates the state, and reopens the scope with LOAD on every attachment. Counted in
         * {@link GraphExecutor#statScopeBreaks}. No allocation.
         */
        public void breakScope(ImageState state, long image, int format, Access want) {
            if (!immediateOpen) throw new IllegalStateException("breakScope outside an open immediate pass");
            Pre p = exec.pre[step.index];
            for (int id : p.attachRes)
                if (exec.imgs[id].image == image) throw new IllegalStateException(step.pass.name + ": sampling its own attachment (feedback) is not a scope break");
            DynRendering.end(cb);
            long a = breakImage.address();
            memPutLong(a + VkImageMemoryBarrier2.SRCSTAGEMASK, state.stages != 0 ? state.stages : VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT);
            memPutLong(a + VkImageMemoryBarrier2.SRCACCESSMASK, state.access);
            memPutLong(a + VkImageMemoryBarrier2.DSTSTAGEMASK, want.stages);
            memPutLong(a + VkImageMemoryBarrier2.DSTACCESSMASK, want.access);
            memPutInt(a + VkImageMemoryBarrier2.OLDLAYOUT, state.layout);
            memPutInt(a + VkImageMemoryBarrier2.NEWLAYOUT, want.layout);
            memPutLong(a + VkImageMemoryBarrier2.IMAGE, image);
            memPutInt(a + VkImageMemoryBarrier2.SUBRESOURCERANGE + VkImageSubresourceRange.ASPECTMASK, aspect(format));
            barrier(cb, breakDep);
            state.set(want.layout, want.stages, 0);
            exec.openScope(cb, p, true);
            exec.statScopeBreaks++;
        }

        void free() {
            breakImage.free();
            breakMemory.free();
            breakDep.free();
        }
    }
}
