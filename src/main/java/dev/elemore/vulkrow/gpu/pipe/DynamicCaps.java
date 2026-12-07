package dev.elemore.vulkrow.gpu.pipe;

import org.lwjgl.vulkan.EXTExtendedDynamicState2;
import org.lwjgl.vulkan.EXTExtendedDynamicState3;

import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK13.*;

/**
 * which pipeline state groups can be DYNAMIC on a device, and the VkDynamicState values of a group set.
 * <ul>
 *   <li>{@link #CORE_13}: Vulkan 1.3 core (extended_dynamic_state + the core part of extended_dynamic_state2, no feature bit):
 *       cull mode, front face, topology WITHIN its class, depth test / write / compare.</li>
 *   <li>{@link #EDS3}: VK_EXT_extended_dynamic_state3 (RADV and lavapipe expose it) adds blend enable,
 *       blend equation, colour write mask, polygon mode, logic-op enable; {@link #LOGIC_OP} is the optional EDS2 feature.
 *       DeviceProfile enables each bit where offered; {@link #of} gives the groups a device really has.</li>
 *   <li>{@link #DEPTH_BIAS}, {@link #LINE_WIDTH}: Vulkan 1.0 dynamic states, not capabilities: a creator whose draws set them (Blaze3D:
 *       every pipeline has dynamic depth bias with depthBiasEnable on, line pipelines also line width) adds them to its keys.</li>
 * </ul>
 * Viewport and scissor are always dynamic (every Vulkrow pipeline), so they are not a group here.
 */
public record DynamicCaps(int mask) {
    public static final int CULL_MODE = 1, FRONT_FACE = 1 << 1, TOPOLOGY = 1 << 2, DEPTH_TEST = 1 << 3, DEPTH_WRITE = 1 << 4,
            DEPTH_COMPARE = 1 << 5, BLEND_ENABLE = 1 << 6, BLEND_EQUATION = 1 << 7, WRITE_MASK = 1 << 8, POLYGON_MODE = 1 << 9,
            LOGIC_OP_ENABLE = 1 << 10, LOGIC_OP = 1 << 11, DEPTH_BIAS = 1 << 12, LINE_WIDTH = 1 << 13;

    public static final DynamicCaps NONE = new DynamicCaps(0);
    public static final DynamicCaps CORE_13 = new DynamicCaps(CULL_MODE | FRONT_FACE | TOPOLOGY | DEPTH_TEST | DEPTH_WRITE | DEPTH_COMPARE);
    public static final DynamicCaps EDS3 = new DynamicCaps(CORE_13.mask | BLEND_ENABLE | BLEND_EQUATION | WRITE_MASK | POLYGON_MODE | LOGIC_OP_ENABLE | LOGIC_OP);

    /**
     * The groups {@code p}'s device can make dynamic: the 1.3 core set always (baseline 1.4), plus each EDS3 / EDS2-logicOp group
     * DeviceProfile enabled (where offered; RADV, lavapipe, ANV, NVIDIA expose all five EDS3 bits in their device profiles; AMD's Windows
     * driver lacks extendedDynamicState2LogicOp; a device without the extension keeps CORE_13).
     */
    public static DynamicCaps of(dev.elemore.vulkrow.vk.DeviceProfile p) {
        int m = CORE_13.mask;
        if (p.eds3BlendEnable()) m |= BLEND_ENABLE;
        if (p.eds3BlendEquation()) m |= BLEND_EQUATION;
        if (p.eds3WriteMask()) m |= WRITE_MASK;
        if (p.eds3PolygonMode()) m |= POLYGON_MODE;
        if (p.eds3LogicOpEnable()) m |= LOGIC_OP_ENABLE;
        if (p.eds2LogicOp()) m |= LOGIC_OP;
        return new DynamicCaps(m);
    }

    public boolean has(int groups) {
        return (mask & groups) == groups;
    }

