package dev.elemore.vulkrow.upscale.fsr;

import org.lwjgl.system.APIUtil;
import org.lwjgl.system.CallbackI;
import org.lwjgl.system.JNI;
import org.lwjgl.system.libffi.FFICIF;
import org.lwjgl.vulkan.VK;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import static org.lwjgl.system.MemoryUtil.*;
import static org.lwjgl.system.libffi.LibFFI.*;

/**
 * a {@code vkGetDeviceProcAddr} for the FidelityFX Vulkan backend of the frame generation context whose
 * {@code vkDestroyImageView} does not destroy at once but hands the destroy to {@link #sink} (in game: the graveyard, i.e. once
 * every frame recorded so far finished).
 * <p>Why: the SDK backend keeps FFX_MAX_QUEUED_FRAMES (4) sets of per-dispatch image views per effect context and every
 * fpUnregisterResources advances that ring and destroys the next set at once. Frame interpolation calls it twice per game frame
 * (ffxFrameInterpolationPrepare and ffxFrameInterpolationDispatch), so its ring covers only two game frames, while Vulkrow keeps up to
 * FrameClock.RING frames in flight: views of a frame still pending were destroyed (in game: VUID-vkDestroyImageView-imageView-01026
 * "in use by VkDescriptorSet ... in use by VkCommandBuffer", lavapipe, every FG scene). Optical flow (one call per frame) had a
 * ring of four frames, too short for a latency of five. The upscaler has the same fix inside libvulkrow_fsr (counted in
 * upscaler dispatches); the frame generation context took the plain loader entry point, so this is the Java side of the same idea,
 * tied to Vulkrow's real GPU progress instead of a dispatch count, and needs no native rebuild.
 * <p>Thread: the SDK calls both functions from the thread that drives it (the render thread). Upcalls are cheap (a few views per
 * frame, about 70 lookups at context creation).
 */
public final class FfxViewRetire {
    private FfxViewRetire() {}

    /** where a deferred destroy goes; the default destroys at once (tools, tests that wait the queue) */
    public static volatile Consumer<Runnable> sink = Runnable::run;

    /** views handed to {@link #sink} / destroyed by it (tests, diagnostics) */
    public static volatile long statDeferred, statDestroyed;

    private static volatile long realGdpa;
    private static final ConcurrentHashMap<Long, Long> REAL_DESTROY = new ConcurrentHashMap<>();
    private static long gdpaStub, destroyStub;

    /**
     * the address to pass as {@code getDeviceProcAddr} to {@link FsrFrameGeneration}; {@code real} = the loader's (or a layer's)
     * vkGetDeviceProcAddr, 0 = the loader's
     */
    public static synchronized long gdpa(long real) {
        realGdpa = real != 0 ? real : VK.getFunctionProvider().getFunctionAddress("vkGetDeviceProcAddr");
        if (gdpaStub == 0) {
            destroyStub = new Destroy().address(); // process lifetime: contexts may still call it at shutdown
            gdpaStub = new Gdpa().address();
        }
        return gdpaStub;
    }

    private static final class Gdpa implements CallbackI {
        private static final FFICIF CIF = APIUtil.apiCreateCIF(FFI_DEFAULT_ABI, ffi_type_pointer, ffi_type_pointer, ffi_type_pointer);

        @Override
        public FFICIF getCallInterface() {
            return CIF;
        }

        @Override
        public void callback(long ret, long args) {
            long dev = memGetAddress(memGetAddress(args)), name = memGetAddress(memGetAddress(args + POINTER_SIZE));
            long r = 0L;
            try {
                r = JNI.callPPP(dev, name, realGdpa);
                if (r != 0L && name != 0L && "vkDestroyImageView".equals(memASCII(name))) {
                    REAL_DESTROY.put(dev, r);
                    r = destroyStub;
                }
            } catch (Throwable ignored) { // never unwind into native code; r stays the real pointer or 0
            }
            APIUtil.apiClosureRetP(ret, r);
        }
    }

    private static final class Destroy implements CallbackI {
        private static final FFICIF CIF = APIUtil.apiCreateCIF(FFI_DEFAULT_ABI, ffi_type_void, ffi_type_pointer, ffi_type_uint64, ffi_type_pointer);

        @Override
        public FFICIF getCallInterface() {
            return CIF;
        }

        @Override
        public void callback(long ret, long args) {
            long dev = memGetAddress(memGetAddress(args)), view = memGetLong(memGetAddress(args + POINTER_SIZE)),
                    alloc = memGetAddress(memGetAddress(args + 2L * POINTER_SIZE));
            if (view == 0L) return;
            Long fn = REAL_DESTROY.get(dev);
            if (fn == null) return; // unreachable: the SDK got this pointer from Gdpa for this device
            Runnable destroy = () -> {
                JNI.callPJPV(dev, view, alloc, fn);
                statDestroyed++;
            };
            try {
                if (alloc != 0L) destroy.run(); // a caller-owned allocator may not outlive the call: no deferral (the SDK passes none)
                else {
                    statDeferred++;
                    sink.accept(destroy);
                }
            } catch (Throwable t) { // the sink failed: leaking one view beats unwinding into the SDK
            }
        }
    }
}
