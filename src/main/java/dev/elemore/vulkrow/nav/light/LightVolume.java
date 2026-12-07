package dev.elemore.vulkrow.nav.light;

import dev.elemore.vulkrow.api.ComputePipelineHandle;
import dev.elemore.vulkrow.api.GpuBuffer;
import dev.elemore.vulkrow.api.VulkrowCompute;
import dev.elemore.vulkrow.deferred.DeferredShaders;
import dev.elemore.vulkrow.gpu.GpuCore;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * the coloured light volume on the GPU, Minecraft-free (the game's {@link LightVoxels} and the lavapipe LightReplay
 * drive the same object). Owner {@value #OWNER} on api 4: the voxel buffer ({@link LightModel} words, 8 MiB), the slot tags
 * (2 KiB) and two light buffers (8 MiB each, ping-pong); every api-4 buffer starts zero-filled. {@link #step}
 * dispatches light_flood.comp once (outside any render pass: BEFORE_MAIN_PASS in game); {@link #current()} is the light
 * buffer the last step wrote. Same graphics queue (an async compute queue is a later measurement).
 */
public final class LightVolume implements AutoCloseable {
    public static final String OWNER = "vulkrow-light";
    static final int PUSH_BYTES = 16;

    private final GpuCore core;
    public final GpuBuffer voxels, tags;
    private final GpuBuffer[] light = new GpuBuffer[2];
    private final ComputePipelineHandle flood;
    private final ByteBuffer push = MemoryUtil.memCalloc(PUSH_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer tagBytes = MemoryUtil.memCalloc(LightModel.SLOTS * 4).order(ByteOrder.LITTLE_ENDIAN);
    private final VulkrowCompute.Binding[][] bind = new VulkrowCompute.Binding[2][];
    /** the light buffer the next step writes (0 / 1); the other one holds the previous step */
    private int write;
    private long steps;
    private boolean closed;

    public LightVolume(GpuCore core) {
        this.core = core;
        try {
            voxels = need(core.createBuffer(OWNER, "light voxels", (long) LightModel.VOXELS * 4, GpuCore.STORAGE));
            tags = need(core.createBuffer(OWNER, "light slot tags", LightModel.SLOTS * 4L, GpuCore.STORAGE));
            for (int i = 0; i < 2; i++) light[i] = need(core.createBuffer(OWNER, "light volume " + i, (long) LightModel.VOXELS * 4, GpuCore.STORAGE));
            flood = core.computePipeline(OWNER, "light flood", DeferredShaders.source("light_flood.comp"), 4, 0, PUSH_BYTES);
            for (int w = 0; w < 2; w++)
                bind[w] = new VulkrowCompute.Binding[]{VulkrowCompute.Binding.read(voxels), VulkrowCompute.Binding.read(tags),
                        VulkrowCompute.Binding.read(light[1 - w]), VulkrowCompute.Binding.write(light[w])};
        } catch (RuntimeException | LinkageError e) {
            core.freeOwner(OWNER);
            MemoryUtil.memFree(push);
            MemoryUtil.memFree(tagBytes);
            throw e;
        }
    }

    private GpuBuffer need(GpuBuffer b) {
        if (b == null) throw new IllegalStateException("light volume buffer refused: " + core.lastRefusal());
        return b;
    }

    /** one slot's 4096 voxel words (LightModel layout); render thread, outside or inside a pass (api 4 routes it) */
    public void uploadSlot(int slot, ByteBuffer words) {
        if (slot < 0 || slot >= LightModel.SLOTS || words.remaining() != LightModel.SLOT_VOXELS * 4)
            throw new IllegalArgumentException("slot " + slot + ", " + words.remaining() + " bytes");
        core.upload(voxels, (long) slot * LightModel.SLOT_VOXELS * 4, words);
    }

    /** all 512 slot tags for the next step */
    public void uploadTags(int[] t) {
        tagBytes.clear();
        for (int i = 0; i < LightModel.SLOTS; i++) tagBytes.putInt(t[i]);
        tagBytes.flip();
        core.upload(tags, 0, tagBytes);
    }

    /** one flood step with the camera in section (csx, csy, csz); outside any render pass */
    public void step(int csx, int csy, int csz) {
        push.clear();
        push.putInt(0, csx).putInt(4, csy).putInt(8, csz).putInt(12, 0);
        push.position(0).limit(PUSH_BYTES);
        core.dispatch(flood, bind[write], push, LightModel.SLOT_VOXELS / 64, LightModel.SLOTS, 1);
        write = 1 - write;
        steps++;
    }

    /** diag (-Dvulkrow.nav.light.cpuflood): the light words computed on the CPU instead of a GPU step (same ping-pong) */
    public void uploadLight(ByteBuffer words) {
        core.upload(light[write], 0, words);
        write = 1 - write;
        steps++;
    }

    /** the light buffer the last {@link #step} wrote (zeros before the first) */
    public GpuBuffer current() {
        return light[1 - write];
    }

    public long steps() {
        return steps;
    }

    public long bytes() {
        return core.ownerBytes(OWNER);
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        core.freeOwner(OWNER);
        MemoryUtil.memFree(push);
        MemoryUtil.memFree(tagBytes);
    }
}
