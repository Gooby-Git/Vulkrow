package dev.elemore.vulkrow.gpu.pipe;

import dev.elemore.vulkrow.frame.vk.NavDevice;
import dev.elemore.vulkrow.perf.PipelineStats;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.lwjgl.vulkan.VK10.*;

/**
 * the one place Vulkrow creates pipelines, one instance per VkDevice.
 * <ul>
 *   <li>Creation from a {@link PipelineKey}: compute, or graphics against dynamic-rendering formats; with
 *       VK_EXT_graphics_pipeline_library a graphics pipeline is FAST-LINKED from four library parts (each part cached by its
 *       {@link PipelineKey#libraryPart} key, so parts are shared between pipelines), else monolithic.</li>
 *   <li>One VkPipelineCache for every creator, loaded from / saved to one {@link PipelineCacheFile} (versioned by GPU,
 *       driverUUID, pipelineCacheUUID and the Vulkrow jar hash; a corrupt or foreign file is dropped with one line).</li>
 *   <li>Pipelines are reference counted per key: {@link #acquire} / {@link #release}. A creator holding a key keeps the
 *       pipeline; the last release destroys it (deferred through the device's frame-safe free). Parts likewise.</li>
 *   <li>Counters: creations (monolithic / linked / parts), in-memory hits, DRIVER cache hits (VK 1.3 creation feedback:
 *       APPLICATION_PIPELINE_CACHE_HIT), creations while a frame records (the gate: 0 after the loading screen); every
 *       creation also reports to {@link PipelineStats} (slow-frame attribution, memStats line).</li>
 *   <li>Prewarm: {@link #workerCache} gives a worker its own VkPipelineCache (no lock contention in the driver);
 *       {@link #mergeWorkerCaches} folds them into the main one.</li>
 * </ul>
 * Thread safety: acquire / release from any thread (prewarm workers, render thread).
 */
public final class PipelineService {
    private static final Map<Long, PipelineService> BY_DEVICE = new HashMap<>();

    /**
     * the service of {@code nav}'s VkDevice, created on first use with the cache file in {@code cacheDir} (null: no file);
     * later callers share it (their {@code cacheDir} is ignored). Pair every call with {@link #close(NavDevice)}.
     */
    public static synchronized PipelineService open(NavDevice nav, Path cacheDir) {
        long k = nav.device.address();
        PipelineService s = BY_DEVICE.get(k);
        if (s == null) BY_DEVICE.put(k, s = new PipelineService(nav, cacheDir, PipelineCacheFile.currentBuild()));
        s.users++;
        return s;
    }

    /** the open service of a device, or null */
    public static synchronized PipelineService of(VkDevice device) {
        return BY_DEVICE.get(device.address());
    }

    private final NavDevice nav;
    private final VkDevice device;
    private final long cache;
    private final Path file;
    private final PipelineCacheFile.Identity identity;
    public final String cacheStatus;
    /** counters: driver blob bytes loaded from the cache file at open, written by the last {@link #save} (-1: not written) */
    public final long loadedBytes;
    public volatile long savedBytes = -1;
    private int users;
    private boolean closed;

    private static final class Entry {
        final long handle;
        final PipelineKey[] parts; // library parts this linked pipeline holds (null: monolithic / compute / a part itself)
        int refs;

        Entry(long handle, PipelineKey[] parts) {
            this.handle = handle;
            this.parts = parts;
        }
    }

    private final ConcurrentHashMap<PipelineKey, Entry> pipelines = new ConcurrentHashMap<>(), parts = new ConcurrentHashMap<>();
    private final Object refLock = new Object();
    /**
     * creations INTO the main cache hold the read lock (vkCreate*Pipelines synchronizes a cache internally), a merge into it the write
     * lock: the Blaze3D creator (render thread), its pre-warm worker and the nav creators share one cache
     */
    /** VK 1.3 creation feedback can be chained (driver cache hit counter); false on a VK 1.2 device without the extension */
    private final boolean feedbackChain;
    private final java.util.concurrent.locks.ReentrantReadWriteLock mainCacheLock = new java.util.concurrent.locks.ReentrantReadWriteLock();

