package dev.elemore.vulkrow.selftest;

import com.mojang.logging.LogUtils;
import dev.elemore.vulkrow.config.VulkrowOptions;
import dev.elemore.vulkrow.tier.RenderTier;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * B: game glue of the Windows test pack's scripted self-test. Inert unless {@code config/vulkrow-selftest.properties} exists with {@code enabled=true}.
 * Singleplayer only, offline: no network calls are made here. Everything is written under
 * {@code <gameDir>/<results>/} (default {@code vulkrow-selftest/}): device-profile.txt, summary.txt, result.txt (PASS/FAIL),
 * DONE (marker, written last), csv/<tier>/*.csv, screenshots/*.png, watchdog.txt on a hang.
 * UNVERIFIED in game (written offline for the Windows laptop; the plan logic is covered by SelfTestPlanTest).
 */
public final class SelfTest implements SelfTestPlan.Env {
    private static final Logger LOG = LogUtils.getLogger();
    private static SelfTest instance;

    private static SelfTestPlan.Config load(Path f) throws IOException {
        return SelfTestPlan.load(f);
    }

    /** client init: installs the tick hook when the config file asks for it */
    public static void installIfRequested(Path configDir, Path gameDir) {
        try {
            Path f = configDir.resolve(SelfTestPlan.FILE);
            if (instance != null || !Files.isRegularFile(f)) return;
            SelfTestPlan.Config c = load(f);
            if (!c.enabled) return;
            instance = new SelfTest(c, gameDir);
            ClientTickEvents.END_CLIENT_TICK.register(mc -> instance.onTick());
            LOG.info("Vulkrow self-test: ENABLED ({} tiers {}, measure {} s each, world {}); results in {}", c.tiers.size(), c.tiers, c.measureSeconds, c.world, instance.dir);
        } catch (Throwable t) {
            LOG.warn("Vulkrow self-test: could not start: {}", t.toString());
        }
    }

    private final SelfTestPlan.Config cfg;
    private final SelfTestPlan plan;
    private final Path dir;
    private final Minecraft mc = Minecraft.getInstance();
    private volatile long lastTickMs;
    private volatile boolean watching;
    private String worldName = "";
    private long worldJoinTicks = -1;
    private final StringBuilder notes = new StringBuilder();

    private SelfTest(SelfTestPlan.Config c, Path gameDir) throws IOException {
        this.cfg = c;
        this.plan = new SelfTestPlan(c, this);
        this.dir = gameDir.resolve(c.results);
        Files.createDirectories(dir);
        Files.deleteIfExists(dir.resolve("DONE")); // a stale marker would end the pack's wait at once
    }

    private void onTick() {
        long now = System.nanoTime() / 1_000_000L;
        lastTickMs = now;
        if (!watching) {
            watching = true;
            startWatchdog();
            writeDeviceProfileLater = true;
        }
        if (mc.level != null && mc.player != null && worldJoinTicks >= 0) worldJoinTicks++;
        if (writeDeviceProfileLater && mc.level != null) { // the device exists once a world is up
            writeDeviceProfileLater = false;
            writeDeviceProfile();
        }
        plan.tick(now);
    }

    private boolean writeDeviceProfileLater;

    // ---- Env ----
    @Override public boolean onTitleScreen() { return mc.screen instanceof TitleScreen && mc.level == null; }

    @Override
    public void createWorld(SelfTestPlan.Config c) {
        worldName = "vulkrow-selftest-" + DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(LocalDateTime.now());
        LevelSettings ls = new LevelSettings(worldName, GameType.CREATIVE, false, Difficulty.PEACEFUL, true, new GameRules(), WorldDataConfiguration.DEFAULT);
        WorldOptions wo = new WorldOptions(c.seed, false, false); // no structures: fewer mixed block types on the path
        boolean flat = "flat".equals(c.world);
        mc.createWorldOpenFlows().createFreshLevel(worldName, ls, wo, ra -> flat
                ? ra.registryOrThrow(net.minecraft.core.registries.Registries.WORLD_PRESET).getHolderOrThrow(WorldPresets.FLAT).value().createWorldDimensions()
                : WorldPresets.createNormalWorldDimensions(ra), mc.screen);
        worldJoinTicks = 0;
    }

