package dev.elemore.vulkrow.memory;

/**
 * Vulkrow: Vulkrow's own device-memory cap and the policy around it. Pure Java: the
 * Vulkan side ({@link MemoryGuard}) feeds samples, so the state machine is tested headless (memoryBudgetTest).
 * <p>
 * Cap = configured {@code maxDeviceMemoryMiB}, or by default {@link #autoCap} (up to VRAM - 4 GiB,
 * at most 12 GiB, never under the value min(50% of VRAM, 6 GiB)); {@code -Dvulkrow.mem.cap=legacy} keeps the value
 *, {@code =auto} the new one, {@code =<GiB>} a fixed
 * value; further
 * bounded by what the driver says this process may still use: Vulkrow's usage + (heap budget - process heap usage) - a
 * 1.5 GiB reserve for the desktop. States: OK; WARN from 85% of the cap (one WARN line, trim trimmable memory);
 * CAPPED at the cap (non-essential allocations refused, essential ones still tried); OUT_OF_MEMORY after a driver
 * OUT_OF_*_MEMORY (sticky until world unload: the frame is abandoned and the world is closed to the title screen).
 */
public final class MemoryBudget {
    public enum State { OK, WARN, CAPPED, OUT_OF_MEMORY }

    public static final long MiB = 1L << 20, GiB = 1L << 30;
    public static final long DESKTOP_RESERVE = 1536 * MiB;
    public static final double WARN_FRACTION = 0.85;

    private long configuredCapMiB; // 0 = auto
    private long largestHeap, driverBudget, driverUsage, vulkrowUsage;
    private long cap;
    private State state = State.OK;
    private boolean warnedThisEpisode;
    private int trims, refusals;

    public MemoryBudget(long configuredCapMiB) {
        this.configuredCapMiB = configuredCapMiB;
    }

    /** a new budget starts on the cap (offline harnesses); the game's {@link MemoryGuard#BUDGET} takes {@link #CAP_MODE} */
    private String capMode = "legacy";

    /** legacy | auto | GiB (the game: {@code -Dvulkrow.mem.cap}, see {@link #CAP_MODE}) */
    public synchronized void capMode(String mode) {
        capMode = mode;
        recompute();
    }

    public synchronized void setConfiguredCapMiB(long mib) {
        this.configuredCapMiB = Math.max(0, mib);
        recompute();
    }

    /**
     * The automatic cap for a heap of {@code heapBytes}: min(50% of VRAM, 6 GiB). The card is shared with the
     * compositor, browser, Steam and (in testing) a second compositor; at the default (60%, 8 GiB) an external
     * watchdog killed the game at 7.7 GiB of Vulkrow memory plus the rest of the desktop before the cap was reached.
     */
    /** the cap (kept for planners that estimate with it, e.g. shaderpack ResourcePlan); the live cap is {@link #cap()} */
    public static long autoCap(long heapBytes) {
        return legacyCap(heapBytes);
    }

    /** behaviour: min(50% of VRAM, 6 GiB) */
    public static long legacyCap(long heapBytes) {
        return Math.min(heapBytes / 2, 6 * GiB);
    }

    /**
     * {@code mode} "auto" = max(value,
     * min(VRAM - 4 GiB, 12 GiB)): 4 GiB stays free for the desktop and other apps, small cards keep the value
     * (8 GB: 4 GiB both ways). "legacy" = the value. A number = that many GiB. The live driver budget bounds the result
     * in {@link #recompute} either way (another app taking VRAM shrinks Vulkrow; the LOD sheds rings first).
     */
    public static long autoCap(long heapBytes, String mode) {
        long legacy = legacyCap(heapBytes);
        if ("legacy".equals(mode)) return legacy;
        if (mode != null && !mode.equals("auto")) {
            try {
                double g = Double.parseDouble(mode);
                if (g > 0) return Math.min(heapBytes, (long) (g * GiB));
            } catch (NumberFormatException ignored) {
                // fall through to auto
            }
        }
        return Math.max(legacy, Math.min(heapBytes - 4 * GiB, 12 * GiB));
    }

