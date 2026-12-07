// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.lod.debug;

import dev.elemore.vulkrow.lod.LodFeature;
import dev.elemore.vulkrow.lod.client.LodClient;

import java.util.Locale;

/**
 * the one place the debug surfaces read Distant Terrain's state: F3 lines, the {@code -Dvulkrow.memStats} block,
 * the {@code /vulkrowlod} sub-commands. The renderer calls {@link #attach} when it creates its {@link LodClient} and
 * {@link #detach} when it closes it; until then everything reports "off" and costs one volatile read.
 *
 * <p>Formatting is split from reading: {@link Snapshot} holds plain numbers so the line formats are unit-testable
 * without a client, a GPU or a world.
 */
public final class LodDebug {
    private LodDebug() {}

    private static volatile LodClient client;
    /** the attached renderer's mesh backlog (sections uploaded, not meshed yet); null = not known */
    private static volatile java.util.function.IntSupplier meshing;

    /**
     * the test harness probe: a far player figure with a name at (x,y,z), as if the server
     * had sent it. Stays until disconnect; the same name moves it. Needs farPlayers on and the LOD session up.
     */
    public static String fakeFarPlayer(double x, double y, double z, String name) {
        java.util.UUID id = java.util.UUID.nameUUIDFromBytes(("vulkrow-fake:" + name).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        dev.elemore.vulkrow.lod.render.LodClientNet.FIGURES.addFake(id, name, x, y, z, 0f);
        return "fake far player " + name + " at " + x + "," + y + "," + z;
    }

    /** No-argument form for Tools.invokeStatic (which passes no arguments): figures about 300 and 1000 blocks east of the local player. */
    public static String fakeFarPlayers() {
        var p = net.minecraft.client.Minecraft.getInstance().player;
        if (p == null) return "no player";
        return fakeFarPlayer(p.getX() + 300, p.getY(), p.getZ(), "Far300") + "; " + fakeFarPlayer(p.getX() + 1000, p.getY(), p.getZ() + 50, "Far1000");
    }

    public static void attach(LodClient c) {
        attach(c, null);
    }

    /** ... with the renderer's mesh backlog, which {@link #memLine} reports as "N meshing". */
    public static void attach(LodClient c, java.util.function.IntSupplier meshBacklog) {
        meshing = meshBacklog;
        client = c;
        LodTelemetry.publish(c != null);
    }

    public static void detach(LodClient c) {
        if (client == c) {
            client = null;
            meshing = null;
            LodTelemetry.publish(false);
        }
    }

    public static LodClient client() {
        return client;
    }

    /** Plain numbers from one client at one moment. */
    public record Snapshot(boolean on, String offReason, long heldMiB, long limitMiB, boolean elastic, long elasticMiB,
                           long uploaded, long uploadedMiB, long evicted, long dropped, long skipped, long shedEvicted,
                           long relocated, long sheds, int planMs, int candidates, int ready) {
        public static Snapshot off(String why) {
            return new Snapshot(false, why, 0, 0, false, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        }

        public static Snapshot of(LodClient c) {
            if (c == null) return off(LodFeature.offReason());
            return new Snapshot(true, null, c.held() >> 20, c.limit() >> 20, c.budget.shrunk(), c.budget.elastic() >> 20,
                    c.uploaded, c.uploadedBytes >> 20, c.evicted, c.dropped, c.skipped, c.shedEvicted, c.relocated, c.sheds,
                    (int) c.residency.lastPlanMs, c.residency.candidates, c.residency.ready.size());
        }
    }

    public static Snapshot snapshot() {
        return Snapshot.of(client);
    }

    /** Settings-scene probe for {@code lod.debugFreeze}: the live client's state (Tools.invokeStatic, no arguments). */
    public static String freezeState() {
        LodClient c = client;
        return "frozen=" + (c != null && c.frozen);
    }

    /** Settings-scene probe for {@code lod.captureVisited}: what the server half does with newly loaded chunks right now. */
    public static String captureState() {
        return "capture=" + (dev.elemore.vulkrow.lod.server.LodServer.running() && dev.elemore.vulkrow.lod.config.LodConfig.INSTANCE.captureVisited);
    }

    /** The F3 right-column lines: none while the feature is not built or has no client (the screen stays as it was). */
    public static String[] f3Lines() {
        return f3Lines(snapshot());
    }

    public static String[] f3Lines(Snapshot s) {
        if (!s.on) return new String[0];
        boolean frozen = client != null && client.frozen;
        return new String[]{
                String.format(Locale.ROOT, "Distant Terrain: %d / %d MiB%s%s", s.heldMiB, s.limitMiB, s.elastic ? " (elastic " + s.elasticMiB + ")" : "", frozen ? " [frozen]" : ""),
                String.format(Locale.ROOT, "  lod up %d (%d MiB) ev %d drop %d shed %d; ready %d, plan %d ms",
                        s.uploaded, s.uploadedMiB, s.evicted, s.dropped, s.shedEvicted + s.relocated, s.ready, s.planMs)};
    }

    /** One line for the {@code [vulkrow-mem]} block ("lod: ..." as {@link LodClient#stats()}, or why it is off). */
    public static String memLine() {
        LodClient c = client;
        if (c == null) return "lod: off (" + LodFeature.offReason() + ")";
        java.util.function.IntSupplier m = meshing;
        String l = m == null ? c.stats() : c.stats() + ", " + m.getAsInt() + " meshing";
        String f = LodProfile.frameLine(); // per-frame upload bytes + the lane's GPU list counts
        return f.isEmpty() ? l : l + "; " + f;
    }
}