    public final AtomicLong created = new AtomicLong(), monolithic = new AtomicLong(), linked = new AtomicLong(), libraries = new AtomicLong(),
            hits = new AtomicLong(), driverCacheHits = new AtomicLong(), inFrame = new AtomicLong(), createNs = new AtomicLong(),
            prewarmCreated = new AtomicLong();

    PipelineService(NavDevice nav, Path cacheDir, String build) {
        this.nav = nav;
        this.device = nav.device;
        this.feedbackChain = device.getCapabilities().Vulkan13 || device.getCapabilities().VK_EXT_pipeline_creation_feedback;
        this.identity = new PipelineCacheFile.Identity(nav.vendorId, nav.deviceId, nav.driverUuid, nav.pipelineCacheUuid, build);
        this.file = cacheDir == null ? null : cacheDir.resolve("pipelines-" + identity.fileTag() + ".bin");
        PipelineCacheFile.Loaded l = file == null ? new PipelineCacheFile.Loaded(null, "no file (not persisted)") : PipelineCacheFile.read(file, identity);
        this.cacheStatus = l.status();
        this.loadedBytes = l.payload() == null ? 0 : l.payload().length;
        this.cache = createCache(l.payload());
    }

    public long cache() {
        return cache;
    }

    public Path file() {
        return file;
    }

    /** a fresh, empty VkPipelineCache for one prewarm worker; give it back through {@link #mergeWorkerCaches} */
    public long workerCache() {
        return createCache(null);
    }

    /** merges worker caches into the main one and destroys them */
    public void mergeWorkerCaches(long[] workers) {
        if (workers.length == 0) return;
        mainCacheLock.writeLock().lock(); // vkMergePipelineCaches: dstCache is externally synchronized (no creation into it meanwhile)
        try (MemoryStack s = MemoryStack.stackPush()) {
            NavDevice.check(vkMergePipelineCaches(device, cache, s.longs(workers)), "merge pipeline caches");
        } finally {
            mainCacheLock.writeLock().unlock();
        }
        for (long c : workers) vkDestroyPipelineCache(device, c, null);
    }

    private long createCache(byte[] data) {
        try (MemoryStack s = MemoryStack.stackPush()) {
            ByteBuffer init = null;
            if (data != null) {
                init = MemoryUtil.memAlloc(data.length);
                init.put(data).flip();
            }
            try {
                var p = s.mallocLong(1);
                NavDevice.check(vkCreatePipelineCache(device, VkPipelineCacheCreateInfo.calloc(s).sType$Default().pInitialData(init), null, p), "pipeline cache");
                return p.get(0);
            } finally {
                if (init != null) MemoryUtil.memFree(init);
            }
        }
    }

    /** the driver's current cache blob (vkGetPipelineCacheData) */
    public byte[] cacheData() {
        mainCacheLock.readLock().lock();
        try (MemoryStack s = MemoryStack.stackPush()) {
            PointerBuffer n = s.mallocPointer(1);
            n.put(0, 0);
            NavDevice.check(vkGetPipelineCacheData(device, cache, n, null), "pipeline cache size");
            long size = n.get(0);
            if (size == 0) return new byte[0];
            ByteBuffer out = MemoryUtil.memAlloc((int) size);
            try {
                n.put(0, size);
                int r = vkGetPipelineCacheData(device, cache, n, out);
                if (r != VK_SUCCESS && r != VK_INCOMPLETE) NavDevice.check(r, "pipeline cache data");
                byte[] b = new byte[(int) Math.min(size, n.get(0))];
                out.get(0, b);
                return b;
            } finally {
                MemoryUtil.memFree(out);
            }
        } finally {
            mainCacheLock.readLock().unlock();
        }
    }

