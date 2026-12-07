package dev.elemore.vulkrow.temporal;

import dev.elemore.vulkrow.memory.MemoryGuard;
import dev.elemore.vulkrow.upscale.ImageRef;
import dev.elemore.vulkrow.upscale.UpscaleInputs;
import dev.elemore.vulkrow.upscale.fsr.FsrUpscaler;
import dev.elemore.vulkrow.upscale.fsr.NativeLoader;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;

import static org.lwjgl.vulkan.VK10.*;

/**
 * FSR 3.1 ({@link FsrUpscaler}, AMD SDK 1.1.4 + shim) behind {@link UpscalerAdapter}.
 * <ul>
 *   <li>Availability ({@link #usable}): native library loads, the device features were enabled at launch
 *   ({@link dev.elemore.vulkrow.vk.DeviceProfile#fsrCapable}), and no failure since the last mode/size change. Otherwise bilinear, with ONE log
 *   line naming the reason ({@link #reason}; the settings row shows it).</li>
 *   <li>Context lifetime ({@link FsrSession}): created on the first FSR frame and whenever render or display size or the
 *   flags change; the old context is destroyed through a deferred frame op (MemoryManager.addFrameOp: runs when this
 *   frame slot comes round again, i.e. after every frame that could have used it finished). Creating needs no idle GPU
 *   (FFX only allocates new resources); destroying does, hence the deferral.</li>
 *   <li>Memory: the SDK's estimate is checked against Vulkrow's budget BEFORE create (MemoryGuard.allowOptional);
 *   refusal = bilinear + one log line. After create the context's real bytes (memoryUsageBytes: SDK internal + shared
 *   images) are counted in MemoryGuard.EXTERNAL until destroy (FFX allocates outside VMA).</li>
 *   <li>Flags: DEPTH_INFINITE (standard Z, near 0.05, infinite far), AUTO_EXPOSURE, LDR colour (RGBA8 scene); shim
 *   NO_FP16 unless shaderFloat16 + shaderInt16 + 16-bit storage were enabled.</li>
 *   <li>Layouts: inputs SHADER_READ_ONLY, output (display colour, STORAGE usage when the features are on) GENERAL, as
 *   the shim declares them; the shim's backend restores those after the dispatch; then the output goes back to
 *   COLOR_ATTACHMENT for the GUI pass (explicit barrier: VulkanImage's helper knows no GENERAL).</li>
 * </ul>
 */
public final class FsrAdapter implements UpscalerAdapter {
    public static final FsrAdapter INSTANCE = new FsrAdapter();

    private final FsrSession session = new FsrSession(new FsrSession.Backend() {
        @Override public FsrUpscaler create(int flags, int shim, int rw, int rh, int dw, int dh) {
            dev.elemore.vulkrow.diag.FeatureFailures.inject("fsr"); // test seam: FsrSession turns a throw into bilinear + one line
            VkDevice d = Vulkan.getVkDevice();
            return FsrUpscaler.create(d.getPhysicalDevice().getInstance().address(), d.getPhysicalDevice().address(), d.address(), 0L,
                    flags, shim, rw, rh, dw, dh);
        }
        @Override public boolean allow(long bytes) { // per-context ceiling of the share table + the guard's total
            return bytes <= dev.elemore.vulkrow.memory.MemoryShares.Owner.FSR.ceiling(MemoryGuard.BUDGET.cap()) && MemoryGuard.allowOptional(bytes);
        }
        @Override public void account(long bytes) { MemoryGuard.addExternal(bytes); }
        @Override public void destroyLater(Runnable r) { MemoryManager.getInstance().addFrameOp(r); }
        @Override public void log(String msg) { Initializer.LOGGER.warn("Vulkrow upscale: {}", msg); }
    });

    private FsrAdapter() {}

    @Override public String name() { return "fsr3.1"; }
    @Override public boolean temporal() { return true; }
    @Override public boolean wantsVelocity() { return true; }

    /** -Dvulkrow.fsr.debugChecking=true: FFX debug checker (create flag); its messages go to Vulkrow's log, each distinct one once. */
    public static final String DEBUG_CHECKING_PROPERTY = "vulkrow.fsr.debugChecking";
    /** -Dvulkrow.fsr.debugView=true: SDK debug view drawn into the output (dispatch flag). */
    public static final String DEBUG_VIEW_PROPERTY = "vulkrow.fsr.debugView";

