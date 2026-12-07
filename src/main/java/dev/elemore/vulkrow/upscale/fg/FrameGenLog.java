package dev.elemore.vulkrow.upscale.fg;

import java.util.function.Consumer;

/** one-line log of frame generation decisions (each distinct line once per session). No Minecraft classes (harness safe). */
public final class FrameGenLog {
    private FrameGenLog() {}

    /** the game sets this to Initializer.LOGGER::info; the harness keeps System.out */
    public static volatile Consumer<String> sink = s -> System.out.println("[Vulkrow FG] " + s);
    private static final java.util.Set<String> seen = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public static void once(String line) {
        if (seen.add(line)) sink.accept("Vulkrow frame generation: " + line);
    }

    /** forget the logged lines (a settings change: the next reason is worth one line again) */
    public static void rearm() {
        seen.clear();
    }
}
