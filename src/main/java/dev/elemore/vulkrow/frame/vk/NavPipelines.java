package dev.elemore.vulkrow.frame.vk;

import dev.elemore.vulkrow.frame.Rw;
import dev.elemore.vulkrow.gpu.DynRendering;
import dev.elemore.vulkrow.gpu.pipe.PipelineKey;
import dev.elemore.vulkrow.gpu.pipe.PipelineService;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static dev.elemore.vulkrow.frame.vk.NavDevice.check;
import static org.lwjgl.vulkan.VK10.*;

/**
 * every pipeline of the No-RT graph.
 * <ul>
 *   <li>Modules from baked SPIR-V ({@link NavShaders}); every discrete option is a SPECIALIZATION CONSTANT ({@link Spec}),
 *       so a permutation is a pipeline, never a recompile.</li>
 *   <li>ONE VkPipelineCache for all of them, loaded from and saved to a file named by the device and driver UUIDs; the
 *       file's VkPipelineCacheHeaderVersionOne (vendor, device, pipelineCacheUUID) is checked before the driver sees it,
 *       a stale or foreign file is dropped (one line).</li>
 *   <li>{@link #prewarm}: builds a permutation list on worker threads, each into its own cache, merged into the main one
 *       (vkMergePipelineCaches), so nothing compiles on the render thread when an option flips.</li>
 *   <li>creation, the cache and its file move to the device's one
 *       {@link PipelineService}; this class then only names its pipelines (a {@link PipelineKey} per permutation), owns its
 *       shader modules and holds one service reference per pipeline it uses. Legacy (default): everything below, the oracle.</li>
 *   <li>Graphics: full-screen pipelines (no vertex input) against the step's attachment formats (VkPipelineRenderingCreateInfo,
 *       dynamic rendering only). With
 *       VK_EXT_graphics_pipeline_library the pipeline is FAST-LINKED from four libraries (vertex input, pre-raster shared
 *       by every full-screen pass; fragment shader per shader + spec; fragment output per format), else monolithic.</li>
 * </ul>
 */
public final class NavPipelines implements AutoCloseable {
    /** (constant_id, value) pairs; booleans as 0/1 */
    public record Spec(int... pairs) {
        public static final Spec NONE = new Spec();

        String key() {
            return Arrays.toString(pairs);
        }
    }

    private final NavDevice dev;
    private final ResourceHeap heap;
    private final NavShaders.Variant variant;
    private final long cache;
    private final Path cacheFile;
    private final Map<String, Long> modules = new ConcurrentHashMap<>();
    private final Map<String, Long> pipelines = new ConcurrentHashMap<>();
    private final Map<String, Long> libraries = new ConcurrentHashMap<>();
    /** counters (logs, tests): created monolithic / fast-linked / taken from {@link #pipelines} */
    public volatile int monolithic, linked, hits;
    public final String cacheStatus;
    /** the device's pipeline service when {@code Rw.PIPES} was on at construction, else null (legacy) */
    private final PipelineService svc;
    /** the service key behind each entry of {@link #pipelines} (released on close) */
    private final Map<String, PipelineKey> keys = new ConcurrentHashMap<>();

    public NavPipelines(NavDevice dev, ResourceHeap heap, Path cacheDir) {
        this.dev = dev;
        this.heap = heap;
        this.variant = dev.bindless ? NavShaders.Variant.BINDLESS : NavShaders.Variant.CLASSIC;
        if (Rw.PIPES) {
            svc = PipelineService.open(dev, cacheDir);
            cacheFile = null;
            cacheStatus = "service " + svc.cacheStatus;
            cache = svc.cache();
            return;
        }
        svc = null;
        this.cacheFile = cacheDir == null ? null : cacheDir.resolve("nav-pipelines-" + hex(dev.deviceUuid) + "-" + hex(dev.driverUuid) + ".bin");
        String status = "no file";
        byte[] data = null;
        if (cacheFile != null && Files.isRegularFile(cacheFile)) {
            try {
                data = Files.readAllBytes(cacheFile);
                String why = headerMismatch(data, dev);
                if (why != null) {
                    status = "dropped (" + why + ")";
                    data = null;
                } else status = "loaded " + (data.length >> 10) + " KiB";
            } catch (IOException e) {
                status = "unreadable (" + e.getMessage() + ")";
            }
        }
        cacheStatus = status;
        cache = createCache(data);
    }

