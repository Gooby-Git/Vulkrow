package dev.elemore.vulkrow.selftest;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/**
 * B: the scripted self-test for the Windows test pack. PURE state machine, no Minecraft,
 * no Vulkan: the game glue ({@link SelfTest}) implements {@link Env} and calls {@link #tick} once per client tick; the
 * offline test ({@code SelfTestPlanTest}) drives it with a fake clock and a recording Env.
 * <p>
 * Script: wait for the title screen, create (or open) the test world, pre-load the flight path, then per tier
 * (default OFF, NO_RT): switch tier, warm up, record the frame-time CSV for {@code measureSeconds} while flying the
 * fixed path, take screenshots at fixed fractions of the run; finally write the summary and quit. A watchdog (phase
 * timeout and total timeout) turns every stuck state into a written FAILED result and a quit, never a hang.
 * <p>
 * Properties (config/vulkrow-selftest.properties; absent file = the self-test is inert):
 * enabled, world=normal|flat, seed, tiers=OFF,NO_RT, pregenSeconds, warmupSeconds, measureSeconds, renderDistance,
 * maxFps, pathRadius, pathY, screenshots, timeoutMinutes, results (directory name under the game directory).
 * Entries "jvm.NAME=VALUE" are applied as {@code -DNAME=VALUE} by the pre-launch entrypoint (only lazily-read
 * properties; JVM flags like -Xmx cannot be set that way).
 */
public final class SelfTestPlan {
    public static final String FILE = "vulkrow-selftest.properties";

    public enum Phase { WAIT_TITLE, CREATE_WORLD, WAIT_WORLD, SETUP, PREGEN, SWITCH, WARMUP, MEASURE, DONE, FAILED }

    /** the game side; every call is made from the client thread inside {@link #tick} */
    public interface Env {
        boolean onTitleScreen();

        /** starts creating/opening the world (async: the server starts and the client joins) */
        void createWorld(Config c);

        /** the client has joined, the player exists, the first chunks are in */
        boolean worldReady();

        /** spectator/creative, clear weather, fixed time, options (render distance, fps cap, vsync off) */
        void setup(Config c);

        /** moves the player; yaw/pitch in degrees */
        void teleport(double x, double y, double z, float yaw, float pitch);

        /** applies a tier by name, returns a note ("" when applied) */
        String switchTier(String tier);

        void startCsv(String tier);

        /** stops the recording; returns the csv path (or "") */
        String stopCsv();

        void screenshot(String name);

        void log(String line);

        /** writes status + per-tier results; {@code status} is "PASS" or "FAIL: reason" */
        void writeResult(String status, List<TierResult> tiers);

        /** ends the game */
        void quit();
    }

    public record TierResult(String tier, String note, String csv, long startMs, long endMs) {}

    public static final class Config {
        public boolean enabled;
        public String world = "normal";
        public long seed = 20261202L;
        public List<String> tiers = List.of("OFF", "NO_RT");
        public int pregenSeconds = 40, warmupSeconds = 12, measureSeconds = 60;
        public int renderDistance = 12, maxFps = 240;
        public double pathRadius = 96, pathY = 110;
        public int screenshots = 3, timeoutMinutes = 30;
        public String results = "vulkrow-selftest";
        /** the "jvm.*" entries without the prefix */
        public final java.util.Map<String, String> jvm = new java.util.TreeMap<>();
    }

