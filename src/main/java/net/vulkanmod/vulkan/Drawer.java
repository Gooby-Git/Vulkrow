package net.vulkanmod.vulkan;

import com.mojang.blaze3d.vertex.VertexFormat;
import net.vulkanmod.vulkan.memory.*;
import net.vulkanmod.vulkan.memory.buffer.Buffer;
import net.vulkanmod.vulkan.memory.buffer.IndexBuffer;
import net.vulkanmod.vulkan.memory.buffer.UniformBuffer;
import net.vulkanmod.vulkan.memory.buffer.VertexBuffer;
import net.vulkanmod.vulkan.memory.buffer.index.AutoIndexBuffer;
import net.vulkanmod.vulkan.util.VUtil;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.Arrays;

import static org.lwjgl.vulkan.VK10.*;

public class Drawer {
    private static final int INITIAL_VB_SIZE = 4000000;
    private static final int INITIAL_IB_SIZE = 1000000;
    private static final int INITIAL_UB_SIZE = 200000;

    private static final LongBuffer buffers = MemoryUtil.memAllocLong(1);
    private static final LongBuffer offsets = MemoryUtil.memAllocLong(1);
    private static final long pBuffers = MemoryUtil.memAddress0(buffers);
    private static final long pOffsets = MemoryUtil.memAddress0(offsets);

    private int framesNum;
    private VertexBuffer[] vertexBuffers;
    private IndexBuffer[] indexBuffers;

    private final AutoIndexBuffer quadsIndexBuffer;
    private final AutoIndexBuffer quadsIntIndexBuffer;
    private final AutoIndexBuffer linesIndexBuffer;
    private final AutoIndexBuffer debugLineStripIndexBuffer;
    private final AutoIndexBuffer triangleFanIndexBuffer;
    private final AutoIndexBuffer triangleStripIndexBuffer;

    private UniformBuffer[] uniformBuffers;

    private int currentFrame;

    public Drawer() {
        // Index buffers
        this.quadsIndexBuffer = new AutoIndexBuffer(AutoIndexBuffer.U16_MAX_VERTEX_COUNT, AutoIndexBuffer.DrawType.QUADS);
        this.quadsIntIndexBuffer = new AutoIndexBuffer(100000, AutoIndexBuffer.DrawType.QUADS);
        this.linesIndexBuffer = new AutoIndexBuffer(10000, AutoIndexBuffer.DrawType.LINES);
        this.debugLineStripIndexBuffer = new AutoIndexBuffer(10000, AutoIndexBuffer.DrawType.DEBUG_LINE_STRIP);
        this.triangleFanIndexBuffer = new AutoIndexBuffer(1000, AutoIndexBuffer.DrawType.TRIANGLE_FAN);
        this.triangleStripIndexBuffer = new AutoIndexBuffer(10000, AutoIndexBuffer.DrawType.TRIANGLE_STRIP);
    }

    public void setCurrentFrame(int currentFrame) {
        this.currentFrame = currentFrame;
    }

    public void createResources(int framesNum) {
        this.framesNum = framesNum;

        if (this.vertexBuffers != null) {
            Arrays.stream(this.vertexBuffers).iterator().forEachRemaining(
                    Buffer::scheduleFree
            );
        }
        this.vertexBuffers = new VertexBuffer[framesNum];
        Arrays.setAll(this.vertexBuffers, i -> new VertexBuffer(INITIAL_VB_SIZE, MemoryTypes.HOST_MEM));

        if (this.indexBuffers != null) {
            Arrays.stream(this.indexBuffers).iterator().forEachRemaining(
                    Buffer::scheduleFree
            );
        }
        this.indexBuffers = new IndexBuffer[framesNum];
        Arrays.setAll(this.indexBuffers, i -> new IndexBuffer(INITIAL_IB_SIZE, MemoryTypes.HOST_MEM));

        if (this.uniformBuffers != null) {
            Arrays.stream(this.uniformBuffers).iterator().forEachRemaining(
                    Buffer::scheduleFree
            );
        }
        this.uniformBuffers = new UniformBuffer[framesNum];
        Arrays.setAll(this.uniformBuffers, i -> new UniformBuffer(INITIAL_UB_SIZE, MemoryTypes.HOST_MEM));
    }

    public void resetBuffers(int currentFrame) {
        this.vertexBuffers[currentFrame].reset();
        this.indexBuffers[currentFrame].reset();
        this.uniformBuffers[currentFrame].reset();
    }