    /**
     * writes the cache file; returns why not when it did not (no file, a driver blob without a valid header: lavapipe writes a
     * truncated one; that blob is not worth keeping), null when written
     */
    public String save() {
        if (file == null) return "not persisted";
        byte[] blob = cacheData();
        String why = PipelineCacheFile.driverHeaderMismatch(blob, identity);
        if (why != null) return why;
        if (!PipelineCacheFile.write(file, identity, blob)) return "not writable";
        savedBytes = blob.length;
        return null;
    }

    // ------------------------------------------------------------------------------------------------ acquire / release

    /** the pipeline of {@code key} (created into the main cache when new); one reference per call, give it back with {@link #release} */
    public long acquire(PipelineKey key) {
        return acquire(key, cache);
    }

    /** as {@link #acquire(PipelineKey)}, a new pipeline is created into {@code intoCache} (a prewarm worker's own cache) */
    public long acquire(PipelineKey key, long intoCache) {
        return acquire(key, intoCache, true);
    }

    /**
     * as {@link #acquire(PipelineKey, long)}; {@code link} false: a new graphics pipeline is MONOLITHIC even on a GPL device (the Blaze3D
     * creator until an optimised re-link exists: a fast-linked pipeline without link-time optimisation may run slower per draw). The
     * first creation of a key decides; keys of different creators differ by layout, so they never meet.
     */
    public long acquire(PipelineKey key, long intoCache, boolean link) {
        if (key.part != 0) throw new IllegalArgumentException("library parts are internal");
        synchronized (refLock) {
            if (closed) throw new IllegalStateException("pipeline service closed");
            Entry e = pipelines.get(key);
            if (e != null) {
                e.refs++;
                hits.incrementAndGet();
                return e.handle;
            }
        }
        boolean main = intoCache == cache;
        if (main) mainCacheLock.readLock().lock();
        Entry made;
        try {
            made = key.kind == PipelineKey.Kind.COMPUTE ? new Entry(createCompute(key, intoCache), null)
                    : nav.gpl && link ? linkGraphics(key, intoCache) : new Entry(createMonolithic(key, intoCache), null);
        } finally {
            if (main) mainCacheLock.readLock().unlock();
        }
        synchronized (refLock) {
            Entry prev = pipelines.putIfAbsent(key, made);
            if (prev != null) { // another thread won: keep theirs, drop ours (and the part references it took)
                prev.refs++;
                destroy(made, false);
                return prev.handle;
            }
            made.refs = 1;
            return made.handle;
        }
    }

    /** gives back one reference; the last one destroys the pipeline (frame-safe deferred free) */
    public void release(PipelineKey key) {
        synchronized (refLock) {
            if (closed) return; // the last close destroyed everything (a creator torn down after the service, e.g. at shutdown)
            Entry e = pipelines.get(key);
            if (e == null) throw new IllegalStateException("release of a key never acquired: " + key);
            if (--e.refs > 0) return;
            pipelines.remove(key);
            destroy(e, true);
        }
    }

    public int pipelineCount() {
        return pipelines.size();
    }

    public int partCount() {
        return parts.size();
    }

    /** caller holds refLock or owns {@code e} exclusively */
    private void destroy(Entry e, boolean deferred) {
        long h = e.handle;
        if (deferred) nav.deferFree(() -> vkDestroyPipeline(device, h, null));
        else vkDestroyPipeline(device, h, null);
        if (e.parts != null) for (PipelineKey p : e.parts) releasePart(p);
    }

    private long acquirePart(PipelineKey part, long intoCache) {
        synchronized (refLock) {
            Entry e = parts.get(part);
            if (e != null) {
                e.refs++;
                return e.handle;
            }
        }
        long h = createPart(part, intoCache);
        synchronized (refLock) {
            Entry prev = parts.putIfAbsent(part, new Entry(h, null));
            if (prev != null) {
                prev.refs++;
                vkDestroyPipeline(device, h, null);
                return prev.handle;
            }
            parts.get(part).refs = 1;
            return h;
        }
    }

