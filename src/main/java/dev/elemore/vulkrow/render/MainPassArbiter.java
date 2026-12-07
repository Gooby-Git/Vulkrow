package dev.elemore.vulkrow.render;

/**
 * interaction matrix of everything that ends, resumes or redirects Vulkrow's main pass, free of Vulkan so it is
 * tested offline ({@code ./gradlew interactionTest}). Four actors:
 * <ul>
 *   <li><b>R</b> render scale's world phase (DefaultMainPass.beginWorld / endWorld): the main target IS the render-size
 *       world set while it is open.</li>
 *   <li><b>W</b> the shader pack's world pass (behind {@code vulkrow.pack.world.split}): its own attachments
 *       (pack gbuffers) are open between a substituted bind and the next foreign recording; Vulkrow's pass is ended
 *       meanwhile.</li>
 *   <li><b>J</b> an api 4.1 mod joining the main pass ({@code beginRendering(mainColor(), mainDepth())}).</li>
 *   <li><b>O</b> api 4.1 {@code runOutsideMainPass(work)} and Vulkrow's own <b>P</b> = VulkanImage.endPassRunResume /
 *       {@link PassResume}: end the bound pass, record, resume on the ACTIVE set, drop Vulkrow's bound-state cache and
 *       re-apply dynamic state. O is implemented AS P (one mechanism).</li>
 * </ul>
 * Rules (who may be active together, who wins):
 * <ol>
 *   <li>R + W: FORBIDDEN. Render scale runs under a pack (render size, bicubic upscale before the hand, no
 *       FSR); the world pass (default-off switch) still refuses an open world phase and turns itself off for the session
 *       with one log line ({@link #worldPassRefusal}); the pack continues terrain-only full mode.</li>
 *   <li>W yields to everything: any J, O, P, render pass begin or end closes W's attachments first and resumes Vulkrow's
 *       pass; the next substituted bind re-opens them. W never records inside another recording.</li>
 *   <li>R + J, R + O, R + P: allowed; J joins the render-size world set (tokens report its size), O / P resume on it.</li>
 *   <li>J + O: FORBIDDEN (O inside an open join): refused with IllegalStateException, the join stays valid.</li>
 *   <li>J while a foreign (mod off-screen) pass is bound: FORBIDDEN, refused; J needs Vulkrow's main target or no pass.</li>
 *   <li>O inside O, P inside O: allowed; the inner one finds no pass bound and just records.</li>
 *   <li>DefaultMainPass.end closes whatever is open (R, then W through endRenderPass) before the swapchain copy; a
 *       frame that ends with W still live (WorldRenderEvents.END skipped) turns W off with one line.</li>
 * </ol>
 * the LOOK is a third axis. {@link Look}: RASTER (Vulkrow's own picture), PACK (Navidson through the loader: its
 * post chain and, behind its switches, W), RT (Vulkrow's ray tracing; actor <b>T</b> = the RT recording at WORLD_START).
 * <ol start="8">
 *   <li>PACK + RT: FORBIDDEN, the Look switch decides ({@link #resolveLook}). The configured Look (launch property
 *       {@code vulkrow.rt.look}, else vulkrow.json {@code look}) wins when both are asked for: Look RAY_TRACED + {@code
 *       vulkrow.pack.enabled} = the pack path stays off with ONE line ({@link #packRefusal}); Look NAVIDSON = RT is not
 *       requested at all (no device features, nothing registered). RT selected but not running (no hardware, dev gate
 *       off, failure) = RASTER, never the pack silently. Hence T + W never meet; the world pass also refuses while RT
 *       runs ({@link #worldPassRefusal(boolean, boolean)}) in case a runtime switch tries.</li>
 *   <li>RT + R (render scale, FSR): ALLOWED. RT targets are render-size (the R world set's size), T records through P
 *       (VulkanImage.endPassRunResume) at WORLD_START and resumes on the ACTIVE set; RT's output (when its passes are
 *       wired) is composed INSIDE the world phase, before endWorld, i.e. before the upscaler cut, exactly where the
 *       raster world picture ends today.</li>
 *   <li>RT + J / O (api-4 mods, Vista): ALLOWED, unchanged. T is a P like any other and cannot be inside J (it runs at
 *       WORLD_START, before any mod joins). Vista's LODs stay RASTER in v1: Vista draws them UNDER the near terrain in the
 *       world phase (BLEND_UNDER, depth-tested), after T; the RT compose stage (NOT wired in int-4: this build builds
 *       acceleration structures only) will sit AFTER Vista's composite and before the upscaler cut, replacing lighting
 *       only where the RT G-buffer has residency geometry and passing raster/LOD pixels through elsewhere. So far LODs are
 *       a raster backdrop behind the RT image.</li>
 *   <li>RT off: none of the above runs; T is not even registered (the frame hook exists only on a device created
 *       with the RT features).</li>
 * </ol>
 */
