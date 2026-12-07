package dev.elemore.vulkrow.upscale.fsr;

import dev.elemore.vulkrow.natives.NativeLib;

/**
 * Loads libvulkrow_fsr (see {@link NativeLib} for the search order; override with -Dvulkrow.fsr.lib=path). Never throws: failure
 * means "unavailable" with a reason string the UI shows.
 */
public final class NativeLoader {
    private static final NativeLib LIB = new NativeLib("vulkrow.fsr.lib", "vulkrow_fsr", () -> FsrNative.structSize() == FsrDispatchStruct.SIZE && FsrNative.reactiveStructSize() == FsrDispatchStruct.REACTIVE_SIZE ? 0 : 1);

    private NativeLoader() {}

    public static boolean load() {
        return LIB.load();
    }

    /** Empty when loaded, else why FSR is unavailable. */
    public static String unavailableReason() {
        return LIB.unavailableReason();
    }

    /** where the library would come from, without loading it (startup self-check) */
    public static String locate() {
        return LIB.locate();
    }
}