    @Override
    public boolean worldReady() {
        return mc.level != null && mc.player != null && mc.screen == null && mc.getSingleplayerServer() != null && worldJoinTicks >= 100;
    }

    @Override
    public void setup(SelfTestPlan.Config c) {
        MinecraftServer s = mc.getSingleplayerServer();
        if (s != null) s.execute(() -> {
            var src = s.createCommandSourceStack().withSuppressedOutput();
            for (String cmd : new String[]{"gamerule doDaylightCycle false", "gamerule doWeatherCycle false", "gamerule doMobSpawning false",
                    "time set 6000", "weather clear 1000000", "gamemode spectator @a"})
                try {
                    s.getCommands().performPrefixedCommand(src, cmd);
                } catch (RuntimeException e) {
                    LOG.warn("Vulkrow self-test: command '{}' failed: {}", cmd, e.toString());
                }
        });
        try {
            mc.options.renderDistance().set(c.renderDistance);
            mc.options.framerateLimit().set(c.maxFps);
            VulkrowOptions.VSYNC.apply(false);
            mc.options.save();
        } catch (Throwable t) {
            note("options: " + t);
        }
    }

    @Override
    public void teleport(double x, double y, double z, float yaw, float pitch) {
        MinecraftServer s = mc.getSingleplayerServer();
        if (s == null) return;
        s.execute(() -> {
            List<ServerPlayer> l = s.getPlayerList().getPlayers();
            if (!l.isEmpty()) {
                ServerPlayer p = l.get(0);
                p.teleportTo(p.serverLevel(), x, y, z, yaw, pitch);
            }
        });
        // the client camera follows the server position; set it directly too so the frame is not one round trip late
        if (mc.player != null) {
            mc.player.setPos(x, y, z);
            mc.player.setYRot(yaw);
            mc.player.setXRot(pitch);
        }
    }

    @Override
    public String switchTier(String tier) {
        RenderTier t = RenderTier.parse(tier);
        if (t == null) throw new IllegalArgumentException("unknown tier " + tier);
        if (!t.implemented) throw new IllegalStateException("tier " + tier + " is not implemented in this build");
        VulkrowOptions.RENDER_TIER.apply(t);
        VulkrowOptions.save();
        return "";
    }

    @Override
    public void startCsv(String tier) {
        Path d = dir.resolve("csv").resolve(tier.toLowerCase(java.util.Locale.ROOT));
        Path f = dev.elemore.vulkrow.telemetry.CsvRecorder.start(d, System.nanoTime());
        if (f == null) throw new IllegalStateException("could not start the telemetry CSV in " + d);
    }

    @Override
    public String stopCsv() {
        Path f = dev.elemore.vulkrow.telemetry.CsvRecorder.file();
        dev.elemore.vulkrow.telemetry.CsvRecorder.stop();
        return f == null ? "" : dir.relativize(f).toString().replace('\\', '/');
    }

    @Override
    public void screenshot(String name) {
        try {
            net.minecraft.client.Screenshot.grab(dir.toFile(), name + ".png", mc.getMainRenderTarget(), c -> {});
        } catch (Throwable t) {
            note("screenshot " + name + ": " + t);
        }
    }

    @Override public void log(String line) { LOG.info("Vulkrow {}", line); }