public final class MainPassArbiter {
    private MainPassArbiter() {}

    /** what the arbiter needs from the renderer (game: Renderer / DefaultMainPass / SubstitutionHook; tests: fakes) */
    public interface Hooks extends PassResume.Hooks {
        /** W: close the pack world pass's attachments if open (resumes Vulkrow's pass). One volatile read when off. */
        void closePackWorldPass();

        /** the bound pass is Vulkrow's main target (any phase) */
        boolean mainTargetBound();

        /** begin Vulkrow's main pass (LOAD) on the active set */
        void resumeMain();

        /** int-2b: the frame command buffer's bound pipeline + dynamic state (PassResume binds Vulkrow's pipeline again) */
        CmdState cmdState();
    }

    /** O / P: end the bound pass (W first), record, resume, invalidate, re-apply */
    public static void runOutside(Hooks h, Runnable work) {
        h.closePackWorldPass();
        PassResume.run(h, h.cmdState(), work);
    }

    /**
     * rules O and P on the frame graph (what out-of-pass work at a slot does). J is unchanged on the graph:
     * a join binds Vulkrow's main target ({@link #prepareJoin}), whose scope the slot's span segment hands to the foreign
     * recorder, so a join inside a slot's work resumes main itself and the slot never resumes a second scope.
     * <ul>
     *   <li>{@code BREAK}: the legacy break (end, record, resume): the frame is not on the graph, or the slot is not ahead
     *       and no run is armed on it.</li>
     *   <li>{@code ENTER_RESUME}: the slot is ahead: suspend once, enter the slot (its EXTENSION pass / declared passes
     *       record), resume the scope only if nothing is bound (a join resumed main itself).</li>
     *   <li>{@code ENTER_SUSPEND}: the first out-of-pass recording of an armed run of Vulkrow's subscribers on a slot ahead:
     *       enter and stay suspended; the run's end resumes.</li>
     *   <li>{@code SUSPEND_ONLY}: an armed run on a slot the frame already passed: one suspend for the run, no entry.</li>
     *   <li>{@code RECORD}: a later recording of a run that already entered: nothing is bound (or a join bound main since,
     *       then the plain break applies): no break of its own.</li>
     * </ul>
     */
    public enum Outside { BREAK, ENTER_RESUME, ENTER_SUSPEND, SUSPEND_ONLY, RECORD }

    /** the graph rule for O / P at a slot (see {@link Outside}); pure: interactionTest walks the whole table */
    public static Outside outsideRule(boolean slotAhead, boolean slotPassed, boolean armedRun, boolean runEntered) {
        if (armedRun) {
            if (runEntered) return Outside.RECORD;
            if (slotAhead) return Outside.ENTER_SUSPEND;
            return slotPassed ? Outside.SUSPEND_ONLY : Outside.BREAK;
        }
        return slotAhead ? Outside.ENTER_RESUME : Outside.BREAK;
    }

    /** J: make Vulkrow's main target the bound pass, or refuse. W yields first. */
    public static void prepareJoin(Hooks h) {
        h.closePackWorldPass();
        if (!h.passBound())
            h.resumeMain();
        else if (!h.mainTargetBound())
            throw new IllegalStateException("api 4.1 main target: another render pass is bound (a mod framebuffer): join from a world stage");
    }

    /** rule 1: null = the world pass may run this frame, else the one-line reason it turns off */
    public static String worldPassRefusal(boolean renderScaleWorldPhase) {
        return renderScaleWorldPhase
                ? "render scale world phase is open: the pack world pass needs the display set (render scale under a pack: world split off)"
                : null;
    }

    /** rules 1 + 8: as above, and never while ray tracing runs (the Look switch keeps them apart) */
    public static String worldPassRefusal(boolean renderScaleWorldPhase, boolean rtRunning) {
        if (rtRunning) return "ray tracing is the Look this session: the pack world pass stays off (the Look switch picks one)";
        return worldPassRefusal(renderScaleWorldPhase);
    }

    /** the three looks */
    public enum Look { RASTER, PACK, RT }

    /**
     * rule 8: what actually renders.
     * @param lookRt     the configured Look is RAY_TRACED (else NAVIDSON)
     * @param rtRunning  RT runs (device features present, dev gate on, no failure)
     * @param packLoaded the pack path is active
     */
    public static Look resolveLook(boolean lookRt, boolean rtRunning, boolean packLoaded) {
        if (lookRt) return rtRunning ? Look.RT : Look.RASTER;
        return packLoaded ? Look.PACK : Look.RASTER;
    }

    /** rule 8: null = the pack path may turn on, else the ONE line saying why it stays off */
    public static String packRefusal(boolean lookRt) {
        return lookRt ? "the Look is ray tracing (vulkrow.rt.look / vulkrow.json look = RAY_TRACED): the shader pack path stays off; "
                + "the Look switch picks one (set Look to Navidson for the pack)" : null;
    }
}