    private void releasePart(PipelineKey part) {
        synchronized (refLock) {
            Entry e = parts.get(part);
            if (e == null || --e.refs > 0) return;
            parts.remove(part);
            long h = e.handle;
            nav.deferFree(() -> vkDestroyPipeline(device, h, null));
        }
    }

    /** the creator is done with the service; the last close saves the cache file and frees everything (deferred) */
    public void close(NavDevice via) {
        synchronized (PipelineService.class) {
            if (--users > 0) return;
            BY_DEVICE.remove(device.address());
        }
        try {
            save();
        } catch (RuntimeException ignored) {
            // a read-only folder or a lost device must not stop the shutdown
        }
        List<Long> all = new ArrayList<>();
        synchronized (refLock) {
            closed = true;
            for (Entry e : pipelines.values()) all.add(e.handle);
            for (Entry e : parts.values()) all.add(e.handle);
            pipelines.clear();
            parts.clear();
        }
        long c = cache;
        VkDevice d = device;
        via.deferFree(() -> {
            for (long h : all) vkDestroyPipeline(d, h, null);
            vkDestroyPipelineCache(d, c, null);
        });
    }

    public String line() {
        return "pipeline service: " + pipelines.size() + " pipelines + " + parts.size() + " parts; created " + created.get() + " (" + monolithic.get()
                + " monolithic, " + linked.get() + " linked, " + libraries.get() + " parts, " + prewarmCreated.get() + " pre-warm; " + createNs.get() / 1_000_000 + " ms), memory hits " + hits.get()
                + ", driver cache hits " + driverCacheHits.get() + ", in recording frames " + inFrame.get() + "; cache " + cacheStatus
                + " (loaded " + loadedBytes / 1024 + " KiB" + (savedBytes >= 0 ? ", saved " + savedBytes / 1024 + " KiB" : "") + ")";
    }

    // ------------------------------------------------------------------------------------------------ creation

    /**
     * {@code intoCache} other than the main cache = a pre-warm worker's creation: counted as pre-warm, never as
     * "in a recording frame" (RECORDING is a global flag: a worker creating while the render thread records is not a frame hitch)
     */
    private void count(long t0, VkPipelineCreationFeedback fb, PipelineStats.Kind kind, long intoCache, PipelineKey key) {
        long ns = System.nanoTime() - t0;
        created.incrementAndGet();
        createNs.addAndGet(ns);
        if ((fb.flags() & VK13.VK_PIPELINE_CREATION_FEEDBACK_APPLICATION_PIPELINE_CACHE_HIT_BIT) != 0) driverCacheHits.incrementAndGet();
        if (intoCache != cache) {
            prewarmCreated.incrementAndGet();
            PipelineStats.createdPrewarm(ns);
            return;
        }
        if (PipelineStats.RECORDING.getAsBoolean()) inFrame.incrementAndGet();
        PipelineStats.created(kind, ns, key::toString); // the key names what an after-load creation was
    }

    /** a zeroed VkPipelineCreationFeedback on the stack (a returned-only struct: LWJGL has no calloc for it) */
    private static VkPipelineCreationFeedback feedbackOut(MemoryStack s) {
        return VkPipelineCreationFeedback.create(s.ncalloc(VkPipelineCreationFeedback.ALIGNOF, 1, VkPipelineCreationFeedback.SIZEOF));
    }

    /**
     * {@code next} behind a creation-feedback struct when the device has it (VK 1.3 core or VK_EXT_pipeline_creation_feedback); else
     * {@code next} alone (the api exerciser's headless device is a VK 1.2 instance, where the struct is invalid)
     */
    private long feedback(MemoryStack s, VkPipelineCreationFeedback fb, long next) {
        if (!feedbackChain) return next;
        return VkPipelineCreationFeedbackCreateInfo.calloc(s).sType$Default().pPipelineCreationFeedback(fb).pNext(next).address();
    }

