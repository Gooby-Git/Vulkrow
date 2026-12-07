// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.frame;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * the shadow-caster hook of the frame API (nothing in the frame changes). A subsystem that owns
 * geometry the shadow cascades must also see (today the Distant Terrain lane) registers a {@link Hook}; the shadow consumer
 * (the No-RT frontend, later the pack's shadow pass) calls {@link #declare} once per cascade, right after it declared the
 * pass that clears / writes the cascade and before the first pass that samples it. The hook adds its own passes to the
 * consumer's graph (the consumer's plan therefore orders them against the cascade by the usual resource rules) and hands back
 * a {@link Declared} the consumer binds on its executor.
 * <p>
 * Contract:
 * <ul>
 *   <li>{@code declare} may return null (no casters this frame / hook off): the consumer's graph is then exactly the graph it
 *       would have without the hook;</li>
 *   <li>a hook only declares passes that use {@code cascade} as a depth attachment with load (DEPTH_LOAD) or not at all;
 *       the consumer clears it before;</li>
 *   <li>{@link Hook#layout()} is equals-compared by the consumer as part of its plan key: any change of the declared shape
 *       (cascade format, buffer sizes, on / off) must change it, so a cached plan is never reused with another shape;</li>
 *   <li>a hook that throws is skipped for the frame and unregistered by {@link #declare} (a hook bug never fails the
 *       consumer's frame).</li>
 * </ul>
 * Pure (no Vulkan): the Vulkan side is whatever the hook binds through {@link Binder}.
 */
public final class ShadowCasters {
    private ShadowCasters() {}

    /** where a declared hook's imported buffers get their VkBuffer (the consumer's executor: {@code exec::bindBuffer}) */
    @FunctionalInterface
    public interface Binder {
        void buffer(Resource imported, long vkBuffer);
    }

    /** what one {@link Hook#declare} added to the consumer's graph */
    public interface Declared {
        /** the passes it added, in declaration order (tests, the consumer's skip handling) */
        List<Pass> passes();

        /** after the consumer compiled and built its executor: the VkBuffers of the imports it declared */
        void bind(Binder b);

        /**
         * Frame API addition: the consumer's cascade body calls this in every frame the cascade records, before the
         * hook's passes record, with the cascade's camera-relative world -> clip matrix of THIS frame (read it inside the call:
         * the array is the consumer's and is reused). Default: ignored (a hook that takes the matrix from elsewhere).
         */
        default void cascade(float[] viewProj) {}
    }

    public interface Hook {
        /** @param cascade the cascade's depth image (already declared and written by the consumer); @param index cascade number */
        Declared declare(RenderGraph g, Resource cascade, int index);

        /**
         * Frame API addition: the same with the consumer's cascade {@code count} (index count - 1 is the farthest,
         * whatever the quality preset made the count). Default: {@link #declare(RenderGraph, Resource, int)}.
         */
        default Declared declare(RenderGraph g, Resource cascade, int index, int count) {
            return declare(g, cascade, index);
        }

        /** shape of what {@link #declare} would add now (equals-compared; null = adds nothing) */
        Object layout();
    }

    private static final CopyOnWriteArrayList<Hook> HOOKS = new CopyOnWriteArrayList<>();

    public static void register(Hook h) {
        if (!HOOKS.contains(h)) HOOKS.add(h);
    }

    public static void unregister(Hook h) {
        HOOKS.remove(h);
    }

    public static boolean any() {
        return !HOOKS.isEmpty();
    }

    /** the plan-key part of every registered hook (null entries dropped): the consumer adds it to its own key */
    public static List<Object> layout() {
        java.util.ArrayList<Object> l = new java.util.ArrayList<>(HOOKS.size());
        for (Hook h : HOOKS) {
            Object o;
            try {
                o = h.layout();
            } catch (RuntimeException | LinkageError e) {
                HOOKS.remove(h);
                continue;
            }
            if (o != null) l.add(o);
        }
        return l;
    }

    /**
     * Frame API addition: allocation-free per-frame form of {@code layout().equals(prev)} for a consumer that keeps
     * the list {@link #layout} returned when it last built its plan ({@code prev}; null = the empty list). Walks the hooks by
     * index (no iterator) and compares each non-null {@link Hook#layout()} in order. A hook that throws makes this false (the
     * consumer then calls {@link #layout}, which drops it); only a changed key allocates (the consumer's {@link #layout} call).
     */
    public static boolean sameLayout(List<Object> prev) {
        int n = prev == null ? 0 : prev.size(), i = 0;
        for (int k = 0; k < HOOKS.size(); k++) { // the bound check first: ending the walk by an exception allocated ~860 B per call
            Hook h;
            try {
                h = HOOKS.get(k);
            } catch (IndexOutOfBoundsException end) { // a concurrent unregister may shrink the list: the walk ends there
                break;
            }
            Object o;
            try {
                o = h.layout();
            } catch (RuntimeException | LinkageError e) {
                return false;
            }
            if (o == null) continue;
            if (i >= n || !o.equals(prev.get(i))) return false;
            i++;
        }
        return i == n;
    }

    /** declares every registered hook for one cascade; the returned list is what to bind (empty: no hook took part) */
    public static List<Declared> declare(RenderGraph g, Resource cascade, int index) {
        return declare(g, cascade, index, -1);
    }

    /**
     * Frame API addition: {@link #declare(RenderGraph, Resource, int)} telling the hooks the consumer's cascade
     * {@code count} ({@link Hook#declare(RenderGraph, Resource, int, int)}; -1 = unknown, the 3-argument form is called).
     */
    public static List<Declared> declare(RenderGraph g, Resource cascade, int index, int count) {
        if (!cascade.depthFormat()) throw new IllegalArgumentException("shadow cascade " + cascade.name + " is not a depth image");
        List<Declared> out = List.of();
        for (Hook h : HOOKS) {
            Declared d;
            try {
                d = count < 0 ? h.declare(g, cascade, index) : h.declare(g, cascade, index, count);
            } catch (RuntimeException | LinkageError e) {
                HOOKS.remove(h);
                continue;
            }
            if (d == null) continue;
            if (out.isEmpty()) out = new java.util.ArrayList<>(2);
            out.add(d);
        }
        return out;
    }

    /** binds what {@link #declare} returned */
    public static void bind(List<Declared> declared, Binder b) {
        for (int i = 0, n = declared.size(); i < n; i++) declared.get(i).bind(b); // indexed: the for-each iterator was 32 B per call
    }

    /** Frame API addition: {@link Declared#cascade} for every entry, allocation-free */
    public static void cascade(List<Declared> declared, float[] viewProj) {
        for (int i = 0, n = declared.size(); i < n; i++) declared.get(i).cascade(viewProj);
    }
}