    public static Config parse(Properties p) {
        Config c = new Config();
        c.enabled = bool(p.getProperty("enabled"), false);
        c.world = "flat".equalsIgnoreCase(p.getProperty("world", "normal").trim()) ? "flat" : "normal";
        c.seed = lng(p.getProperty("seed"), c.seed);
        String t = p.getProperty("tiers");
        if (t != null && !t.isBlank()) {
            List<String> l = new ArrayList<>();
            for (String s : t.split(",")) if (!s.isBlank()) l.add(s.trim().toUpperCase(Locale.ROOT));
            if (!l.isEmpty()) c.tiers = List.copyOf(l);
        }
        c.pregenSeconds = clamp(p.getProperty("pregenSeconds"), c.pregenSeconds, 0, 300);
        c.warmupSeconds = clamp(p.getProperty("warmupSeconds"), c.warmupSeconds, 0, 120);
        c.measureSeconds = clamp(p.getProperty("measureSeconds"), c.measureSeconds, 5, 600);
        c.renderDistance = clamp(p.getProperty("renderDistance"), c.renderDistance, 2, 32);
        c.maxFps = clamp(p.getProperty("maxFps"), c.maxFps, 30, 240); // SYSTEM SAFETY: never uncapped
        c.pathRadius = clamp(p.getProperty("pathRadius"), (int) c.pathRadius, 16, 512);
        c.pathY = clamp(p.getProperty("pathY"), (int) c.pathY, 20, 300);
        c.screenshots = clamp(p.getProperty("screenshots"), c.screenshots, 0, 10);
        c.timeoutMinutes = clamp(p.getProperty("timeoutMinutes"), c.timeoutMinutes, 5, 240);
        String r = p.getProperty("results", c.results).trim();
        c.results = r.matches("[A-Za-z0-9._-]{1,64}") ? r : "vulkrow-selftest"; // a directory NAME under the game dir, never a path
        for (String k : p.stringPropertyNames())
            if (k.startsWith("jvm.") && k.length() > 4 && k.substring(4).matches("(?:vulkrow|iroh)\\.[A-Za-z0-9._-]{1,80}")) c.jvm.put(k.substring(4), p.getProperty(k).trim()); // RENAME: old entries aliased by LegacyNames rename:keep
        return c;
    }