    private static VkSpecializationInfo spec(MemoryStack s, PipelineKey.Stage st) {
        int[] sp = st.spec;
        if (sp.length == 0) return null;
        int n = sp.length / 2;
        VkSpecializationMapEntry.Buffer map = VkSpecializationMapEntry.calloc(n, s);
        ByteBuffer data = s.malloc(4 * n);
        for (int i = 0; i < n; i++) {
            map.get(i).constantID(sp[2 * i]).offset(4 * i).size(4);
            data.putInt(4 * i, sp[2 * i + 1]);
        }
        return VkSpecializationInfo.calloc(s).pMapEntries(map).pData(data);
    }

    private static VkPipelineShaderStageCreateInfo.Buffer stages(MemoryStack s, PipelineKey k) {
        VkPipelineShaderStageCreateInfo.Buffer b = VkPipelineShaderStageCreateInfo.calloc(k.stageCount(), s);
        for (int i = 0; i < k.stageCount(); i++) {
            PipelineKey.Stage st = k.stage(i);
            b.get(i).sType$Default().stage(st.stage).module(st.handle).pName(s.UTF8("main")).pSpecializationInfo(spec(s, st));
        }
        return b;
    }

    private long createCompute(PipelineKey k, long intoCache) {
        long t0 = System.nanoTime();
        try (MemoryStack s = MemoryStack.stackPush()) {
            VkPipelineCreationFeedback fb = feedbackOut(s);
            VkComputePipelineCreateInfo.Buffer ci = VkComputePipelineCreateInfo.calloc(1, s).sType$Default().pNext(feedback(s, fb, 0))
                    .stage(stages(s, k).get(0)).layout(k.layout);
            var out = s.mallocLong(1);
            NavDevice.check(vkCreateComputePipelines(device, intoCache, ci, null, out), "compute pipeline " + k);
            monolithic.incrementAndGet();
            count(t0, fb, PipelineStats.Kind.COMPUTE, intoCache, k);
            return out.get(0);
        }
    }

    private static VkPipelineRenderingCreateInfo rendering(MemoryStack s, PipelineKey k) {
        return VkPipelineRenderingCreateInfo.calloc(s).sType$Default().pColorAttachmentFormats(k.colorCount() == 0 ? null : s.ints(k.colorFormats()))
                .depthAttachmentFormat(k.depthFormat).stencilAttachmentFormat(k.stencilFormat);
    }

    private static VkPipelineVertexInputStateCreateInfo vertexInput(MemoryStack s, PipelineKey k) {
        VkPipelineVertexInputStateCreateInfo vi = VkPipelineVertexInputStateCreateInfo.calloc(s).sType$Default();
        if (k.bindingCount() > 0) {
            VkVertexInputBindingDescription.Buffer b = VkVertexInputBindingDescription.calloc(k.bindingCount(), s);
            for (int i = 0; i < k.bindingCount(); i++) b.get(i).binding(k.binding(i, 0)).stride(k.binding(i, 1)).inputRate(k.binding(i, 2));
            vi.pVertexBindingDescriptions(b);
        }
        if (k.attributeCount() > 0) {
            VkVertexInputAttributeDescription.Buffer a = VkVertexInputAttributeDescription.calloc(k.attributeCount(), s);
            for (int i = 0; i < k.attributeCount(); i++)
                a.get(i).location(k.attribute(i, 0)).binding(k.attribute(i, 1)).format(k.attribute(i, 2)).offset(k.attribute(i, 3));
            vi.pVertexAttributeDescriptions(a);
        }
        return vi;
    }

    private static VkPipelineInputAssemblyStateCreateInfo inputAssembly(MemoryStack s, PipelineKey k) {
        return VkPipelineInputAssemblyStateCreateInfo.calloc(s).sType$Default().topology(k.topology);
    }

    private static VkPipelineViewportStateCreateInfo viewport(MemoryStack s) {
        return VkPipelineViewportStateCreateInfo.calloc(s).sType$Default().viewportCount(1).scissorCount(1);
    }

