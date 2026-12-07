package dev.elemore.vulkrow.nav;

import dev.elemore.vulkrow.frame.MainGraph;
import dev.elemore.vulkrow.render.MainSlots;

/**
 * The main-graph entry rule of a No-RT chain that owns a slot with no
 * hooks of its own (NAV_SKY: the sky chain, NAV_POST: the post chain). A slot is in a plan only while it was WANTED within
 * MainSlots.KEEP_FRAMES, and a plan without the slot has none of the chain's per-frame imports bound (NavRuntime.graphBind:
 * sun / moon / bloom ids stay 0). The old rule marked the slot wanted only after those imports matched, so with the celestial
 * textures loaded (or bloom on) the slot never entered a plan: both chains stayed on their own executors, the main plan had no
 * sky.octaMap, NortChain declared no water passes although the key said water. The slot is now wanted as soon as the frame's
 * layout declares the chain; the next plan has it, its imports bind, and the chain enters.
 */
public final class NavSlotGate {
    private NavSlotGate() {
    }

    public enum Gate {
        /** the layout does not declare the chain: legacy executor, slot not wanted */
        LEGACY,
        /** declared but this plan cannot run it (another layout, or its imports are not this frame's): legacy now, slot wanted */
        WANT,
        /** enter the slot */
        ENTER
    }

    /**
     * {@code declared}: this frame's layout declares the chain; {@code planned}: the current plan was declared with this layout
     * (and on the image the hook draws to); {@code bound}: the plan's per-frame imports are what the hook sees now. Marks
     * {@code s} wanted unless LEGACY. No allocation.
     */
    public static Gate gate(MainGraph.Slot s, boolean declared, boolean planned, boolean bound) {
        if (!declared) return Gate.LEGACY;
        MainSlots.want(s);
        return planned && bound ? Gate.ENTER : Gate.WANT;
    }
}
