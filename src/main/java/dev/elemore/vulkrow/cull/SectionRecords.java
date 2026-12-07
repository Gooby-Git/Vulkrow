package dev.elemore.vulkrow.cull;

import org.lwjgl.system.MemoryUtil;

/**
 * the layout of the section record buffer and of the
 * per-layer command array the GPU cull ({@link SectionCull}, {@code section_cull.comp}) reads. Pure layout code, no device.
 * <pre>
 *   record i (16 B, ivec4):  section x, section y (bits 0-23, signed) | facing code << 24, section z, packed box
 *   facing code:             slice 3: 0 = no facing test, 1..6 = QuadFacing ordinal + 1 (X_POS, X_NEG, Y_POS, Y_NEG, Z_POS,
 *                            Z_NEG): every quad of the record's commands faces that way (the arena's facing buckets)
 *   segment table:           slice 3: records [capacity, 2 * capacity) of the same buffer: segment s = (first record, count,
 *                            0, 0), count <= {@link #SEG}; the caller draws each segment with one vkCmdDrawIndexedIndirectCount
 *                            per layer (maxDrawCount = the segment's count, never more)
 *   packed box:              bits 0-4 lo x, 5-9 lo y, 10-14 lo z (each lo + 8: -8..23 blocks from the section origin),
 *                            15-19 hi x, 20-24 hi y, 25-29 hi z (each hi + 7: -7..24), hi >= lo; bits 0-29 are CullBounds'
 *                            word (slice 2: geometry may reach past its section, e.g. offset plants); bit 30 EMPTY (no
 *                            geometry: never tested, never drawn); bit 31 KEEP (no usable box: never culled, drawn by pass 1)
 *   commands:                [layer][record] VkDrawIndexedIndirectCommand (5 uints, 20 B); firstInstance = the record index,
 *                            so the vertex stage finds its section through the record (no firstInstance position packing, so
 *                            no render distance 126 / height 127 limit)
 * </pre>
 * Integer box corners keep the camera-relative float of a corner two records share identical on the GPU (the shader adds
 * the integers before subtracting the camera fraction), which keeps depth ties between neighbours watertight. Slice 2 adds
 * the stream offsets (P, S, X) to the record when the arena moves to split streams; the box word stays.
 */
public final class SectionRecords {
    private SectionRecords() {}

    public static final int RECORD_BYTES = 16, CMD_UINTS = 5, CMD_BYTES = 20;
    /** slice 3: records per segment at most (section_cull.comp: 256 threads x 8) */
    public static final int SEG = 2048;
    /** slice 3: facing code of a record without a facing test */
    public static final int NO_FACING = 0;
    public static final int EMPTY = 1 << 30, KEEP = 1 << 31;
    /** layers one record carries at most (the shader clamps to the same value) */
    public static final int MAX_LAYERS = 8;

    /** the packed box word; lo -8..23, hi -7..24 blocks from the section origin, hi >= lo per axis */
    public static int packBox(int lx, int ly, int lz, int hx, int hy, int hz) {
        if (lx < -8 || ly < -8 || lz < -8 || lx > 23 || ly > 23 || lz > 23 || hx < -7 || hy < -7 || hz < -7 || hx > 24 || hy > 24 || hz > 24
                || hx < lx || hy < ly || hz < lz)
            throw new IllegalArgumentException("box " + lx + "," + ly + "," + lz + " .. " + hx + "," + hy + "," + hz);
        return (lx + 8) | (ly + 8) << 5 | (lz + 8) << 10 | (hx + 7) << 15 | (hy + 7) << 20 | (hz + 7) << 25;
    }

    /** corner of a packed box in blocks from the section origin: axis 0..2, hi false = lo */
    public static int corner(int box, int axis, boolean hi) {
        return (box >>> ((hi ? 15 : 0) + 5 * axis) & 31) - (hi ? 7 : 8);
    }

    /**
     * the record box of a CullBounds word (net.vulkanmod.render.chunk.cull.CullBounds; the same bits 0-29).
     * Absent (0: no box recorded for a command that draws) or OVERFLOW: {@link #KEEP}, never culled.
     */
    public static int fromCullBounds(int w) {
        if ((w & (1 << 30)) == 0 || (w & (1 << 31)) != 0) return KEEP;
        return w & 0x3FFFFFFF;
    }

    public static boolean keep(int box) {
        return (box & KEEP) != 0;
    }

    public static boolean empty(int box) {
        return (box & EMPTY) != 0;
    }

    /** writes record {@code i} at {@code base} (a mapped address), no facing test */
    public static void put(long base, int i, int sx, int sy, int sz, int box) {
        put(base, i, sx, sy, sz, box, NO_FACING);
    }

    /** slice 3: record {@code i} with a facing code (0 = none, 1..6 = QuadFacing ordinal + 1); |sy| < 2^23 */
    public static void put(long base, int i, int sx, int sy, int sz, int box, int facing) {
        long a = base + (long) i * RECORD_BYTES;
        MemoryUtil.memPutInt(a, sx);
        MemoryUtil.memPutInt(a + 4, (sy & 0xFFFFFF) | (facing & 15) << 24);
        MemoryUtil.memPutInt(a + 8, sz);
        MemoryUtil.memPutInt(a + 12, box);
    }

    /** slice 3: the facing code of a QuadFacing ordinal (0..5 a direction; 6 UNDEFINED or anything else: no facing test) */
    public static int facingCode(int quadFacing) {
        return quadFacing >= 0 && quadFacing < 6 ? quadFacing + 1 : NO_FACING;
    }

    /** slice 3: bytes of a record buffer for {@code capacity} records + its segment table */
    public static long recordBufferBytes(int capacity) {
        return 2L * capacity * RECORD_BYTES;
    }

    /** slice 3: segment {@code s} of the table in a record buffer of {@code capacity} records */
    public static void putSegment(long base, int capacity, int s, int first, int count) {
        if (count < 0 || count > SEG) throw new IllegalArgumentException("segment count " + count);
        long a = base + ((long) capacity + s) * RECORD_BYTES;
        MemoryUtil.memPutInt(a, first);
        MemoryUtil.memPutInt(a + 4, count);
        MemoryUtil.memPutInt(a + 8, 0);
        MemoryUtil.memPutInt(a + 12, 0);
    }

    /** byte offset of the command of (layer, record) in an array with {@code capacity} records per layer */
    public static long cmdOffset(int layer, int record, int capacity) {
        return ((long) layer * capacity + record) * CMD_BYTES;
    }

    /** writes one VkDrawIndexedIndirectCommand */
    public static void putCmd(long base, int layer, int record, int capacity, int indexCount, int instanceCount, int firstIndex, int vertexOffset, int firstInstance) {
        long a = base + cmdOffset(layer, record, capacity);
        MemoryUtil.memPutInt(a, indexCount);
        MemoryUtil.memPutInt(a + 4, instanceCount);
        MemoryUtil.memPutInt(a + 8, firstIndex);
        MemoryUtil.memPutInt(a + 12, vertexOffset);
        MemoryUtil.memPutInt(a + 16, firstInstance);
    }
}