    /** the groups a VK_EXT_graphics_pipeline_library part owns (its library must carry their dynamic states) */
    public static int groupsOf(int part) {
        return switch (part) {
            case PipelineKey.PART_VERTEX_INPUT -> TOPOLOGY;
            case PipelineKey.PART_PRE_RASTER -> CULL_MODE | FRONT_FACE | POLYGON_MODE | DEPTH_BIAS | LINE_WIDTH;
            case PipelineKey.PART_FRAGMENT_SHADER -> DEPTH_TEST | DEPTH_WRITE | DEPTH_COMPARE;
            case PipelineKey.PART_FRAGMENT_OUTPUT -> BLEND_ENABLE | BLEND_EQUATION | WRITE_MASK | LOGIC_OP_ENABLE | LOGIC_OP;
            default -> throw new IllegalArgumentException("part " + part);
        };
    }

    /** the VkDynamicState list for {@code groups}; viewport + scissor first when {@code viewport} (the pre-raster part, or monolithic) */
    public static int[] vkStates(int groups, boolean viewport) {
        List<Integer> s = new ArrayList<>();
        if (viewport) {
            s.add(VK_DYNAMIC_STATE_VIEWPORT);
            s.add(VK_DYNAMIC_STATE_SCISSOR);
        }
        if ((groups & CULL_MODE) != 0) s.add(VK_DYNAMIC_STATE_CULL_MODE);
        if ((groups & FRONT_FACE) != 0) s.add(VK_DYNAMIC_STATE_FRONT_FACE);
        if ((groups & TOPOLOGY) != 0) s.add(VK_DYNAMIC_STATE_PRIMITIVE_TOPOLOGY);
        if ((groups & DEPTH_TEST) != 0) s.add(VK_DYNAMIC_STATE_DEPTH_TEST_ENABLE);
        if ((groups & DEPTH_WRITE) != 0) s.add(VK_DYNAMIC_STATE_DEPTH_WRITE_ENABLE);
        if ((groups & DEPTH_COMPARE) != 0) s.add(VK_DYNAMIC_STATE_DEPTH_COMPARE_OP);
        if ((groups & BLEND_ENABLE) != 0) s.add(EXTExtendedDynamicState3.VK_DYNAMIC_STATE_COLOR_BLEND_ENABLE_EXT);
        if ((groups & BLEND_EQUATION) != 0) s.add(EXTExtendedDynamicState3.VK_DYNAMIC_STATE_COLOR_BLEND_EQUATION_EXT);
        if ((groups & WRITE_MASK) != 0) s.add(EXTExtendedDynamicState3.VK_DYNAMIC_STATE_COLOR_WRITE_MASK_EXT);
        if ((groups & POLYGON_MODE) != 0) s.add(EXTExtendedDynamicState3.VK_DYNAMIC_STATE_POLYGON_MODE_EXT);
        if ((groups & LOGIC_OP_ENABLE) != 0) s.add(EXTExtendedDynamicState3.VK_DYNAMIC_STATE_LOGIC_OP_ENABLE_EXT);
        if ((groups & LOGIC_OP) != 0) s.add(EXTExtendedDynamicState2.VK_DYNAMIC_STATE_LOGIC_OP_EXT);
        if ((groups & DEPTH_BIAS) != 0) s.add(VK_DYNAMIC_STATE_DEPTH_BIAS);
        if ((groups & LINE_WIDTH) != 0) s.add(VK_DYNAMIC_STATE_LINE_WIDTH);
        int[] out = new int[s.size()];
        for (int i = 0; i < out.length; i++) out[i] = s.get(i);
        return out;
    }

    /**
     * the representative of a topology's class (point / line / triangle / patch list): without
     * dynamicPrimitiveTopologyUnrestricted a dynamic topology may only change within the class the pipeline was built with
     */
    public static int topologyClass(int topology) {
        return switch (topology) {
            case VK_PRIMITIVE_TOPOLOGY_POINT_LIST -> VK_PRIMITIVE_TOPOLOGY_POINT_LIST;
            case VK_PRIMITIVE_TOPOLOGY_LINE_LIST, VK_PRIMITIVE_TOPOLOGY_LINE_STRIP, VK_PRIMITIVE_TOPOLOGY_LINE_LIST_WITH_ADJACENCY,
                 VK_PRIMITIVE_TOPOLOGY_LINE_STRIP_WITH_ADJACENCY -> VK_PRIMITIVE_TOPOLOGY_LINE_LIST;
            case VK_PRIMITIVE_TOPOLOGY_PATCH_LIST -> VK_PRIMITIVE_TOPOLOGY_PATCH_LIST;
            default -> VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
        };
    }
}