    /** {@code -Dvulkrow.mem.cap}: legacy | auto | GiB; default legacy with -Dvulkrow.debug=true, else auto */
    public static final String CAP_MODE = System.getProperty("vulkrow.mem.cap", Boolean.getBoolean("vulkrow.debug") ? "legacy" : "auto");

    /**
     * One sample (about once a second): largest device-local heap size, the driver's budget and usage for that heap
     * (VK_EXT_memory_budget; pass budget 0 when unavailable), and Vulkrow's own device-local bytes (VMA statistics).
     * Returns the transition, or null when the state did not change.
     */
    public synchronized State sample(long largestHeap, long driverBudget, long driverUsage, long vulkrowUsage) {
        this.largestHeap = largestHeap;
        this.driverBudget = driverBudget;
        this.driverUsage = driverUsage;
        this.vulkrowUsage = vulkrowUsage;
        State before = this.state;
        recompute();
        return before != this.state ? this.state : null;
    }

    private void recompute() {
        // the automatic cap is a share of what the driver lets THIS process use (VK_EXT_memory_budget: 14.22 GiB of a
        // 15.92 GiB heap on RADV), not of the heap size; without the extension the budget is VMA's estimate (80% of the heap)
        long basis = driverBudget > 0 ? Math.min(largestHeap, driverBudget) : largestHeap;
        long c = configuredCapMiB > 0 ? configuredCapMiB * MiB : autoCap(basis, capMode);
        if (driverBudget > 0) {
            long headroom = driverBudget - driverUsage - DESKTOP_RESERVE; // what the process may still add safely
            c = Math.min(c, Math.max(0, vulkrowUsage + headroom));
        }
        this.cap = c;
        if (state == State.OUT_OF_MEMORY) return; // sticky until reset()
        if (c <= 0) { state = State.CAPPED; return; }
        if (vulkrowUsage >= c) state = State.CAPPED;
        else if (vulkrowUsage >= (long) (c * WARN_FRACTION)) state = State.WARN;
        else { state = State.OK; warnedThisEpisode = false; }
    }

    /** True once per WARN episode: the caller logs the breakdown and trims. */
    public synchronized boolean takeWarn() {
        if ((state == State.WARN || state == State.CAPPED) && !warnedThisEpisode) {
            warnedThisEpisode = true;
            trims++;
            return true;
        }
        return false;
    }

    /**
     * May a new allocation of {@code bytes} proceed? Essential allocations (the frame cannot work without them) always
     * may, unless the driver already reported out of memory; non-essential ones (optional caches, extra targets, dynamic
     * textures nobody samples, staging pool growth beyond need) are refused at the cap or when they would cross it.
     */
    public synchronized boolean allow(long bytes, boolean essential) {
        if (state == State.OUT_OF_MEMORY) { refusals++; return false; }
        if (essential) return true;
        if (state == State.CAPPED || vulkrowUsage + bytes > cap) { refusals++; return false; }
        return true;
    }

    /** The driver returned VK_ERROR_OUT_OF_DEVICE/HOST_MEMORY. Returns true the first time (caller logs + leaves). */
    public synchronized boolean outOfMemory() {
        boolean first = state != State.OUT_OF_MEMORY;
        state = State.OUT_OF_MEMORY;
        return first;
    }

    /** After the world was closed and memory released: back to normal sampling. */
    public synchronized void reset() {
        state = State.OK;
        warnedThisEpisode = false;
        recompute();
    }

    public synchronized State state() { return state; }

    public synchronized long cap() { return cap; }

    public synchronized long vulkrowUsage() { return vulkrowUsage; }

    /** the largest device-local heap (the card's VRAM; 0 before the first sample) */
    public synchronized long largestHeap() { return largestHeap; }

    public synchronized long driverBudget() { return driverBudget; }

    public synchronized long driverUsage() { return driverUsage; }

    public synchronized int refusals() { return refusals; }

    public synchronized int trims() { return trims; }

    public synchronized String summary() {
        return String.format("vulkrow %d MiB / cap %d MiB (%s), heap %d MiB, driver usage %d / budget %d MiB, refusals %d",
                vulkrowUsage / MiB, cap / MiB, state, largestHeap / MiB, driverUsage / MiB, driverBudget / MiB, refusals);
    }
}
