package dev.elemore.vulkrow.gpu.depth;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.EnumSet;
import java.util.List;

/**
 * what a precompiled SPIR-V module does with depth, read from its decorations (no text to rewrite: the
 * boundary cannot convert it). A module is DEPTH-UNSAFE on a reversed world when its fragment stage can read FragCoord.z
 * (component 2 extracted / shuffled / indexed, or the whole vec4 used; x / y / w only uses are safe) or writes FragDepth, or
 * its vertex layout names ProjMat
 * (position from the game's standard projection, which only the MVP uniform gets reversed). Pure (no Vulkan).
 * <p>
 * SPIR-V 1.x: header 5 words; instruction word 0 = (word count << 16) | opcode; OpDecorate = 71 (target, decoration, ...),
 * OpMemberDecorate = 72 (type, member, decoration, ...), Decoration BuiltIn = 11, BuiltIn FragCoord = 15, FragDepth = 22.
 */
public final class SpirvDepthScan {
    private SpirvDepthScan() {}

    public enum Use {
        /** FragCoord is decorated (some use) */
        FRAG_COORD,
        /** a FragCoord use that can carry z: component 2 extracted / shuffled / indexed, or the whole vec4 used (stored, passed) */
        FRAG_COORD_Z,
        FRAG_DEPTH
    }

    static final int OP_CONSTANT = 43, OP_LOAD = 61, OP_ACCESS_CHAIN = 65, OP_IN_BOUNDS_ACCESS_CHAIN = 66, OP_VECTOR_SHUFFLE = 79,
            OP_COMPOSITE_EXTRACT = 81, OP_NAME = 5, OP_MEMBER_NAME = 6, OP_DECORATE_ID = 332, OP_ENTRY_POINT = 15, OP_VARIABLE = 59;
    static final int MAGIC = 0x07230203, OP_DECORATE = 71, OP_MEMBER_DECORATE = 72, DEC_BUILTIN = 11, BUILTIN_FRAG_COORD = 15,
            BUILTIN_FRAG_DEPTH = 22;

    /** the depth built-ins a module decorates; empty for a module that is not SPIR-V (never throws) */
    public static EnumSet<Use> scan(ByteBuffer spirv) {
        EnumSet<Use> out = EnumSet.noneOf(Use.class);
        if (spirv == null || spirv.remaining() < 20) return out;
        ByteBuffer b = spirv.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int base = b.position(), words = b.remaining() / 4;
        if (b.getInt(base) != MAGIC) {
            b.order(ByteOrder.BIG_ENDIAN);
            if (b.getInt(base) != MAGIC) return out;
        }
        java.util.Set<Integer> coordVars = new java.util.HashSet<>(), loads = new java.util.HashSet<>();
        java.util.Map<Integer, Integer> consts = new java.util.HashMap<>();
        for (int i = 5; i < words; ) {
            int w0 = b.getInt(base + i * 4), count = w0 >>> 16, op = w0 & 0xFFFF;
            if (count == 0 || i + count > words) break; // malformed: stop rather than loop
            int dec = op == OP_DECORATE ? 2 : op == OP_MEMBER_DECORATE ? 3 : -1;
            if (dec > 0 && count > dec + 1 && b.getInt(base + (i + dec) * 4) == DEC_BUILTIN) {
                int builtin = b.getInt(base + (i + dec + 1) * 4);
                if (builtin == BUILTIN_FRAG_COORD) {
                    out.add(Use.FRAG_COORD);
                    if (op == OP_DECORATE) coordVars.add(b.getInt(base + (i + 1) * 4));
                    else out.add(Use.FRAG_COORD_Z); // a redeclared block member: not traced, conservative
                } else if (builtin == BUILTIN_FRAG_DEPTH) out.add(Use.FRAG_DEPTH);
            }
            if (op == OP_CONSTANT && count == 4) consts.put(b.getInt(base + (i + 2) * 4), b.getInt(base + (i + 3) * 4));
            i += count;
        }
        if (coordVars.isEmpty()) return out;
        // pass 2: which uses of FragCoord can read z (SPIR-V puts definitions before uses inside a function: one pass suffices)
        for (int i = 5; i < words && !out.contains(Use.FRAG_COORD_Z); ) {
            int w0 = b.getInt(base + i * 4), count = w0 >>> 16, op = w0 & 0xFFFF;
            if (count == 0 || i + count > words) break;
            int at = base + i * 4;
            switch (op) {
                case OP_NAME, OP_MEMBER_NAME, OP_DECORATE, OP_MEMBER_DECORATE, OP_DECORATE_ID, OP_ENTRY_POINT, OP_VARIABLE -> {} // the definition and the interface list name the variable
                case OP_LOAD -> {
                    if (count >= 4 && coordVars.contains(b.getInt(at + 12))) loads.add(b.getInt(at + 8));
                }
                case OP_ACCESS_CHAIN, OP_IN_BOUNDS_ACCESS_CHAIN -> {
                    if (count >= 5 && coordVars.contains(b.getInt(at + 12))) {
                        Integer c = consts.get(b.getInt(at + 16));
                        if (c == null || c == 2) out.add(Use.FRAG_COORD_Z); // gl_FragCoord.z, or a dynamic index
                    } else if (refs(b, at, count, 3, coordVars)) out.add(Use.FRAG_COORD_Z);
                }
                case OP_COMPOSITE_EXTRACT -> {
                    if (count >= 5 && loads.contains(b.getInt(at + 12))) {
                        if (b.getInt(at + 16) == 2) out.add(Use.FRAG_COORD_Z);
                    } else if (refs(b, at, count, 3, loads)) out.add(Use.FRAG_COORD_Z);
                }
                case OP_VECTOR_SHUFFLE -> {
                    boolean v1 = count >= 5 && loads.contains(b.getInt(at + 12)), v2 = count >= 5 && loads.contains(b.getInt(at + 16));
                    for (int k = 5; k < count && (v1 || v2); k++) {
                        int comp = b.getInt(at + k * 4);
                        if ((v1 && comp == 2) || (v2 && comp == 6)) out.add(Use.FRAG_COORD_Z); // vec4 operands: the second starts at 4
                    }
                }
                default -> {
                    // any other use of the whole vec4 (stored, passed, arithmetic) or of the variable itself: conservative
                    if (refs(b, at, count, 1, loads) || refs(b, at, count, 1, coordVars)) out.add(Use.FRAG_COORD_Z);
                }
            }
            i += count;
        }
        return out;
    }

    private static boolean refs(ByteBuffer b, int at, int count, int from, java.util.Set<Integer> ids) {
        for (int k = from; k < count; k++) if (ids.contains(b.getInt(at + k * 4))) return true;
        return false;
    }

    /** why a precompiled api shader would be wrong on a reversed world, or null when it is safe (MVP-only position, no depth built-ins) */
    public static String unsafeReason(List<String> vertexUniforms, ByteBuffer fragmentSpirv) {
        StringBuilder r = new StringBuilder();
        if (vertexUniforms == null) r.append("no vertex layout (position source unknown)");
        else if (vertexUniforms.contains("ProjMat")) r.append("vertex position from ProjMat (only MVP is reversed)");
        EnumSet<Use> f = scan(fragmentSpirv);
        if (f.contains(Use.FRAG_COORD_Z)) r.append(r.length() > 0 ? ", " : "").append("fragment reads gl_FragCoord.z");
        if (f.contains(Use.FRAG_DEPTH)) r.append(r.length() > 0 ? ", " : "").append("fragment writes gl_FragDepth");
        return r.length() == 0 ? null : r.toString();
    }
}
