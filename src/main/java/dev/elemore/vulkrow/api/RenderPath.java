package dev.elemore.vulkrow.api;

/** Which of Vulkrow's render paths is drawing the world. Constants are only ever appended. */
public enum RenderPath {
    /** Vanilla-equivalent rasterisation (parity target: the vanilla OpenGL image). The only path in Phase 1 and 2. */
    RASTER,
    /** An Iris-format shader pack loaded through Vulkrow's pack loader (Phase 3). Reserved. */
    PACK,
    /** Ray-traced path (hybrid or full path tracing, Phase 5+). Reserved. */
    RT
}