    private static VkPipelineRasterizationStateCreateInfo raster(MemoryStack s, PipelineKey k) {
        return VkPipelineRasterizationStateCreateInfo.calloc(s).sType$Default().polygonMode(k.polygonMode).cullMode(k.cullMode)
                .frontFace(k.frontFace).lineWidth(1f).depthBiasEnable((k.dynamic & DynamicCaps.DEPTH_BIAS) != 0); // bias values: dynamic
    }

    private static VkPipelineMultisampleStateCreateInfo multisample(MemoryStack s, PipelineKey k) {
        return VkPipelineMultisampleStateCreateInfo.calloc(s).sType$Default().rasterizationSamples(k.samples);
    }

    private static VkPipelineDepthStencilStateCreateInfo depthStencil(MemoryStack s, PipelineKey k) {
        return VkPipelineDepthStencilStateCreateInfo.calloc(s).sType$Default().depthTestEnable(k.depthTest).depthWriteEnable(k.depthWrite)
                .depthCompareOp(k.depthCompare);
    }

    private static VkPipelineColorBlendStateCreateInfo blend(MemoryStack s, PipelineKey k) {
        VkPipelineColorBlendAttachmentState.Buffer a = VkPipelineColorBlendAttachmentState.calloc(Math.max(1, k.colorCount()), s);
        for (int i = 0; i < k.colorCount(); i++) {
            a.get(i).blendEnable(k.blend(i, 0) != 0).srcColorBlendFactor(k.blend(i, 1)).dstColorBlendFactor(k.blend(i, 2)).colorBlendOp(k.blend(i, 3))
                    .srcAlphaBlendFactor(k.blend(i, 4)).dstAlphaBlendFactor(k.blend(i, 5)).alphaBlendOp(k.blend(i, 6)).colorWriteMask(k.blend(i, 7));
        }
        if (k.colorCount() == 0) a.limit(0);
        return VkPipelineColorBlendStateCreateInfo.calloc(s).sType$Default().logicOpEnable(k.logicOpEnable).logicOp(k.logicOp).pAttachments(a);
    }

    private static VkPipelineDynamicStateCreateInfo dynamic(MemoryStack s, int groups, boolean viewport) {
        int[] st = DynamicCaps.vkStates(groups, viewport);
        return st.length == 0 ? null : VkPipelineDynamicStateCreateInfo.calloc(s).sType$Default().pDynamicStates(s.ints(st));
    }

    private long createMonolithic(PipelineKey k, long intoCache) {
        long t0 = System.nanoTime();
        try (MemoryStack s = MemoryStack.stackPush()) {
            VkPipelineCreationFeedback fb = feedbackOut(s);
            VkGraphicsPipelineCreateInfo.Buffer ci = VkGraphicsPipelineCreateInfo.calloc(1, s).sType$Default().pStages(stages(s, k))
                    .pVertexInputState(vertexInput(s, k)).pInputAssemblyState(inputAssembly(s, k)).pViewportState(viewport(s))
                    .pRasterizationState(raster(s, k)).pMultisampleState(multisample(s, k)).pDepthStencilState(depthStencil(s, k))
                    .pColorBlendState(blend(s, k)).pDynamicState(dynamic(s, k.dynamic, true)).layout(k.layout);
            ci.pNext(feedback(s, fb, rendering(s, k).address()));
            var out = s.mallocLong(1);
            NavDevice.check(vkCreateGraphicsPipelines(device, intoCache, ci, null, out), "graphics pipeline " + k);
            monolithic.incrementAndGet();
            count(t0, fb, PipelineStats.Kind.GRAPHICS, intoCache, k);
            return out.get(0);
        }
    }

