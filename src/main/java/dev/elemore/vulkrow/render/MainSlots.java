package dev.elemore.vulkrow.render;

import dev.elemore.vulkrow.frame.MainGraph.Slot;
import dev.elemore.vulkrow.frame.vk.MainFrame;
import net.vulkanmod.vulkan.Renderer;

/**
 * the host side of the frame graph's segment slots ({@code frame.MainGraph.Slot}). Every Vulkrow-owned
 * out-of-pass recording at a slot point goes through {@link #run}: on the graph path (part {@code slots}) with the slot in
 * this frame's plan and not yet passed, the foreign (VulkanMod) scope is suspended ONCE, the graph enters the slot's
 * segment (unreached slots before it are passed over), the work records outside any scope, and the scope is resumed only if
 * nothing the work did left a pass bound (a main join resumes it itself). Otherwise the legacy break runs
 * ({@code VulkanImage.endPassRunResume}, the oracle) and the slot is marked as wanted, so the next frames' plan has it.
 * <p>
 * Hook stages ({@link #dispatch}): same hooks in the same priority order as before; each contiguous run of Vulkrow's own
 * subscribers is armed and enters the slot LAZILY at its first out-of-pass recording (review of slice 2: a run that records
 * nothing must not break the scope, and mods keep their place between Vulkrow's hooks). Render thread only.
 */
public final class MainSlots {
    private MainSlots() {
    }

    /** a slot wanted within this many frames stays in the plan (no plan flip-flop for work that skips a frame) */
    static final int KEEP_FRAMES = 120;
    private static final long[] WANTED = new long[Slot.VALUES.length];
    private static long frame;
    /** slots run in the graph / through the legacy break (telemetry) */
    public static long statGraph, statLegacy;
    /** runs armed on a slot already passed this frame (one suspend for the run, no graph entry; slice 4) */
    public static long statCoalescedOnly;

    /** frame start (DefaultMainPass, graph path): the slot mask for this frame's plan; 0 with part {@code slots} off */
    public static int beginFrame() {
        frame++;
        if (!dev.elemore.vulkrow.frame.Rw.SLOTS) return 0;
        int m = 0;
        for (Slot s : Slot.VALUES) if (WANTED[s.ordinal()] != 0 && frame - WANTED[s.ordinal()] <= KEEP_FRAMES) m |= s.bit();
        return m;
    }

    /**
     * marks {@code s} wanted (in the next plans' masks for {@link #KEEP_FRAMES}) without entering it: a slot with no hooks
     * of its own whose work cannot run in a plan without it (nav.NavSlotGate)
     */
    public static void want(Slot s) {
        if (dev.elemore.vulkrow.frame.Rw.SLOTS) WANTED[s.ordinal()] = frame;
    }

    /** the frame's main frame when it runs on the graph and {@code s} is ahead in its plan (else null) */
    private static MainFrame ahead(Slot s) {
        if (!net.vulkanmod.vulkan.pass.DefaultMainPass.frameOnGraph) return null;
        if (!(Renderer.getInstance().getMainPass() instanceof net.vulkanmod.vulkan.pass.DefaultMainPass dmp)) return null;
        MainFrame mf = dmp.graphFrame();
        return mf != null && mf.slotAhead(s) ? mf : null;
    }

    private static boolean loggedEnterFailure;

    /** the frame runs on the graph and already entered or passed {@code s} */
    private static boolean passed(Slot s) {
        if (!net.vulkanmod.vulkan.pass.DefaultMainPass.frameOnGraph) return false;
        if (!(Renderer.getInstance().getMainPass() instanceof net.vulkanmod.vulkan.pass.DefaultMainPass dmp)) return false;
        MainFrame mf = dmp.graphFrame();
        return mf != null && mf.slotPassed(s);
    }

    /**
     * Enters {@code s} on {@code mf} (scope already ended). A graph invariant failure is logged once and the frame goes on
     * without the graph (its later slots run their legacy breaks; DefaultMainPass.end presents through the legacy copy when
     * the graph frame is no longer open): never a reason to disable the work itself.
     */
    private static void enter(MainFrame mf, Slot s, Runnable work, boolean host) {
        if (!dev.elemore.vulkrow.frame.Rw.EXT) { // slice 2 shape (the ext oracle): enter, then the work after the slot's entry
            try {
                mf.enterSlot(s);
            } catch (RuntimeException e) {
                enterFailed(mf, s, e);
            }
            work.run();
            return;
        }
        Throwable err;
        try {
            err = host ? mf.enterSlot(s, work) : null; // the work records as the slot's EXTENSION pass
        } catch (RuntimeException e) {
            enterFailed(mf, s, e);
            Runnable w = mf.takePending();
            err = mf.takePendingError(); // the work ran and threw before the graph failed: still the work's failure
            if (w != null) w.run(); // the graph failed before the pass ran: the work still records (legacy position)
            if (err != null) sneaky(err);
            return;
        }
        if (!host) { // slice 4: work that may leave a scope bound (the pack's world pass) runs inside the open segment
            try {
                mf.enterSlot(s);
            } catch (RuntimeException e) {
                enterFailed(mf, s, e);
            }
            work.run();
            return;
        }
        if (err != null) sneaky(err); // the work's own failure, as if it had run directly
    }