    public static Config load(java.nio.file.Path f) throws java.io.IOException {
        Properties p = new Properties();
        try (java.io.InputStream in = java.nio.file.Files.newInputStream(f)) {
            p.load(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
        }
        return parse(p);
    }

    /** called from the PRE-LAUNCH entrypoint (plain java only: nothing of Minecraft may load there): applies the "jvm.vulkrow.*" entries as system properties. */
    public static void applyJvmProps(java.nio.file.Path configDir) {
        try {
            java.nio.file.Path f = configDir.resolve(FILE);
            if (!java.nio.file.Files.isRegularFile(f)) return;
            Config c = load(f);
            if (!c.enabled) return;
            c.jvm.forEach((k, v) -> {
                if (System.getProperty(k) == null) System.setProperty(k, v);
            });
        } catch (Throwable t) {
            // pre-launch must never break the boot
        }
    }

    /** the fixed flight: a circle of radius r around the origin at height y, one lap per 40 s, looking along the direction of travel with a slight downward pitch */
    public static double[] path(Config c, double tSeconds) {
        double a = (tSeconds / 40.0) * 2 * Math.PI;
        double x = Math.cos(a) * c.pathRadius, z = Math.sin(a) * c.pathRadius;
        // Minecraft yaw 0 = +Z (south), 90 = -X; tangent of travel = (-sin a, cos a)
        double dx = -Math.sin(a), dz = Math.cos(a);
        double yaw = Math.toDegrees(Math.atan2(-dx, dz));
        return new double[]{x, c.pathY, z, yaw, 12.0};
    }

    // ---- the machine ----
    private final Config c;
    private final Env env;
    private Phase phase = Phase.WAIT_TITLE;
    private long phaseStartMs = -1, startMs = -1, flightStartMs;
    private int tierIndex;
    private int shotsTaken;
    private final List<TierResult> results = new ArrayList<>();
    private String curNote = "", curCsv = "";
    private long measureStartMs;

    public SelfTestPlan(Config c, Env env) {
        this.c = c;
        this.env = env;
    }

    public Phase phase() { return phase; }

    public boolean finished() { return phase == Phase.DONE || phase == Phase.FAILED; }

    public List<TierResult> results() { return results; }

    private void enter(Phase p, long now) {
        env.log("selftest: " + phase + " -> " + p + (p == Phase.SWITCH || p == Phase.WARMUP || p == Phase.MEASURE ? " (" + c.tiers.get(Math.min(tierIndex, c.tiers.size() - 1)) + ")" : ""));
        phase = p;
        phaseStartMs = now;
    }

    private void fail(String why, long now) {
        if (finished()) return;
        env.log("selftest: FAILED: " + why);
        try {
            if (phase == Phase.MEASURE) curCsv = env.stopCsv();
        } catch (RuntimeException ignored) {
        }
        phase = Phase.FAILED;
        env.writeResult("FAIL: " + why, results);
        env.quit();
    }

    private long phaseLimitMs() {
        return switch (phase) {
            case WAIT_TITLE -> 180_000; // the game is still booting / reloading resources
            case CREATE_WORLD, WAIT_WORLD -> 240_000; // normal-world generation on a laptop CPU
            case SETUP, SWITCH -> 60_000;
            case PREGEN -> (c.pregenSeconds + 60) * 1000L;
            case WARMUP -> (c.warmupSeconds + 60) * 1000L;
            case MEASURE -> (c.measureSeconds + 90) * 1000L;
            default -> Long.MAX_VALUE;
        };
    }

    /** one client tick; {@code nowMs} is a monotonic millisecond clock */
    public void tick(long nowMs) {
        if (finished()) return;
        if (startMs < 0) { startMs = nowMs; phaseStartMs = nowMs; }
        try {
            if (nowMs - startMs > c.timeoutMinutes * 60_000L) { fail("total timeout " + c.timeoutMinutes + " min in phase " + phase, nowMs); return; }
            if (nowMs - phaseStartMs > phaseLimitMs()) { fail("phase " + phase + " timeout", nowMs); return; }
            switch (phase) {
                case WAIT_TITLE -> {
                    if (nowMs - startMs >= 8_000 && env.onTitleScreen()) { env.createWorld(c); enter(Phase.CREATE_WORLD, nowMs); }
                }
                case CREATE_WORLD -> enter(Phase.WAIT_WORLD, nowMs);
                case WAIT_WORLD -> {
                    if (env.worldReady()) enter(Phase.SETUP, nowMs);
                }
                case SETUP -> {
                    env.setup(c);
                    flightStartMs = nowMs;
                    enter(c.pregenSeconds > 0 ? Phase.PREGEN : Phase.SWITCH, nowMs);
                }
                case PREGEN -> {
                    fly(nowMs);
                    if (nowMs - phaseStartMs >= c.pregenSeconds * 1000L) enter(Phase.SWITCH, nowMs);
                }
                case SWITCH -> {
                    String t = c.tiers.get(tierIndex);
                    curNote = env.switchTier(t);
                    shotsTaken = 0;
                    enter(Phase.WARMUP, nowMs);
                }
                case WARMUP -> {
                    fly(nowMs);
                    if (nowMs - phaseStartMs >= c.warmupSeconds * 1000L) {
                        env.startCsv(c.tiers.get(tierIndex));
                        measureStartMs = nowMs;
                        enter(Phase.MEASURE, nowMs);
                    }
                }
                case MEASURE -> {
                    fly(nowMs);
                    long el = nowMs - measureStartMs;
                    // screenshots at (k+1)/(n+1) of the run
                    if (shotsTaken < c.screenshots && el >= (shotsTaken + 1) * (c.measureSeconds * 1000L) / (c.screenshots + 1)) {
                        env.screenshot(c.tiers.get(tierIndex).toLowerCase(Locale.ROOT) + "-" + (++shotsTaken));
                    }
                    if (el >= c.measureSeconds * 1000L) {
                        curCsv = env.stopCsv();
                        results.add(new TierResult(c.tiers.get(tierIndex), curNote, curCsv, measureStartMs, nowMs));
                        if (++tierIndex >= c.tiers.size()) {
                            phase = Phase.DONE;
                            env.log("selftest: DONE");
                            env.writeResult("PASS", results);
                            env.quit();
                        } else enter(Phase.SWITCH, nowMs);
                    }
                }
                default -> {
                }
            }
        } catch (RuntimeException | Error e) {
            fail(phase + ": " + e, nowMs);
        }
    }

    private void fly(long nowMs) {
        double[] p = path(c, (nowMs - flightStartMs) / 1000.0);
        env.teleport(p[0], p[1], p[2], (float) p[3], (float) p[4]);
    }

    // ---- helpers ----
    private static boolean bool(String s, boolean d) { return s == null ? d : s.trim().equalsIgnoreCase("true") || s.trim().equals("1"); }

    private static long lng(String s, long d) {
        try { return s == null ? d : Long.parseLong(s.trim()); } catch (NumberFormatException e) { return d; }
    }

    private static int clamp(String s, int d, int lo, int hi) {
        long v = lng(s, d);
        return (int) Math.max(lo, Math.min(hi, v));
    }
}