    /** one VK_EXT_graphics_pipeline_library part ({@code part.part} says which) */
    private long createPart(PipelineKey p, long intoCache) {
        long t0 = System.nanoTime();
        try (MemoryStack s = MemoryStack.stackPush()) {
            VkPipelineCreationFeedback fb = feedbackOut(s);
            VkGraphicsPipelineLibraryCreateInfoEXT li = VkGraphicsPipelineLibraryCreateInfoEXT.calloc(s).sType$Default().flags(p.part);
            VkGraphicsPipelineCreateInfo.Buffer ci = VkGraphicsPipelineCreateInfo.calloc(1, s).sType$Default()
                    .flags(KHRPipelineLibrary.VK_PIPELINE_CREATE_LIBRARY_BIT_KHR | EXTGraphicsPipelineLibrary.VK_PIPELINE_CREATE_RETAIN_LINK_TIME_OPTIMIZATION_INFO_BIT_EXT);
            long next = li.address();
            switch (p.part) {
                case PipelineKey.PART_VERTEX_INPUT -> ci.pVertexInputState(vertexInput(s, p)).pInputAssemblyState(inputAssembly(s, p))
                        .pDynamicState(dynamic(s, p.dynamic, false));
                case PipelineKey.PART_PRE_RASTER -> ci.pStages(stages(s, p)).pViewportState(viewport(s)).pRasterizationState(raster(s, p))
                        .pDynamicState(dynamic(s, p.dynamic, true)).layout(p.layout);
                case PipelineKey.PART_FRAGMENT_SHADER -> ci.pStages(stages(s, p)).pDepthStencilState(depthStencil(s, p)).pMultisampleState(multisample(s, p))
                        .pDynamicState(dynamic(s, p.dynamic, false)).layout(p.layout);
                default -> ci.pColorBlendState(blend(s, p)).pMultisampleState(multisample(s, p)).pDynamicState(dynamic(s, p.dynamic, false));
            }
            if (p.part != PipelineKey.PART_VERTEX_INPUT) { // pre-raster, fragment shader and output parts need the attachment shape
                VkPipelineRenderingCreateInfo r = rendering(s, p);
                r.pNext(next);
                next = r.address();
            }
            ci.pNext(feedback(s, fb, next));
            var out = s.mallocLong(1);
            NavDevice.check(vkCreateGraphicsPipelines(device, intoCache, ci, null, out), "pipeline library part " + p);
            libraries.incrementAndGet();
            count(t0, fb, PipelineStats.Kind.GRAPHICS, intoCache, p);
            return out.get(0);
        }
    }

    private static final int[] PARTS = {PipelineKey.PART_VERTEX_INPUT, PipelineKey.PART_PRE_RASTER, PipelineKey.PART_FRAGMENT_SHADER, PipelineKey.PART_FRAGMENT_OUTPUT};

    private Entry linkGraphics(PipelineKey k, long intoCache) {
        PipelineKey[] keys = new PipelineKey[4];
        long[] libs = new long[4];
        for (int i = 0; i < 4; i++) {
            keys[i] = k.libraryPart(PARTS[i]);
            libs[i] = acquirePart(keys[i], intoCache);
        }
        long t0 = System.nanoTime();
        try (MemoryStack s = MemoryStack.stackPush()) {
            VkPipelineCreationFeedback fb = feedbackOut(s);
            VkPipelineLibraryCreateInfoKHR li = VkPipelineLibraryCreateInfoKHR.calloc(s).sType$Default().pLibraries(s.longs(libs));
            // fast link: no LINK_TIME_OPTIMIZATION flag (an optimised re-link in the background is a later, measured first)
            VkGraphicsPipelineCreateInfo.Buffer ci = VkGraphicsPipelineCreateInfo.calloc(1, s).sType$Default()
                    .pNext(feedback(s, fb, li.address())).layout(k.layout);
            var out = s.mallocLong(1);
            NavDevice.check(vkCreateGraphicsPipelines(device, intoCache, ci, null, out), "linked pipeline " + k);
            linked.incrementAndGet();
            count(t0, fb, PipelineStats.Kind.GRAPHICS, intoCache, k);
            return new Entry(out.get(0), keys);
        }
    }
}
