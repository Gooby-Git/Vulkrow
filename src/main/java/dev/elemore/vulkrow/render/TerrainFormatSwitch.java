// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.
package dev.elemore.vulkrow.render;

/**
 * the section vertex format switches at runtime (16-byte compressed <-> 36-byte pack format), so a shader pack
 * goes on, off or between FULL and post mode without a restart, as Iris does (Iris reloads its pipeline and calls
 * {@code levelRenderer.allChanged()} on every pack change). Pure order of the steps; the game supplies the
 * {@link Seams}. Render thread, between frames (a task drain or a screen callback), never inside a pack frame.
 * <ol>
 *   <li>{@link Seams#stopBuilders}: the chunk builders are joined first: they read the format (TerrainBuilder, the
 *       block / fluid renderers' flags, UploadBuffer's cull scan) and must not see it change under a build.</li>
 *   <li>{@link Seams#rebuildPipelines}: the terrain pipelines for the new stride exist before anything reads the new
 *       format; the old ones are freed after the frames in flight (they may be bound in a recorded frame).</li>
 *   <li>{@link Seams#refreshStatics}: DrawBuffers sizes, the upload budget, the animation overlay, PackStartup.FULL.</li>
 *   <li>{@link Seams#packFormatChanged}: the pack executor is dropped and rebuilt for the new mode at its next frame.</li>
 *   <li>{@link Seams#remesh}: {@code levelRenderer.allChanged()}: new builders in the new format, area buffers freed,
 *       the world arena decided again, every section meshed again.</li>
 * </ol>
 * Nothing happens when the format already matches (a pack A -> pack B reload in FULL keeps the format). A failed
 * pipeline build (step 2) keeps the old format and pipelines, restarts the builders through a remesh and rethrows.
 */
public final class TerrainFormatSwitch {
    private TerrainFormatSwitch() {}

    public interface Seams {
        /** the current section format is the 36-byte pack format */
        boolean wide();

        void stopBuilders();

        void rebuildPipelines(boolean wide);

        void refreshStatics(boolean wide);

        void packFormatChanged();

        /** levelRenderer.allChanged(); a no-op without a level (setLevel remeshes later) */
        void remesh();
    }

    /** @return true when the format was switched */
    public static boolean apply(boolean wantWide, Seams s) {
        if (s.wide() == wantWide)
            return false;
        s.stopBuilders();
        try {
            s.rebuildPipelines(wantWide);
        } catch (RuntimeException e) {
            s.remesh(); // the old format stays: builders must run again (allChanged recreates them)
            throw e;
        }
        s.refreshStatics(wantWide);
        s.packFormatChanged();
        s.remesh();
        return true;
    }
}