    public void draw(ByteBuffer vertexData, VertexFormat.Mode mode, VertexFormat vertexFormat, int vertexCount) {
        draw(vertexData, null, mode, vertexFormat, vertexCount);
    }

    /** what the last immediate draw recorded (dev.elemore.vulkrow.deferred.ShadowCasters reads it right after the draw) */
    public static long lastVb, lastVbOffset, lastIb, lastIbOffset;
    public static int lastIndexType, lastCount;
    public static boolean lastIndexed, lastDrawn;

    public void draw(ByteBuffer vertexData, ByteBuffer indexData, VertexFormat.Mode mode, VertexFormat vertexFormat, int vertexCount) {
        lastDrawn = false;
        VertexBuffer vertexBuffer = this.vertexBuffers[this.currentFrame];
        int size = vertexFormat.getVertexSize() * vertexCount;
        unshrinkBakedUv(vertexData, mode, vertexFormat, vertexCount);
        boolean aux = dev.elemore.vulkrow.shaderpack.runtime.AuxStream.kind != 0 && uploadAux(vertexBuffer, vertexData, mode, vertexFormat, vertexCount);
        vertexBuffer.copyBuffer(vertexData, size);
        if (aux)
            bindAux();

        if (indexData != null) {
            IndexBuffer indexBuffer = this.indexBuffers[this.currentFrame];
            indexBuffer.copyBuffer(indexData, indexData.remaining());

            int indexCount = vertexCount * 3 / 2;

            drawIndexed(vertexBuffer, indexBuffer, indexCount);
        }
        else {
            AutoIndexBuffer autoIndexBuffer = getAutoIndexBuffer(mode, vertexCount);

            if (autoIndexBuffer != null) {
                int indexCount = autoIndexBuffer.getIndexCount(vertexCount);
                autoIndexBuffer.checkCapacity(vertexCount); // upstream VulkanMod 7a1e520: capacity is in vertices

                drawIndexed(vertexBuffer, autoIndexBuffer.getIndexBuffer(), indexCount);
            }
            else {
                draw(vertexBuffer, vertexCount);
            }
        }
    }

    /**
     * one upload, then one draw per run ({@code first[i]}, {@code count[i]} in draw elements: indices of
     * the sorted or the auto index buffer, vertices of a plain draw); {@code beforeRun} is called before every run but the
     * first (the caller re-binds that run's uniforms; false = the bind failed: the remaining runs are dropped). Only for QUADS / TRIANGLES (the formats Iris extends with ids).
     */
    public void drawRuns(ByteBuffer vertexData, ByteBuffer indexData, VertexFormat.Mode mode, VertexFormat vertexFormat, int vertexCount,
                         int[] first, int[] count, int runs, java.util.function.IntPredicate beforeRun) {
        lastDrawn = false;
        VertexBuffer vertexBuffer = this.vertexBuffers[this.currentFrame];
        unshrinkBakedUv(vertexData, mode, vertexFormat, vertexCount);
        boolean aux = dev.elemore.vulkrow.shaderpack.runtime.AuxStream.kind != 0 && uploadAux(vertexBuffer, vertexData, mode, vertexFormat, vertexCount);
        vertexBuffer.copyBuffer(vertexData, vertexFormat.getVertexSize() * vertexCount);
        Buffer ib;
        int indexType;
        if (indexData != null) {
            IndexBuffer indexBuffer = this.indexBuffers[this.currentFrame];
            indexBuffer.copyBuffer(indexData, indexData.remaining());
            ib = indexBuffer;
            indexType = indexBuffer.indexType.value;
        } else {
            AutoIndexBuffer autoIndexBuffer = getAutoIndexBuffer(mode, vertexCount);
            if (autoIndexBuffer != null) {
                autoIndexBuffer.checkCapacity(vertexCount);
                ib = autoIndexBuffer.getIndexBuffer();
                indexType = autoIndexBuffer.getIndexBuffer().indexType.value;
            } else {
                ib = null;
                indexType = 0;
            }
        }
        for (int i = 0; i < runs; i++) {
            if (i > 0 && !beforeRun.test(i))
                break;
            VkCommandBuffer commandBuffer = Renderer.recordingCommandBuffer("drawRuns");
            if (commandBuffer == null) return;
            VUtil.UNSAFE.putLong(pBuffers, vertexBuffer.getId());
            VUtil.UNSAFE.putLong(pOffsets, vertexBuffer.getOffset());
            nvkCmdBindVertexBuffers(commandBuffer, 0, 1, pBuffers, pOffsets);
            if (aux) // every run: the run's re-bind (bindExternalDraw) put the fallback back on binding 2
                bindAux();
            if (ib != null) {
                bindIndexBuffer(commandBuffer, ib, indexType);
                vkCmdDrawIndexed(commandBuffer, count[i], 1, first[i], 0, 0);
            } else
                vkCmdDraw(commandBuffer, count[i], 1, first[i], 0);
        }
        lastVb = vertexBuffer.getId();
        lastVbOffset = vertexBuffer.getOffset();
        lastIndexed = ib != null;
        lastDrawn = true;
    }

