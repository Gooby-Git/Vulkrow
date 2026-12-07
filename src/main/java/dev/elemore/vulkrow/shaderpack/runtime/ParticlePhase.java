package dev.elemore.vulkrow.shaderpack.runtime;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * the pack's particle ordering in game (Iris behaviour, fabric MixinLevelRenderer +
 * MixinParticleEngine, read 12ea3bf; nothing copied). Game-free so irisSpecTest checks it.
 * <ul>
 *   <li>AFTER (default): vanilla draws every sheet at its own call after translucent terrain; nothing early.</li>
 *   <li>MIXED (Complementary, BSL, ...): the OPAQUE sheets (opaque, lit, custom, no-render) are drawn early, right before
 *       the entities (after vanilla pushed the camera rotation onto the model-view stack), so they take the pack's
 *       opaque program (gbuffers_particles chain) and the deferred lighting; vanilla's later call draws the rest
 *       (terrain sheet, translucent sheet and any modded sheet) with the translucent programs.</li>
 *   <li>BEFORE: everything is drawn early; vanilla's later call draws nothing.</li>
 * </ul>
 * Iris' OPAQUE phase draws exactly the opaque list (not RENDER_ORDER filtered); its TRANSLUCENT phase draws RENDER_ORDER
 * minus the opaque list. {@link #current} is the render-thread state the ParticleEngine mixin reads; it is
 * {@link Phase#EVERYTHING} outside a pack world frame, so vanilla (no pack) is untouched.
 */
public final class ParticlePhase {
    private ParticlePhase() {
    }

    public enum Phase { EVERYTHING, OPAQUE, TRANSLUCENT, NONE }

    /** render thread only: what the next ParticleEngine.render draws */
    public static Phase current = Phase.EVERYTHING;

    /** the early call's phase (before entities) for a plan ordering, null = no early call */
    public static Phase early(String ordering) {
        return switch (ordering == null ? "AFTER" : ordering) {
            case "MIXED" -> Phase.OPAQUE;
            case "BEFORE" -> Phase.EVERYTHING;
            default -> null;
        };
    }

    /** the phase vanilla's own call (after translucent terrain) runs in, once the early call happened */
    public static Phase late(String ordering) {
        return switch (ordering == null ? "AFTER" : ordering) {
            case "MIXED" -> Phase.TRANSLUCENT;
            case "BEFORE" -> Phase.NONE;
            default -> Phase.EVERYTHING;
        };
    }

    /** the sheets a render call iterates in {@code p}; {@code order} is vanilla's RENDER_ORDER, {@code opaque} the opaque sheets */
    public static <T> List<T> select(List<T> order, List<T> opaque, Phase p) {
        return switch (p) {
            case EVERYTHING -> order;
            case OPAQUE -> opaque;
            case NONE -> List.of();
            case TRANSLUCENT -> without(order, opaque);
        };
    }

    private static <T> List<T> without(List<T> order, Collection<T> drop) {
        List<T> out = new ArrayList<>(order.size()); // copied per call: a mod may add sheets to the order later (Iris does the same)
        for (T t : order)
            if (!drop.contains(t))
                out.add(t);
        return out;
    }
}