    private static void enterFailed(MainFrame mf, Slot s, RuntimeException e) {
        if (!loggedEnterFailure) {
            loggedEnterFailure = true;
            net.vulkanmod.Initializer.LOGGER.error("Vulkrow: frame graph slot {} could not be entered; this frame continues on the legacy path", s, e);
        }
        mf.abandon();
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void sneaky(Throwable t) throws T {
        throw (T) t;
    }

    /**
     * Records {@code work} outside the bound rendering scope at slot {@code s}: in the slot's graph segment when it is ahead,
     * else as the legacy break. {@code work} may itself break or join (both check what is bound).
     */
    public static void run(Slot s, Runnable work) {
        run(s, work, true);
    }

    /**
     * As above; {@code host} false: the work may leave a rendering scope bound (the shader pack's world pass), so it records
     * after the slot's entry, inside the open segment (slice 2 order), never as the slot's EXTENSION pass.
     */
    public static void run(Slot s, Runnable work, boolean host) {
        if (dev.elemore.vulkrow.frame.Rw.SLOTS) WANTED[s.ordinal()] = frame;
        MainFrame mf = ahead(s);
        if (MainPassArbiter.outsideRule(mf != null, false, false, false) == MainPassArbiter.Outside.BREAK) {
            statLegacy++;
            net.vulkanmod.vulkan.texture.VulkanImage.endPassRunResume(work);
            return;
        }
        statGraph++;
        net.vulkanmod.vulkan.texture.VulkanImage.endPassRunResume(() -> enter(mf, s, work, host), net.vulkanmod.vulkan.texture.VulkanImage.RESUME_IF_UNBOUND);
    }

    // ------------------------------------------------------------------------------------------------ hook stages (lazy)

    /** the slot armed by the current run of Vulkrow's subscribers (null: none) and whether the run entered it */
    private static Slot armedSlot;
    private static MainFrame armedFrame;
    private static boolean entered;
    private static Slot dispatchSlot;
    /** a run of Vulkrow's own subscribers is executing (slice 3: their api-4 calls keep the run's lazy entry) */
    private static boolean inRun;

    private static final dev.elemore.vulkrow.apiimpl.FrameHooks.Runs RUNS = new dev.elemore.vulkrow.apiimpl.FrameHooks.Runs() {
        public void begin() {
            inRun = true;
            MainFrame mf = ahead(dispatchSlot);
            // a slot already entered this frame (the pack's segment ran before the stage's hooks, or an
            // earlier run of the stage) still coalesces the run's breaks into one suspend, just without a second entry
            armedSlot = mf != null || passed(dispatchSlot) ? dispatchSlot : null;
            armedFrame = mf;
            entered = false;
        }

        public void end() {
            inRun = false;
            boolean was = entered;
            armedSlot = null;
            armedFrame = null;
            entered = false;
            if (was) net.vulkanmod.vulkan.texture.VulkanImage.resumeSuspended();
        }
    };

    /** true while a run of Vulkrow's subscribers has an armed slot (VulkanImage.endPassRunResume asks; one static read) */
    public static boolean armed() {
        return armedSlot != null;
    }

    /**
     * The first out-of-pass recording of an armed run (VulkanImage.endPassRunResume): ends the bound pass, enters the slot,
     * records, and leaves the pass SUSPENDED (the run's end resumes it unless a join bound main meanwhile), so the run's
     * next out-of-pass recordings find nothing bound and record without a break of their own. False: not the first (the
     * caller breaks as before: a join resumed main since).
     */
    public static boolean lazyEnter(Runnable record) {
        MainFrame mf = armedFrame;
        Slot s = armedSlot;
        MainPassArbiter.Outside rule = MainPassArbiter.outsideRule(mf != null, mf == null, true, entered);
        if (rule == MainPassArbiter.Outside.RECORD) return false;
        entered = true;
        if (rule == MainPassArbiter.Outside.SUSPEND_ONLY) { // slot passed already (slice 4): suspend only, no entry
            statCoalescedOnly++;
            net.vulkanmod.vulkan.texture.VulkanImage.endPassRunResume(record, net.vulkanmod.vulkan.texture.VulkanImage.SUSPEND);
            return true;
        }
        statGraph++;
        net.vulkanmod.vulkan.texture.VulkanImage.endPassRunResume(() -> enter(mf, s, record, true), net.vulkanmod.vulkan.texture.VulkanImage.SUSPEND);
        return true;
    }

    /**
     * Hook stage {@code stage} at slot {@code s}: same hooks, same priority order as before. Each contiguous run of Vulkrow's own
     * subscribers is ARMED: the first of them that records outside the pass ends the scope and enters the slot, the others
     * of the run then record without breaks of their own (up to the first main join, which resumes main), and the scope is
     * resumed at the run's end. A run that records nothing out of pass costs nothing (no break, the slot is passed over).
     */
    public static void dispatch(Slot s, dev.elemore.vulkrow.api.FrameStage stage) {
        boolean internal = dev.elemore.vulkrow.frame.Rw.SLOTS && dev.elemore.vulkrow.apiimpl.FrameHooks.countInternal(stage) != 0;
        boolean mods = dev.elemore.vulkrow.frame.Rw.SLOTS && dev.elemore.vulkrow.frame.Rw.EXT && dev.elemore.vulkrow.apiimpl.FrameHooks.countOnPath(stage) != 0;
        if (!internal && !mods) {
            dev.elemore.vulkrow.apiimpl.FrameHooks.dispatch(stage);
            return;
        }
        if (internal) WANTED[s.ordinal()] = frame; // mods-only stages want the slot when their hooks record outside (outside())
        Slot outer = dispatchSlot; // review: a hook that dispatches a nested stage must not clobber this one
        dispatchSlot = s;
        try {
            dev.elemore.vulkrow.apiimpl.FrameHooks.dispatch(stage, internal ? RUNS : null);
        } finally {
            dispatchSlot = outer;
        }
    }

    /**
     * api-4 out-of-pass work ({@code VulkrowGpuDevice.runOutsideMainPass}, its main colour copy). Inside a
     * run of Vulkrow's subscribers: the run's lazy slot entry (as before). Inside a MOD's hook at a slot stage (part {@code ext}):
     * the slot, as {@link #run} (the slot's EXTENSION pass when it is the slot's first work, resumed at once so the mod finds
     * the pass bound again). Anywhere else: the legacy break. The api-4 upload routes see the same "no pass bound" state in
     * every branch (GpuCore's five-route table is unchanged).
     */
    public static void outside(Runnable work) {
        Slot s = dispatchSlot;
        if (s == null || inRun || !dev.elemore.vulkrow.frame.Rw.EXT || !dev.elemore.vulkrow.frame.Rw.SLOTS) {
            net.vulkanmod.vulkan.texture.VulkanImage.endPassRunResume(work);
            return;
        }
        statExt++;
        run(s, work);
    }

    /**
     * enters slot {@code s} (a slot without hooks of its own: NAV_SKY, NAV_POST) so the executor steps the
     * graph passes declared there (MainGraph.SlotPasses). Inside a run of Vulkrow's subscribers this IS the run's lazy entry
     * (one suspend for the run, resumed at its end); elsewhere the scope is suspended, the slot entered and the scope resumed
     * if nothing is bound. Marks the slot wanted. False: the slot is not ahead in this frame's graph plan, or the graph failed
     * to enter it (logged once, frame continues on the legacy path): the caller records its work the legacy way.
     */
    public static boolean enterPasses(Slot s) {
        return enterPasses(s, null);
    }

    /** As above; {@code around} wraps the entry (runs with nothing bound; GpuCore.outsideBracket: upload drain / settle) */
    public static boolean enterPasses(Slot s, java.util.function.Consumer<Runnable> around) {
        if (dev.elemore.vulkrow.frame.Rw.SLOTS) WANTED[s.ordinal()] = frame;
        MainFrame mf = ahead(s);
        MainPassArbiter.Outside rule = MainPassArbiter.outsideRule(mf != null, false, armedSlot != null, false);
        if (rule == MainPassArbiter.Outside.BREAK) return false;
        statGraph++;
        enterOk = true;
        enterFrame = mf;
        enterSlot = s;
        enterAround = around;
        if (rule == MainPassArbiter.Outside.ENTER_SUSPEND) {
            entered = true; // the run's end resumes the scope
            net.vulkanmod.vulkan.texture.VulkanImage.endPassRunResume(ENTER, net.vulkanmod.vulkan.texture.VulkanImage.SUSPEND);
        } else {
            net.vulkanmod.vulkan.texture.VulkanImage.endPassRunResume(ENTER, net.vulkanmod.vulkan.texture.VulkanImage.RESUME_IF_UNBOUND);
        }
        enterFrame = null;
        enterAround = null;
        return enterOk;
    }

    private static boolean enterOk;
    private static MainFrame enterFrame;
    private static Slot enterSlot;
    private static java.util.function.Consumer<Runnable> enterAround;
    private static final Runnable ENTER_SLOT = MainSlots::enterSlotNow;
    private static final Runnable ENTER = () -> {
        if (enterAround != null) enterAround.accept(ENTER_SLOT);
        else enterSlotNow();
    };

    private static void enterSlotNow() {
        try {
            enterFrame.enterSlot(enterSlot);
        } catch (RuntimeException e) {
            enterOk = false;
            enterFailed(enterFrame, enterSlot, e);
        }
    }

    /** the frame's main frame when it runs on the graph (null: legacy frame) */
    public static MainFrame graphFrame() {
        if (!net.vulkanmod.vulkan.pass.DefaultMainPass.frameOnGraph) return null;
        if (!(Renderer.getInstance().getMainPass() instanceof net.vulkanmod.vulkan.pass.DefaultMainPass dmp)) return null;
        MainFrame mf = dmp.graphFrame();
        return mf != null && mf.open() ? mf : null;
    }

    /** api-4 out-of-pass calls made by mods' hooks routed to their stage's slot (telemetry) */
    public static long statExt;
}