    /**
     * a pack draw armed by the world pass (BakedUvUnshrink: entity / block format, block atlas bound) gets Iris's
     * unshrunk baked-quad uvs, in place, before the aux stream reads them and before the upload. Consumes the arm.
     */
    private static void unshrinkBakedUv(ByteBuffer vertexData, VertexFormat.Mode mode, VertexFormat vertexFormat, int vertexCount) {
        int w = dev.elemore.vulkrow.shaderpack.runtime.BakedUvUnshrink.take();
        if (w == 0 || mode != VertexFormat.Mode.QUADS)
            return;
        int stride = vertexFormat.getVertexSize();
        if (vertexFormat != com.mojang.blaze3d.vertex.DefaultVertexFormat.NEW_ENTITY && vertexFormat != com.mojang.blaze3d.vertex.DefaultVertexFormat.BLOCK)
            return; // uv0 as floats at +16 only in these two
        if (vertexData.remaining() < (long) stride * vertexCount)
            return;
        dev.elemore.vulkrow.shaderpack.runtime.BakedUvUnshrink.apply(MemoryUtil.memAddress(vertexData), stride, vertexCount, w,
                dev.elemore.vulkrow.shaderpack.runtime.BakedUvUnshrink.armedH);
    }

    /** the aux stream of the current draw (vertex binding 2), uploaded by {@link #uploadAux} */
    private long auxBuffer, auxOffset;

    /**
     * consumes {@code AuxStream.kind} (armed by the world pass for a pack pipeline that reads Iris's extended
     * vertex data), computes the stream from the vertices and copies it into this frame's vertex ring BEFORE the vertices
     * (the ring's getOffset() then names the vertices again), 16-byte aligned. False: nothing to bind (the fallback stays).
     */
    private boolean uploadAux(VertexBuffer vertexBuffer, ByteBuffer vertexData, VertexFormat.Mode mode, VertexFormat vertexFormat, int vertexCount) {
        int kind = dev.elemore.vulkrow.shaderpack.runtime.AuxStream.kind;
        dev.elemore.vulkrow.shaderpack.runtime.AuxStream.kind = 0;
        ByteBuffer a = dev.elemore.vulkrow.shaderpack.runtime.AuxStream.compute(vertexData, vertexFormat.getVertexSize(), kind,
                mode == VertexFormat.Mode.QUADS ? 4 : mode == VertexFormat.Mode.TRIANGLES ? 3 : 0, vertexCount);
        if (a == null)
            return false;
        long at = (vertexBuffer.getUsedBytes() + 15) & ~15L;
        vertexBuffer.copyBuffer(a, a.remaining(), (int) at);
        auxBuffer = vertexBuffer.getId();
        auxOffset = vertexBuffer.getOffset();
        return true;
    }

    private void bindAux() {
        VkCommandBuffer commandBuffer = Renderer.recordingCommandBuffer("aux");
        if (commandBuffer == null) return;
        VUtil.UNSAFE.putLong(pBuffers, auxBuffer);
        VUtil.UNSAFE.putLong(pOffsets, auxOffset);
        nvkCmdBindVertexBuffers(commandBuffer, 2, 1, pBuffers, pOffsets);
    }

    public void drawIndexed(Buffer vertexBuffer, IndexBuffer indexBuffer, int indexCount) {
       drawIndexed(vertexBuffer, indexBuffer, indexCount, indexBuffer.indexType.value);
    }