    /**
     * FSR create flags: DEPTH_INFINITE | AUTO_EXPOSURE, plus DEBUG_CHECKING when the property is on. DEPTH_INVERTED on
     * a reversed launch (the velocity pass writes the merged depth reversed for every frame, pack frames included).
     */
    public static int fsrFlags() {
        return FsrUpscaler.DEPTH_INFINITE | FsrUpscaler.AUTO_EXPOSURE
                | (dev.elemore.vulkrow.gpu.depth.DepthContract.REVERSED ? FsrUpscaler.DEPTH_INVERTED : 0)
                | (Boolean.getBoolean(DEBUG_CHECKING_PROPERTY) ? FsrUpscaler.DEBUG_CHECKING : 0);
    }

    /** The five SetConstant tuning values for the live context (Q3 wires the settings to this). */
    public void setTuning(dev.elemore.vulkrow.upscale.fsr.FsrTuning t) {
        session.setTuning(t);
    }

    /** FSR can be used now (a failed create blocks it until the mode/size changes). */
    public boolean usable() {
        return dev.elemore.vulkrow.vk.DeviceProfile.game().fsrCapable() && NativeLoader.load() && !session.failed();
    }

    /** Why FSR is not usable, or "" (settings row). */
    public String reason() {
        if (!NativeLoader.load())
            return "needs the native library (" + NativeLoader.unavailableReason() + ")";
        if (!dev.elemore.vulkrow.vk.DeviceProfile.game().fsrCapable())
            return dev.elemore.vulkrow.vk.DeviceProfile.game().upscaleRequested() ? "this GPU lacks storage-image formats or subgroup quad ops" : "restart needed (device features are enabled at launch)";
        return session.failed() ? session.failure() : "";
    }

    /** a mode or size change: allow a new attempt after a failure */
    public void retry() {
        session.clearFailure();
    }

    private float tunedRatio = -1f;

    /**
     * records the SDK's auto-generated reactive mask (|colour - opaque| scaled by {@code g}) into {@code out}
     * (R32_SFLOAT, STORAGE, GENERAL) ahead of the velocity pass, which folds it into the reactive mask. {@code colour}
     * must be in GENERAL or SHADER_READ_ONLY (the layout it is in NOW), {@code opaque} SHADER_READ_ONLY.
     * Returns false (caller falls back to the own colour-difference pass) when FSR has no context.
     */
    public boolean generateReactive(VkCommandBuffer cmd, VulkanImage colour, VulkanImage opaque, VulkanImage out, int displayW, int displayH,
                                    dev.elemore.vulkrow.upscale.fsr.ReactiveGen g) {
        int flags = fsrFlags();
        int shim = dev.elemore.vulkrow.vk.DeviceProfile.game().fp16ShadersAllowed() ? 0 : FsrUpscaler.NO_FP16;
        if (session.ensure(flags, shim, colour.width, colour.height, displayW, displayH) == null)
            return false;
        return session.generateReactive(cmd.address(), ref(opaque), ref(colour), ref(out), colour.width, colour.height, g);
    }