    @Override
    public void writeResult(String status, List<SelfTestPlan.TierResult> tiers) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("status: ").append(status).append('\n');
            sb.append("world: ").append(cfg.world).append(" seed ").append(cfg.seed).append(" name ").append(worldName).append('\n');
            sb.append("path: circle r=").append(cfg.pathRadius).append(" y=").append(cfg.pathY).append(", 40 s per lap; measure ").append(cfg.measureSeconds).append(" s per tier, warm-up ").append(cfg.warmupSeconds).append(" s\n");
            sb.append("render distance ").append(cfg.renderDistance).append(", fps cap ").append(cfg.maxFps).append(", vsync off\n\n");
            for (SelfTestPlan.TierResult t : tiers) {
                sb.append("[").append(t.tier()).append("] ");
                if (t.csv().isEmpty()) sb.append("no csv");
                else
                    try {
                        sb.append(CsvSummary.read(dir.resolve(t.csv())).line());
                    } catch (IOException e) {
                        sb.append("csv unreadable: ").append(e);
                    }
                sb.append("  csv=").append(t.csv()).append(t.note().isEmpty() ? "" : "  note=" + t.note()).append('\n');
            }
            if (notes.length() > 0) sb.append("\nnotes:\n").append(notes);
            Files.writeString(dir.resolve("summary.txt"), sb.toString());
            Files.writeString(dir.resolve("result.txt"), status + "\n");
            Files.writeString(dir.resolve("DONE"), status + "\n"); // last: the pack's wait loop watches this file
        } catch (IOException e) {
            LOG.warn("Vulkrow self-test: could not write the result: {}", e.toString());
        }
    }

    @Override public void quit() { mc.execute(mc::stop); }

    private void note(String s) { notes.append("- ").append(s).append('\n'); LOG.warn("Vulkrow self-test: {}", s); }

    // ---- device profile ----
    private void writeDeviceProfile() {
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(dir.resolve("device-profile.txt"), StandardCharsets.UTF_8))) {
            w.println("java: " + System.getProperty("java.version") + " " + System.getProperty("java.vendor") + " (" + System.getProperty("java.vm.name") + ")");
            w.println("os: " + System.getProperty("os.name") + " " + System.getProperty("os.version") + " " + System.getProperty("os.arch"));
            w.println("cpus: " + Runtime.getRuntime().availableProcessors() + ", max heap MiB: " + Runtime.getRuntime().maxMemory() / (1 << 20));
            var cr = dev.elemore.vulkrow.ui.CapabilityReport.get();
            w.println("gpu: " + cr.gpu + " | vendor " + cr.vendor + " | driver " + cr.driver + " | vulkan " + cr.vulkan + " | device extensions " + cr.extensionCount);
            for (Map.Entry<String, dev.elemore.vulkrow.ui.CapabilityReport.Item> e : cr.items.entrySet())
                w.println("  " + e.getKey() + ": " + (e.getValue().found() ? "yes" : "NO") + " (" + e.getValue().detail() + ")");
            w.println(dev.elemore.vulkrow.diag.StartupReport.line());
            w.println("window: " + mc.getWindow().getWidth() + "x" + mc.getWindow().getHeight());
        } catch (Throwable t) {
            note("device profile: " + t);
        }
        try { // Vulkrow's own settings (no secrets in it) for the run
            Path j = net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir().resolve("vulkrow.json");
            if (Files.isRegularFile(j)) Files.copy(j, dir.resolve("vulkrow.json.copy"), StandardCopyOption.REPLACE_EXISTING);
        } catch (Throwable ignored) {
        }
    }

    // ---- hang canary: the main thread stopped ticking ----
    private void startWatchdog() {
        Thread t = new Thread(() -> {
            while (!plan.finished()) {
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException e) {
                    return;
                }
                long stall = System.nanoTime() / 1_000_000L - lastTickMs;
                if (stall > 180_000L && !plan.finished()) {
                    try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(dir.resolve("watchdog.txt")))) {
                        w.println("the client thread made no tick for " + stall / 1000 + " s in phase " + plan.phase() + "; thread dump:");
                        for (var e : Thread.getAllStackTraces().entrySet()) {
                            w.println("\n\"" + e.getKey().getName() + "\" " + e.getKey().getState());
                            for (StackTraceElement el : e.getValue()) w.println("    at " + el);
                        }
                    } catch (IOException ignored) {
                    }
                    writeResult("FAIL: hang (no client tick for " + stall / 1000 + " s in " + plan.phase() + ")", plan.results());
                    Runtime.getRuntime().halt(3);
                }
            }
        }, "vulkrow-selftest-watchdog");
        t.setDaemon(true);
        t.start();
    }
}
