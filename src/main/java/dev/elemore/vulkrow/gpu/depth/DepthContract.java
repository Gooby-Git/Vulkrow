package dev.elemore.vulkrow.gpu.depth;

/**
 * the launch-time depth switches, read once at class
 * load (the format is fixed at device creation and every pipeline bakes the convention, so neither flips at runtime: the
 * oracle compare is two launches).
 * <ul>
 *   <li>{@code -Dvulkrow.rw.depthfmt=graph|legacy} (default graph; {@code -Dvulkrow.rw=legacy} also selects legacy): graph = ONE
 *       world depth format, D32_SFLOAT on every vendor. Legacy = the D24S8-first order (NVIDIA / Intel D24S8, AMD
 *       D32F), the oracle until the sweep.</li>
 *   <li>{@code -Dvulkrow.rw.depth=standard|legacy|reversed} (legacy = standard, the oracle): the world depth convention inside Vulkrow's own tiers (Off, No-RT, RT; never
 *       the GLSL pack tier, never the GUI depth). Default standard until the boundary is complete and passed the train's
 *       in-game batch; reversed needs graph depthfmt (a D24 UNORM buffer gains nothing from reversal).</li>
 * </ul>
 */
public final class DepthContract {
    private DepthContract() {}

    /** one D32F world depth on every vendor */
    public static final boolean WORLD_D32F = flag("depthfmt");
    /** reversed infinite Z requested for Vulkrow-owned tiers (needs {@link #WORLD_D32F}) */
    public static final boolean REVERSED_REQUESTED = "reversed".equalsIgnoreCase(System.getProperty("vulkrow.rw.depth", "standard").trim())
            && !"legacy".equalsIgnoreCase(System.getProperty("vulkrow.rw", "graph").trim());
    /**
     * true once the Blaze3D boundary is in the build (DepthPhase state table, reversed MVP, clip
     * epilogue + FragCoord/FragDepth/DepthSampler rewrites as a specialization constant, converted No-RT / temporal reads,
     * reversed Hi-Z). The DEFAULT stays standard until the train's in-game gate.
     */
    public static final boolean R8_BOUNDARY = true;
    public static final boolean REVERSED = REVERSED_REQUESTED && WORLD_D32F && R8_BOUNDARY;

    static boolean flag(String part) {
        String v = System.getProperty("vulkrow.rw." + part);
        if (v == null) v = System.getProperty("vulkrow.rw", "graph");
        return !"legacy".equalsIgnoreCase(v.trim());
    }

    /** the 24-bit-first order of the legacy oracle (Vulkan.use24BitsDepthFormat) */
    public static boolean use24Bits() {
        return !WORLD_D32F;
    }

    public static String describe() {
        return "depth fmt=" + (WORLD_D32F ? "D32F" : "legacy(D24S8-first)") + " convention=" + (REVERSED ? "reversed" : "standard")
                + (REVERSED_REQUESTED && !REVERSED ? (WORLD_D32F ? " (reversed refused: the depth boundary conversion is not in this build)" : " (reversed refused: needs depthfmt=graph)") : "");
    }
}
