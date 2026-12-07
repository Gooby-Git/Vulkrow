package net.vulkanmod.vulkan.shader;

import dev.elemore.vulkrow.cache.DiskCache;
import dev.elemore.vulkrow.perf.PerfSwitches;
import dev.elemore.vulkrow.perf.PrewarmList;
import dev.elemore.vulkrow.perf.PrewarmList.Entry;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.framebuffer.AttachmentFormats;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/**
 * (L8, switch {@code vulkrow.pipeline.prewarm}, default ON). Records the graphics pipeline states first seen in play and, after the
 * next resource reload, creates them on a worker thread before their first bind, so the first sight of a state in flight is a map
 * hit instead of a driver compile inside the frame.
 * <ul>
 *   <li>Record: {@link #record} on every NORMAL pipeline creation (a miss in {@code GraphicsPipeline.getHandle}); list saved to
 *       {@code config/vulkrow/cache/prewarm.txt} (DiskCache, SHA-256 framed) at most every 30 s and at shutdown.</li>
 *   <li>Use: {@link #kick} when the loading overlay closes (render thread): header check (Vulkrow build, driver id, mod/pack fingerprint),
 *       then one daemon worker creates each (pipeline name, state, attachment formats) for every live pipeline of that name.</li>
 *   <li>Threading: vkCreateGraphicsPipelines is thread safe and the pipeline cache is internally synchronized (no
 *       EXTERNALLY_SYNCHRONIZED flag). The worker never touches the pipelines' state maps; it parks handles in a per-pipeline table guarded by
 *       a lock that cleanUp also takes. Pipelines name attachment formats only, so the worker
 *       needs no pass object at all.</li>
 * </ul>
 * Off: record / kick return at a volatile read; nothing else changes.
 */
public final class PipelinePrewarm {
    public static final String FILE = "prewarm.txt";
    private static final long SAVE_EVERY_NS = 30_000_000_000L;

    private static final Set<Entry> known = ConcurrentHashMap.newKeySet();
    private static volatile boolean dirty;
    private static volatile long lastSave;
    private static volatile Thread worker;
    private static volatile boolean stop;
    /** the on-disk list has been read (kick ran): until then nothing is saved, or the list written by earlier sessions would be replaced by the few loading-screen states */
    private static volatile boolean listLoaded;
    private static volatile PrewarmList.Header lastHeader;
    /** progress for the settings page: states handled / queued by the current or last worker run */
    private static volatile int progressDone, progressTotal;

    public static String progressLine() {
        return dev.elemore.vulkrow.perf.PerfOptions.prewarmLine(progressDone, progressTotal, dev.elemore.vulkrow.perf.PipelineStats.prewarmFailedCount(), worker != null);
    }

    private PipelinePrewarm() {}

    /** passKind is always 0 (a dynamic-rendering pipeline depends on formats only) */
    static Entry entry(String name, PipelineState s, AttachmentFormats f) {
        return new Entry(name, s.assemblyRasterState, s.blendState_i, s.depthState_i, s.logicOp_i, s.colorMask_i, f.firstColor(), f.depth(), 0);
    }

    static PipelineState state(Entry e) {
        return new PipelineState(e.assembly(), e.blend(), e.depth(), e.logicOp(), e.colorMask(), null);
    }

    /** a normal creation happened (render thread, usually): remember the state; saves the list now and then */
    static void record(String name, PipelineState s, AttachmentFormats f) {
        if (!PerfSwitches.pipelinePrewarmOn) return;
        Entry e = entry(name, s, f);
        if (!e.valid() || known.size() >= PrewarmList.MAX_ENTRIES) return;
        if (known.add(e)) {
            dirty = true;
            long now = System.nanoTime();
            if (now - lastSave > SAVE_EVERY_NS) save();
        }
    }

    /** the list as it stands (tests, report) */
    public static int knownCount() {
        return known.size();
    }

    // ================================================================ header

    /** Vulkrow build + driver id + mod/resource-pack fingerprint. Render thread (reads Minecraft.options). */
    static PrewarmList.Header header() {
        String build = net.fabricmc.loader.api.FabricLoader.getInstance().getModContainer("vulkrow")
                .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("dev");
        var p = DeviceManager.deviceProperties;
        StringBuilder uuid = new StringBuilder();
        for (int i = 0; i < VK_UUID_SIZE; i++) uuid.append(String.format("%02x", p.pipelineCacheUUID(i)));
        String driver = PrewarmList.driverId(p.vendorID(), p.deviceID(), p.driverVersion(), p.apiVersion(), uuid.toString());
        java.util.List<String> parts = new java.util.ArrayList<>();
        for (var m : net.fabricmc.loader.api.FabricLoader.getInstance().getAllMods()) {
            String s = m.getMetadata().getId() + "@" + m.getMetadata().getVersion().getFriendlyString();
            try {
                for (var path : m.getOrigin().getPaths()) {
                    if (java.nio.file.Files.isRegularFile(path))
                        s += ":" + java.nio.file.Files.size(path) + ":" + java.nio.file.Files.getLastModifiedTime(path).toMillis();
                }
            } catch (Exception ignored) {
            }
            parts.add(s);
        }
        var mc = net.minecraft.client.Minecraft.getInstance();
        if (mc != null && mc.options != null) {
            for (String rp : mc.options.resourcePacks) parts.add("rp:" + rp);
            for (String rp : mc.options.incompatibleResourcePacks) parts.add("irp:" + rp);
        }
        return new PrewarmList.Header(build, driver, PrewarmList.fingerprint(parts));
    }