    static String hex(byte[] b) {
        return java.util.HexFormat.of().formatHex(b);
    }

    /** null when {@code data} is a VkPipelineCacheHeaderVersionOne cache for this device, else why not */
    public static String headerMismatch(byte[] data, NavDevice dev) {
        if (data.length < 32) return "short file";
        ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int headerSize = b.getInt(0), version = b.getInt(4), vendor = b.getInt(8), device = b.getInt(12);
        if (headerSize < 32 || version != VK_PIPELINE_CACHE_HEADER_VERSION_ONE) return "header version " + version;
        if (vendor != dev.vendorId || device != dev.deviceId) return "other GPU";
        for (int i = 0; i < VK_UUID_SIZE; i++)
            if (data[16 + i] != dev.pipelineCacheUuid[i]) return "other driver build (pipelineCacheUUID)";
        return null;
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
                check(vkCreatePipelineCache(dev.device, VkPipelineCacheCreateInfo.calloc(s).sType$Default().pInitialData(init), null, p), "nav pipeline cache");
                return p.get(0);
            } finally {
                if (init != null) MemoryUtil.memFree(init);
            }
        }
    }

    public long cache() {
        return cache;
    }

    /** writes the cache file (end of prewarm, world exit, close) */
    public void save() {
        if (svc != null) {
            svc.save();
            return;
        }
        if (cacheFile == null) return;
        try (MemoryStack s = MemoryStack.stackPush()) {
            PointerBuffer n = s.mallocPointer(1);
            n.put(0, 0);
            check(vkGetPipelineCacheData(dev.device, cache, n, null), "nav cache size");
            long size = n.get(0);
            ByteBuffer out = MemoryUtil.memAlloc((int) size);
            try {
                n.put(0, size);
                int r = vkGetPipelineCacheData(dev.device, cache, n, out);
                if (r != VK_SUCCESS && r != VK_INCOMPLETE) check(r, "nav cache data");
                byte[] b = new byte[(int) Math.min(size, n.get(0))];
                if (Boolean.getBoolean("vulkrow.nav.cacheDebug")) System.out.println("nav cache: size " + size + " written " + n.get(0) + " r " + r);
                out.get(0, b);
                Files.createDirectories(cacheFile.getParent());
                Path tmp = cacheFile.resolveSibling(cacheFile.getFileName() + ".tmp");
                Files.write(tmp, b);
                Files.move(tmp, cacheFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                throw new IllegalStateException("nav pipeline cache save: " + e.getMessage(), e);
            } finally {
                MemoryUtil.memFree(out);
            }
        }
    }

    private long module(String name) {
        return modules.computeIfAbsent(name, n -> {
            ByteBuffer spv = NavShaders.spirv(n, variant);
            try (MemoryStack s = MemoryStack.stackPush()) {
                var p = s.mallocLong(1);
                check(vkCreateShaderModule(dev.device, VkShaderModuleCreateInfo.calloc(s).sType$Default().pCode(spv), null, p), "nav module " + n);
                return p.get(0);
            } finally {
                MemoryUtil.memFree(spv);
            }
        });
    }

    private static VkSpecializationInfo spec(MemoryStack s, Spec sp) {
        if (sp == null || sp.pairs.length == 0) return null;
        int n = sp.pairs.length / 2;
        VkSpecializationMapEntry.Buffer map = VkSpecializationMapEntry.calloc(n, s);
        ByteBuffer data = s.malloc(4 * n);
        for (int i = 0; i < n; i++) {
            map.get(i).constantID(sp.pairs[2 * i]).offset(4 * i).size(4);
            data.putInt(4 * i, sp.pairs[2 * i + 1]);
        }
        return VkSpecializationInfo.calloc(s).pMapEntries(map).pData(data);
    }

    // ------------------------------------------------------------------------------------------------ compute

    public long compute(String shader, Spec sp) {
        return compute(shader, sp, cache);
    }

    /** frame API addition (proposed): a compute pipeline on the WIDE pass binding ({@link WideBinding}) */
    public long computeWide(String shader, Spec sp) {
        return compute(shader, sp, cache, true);
    }

    private long compute(String shader, Spec sp, long intoCache) {
        return compute(shader, sp, intoCache, false);
    }

    private long compute(String shader, Spec sp, long intoCache, boolean wide) {
        String key = (wide ? "W|" : "C|") + shader + "|" + sp.key();
        Long p = pipelines.get(key);
        if (p != null) {
            hits++;
            return p;
        }
        if (svc != null) {
            long layout = wide ? heap.wide().pipelineLayout() : heap.pipelineLayout();
            PipelineKey k = PipelineKey.compute(stage(VK_SHADER_STAGE_COMPUTE_BIT, shader, sp), layout).build();
            long made = viaService(key, k, intoCache);
            monolithic++;
            return made;
        }
        try (MemoryStack s = MemoryStack.stackPush()) {
            VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(s).sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT)
                    .module(module(shader)).pName(s.UTF8("main")).pSpecializationInfo(spec(s, sp));
            VkComputePipelineCreateInfo.Buffer ci = VkComputePipelineCreateInfo.calloc(1, s).sType$Default().stage(stage)
                    .layout(wide ? heap.wide().pipelineLayout() : heap.pipelineLayout());
            var out = s.mallocLong(1);
            check(vkCreateComputePipelines(dev.device, intoCache, ci, null, out), "nav compute " + shader);
            Long prev = pipelines.putIfAbsent(key, out.get(0));
            if (prev != null) { // another prewarm thread won
                vkDestroyPipeline(dev.device, out.get(0), null);
                return prev;
            }
            monolithic++;
            return out.get(0);
        }
    }

    // ------------------------------------------------------------------------------------------------ graphics

    /** full-screen pipeline writing one colour attachment of {@code colorFormat} in {@code colorLayout} */
    public long fullscreen(String fragment, Spec sp, int colorFormat) {
        return fullscreen(fragment, sp, colorFormat, cache, false);
    }

    /**
     * as {@link #fullscreen}, blended OVER the attachment with premultiplied alpha (colour and alpha: ONE,
     * ONE_MINUS_SRC_ALPHA). The UI composite ({@code ui.color} over {@code scene.color}).
     */
    public long fullscreenOver(String fragment, Spec sp, int colorFormat) {
        return fullscreen(fragment, sp, colorFormat, cache, true);
    }

    private long fullscreen(String fragment, Spec sp, int colorFormat, long intoCache) {
        return fullscreen(fragment, sp, colorFormat, intoCache, false);
    }

    private long fullscreen(String fragment, Spec sp, int colorFormat, long intoCache, boolean over) {
        String key = (over ? "GO|" : "G|") + fragment + "|" + sp.key() + "|" + colorFormat;
        Long p = pipelines.get(key);
        if (p != null) {
            hits++;
            return p;
        }
        if (svc != null) {
            PipelineKey.Builder b = PipelineKey.graphics().stages(stage(VK_SHADER_STAGE_VERTEX_BIT, "nav_fullscreen.vert", Spec.NONE),
                    stage(VK_SHADER_STAGE_FRAGMENT_BIT, fragment, sp)).layout(heap.pipelineLayout());
            if (over) b.color(colorFormat, true, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA, VK_BLEND_OP_ADD, VK_BLEND_FACTOR_ONE,
                    VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA, VK_BLEND_OP_ADD, 0xF);
            else b.color(colorFormat);
            long made = viaService(key, b.build(), intoCache); // the same state as below: one colour, no depth, viewport + scissor dynamic
            if (dev.gpl) linked++;
            else monolithic++;
            return made;
        }
        long made = dev.gpl ? linkedFullscreen(fragment, sp, colorFormat, intoCache, over) : monolithicFullscreen(fragment, sp, colorFormat, intoCache, over);
        Long prev = pipelines.putIfAbsent(key, made);
        if (prev != null) {
            vkDestroyPipeline(dev.device, made, null);
            return prev;
        }
        return made;
    }

    /** a stage of this backend's baked SPIR-V; the identity names the variant (bindless and classic code differ) */
    private PipelineKey.Stage stage(int stageBit, String shader, Spec sp) {
        return new PipelineKey.Stage(stageBit, "nav:" + variant + ":" + shader, module(shader), sp == null ? new int[0] : sp.pairs);
    }

    /** one service reference per local entry; a lost race gives its reference back */
    private long viaService(String local, PipelineKey k, long intoCache) {
        long h = svc.acquire(k, intoCache);
        synchronized (keys) {
            Long prev = pipelines.putIfAbsent(local, h);
            if (prev != null) {
                svc.release(k);
                return prev;
            }
            keys.put(local, k);
        }
        return h;
    }

    /** the attachment shape every nav pipeline is built for (one colour, no depth), as the executor's scopes */
    private VkPipelineRenderingCreateInfo rendering(MemoryStack s, int colorFormat) {
        return DynRendering.pipeline(s, colorFormat, 0);
    }

    private long monolithicFullscreen(String fragment, Spec sp, int colorFormat, long intoCache, boolean over) {
        try (MemoryStack s = MemoryStack.stackPush()) {
            VkPipelineShaderStageCreateInfo.Buffer stages = VkPipelineShaderStageCreateInfo.calloc(2, s);
            stages.get(0).sType$Default().stage(VK_SHADER_STAGE_VERTEX_BIT).module(module("nav_fullscreen.vert")).pName(s.UTF8("main"));
            stages.get(1).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(module(fragment)).pName(s.UTF8("main")).pSpecializationInfo(spec(s, sp));
            VkGraphicsPipelineCreateInfo.Buffer ci = VkGraphicsPipelineCreateInfo.calloc(1, s).sType$Default().pStages(stages)
                    .pVertexInputState(vertexInput(s)).pInputAssemblyState(inputAssembly(s)).pViewportState(viewport(s))
                    .pRasterizationState(raster(s)).pMultisampleState(multisample(s)).pDepthStencilState(depthStencil(s))
                    .pColorBlendState(blend(s, over)).pDynamicState(dynamic(s)).layout(heap.pipelineLayout());
            ci.pNext(rendering(s, colorFormat).address());
            var out = s.mallocLong(1);
            check(vkCreateGraphicsPipelines(dev.device, intoCache, ci, null, out), "nav graphics " + fragment);
            monolithic++;
            return out.get(0);
        }
    }

    /** VK_EXT_graphics_pipeline_library: one library part (flags = which part) */
    private long library(String key, int part, String fragment, Spec sp, int colorFormat, long intoCache) {
        return libraries.computeIfAbsent(key, k -> {
            try (MemoryStack s = MemoryStack.stackPush()) {
                VkGraphicsPipelineLibraryCreateInfoEXT li = VkGraphicsPipelineLibraryCreateInfoEXT.calloc(s).sType$Default().flags(part);
                VkGraphicsPipelineCreateInfo.Buffer ci = VkGraphicsPipelineCreateInfo.calloc(1, s).sType$Default()
                        .flags(KHRPipelineLibrary.VK_PIPELINE_CREATE_LIBRARY_BIT_KHR | EXTGraphicsPipelineLibrary.VK_PIPELINE_CREATE_RETAIN_LINK_TIME_OPTIMIZATION_INFO_BIT_EXT);
                long next = li.address();
                if (part == EXTGraphicsPipelineLibrary.VK_GRAPHICS_PIPELINE_LIBRARY_VERTEX_INPUT_INTERFACE_BIT_EXT) {
                    ci.pVertexInputState(vertexInput(s)).pInputAssemblyState(inputAssembly(s));
                } else if (part == EXTGraphicsPipelineLibrary.VK_GRAPHICS_PIPELINE_LIBRARY_PRE_RASTERIZATION_SHADERS_BIT_EXT) {
                    VkPipelineShaderStageCreateInfo.Buffer st = VkPipelineShaderStageCreateInfo.calloc(1, s);
                    st.get(0).sType$Default().stage(VK_SHADER_STAGE_VERTEX_BIT).module(module("nav_fullscreen.vert")).pName(s.UTF8("main"));
                    ci.pStages(st).pViewportState(viewport(s)).pRasterizationState(raster(s)).pDynamicState(dynamic(s)).layout(heap.pipelineLayout());
                } else if (part == EXTGraphicsPipelineLibrary.VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_SHADER_BIT_EXT) {
                    VkPipelineShaderStageCreateInfo.Buffer st = VkPipelineShaderStageCreateInfo.calloc(1, s);
                    st.get(0).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(module(fragment)).pName(s.UTF8("main")).pSpecializationInfo(spec(s, sp));
                    ci.pStages(st).pDepthStencilState(depthStencil(s)).pMultisampleState(multisample(s)).layout(heap.pipelineLayout());
                } else {
                    ci.pColorBlendState(blend(s, k.endsWith("|over"))).pMultisampleState(multisample(s));
                }
                // pre-raster, fragment shader and output parts need the attachment shape
                if (part != EXTGraphicsPipelineLibrary.VK_GRAPHICS_PIPELINE_LIBRARY_VERTEX_INPUT_INTERFACE_BIT_EXT) {
                    VkPipelineRenderingCreateInfo r = rendering(s, colorFormat);
                    r.pNext(next);
                    next = r.address();
                }
                ci.pNext(next);
                var out = s.mallocLong(1);
                check(vkCreateGraphicsPipelines(dev.device, intoCache, ci, null, out), "nav pipeline library " + k);
                return out.get(0);
            }
        });
    }

    private long linkedFullscreen(String fragment, Spec sp, int colorFormat, long intoCache, boolean over) {
        String shape = String.valueOf(colorFormat);
        long vi = library("VI", EXTGraphicsPipelineLibrary.VK_GRAPHICS_PIPELINE_LIBRARY_VERTEX_INPUT_INTERFACE_BIT_EXT, null, null, colorFormat, intoCache);
        long pre = library("PRE|" + shape, EXTGraphicsPipelineLibrary.VK_GRAPHICS_PIPELINE_LIBRARY_PRE_RASTERIZATION_SHADERS_BIT_EXT, null, null, colorFormat, intoCache);
        long fs = library("FS|" + fragment + "|" + sp.key() + "|" + shape, EXTGraphicsPipelineLibrary.VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_SHADER_BIT_EXT,
                fragment, sp, colorFormat, intoCache);
        long fo = library("FO|" + shape + (over ? "|over" : ""), EXTGraphicsPipelineLibrary.VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_OUTPUT_INTERFACE_BIT_EXT, null, null, colorFormat, intoCache);
        try (MemoryStack s = MemoryStack.stackPush()) {
            VkPipelineLibraryCreateInfoKHR libs = VkPipelineLibraryCreateInfoKHR.calloc(s).sType$Default().pLibraries(s.longs(vi, pre, fs, fo));
            // fast link: no LINK_TIME_OPTIMIZATION flag (an optimised re-link in the background is a later step, measured first)
            VkGraphicsPipelineCreateInfo.Buffer ci = VkGraphicsPipelineCreateInfo.calloc(1, s).sType$Default().pNext(libs.address())
                    .layout(heap.pipelineLayout());
            var out = s.mallocLong(1);
            check(vkCreateGraphicsPipelines(dev.device, intoCache, ci, null, out), "nav linked " + fragment);
            linked++;
            return out.get(0);
        }
    }

    private static VkPipelineVertexInputStateCreateInfo vertexInput(MemoryStack s) {
        return VkPipelineVertexInputStateCreateInfo.calloc(s).sType$Default();
    }

    private static VkPipelineInputAssemblyStateCreateInfo inputAssembly(MemoryStack s) {
        return VkPipelineInputAssemblyStateCreateInfo.calloc(s).sType$Default().topology(VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST);
    }

    private static VkPipelineViewportStateCreateInfo viewport(MemoryStack s) {
        return VkPipelineViewportStateCreateInfo.calloc(s).sType$Default().viewportCount(1).scissorCount(1);
    }

    private static VkPipelineRasterizationStateCreateInfo raster(MemoryStack s) {
        return VkPipelineRasterizationStateCreateInfo.calloc(s).sType$Default().polygonMode(VK_POLYGON_MODE_FILL).cullMode(VK_CULL_MODE_NONE)
                .frontFace(VK_FRONT_FACE_COUNTER_CLOCKWISE).lineWidth(1f);
    }

    private static VkPipelineMultisampleStateCreateInfo multisample(MemoryStack s) {
        return VkPipelineMultisampleStateCreateInfo.calloc(s).sType$Default().rasterizationSamples(VK_SAMPLE_COUNT_1_BIT);
    }

    private static VkPipelineDepthStencilStateCreateInfo depthStencil(MemoryStack s) {
        return VkPipelineDepthStencilStateCreateInfo.calloc(s).sType$Default();
    }

    private static VkPipelineColorBlendStateCreateInfo blend(MemoryStack s, boolean over) {
        VkPipelineColorBlendAttachmentState.Buffer a = VkPipelineColorBlendAttachmentState.calloc(1, s).colorWriteMask(0xF);
        if (over) a.blendEnable(true).srcColorBlendFactor(VK_BLEND_FACTOR_ONE).dstColorBlendFactor(VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
                .colorBlendOp(VK_BLEND_OP_ADD).srcAlphaBlendFactor(VK_BLEND_FACTOR_ONE).dstAlphaBlendFactor(VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
                .alphaBlendOp(VK_BLEND_OP_ADD);
        return VkPipelineColorBlendStateCreateInfo.calloc(s).sType$Default().pAttachments(a);
    }

    private static VkPipelineDynamicStateCreateInfo dynamic(MemoryStack s) {
        return VkPipelineDynamicStateCreateInfo.calloc(s).sType$Default().pDynamicStates(s.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR));
    }

    // ------------------------------------------------------------------------------------------------ prewarm

    /** one pipeline to build ahead of use */
    public record Wanted(String shader, Spec spec, int colorFormat) {
        public static Wanted compute(String shader, Spec spec) {
            return new Wanted(shader, spec, 0);
        }

        public static Wanted fullscreen(String fragment, Spec spec, int colorFormat) {
            return new Wanted(fragment, spec, colorFormat);
        }

        /** frame API addition (proposed): a compute pipeline on the WIDE binding */
        public static Wanted computeWide(String shader, Spec spec) {
            return new Wanted(shader, spec, WIDE);
        }

        /** frame API addition: a {@link #fullscreenOver} pipeline (premultiplied OVER) for prewarm */
        public static Wanted fullscreenOver(String fragment, Spec spec, int colorFormat) {
            return new Wanted(fragment, spec, colorFormat | OVER);
        }
    }

    /** {@link Wanted#colorFormat} bit of a premultiplied-OVER full-screen pipeline (VkFormat values stay far below it) */
    public static final int OVER = 1 << 30;

    /** {@link Wanted#colorFormat} of a WIDE compute pipeline */
    public static final int WIDE = -1;

    /**
     * Builds every wanted pipeline on {@code threads} workers, each into its own VkPipelineCache, then merges those into
     * the main cache and saves it. Returns the wall time in ns.
     */
    public long prewarm(List<Wanted> wanted, int threads) {
        long t0 = System.nanoTime();
        for (Wanted w : wanted) module(w.colorFormat == 0 ? w.shader : w.shader); // modules once, before the workers
        if (wanted.stream().anyMatch(w -> w.colorFormat > 0)) module("nav_fullscreen.vert");
        int n = Math.max(1, Math.min(threads, wanted.size()));
        long[] caches = new long[n];
        List<Thread> ts = new ArrayList<>();
        List<Throwable> errors = java.util.Collections.synchronizedList(new ArrayList<>());
        for (int t = 0; t < n; t++) {
            caches[t] = svc != null ? svc.workerCache() : createCache(null);
            int ti = t;
            Thread th = new Thread(() -> {
                try {
                    for (int i = ti; i < wanted.size(); i += n) {
                        Wanted w = wanted.get(i);
                        if (w.colorFormat == 0) compute(w.shader, w.spec, caches[ti]);
                        else if (w.colorFormat == WIDE) compute(w.shader, w.spec, caches[ti], true);
                        else fullscreen(w.shader, w.spec, w.colorFormat & ~OVER, caches[ti], (w.colorFormat & OVER) != 0);
                    }
                } catch (Throwable e) {
                    errors.add(e);
                }
            }, "vulkrow-nav-prewarm-" + t);
            th.setDaemon(true);
            ts.add(th);
            th.start();
        }
        for (Thread th : ts) {
            try {
                th.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (svc != null) svc.mergeWorkerCaches(caches);
        else {
            try (MemoryStack s = MemoryStack.stackPush()) {
                check(vkMergePipelineCaches(dev.device, cache, s.longs(caches)), "nav merge caches");
            }
            for (long c : caches) vkDestroyPipelineCache(dev.device, c, null);
        }
        if (!errors.isEmpty()) throw new IllegalStateException("nav prewarm: " + errors.get(0), errors.get(0));
        save();
        if (svc != null) org.slf4j.LoggerFactory.getLogger("Vulkrow").info("Vulkrow: nav prewarm {} pipelines; {}", wanted.size(), svc.line()); // cold/warm legs read this
        return System.nanoTime() - t0;
    }

    public int pipelineCount() {
        return pipelines.size();
    }

    @Override
    public void close() {
        if (svc != null) { // give back every reference, free the modules; the service frees the pipelines (last user)
            for (PipelineKey k : keys.values()) svc.release(k);
            keys.clear();
            pipelines.clear();
            Map<String, Long> m = new HashMap<>(modules);
            modules.clear();
            VkDevice d = dev.device;
            dev.deferFree(() -> {
                for (long x : m.values()) vkDestroyShaderModule(d, x, null);
            });
            svc.close(dev);
            return;
        }
        try {
            save();
        } catch (RuntimeException ignored) {
            // a read-only folder must not stop the shutdown
        }
        Map<String, Long> p = new HashMap<>(pipelines), l = new HashMap<>(libraries), m = new HashMap<>(modules);
        long c = cache;
        VkDevice d = dev.device;
        dev.deferFree(() -> {
            for (long x : p.values()) vkDestroyPipeline(d, x, null);
            for (long x : l.values()) vkDestroyPipeline(d, x, null);
            for (long x : m.values()) vkDestroyShaderModule(d, x, null);
            vkDestroyPipelineCache(d, c, null);
        });
        pipelines.clear();
        libraries.clear();
        modules.clear();
    }
}
