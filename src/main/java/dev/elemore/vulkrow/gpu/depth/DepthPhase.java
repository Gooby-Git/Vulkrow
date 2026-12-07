package dev.elemore.vulkrow.gpu.depth;

/**
 * the depth convention of the draws being
 * recorded now. Reversed only while the world is drawn (GameRenderer.renderLevel, hand included) on a launch with
 * {@link DepthContract#REVERSED} and no shader pack active; the GUI, the pack tier and everything outside the level stay
 * standard. Game threads see only the render thread's view (single writer, the render thread).
 * <p>
 * While {@link #reversed} is true: Blaze3D depth funcs are mirrored and the pipeline state carries
 * {@code PipelineState.DepthState.REVERSED_BIT} (the pipeline's specialization constant {@link DepthEpilogue#SPEC_ID} is
 * true: clip epilogue for vertex shaders without MVP, FragCoord.z / FragDepth / DepthSampler conversions), depth clears
 * write {@code 1 - v}, depth bias is negated, and the GPU MVP gets the exact reversed projection
 * ({@link DepthMath#reversedInfinite}). The CPU-side matrices (RenderSystem, frustums, mods) never change.
 * <p>
 * {@link #worldReversed} is the convention of the WORLD DEPTH CONTENT of this frame (set when the phase starts, kept until
 * the next frame's start), for readers that run after the phase ended (temporal velocity / FSR inputs).
 */
public final class DepthPhase {
    private DepthPhase() {}

    /** the draws recorded now go into a reversed depth buffer */
    public static boolean reversed;
    /** the world depth of the current frame holds reversed values (the last world phase of this frame was reversed) */
    public static boolean worldReversed;
    /** world phases entered (diagnostics: DepthReversedReplay, the startup line) */
    public static long phases;

    /** VRenderSystem installs this: recompute the GPU MVP and re-issue the depth bias with the new sign */
    public static Runnable onToggle = () -> {};
    /** shader-pack activity probe (installed by the pack runtime when it loads); a pure default for the offline tests */
    public static java.util.function.BooleanSupplier packActive = () -> false;

    /**
     * a foreign shader that cannot be rewritten (api-3 {@code VulkrowShaders.compileSpirv} SPIR-V with ProjMat in
     * its vertex layout, or FragCoord / FragDepth built-ins) was registered: the world stays standard for the rest of the session
     * (as with a shader pack), so it never draws into a reversed buffer. Null = none. Set once, logged once.
     */
    public static volatile String foreignVeto;

    /** a shader that would be silently wrong on a reversed world: the world phase is standard from the next frame on */
    public static synchronized void vetoForeign(String reason) {
        if (foreignVeto != null || !DepthContract.REVERSED) return;
        foreignVeto = reason;
        org.slf4j.LoggerFactory.getLogger("Vulkrow").warn("Vulkrow depth: reversed Z off for this session (the world stays standard, as with a shader pack): {}", reason);
    }

    /** the phase decision: reversed launch and no pack (the GLSL tier owns its depth semantics: always standard) */
    public static boolean wants(boolean reversedLaunch, boolean packActive) {
        return reversedLaunch && !packActive;
    }

    /**
     * the decision {@link #beginWorld} will take this frame (reversed launch, no foreign veto, no pack): MainFrame puts it in
     * the main graph key ({@code MainGraph.Key.worldDepth}) before the world phase starts. Standard launches: no probe.
     */
    public static boolean plannedWorldReversed() {
        return DepthContract.REVERSED && foreignVeto == null && wants(true, packActive.getAsBoolean());
    }

    /** GameRenderer.renderLevel HEAD */
    public static void beginWorld() {
        boolean r = plannedWorldReversed();
        worldReversed = r;
        if (r) phases++;
        set(r);
    }

    /** GameRenderer.renderLevel RETURN (after the hand): the GUI that follows is standard */
    public static void endWorld() {
        set(false);
    }

    /** test / recovery hook: force the phase (a world-render exception must not leave the GUI reversed) */
    public static void set(boolean r) {
        if (reversed == r) return;
        reversed = r;
        onToggle.run();
    }

    // ---- the state table, applied at the Blaze3D sinks (GL enums / clear values / bias as the game issues them) ----

    /** GL depth func as recorded now */
    public static int func(int glFunc) {
        return reversed ? DepthMath.mirrorFunc(glFunc) : glFunc;
    }

    /** a depth clear value as written now */
    public static float clearValue(float standard) {
        return reversed ? DepthMath.mirrorClear(standard) : standard;
    }

    /** a depth bias factor (constant or slope) as recorded now */
    public static float bias(float b) {
        return reversed ? DepthMath.mirrorBias(b) : b;
    }

    /** a depth value read back from the world depth (glReadPixels / api readback of a world depth), as game (standard) depth */
    public static float readback(float d) {
        return worldReversed ? DepthMath.toGameStandard(d) : d;
    }
}
