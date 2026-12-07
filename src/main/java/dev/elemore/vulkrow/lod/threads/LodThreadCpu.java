// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.lod.threads;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * CPU seconds used by the {@code vulkrow-lod-*} threads (residency, seed pool, workers, gap fill, ...) between two
 * calls, per thread group ("vulkrow-lod-seed-3" counts under "seed"), through ThreadMXBean. Pure Java, safe on a server. A
 * thread that exits between two samples drops its last partial window (the pools keep their threads, so this is small).
 * Called from the profile line every 5 s, so the thread walk is not per frame.
 */
public final class LodThreadCpu {
    private static final Map<Long, Long> last = new HashMap<>();
    private static long lastWall;

    private LodThreadCpu() {}

    /** "window=5.00s total=0.412s seed=0.300 residency=0.080 ..." CPU seconds per group since the last call; "" when unsupported or none. */
    public static synchronized String take() {
        ThreadMXBean m = ManagementFactory.getThreadMXBean();
        if (!m.isThreadCpuTimeSupported()) return "";
        if (!m.isThreadCpuTimeEnabled()) {
            try {
                m.setThreadCpuTimeEnabled(true);
            } catch (UnsupportedOperationException | SecurityException e) {
                return "";
            }
        }
        long now = System.nanoTime();
        Map<String, Double> groups = new TreeMap<>();
        Map<Long, Long> seen = new HashMap<>();
        long[] ids = m.getAllThreadIds();
        ThreadInfo[] infos = m.getThreadInfo(ids);
        double total = 0;
        for (int i = 0; i < ids.length; i++) {
            ThreadInfo ti = infos[i];
            if (ti == null || !ti.getThreadName().startsWith(LodThreads.PREFIX)) continue;
            long cpu = m.getThreadCpuTime(ids[i]);
            if (cpu < 0) continue;
            seen.put(ids[i], cpu);
            Long prev = last.get(ids[i]);
            double d = (cpu - (prev == null ? 0 : prev)) / 1e9;
            total += d;
            groups.merge(group(ti.getThreadName()), d, Double::sum);
        }
        double window = lastWall == 0 ? 0 : (now - lastWall) / 1e9;
        lastWall = now;
        last.clear();
        last.putAll(seen);
        if (groups.isEmpty() || window == 0) return "";
        StringBuilder b = new StringBuilder(String.format(Locale.ROOT, "window=%.2fs total=%.3fs", window, total));
        for (var e : groups.entrySet()) b.append(' ').append(e.getKey()).append('=').append(String.format(Locale.ROOT, "%.3f", e.getValue()));
        return b.toString();
    }

    /** "vulkrow-lod-seed-3" -> "seed", "vulkrow-lod-residency" -> "residency". */
    public static String group(String threadName) {
        String s = threadName.substring(LodThreads.PREFIX.length());
        int i = s.length();
        while (i > 0 && Character.isDigit(s.charAt(i - 1))) i--;
        if (i > 0 && i < s.length() && s.charAt(i - 1) == '-') i--;
        else i = s.length();
        return i == 0 ? s : s.substring(0, i);
    }
}
