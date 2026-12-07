// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors. Originally Vista, by the same author.

package dev.elemore.vulkrow.lod.nat;

import dev.elemore.vulkrow.natives.NativeLib;

/**
 * Loads libvulkrow_lod (jar {@code /natives/<os>-<arch>/}, or {@code -Dvulkrow.lod.native=path} for tests and development) and
 * checks its ABI against {@link LodNative#ABI}. Never throws: when it is unavailable the Java implementations run.
 */
public final class LodNativeLoader {
    private static final NativeLib LIB = new NativeLib("vulkrow.lod.native", "vulkrow_lod", () -> LodNative.abi() == LodNative.ABI ? 0 : 1);

    private LodNativeLoader() {}

    public static boolean load() {
        return LIB.load();
    }

    public static String unavailableReason() {
        return LIB.unavailableReason();
    }

    /** True when the loaded library contains the private seed worldgen. */
    public static boolean hasSeed() {
        return LIB.load() && LodNative.hasSeed() == 1;
    }

    /** Where the loaded library came from ("jar", "prop <path>", ...), "" when not loaded. */
    public static String source() {
        return LIB.source();
    }

    public static String locate() {
        return LIB.locate();
    }
}