    @Override
    public void dispatch(VkCommandBuffer cmd, MemoryStack stack, Inputs in) {
        int flags = fsrFlags();
        int shim = dev.elemore.vulkrow.vk.DeviceProfile.game().fp16ShadersAllowed() ? 0 : FsrUpscaler.NO_FP16;
        FsrUpscaler up = session.ensure(flags, shim, in.renderW(), in.renderH(), in.displayW(), in.displayH());
        if (up == null) {
            Bilinear.INSTANCE.dispatch(cmd, stack, in);
            return;
        }
        float ratio = in.renderW() > 0 ? (float) in.displayW() / in.renderW() : 1f;
        if (ratio != tunedRatio) {   // Q3: per-mode constant defaults (+ -D overrides), re-applied when the mode / scale changes
            tunedRatio = ratio;
            session.setTuning(dev.elemore.vulkrow.upscale.fsr.FsrTuning.forRatio(ratio));
        }
        // inputs -> SHADER_READ_ONLY for compute; output -> GENERAL (explicit: the helper knows no GENERAL)
        toRead(stack, cmd, in.colour());
        toRead(stack, cmd, in.depth());
        toRead(stack, cmd, in.velocity());
        toRead(stack, cmd, in.reactive());
        toRead(stack, cmd, in.transparency());
        VulkanImage out = in.output();
        // source = the stages/writes of the layout the output rests in, not ALL_COMMANDS
        VulkanImage.transitionLayout(stack, cmd, out, out.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                VulkanImage.stagesOfLayout(out.getCurrentLayout()), VulkanImage.writeAccessOfLayout(out.getCurrentLayout()),
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT);

        UpscaleInputs u = FsrSession.inputs(cmd.address(), ref(in.colour()), ref(in.depth()), ref(in.velocity()),
                ref(in.reactive()), ref(in.transparency()), ref(out),
                new FsrSession.Numbers(in.jitterX(), in.jitterY(), in.mvScaleX(), in.mvScaleY(), in.renderW(), in.renderH(),
                        in.displayW(), in.displayH(), in.sharpness(), in.frameTimeMs(), in.cameraNear(), in.cameraFar(), in.fovY(), in.reset()));
        u.debugView = Boolean.getBoolean(DEBUG_VIEW_PROPERTY);
        session.dispatch(u);

        // back to what the GUI pass expects (render pass begin moves it on from COLOR_ATTACHMENT)
        VulkanImage.transitionLayout(stack, cmd, out, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
    }

    /**
     * the dispatch inside MainGraph's COMPUTE {@code upscale} node. No transitions: the graph has the inputs
     * in SHADER_READ_ONLY and {@code out} in GENERAL (its declared accesses), and they are passed to FFX as exactly those resource
     * states, which the FFX backend restores after its internal transitions (the same contract as the legacy dispatch, whose
     * transitions establish the same layouts first). Same numbers and FFX inputs as {@link #dispatch}.
     * @return false without a context (create refused / failed): the node falls back to its blit
     */
    public boolean dispatchDeclared(VkCommandBuffer cmd, VulkanImage colour, VulkanImage depth, VulkanImage velocity, VulkanImage reactive,
                                    VulkanImage transparency, VulkanImage out, FsrSession.Numbers n) {
        int flags = fsrFlags();
        int shim = dev.elemore.vulkrow.vk.DeviceProfile.game().fp16ShadersAllowed() ? 0 : FsrUpscaler.NO_FP16;
        FsrUpscaler up = session.ensure(flags, shim, n.renderW(), n.renderH(), n.displayW(), n.displayH());
        if (up == null)
            return false;
        float ratio = n.renderW() > 0 ? (float) n.displayW() / n.renderW() : 1f;
        if (ratio != tunedRatio) {   // Q3, as dispatch
            tunedRatio = ratio;
            session.setTuning(dev.elemore.vulkrow.upscale.fsr.FsrTuning.forRatio(ratio));
        }
        UpscaleInputs u = FsrSession.inputs(cmd.address(), ref(colour, ImageRef.LAYOUT_SHADER_READ_ONLY), ref(depth, ImageRef.LAYOUT_SHADER_READ_ONLY),
                ref(velocity, ImageRef.LAYOUT_SHADER_READ_ONLY), ref(reactive, ImageRef.LAYOUT_SHADER_READ_ONLY),
                ref(transparency, ImageRef.LAYOUT_SHADER_READ_ONLY), ref(out, ImageRef.LAYOUT_GENERAL), n);
        u.debugView = Boolean.getBoolean(DEBUG_VIEW_PROPERTY);
        session.dispatch(u);
        return true;
    }

    private static ImageRef ref(VulkanImage i, int layout) {
        return i == null ? ImageRef.NONE : new ImageRef(i.getId(), i.format, i.width, i.height, i.usage, layout);
    }

    private static void toRead(MemoryStack stack, VkCommandBuffer cmd, VulkanImage img) {
        if (img == null || img.getCurrentLayout() == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
            return;
        VulkanImage.transitionLayout(stack, cmd, img, img.getCurrentLayout(), VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VulkanImage.stagesOfLayout(img.getCurrentLayout()), VulkanImage.writeAccessOfLayout(img.getCurrentLayout()),
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
    }

    private static ImageRef ref(VulkanImage i) {
        if (i == null)
            return ImageRef.NONE;
        int layout = i.getCurrentLayout() == VK_IMAGE_LAYOUT_GENERAL ? ImageRef.LAYOUT_GENERAL : ImageRef.LAYOUT_SHADER_READ_ONLY;
        return new ImageRef(i.getId(), i.format, i.width, i.height, i.usage, layout);
    }

    /** last FFX runtime messages (warnings), "" when none */
    public String drainMessages() {
        return session.drainMessages();
    }

    /** deferred (frame op): in-flight frames may still use the context */
    @Override
    public void destroy() {
        session.close();
    }

    /** shutdown, GPU idle (Vulkan.cleanUp): close now, frame ops will not run any more */
    public void destroyNow() {
        session.closeNow();
    }
}