    public void drawIndexed(Buffer vertexBuffer, Buffer indexBuffer, int indexCount, int indexType) {
        dev.elemore.vulkrow.shaderpack.runtime.AuxStream.kind = 0; // a VBO draw: the fallback aux binding serves (no CPU vertices)
        dev.elemore.vulkrow.shaderpack.runtime.BakedUvUnshrink.take(); // a VBO draw: no CPU vertices to unshrink
        VkCommandBuffer commandBuffer = Renderer.recordingCommandBuffer("drawIndexed"); // rc3r2: no frame, no draw
        if (commandBuffer == null) return;

        VUtil.UNSAFE.putLong(pBuffers, vertexBuffer.getId());
        VUtil.UNSAFE.putLong(pOffsets, vertexBuffer.getOffset());
        nvkCmdBindVertexBuffers(commandBuffer, 0, 1, pBuffers, pOffsets);

        bindIndexBuffer(commandBuffer, indexBuffer, indexType);
        vkCmdDrawIndexed(commandBuffer, indexCount, 1, 0, 0, 0);
        lastVb = vertexBuffer.getId();
        lastVbOffset = vertexBuffer.getOffset();
        lastIb = indexBuffer.getId();
        lastIbOffset = indexBuffer.getOffset();
        lastIndexType = indexType;
        lastCount = indexCount;
        lastIndexed = lastDrawn = true;
    }

    public void draw(VertexBuffer vertexBuffer, int vertexCount) {
        dev.elemore.vulkrow.shaderpack.runtime.AuxStream.kind = 0;
        VkCommandBuffer commandBuffer = Renderer.recordingCommandBuffer("draw");
        if (commandBuffer == null) return;

        VUtil.UNSAFE.putLong(pBuffers, vertexBuffer.getId());
        VUtil.UNSAFE.putLong(pOffsets, vertexBuffer.getOffset());
        nvkCmdBindVertexBuffers(commandBuffer, 0, 1, pBuffers, pOffsets);

        vkCmdDraw(commandBuffer, vertexCount, 1, 0, 0);
        lastVb = vertexBuffer.getId();
        lastVbOffset = vertexBuffer.getOffset();
        lastCount = vertexCount;
        lastIndexed = false;
        lastDrawn = true;
    }

    public void bindIndexBuffer(VkCommandBuffer commandBuffer, Buffer indexBuffer, int indexType) {
        vkCmdBindIndexBuffer(commandBuffer, indexBuffer.getId(), indexBuffer.getOffset(), indexType);
    }

    public void cleanUpResources() {
        Buffer buffer;
        for (int i = 0; i < this.framesNum; ++i) {
            buffer = this.vertexBuffers[i];
            MemoryManager.freeBuffer(buffer.getId(), buffer.getAllocation());

            buffer = this.indexBuffers[i];
            MemoryManager.freeBuffer(buffer.getId(), buffer.getAllocation());

            buffer = this.uniformBuffers[i];
            MemoryManager.freeBuffer(buffer.getId(), buffer.getAllocation());
        }

        this.quadsIndexBuffer.freeBuffer();
        this.quadsIntIndexBuffer.freeBuffer();
        this.linesIndexBuffer.freeBuffer();
        this.triangleFanIndexBuffer.freeBuffer();
        this.triangleStripIndexBuffer.freeBuffer();
        this.debugLineStripIndexBuffer.freeBuffer();
    }

    /** this frame's host-visible vertex ring (the block-animation overlay appends its vertices to it) */
    public VertexBuffer getVertexBuffer() {
        return this.vertexBuffers[this.currentFrame];
    }

    public AutoIndexBuffer getQuadsIndexBuffer() {
        return this.quadsIndexBuffer;
    }

    public AutoIndexBuffer getLinesIndexBuffer() {
        return this.linesIndexBuffer;
    }

    public AutoIndexBuffer getTriangleFanIndexBuffer() {
        return this.triangleFanIndexBuffer;
    }

    public AutoIndexBuffer getTriangleStripIndexBuffer() {
        return this.triangleStripIndexBuffer;
    }

    public AutoIndexBuffer getDebugLineStripIndexBuffer() {
        return this.debugLineStripIndexBuffer;
    }

    public UniformBuffer getUniformBuffer() {
        return this.uniformBuffers[this.currentFrame];
    }

    public AutoIndexBuffer getAutoIndexBuffer(VertexFormat.Mode mode, int vertexCount) {
        return switch (mode) {
            case QUADS -> {
                int indexCount = vertexCount * 3 / 2;

                yield indexCount > AutoIndexBuffer.U16_MAX_VERTEX_COUNT
                        ? this.quadsIntIndexBuffer : this.quadsIndexBuffer;
            }
            case LINES -> this.linesIndexBuffer;
            case TRIANGLE_FAN -> this.triangleFanIndexBuffer;
            case TRIANGLE_STRIP, LINE_STRIP -> this.triangleStripIndexBuffer;
            case DEBUG_LINE_STRIP -> this.debugLineStripIndexBuffer;
            case TRIANGLES, DEBUG_LINES -> null;
		};
    }
}
