package dev.elemore.vulkrow.gpu.pipe;

import dev.elemore.vulkrow.frame.Rw;
import dev.elemore.vulkrow.perf.PipelineStats;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

import static org.lwjgl.vulkan.VK10.*;

/**
 * the drop-in for Vulkrow's raw compute creators that made pipelines with {@code vkCreateComputePipelines(dev,
 * VK_NULL_HANDLE, ci)} (LOD lane, Hi-Z / terrain cull, velocity / bicubic, RT compute, denoisers). Under {@code -Dvulkrow.rw.pipes=graph}
 * with a {@link PipelineService} open on the device (the game: always, Blaze3D opens it at the first pipeline) the pipeline is a
 * static compute key on the service (one shared, persisted cache; counters; the in-frame gate), else the legacy creation (timed into
 * {@link PipelineStats} as before). {@link #destroy} gives a service pipeline back, or destroys a legacy one.
 * A create info the key cannot express (pNext, flags, a base pipeline, a stage with pNext / flags / another entry point, a
 * specialization constant that is not 4 bytes) stays legacy: equality first.
 */
public final class ServicePipes {
    private ServicePipes() {}

    private record Ref(PipelineService svc, PipelineKey key) {}

    /** service references per handle (equal keys share one handle: one entry per acquire) */
    private static final Map<Long, ArrayDeque<Ref>> REFS = new HashMap<>();

    /**
     * {@code vkCreateComputePipelines(dev, VK_NULL_HANDLE, ci, null, out)} for ONE create info; {@code contentId} names the module's
     * code ({@link PipelineKey.Stage#contentId}: never a module handle, those are recycled). Returns the VkResult.
     */
    public static int compute(VkDevice dev, VkComputePipelineCreateInfo.Buffer ci, LongBuffer out, String contentId) {
        PipelineService svc = Rw.PIPES ? PipelineService.of(dev) : null;
        PipelineKey k = svc == null || ci.remaining() != 1 ? null : key(ci.get(ci.position()), contentId);
        if (k == null) {
            long t0 = System.nanoTime();
            int r = vkCreateComputePipelines(dev, VK_NULL_HANDLE, ci, null, out);
            if (r == VK_SUCCESS) PipelineStats.created(PipelineStats.Kind.COMPUTE, System.nanoTime() - t0); // rule (the service counts its own)
            return r;
        }
        long h = svc.acquire(k);
        synchronized (REFS) {
            REFS.computeIfAbsent(h, x -> new ArrayDeque<>()).push(new Ref(svc, k));
        }
        out.put(out.position(), h);
        return VK_SUCCESS;
    }

    /**
     * a graphics pipeline as the static key {@code b} (the caller's legacy create info expressed as a key: dynamic
     * rendering, monolithic) when a service is open on {@code dev} under {@code -Dvulkrow.rw.pipes=graph}; VK_NULL_HANDLE otherwise, and the
     * caller creates it the legacy way. Either is given back with {@link #destroy}.
     */
    public static long graphics(VkDevice dev, PipelineKey.Builder b) {
        PipelineService svc = Rw.PIPES ? PipelineService.of(dev) : null;
        if (svc == null) return VK_NULL_HANDLE;
        PipelineKey k = b.build();
        long h = svc.acquire(k, svc.cache(), false);
        synchronized (REFS) {
            REFS.computeIfAbsent(h, x -> new ArrayDeque<>()).push(new Ref(svc, k));
        }
        return h;
    }

    /** the static compute key of {@code c}, or null when the key cannot express it */
    static PipelineKey key(VkComputePipelineCreateInfo c, String contentId) {
        if (contentId == null || c.pNext() != 0 || c.flags() != 0 || c.basePipelineHandle() != VK_NULL_HANDLE) return null;
        VkPipelineShaderStageCreateInfo st = c.stage();
        if (st.pNext() != 0 || st.flags() != 0 || st.stage() != VK_SHADER_STAGE_COMPUTE_BIT || !"main".equals(st.pNameString())) return null;
        int[] spec = new int[0];
        VkSpecializationInfo si = st.pSpecializationInfo();
        if (si != null && si.mapEntryCount() > 0) {
            VkSpecializationMapEntry.Buffer m = si.pMapEntries();
            ByteBuffer d = si.pData();
            if (m == null || d == null) return null;
            d = d.duplicate().order(ByteOrder.nativeOrder());
            spec = new int[2 * m.remaining()];
            for (int i = 0; i < m.remaining(); i++) {
                VkSpecializationMapEntry e = m.get(m.position() + i);
                if (e.size() != 4 || e.offset() + 4 > d.capacity()) return null;
                spec[2 * i] = e.constantID();
                spec[2 * i + 1] = d.getInt(e.offset());
            }
        }
        return PipelineKey.compute(new PipelineKey.Stage(VK_SHADER_STAGE_COMPUTE_BIT, contentId, st.module(), spec), c.layout()).build();
    }

    /** gives a service pipeline back (deferred free in the service), else {@code vkDestroyPipeline}; 0 is ignored */
    public static void destroy(VkDevice dev, long pipeline) {
        if (pipeline == VK_NULL_HANDLE) return;
        Ref r = null;
        synchronized (REFS) {
            ArrayDeque<Ref> q = REFS.get(pipeline);
            if (q != null) {
                r = q.pop();
                if (q.isEmpty()) REFS.remove(pipeline);
            }
        }
        if (r != null) r.svc.release(r.key);
        else vkDestroyPipeline(dev, pipeline, null);
    }

    /** tests: service references held through this class */
    public static int held() {
        synchronized (REFS) {
            int n = 0;
            for (ArrayDeque<Ref> q : REFS.values()) n += q.size();
            return n;
        }
    }
}