    // ================================================================ save / load

    /** Writes the list (at most MAX_ENTRIES). Never throws. */
    public static void save() {
        lastSave = System.nanoTime();
        if (!dirty || !listLoaded) return;
        try {
            PrewarmList.Header h = lastHeader != null ? lastHeader : header();
            lastHeader = h;
            DiskCache.write(FILE, PrewarmList.encode(h, known));
            dirty = false;
        } catch (Throwable t) {
            Initializer.LOGGER.warn("Vulkrow: pipeline pre-warm list not saved: {}", t.toString());
        }
    }

    // ================================================================ pre-warm

    /**
     * Render thread, when the loading overlay closes. Reads the list, then starts the worker. A list written under another build /
     * driver / pack is dropped (and replaced by what this session records).
     */
    public static void kick() {
        if (!PerfSwitches.pipelinePrewarmOn || worker != null) return;
        try {
            PrewarmList.Header h = header();
            lastHeader = h;
            PrewarmList.Loaded loaded = PrewarmList.decode(DiskCache.read(FILE), h);
            if (!loaded.accepted()) {
                Initializer.LOGGER.info("Vulkrow: pipeline pre-warm list not used: {}", loaded.reason());
                listLoaded = true; // what this session recorded replaces the stale list at the first save
                dirty = true;
                return;
            }
            known.addAll(loaded.entries());
            listLoaded = true;
            dirty = true;
            List<GraphicsPipeline> pipelines = GraphicsPipeline.snapshot();
            if (loaded.entries().isEmpty() || pipelines.isEmpty()) return;
            stop = false;
            Thread t = new Thread(() -> run(loaded.entries(), pipelines), "vulkrow-pipeline-prewarm");
            t.setDaemon(true);
            worker = t;
            t.start();
        } catch (Throwable t) {
            worker = null;
            Initializer.LOGGER.warn("Vulkrow: pipeline pre-warm not started: {}", t.toString());
        }
    }

    private static void run(List<Entry> entries, List<GraphicsPipeline> pipelines) {
        long t0 = System.nanoTime();
        int made = 0, tried = 0;
        progressDone = 0;
        progressTotal = entries.size();
        // graph pipelines pre-warm through the service into this worker's own VkPipelineCache (merged at the end)
        dev.elemore.vulkrow.gpu.pipe.PipelineService svc = null;
        long workerCache = 0L;
        for (GraphicsPipeline g : pipelines)
            if (g.graph()) {
                svc = B3dPipelines.service();
                workerCache = svc.workerCache();
                break;
            }
        try {
            java.util.Map<String, List<GraphicsPipeline>> byName = new java.util.HashMap<>();
            for (GraphicsPipeline g : pipelines) byName.computeIfAbsent(g.name, k -> new java.util.ArrayList<>()).add(g);
            for (Entry e : entries) {
                if (stop) break;
                progressDone++;
                List<GraphicsPipeline> gs = byName.get(e.pipeline());
                if (gs == null || e.colorFormat() == 0 || e.passKind() != 0) continue; // unknown pipeline now; colour-less scope: never used by the renderer; kind != 0: a pre-R5 list
                for (GraphicsPipeline g : gs) {
                    tried++;
                    if (g.prewarm(e, workerCache)) made++;
                }
            }
        } catch (Throwable t) {
            Initializer.LOGGER.warn("Vulkrow: pipeline pre-warm stopped: {}", t.toString());
        } finally {
            if (svc != null) {
                try {
                    svc.mergeWorkerCaches(new long[]{workerCache}); // pipelines stay valid; their cache data joins the shared file
                } catch (Throwable t) {
                    Initializer.LOGGER.warn("Vulkrow: pipeline pre-warm cache merge failed: {}", t.toString());
                }
                Initializer.LOGGER.info("Vulkrow: pipeline pre-warm {}", svc.line());
            }
            Initializer.LOGGER.info("Vulkrow: pipeline pre-warm: {} of {} states created in {} ms (list {})", made, tried, (System.nanoTime() - t0) / 1_000_000, entries.size());
            worker = null;
        }
    }

    /** shutdown, before the pipeline cache and device go: stop the worker (bounded wait), then save the list */
    public static void shutdown() {
        stop = true;
        Thread t = worker;
        if (t != null) {
            try {
                t.join(20_000);
                if (t.isAlive()) Initializer.LOGGER.error("Vulkrow: pipeline pre-warm worker still running at shutdown after 20 s");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (PerfSwitches.pipelinePrewarmOn) save();
    }
}
