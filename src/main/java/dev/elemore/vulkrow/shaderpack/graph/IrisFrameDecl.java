// SPDX-License-Identifier: LGPL-3.0-only
package dev.elemore.vulkrow.shaderpack.graph;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.elemore.vulkrow.frame.Access;
import dev.elemore.vulkrow.frame.CompiledGraph;
import dev.elemore.vulkrow.frame.Pass;
import dev.elemore.vulkrow.frame.RenderGraph;
import dev.elemore.vulkrow.frame.Resource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * REWRITE groundwork (g): the pack's composite-style passes of one folder declared as frame-graph passes
 * ({@code dev.elemore.vulkrow.frame}) from Iris's own plan ({@code pack.json iris.folders.<f>.plan}, IrisPlan): pass order,
 * draw buffers and the half each buffer is read from / written to (Iris BufferFlipper: flipped = read alt, write main;
 * final reads finalFlipped). What a program samples is its reflection (the {@code vulkrow.graph.v1} reads of kind
 * colortex); everything else about the pass comes from the plan. One transient image per colortex half
 * ({@code colortexN.main} / {@code .alt}); the swapchain is imported as {@code output}.
 * <p>
 * Not executed: the executor still records from {@code vulkrow.graph.v1} (PassGraph). {@link #check} projects the
 * declaration back (order, write and read halves) and diffs it against {@code vulkrow.graph.v1}; equality means can
 * switch the executor to these declarations without changing what any pass reads or writes. Compute passes, the
 * shadowcomp chain and the geometry stages are not declared yet (next slices).
 */
public final class IrisFrameDecl {

    private static final int R8G8B8A8_UNORM = 37; // placeholder format: the declaration is about order and halves

    public record Use(String pass, String target, String half, boolean write) {}

    public final RenderGraph graph = new RenderGraph().aliasing(false);
    public final List<String> order = new ArrayList<>();
    public final List<Use> uses = new ArrayList<>();
    public CompiledGraph compiled;
    private final Map<String, Resource> images = new LinkedHashMap<>();
    private Resource output;
    /** frame start: Iris clears both halves of every cleared target and the gbuffer stages draw into them; one producer
     *  pass stands for both until the geometry stages are declared (next slice) */
    private Pass start;

    private static JsonArray arr(JsonObject o, String k) {
        return o != null && o.has(k) && o.get(k).isJsonArray() ? o.getAsJsonArray(k) : new JsonArray();
    }

    private Resource half(String target, String half) {
        if (target.equals("output")) {
            if (output == null)
                output = graph.importImage("output", R8G8B8A8_UNORM, 1920, 1080, 0L, 0L, 0, 2, 0x400L, 0x100L, true);
            return output;
        }
        return images.computeIfAbsent(target + "." + half, n -> {
            Resource r = graph.transientImage(n, R8G8B8A8_UNORM, Resource.Size.FULL);
            start.use(r, Access.COLOR_WRITE);
            return r;
        });
    }

    private static Set<Integer> ints(JsonArray a) {
        Set<Integer> s = new TreeSet<>();
        if (a != null)
            for (JsonElement e : a)
                s.add(e.getAsInt());
        return s;
    }

    /** colortex names the program samples, from its vulkrow.graph.v1 reads (reflection) */
    private static Set<String> sampled(JsonObject graphPass) {
        Set<String> s = new LinkedHashSet<>();
        if (graphPass != null && graphPass.has("reads"))
            for (JsonElement e : arr(graphPass, "reads")) {
                JsonObject r = e.getAsJsonObject();
                if (r.has("kind") && r.get("kind").getAsString().equals("colortex"))
                    s.add(r.get("resource").getAsString());
            }
        return s;
    }

    private static int bufferIndex(String colortex) {
        return Integer.parseInt(colortex.substring("colortex".length()));
    }

    /** Declares the folder's composite-style passes from {@code plan} and compiles the graph. */
    public static IrisFrameDecl of(JsonObject plan, JsonObject frame) {
        IrisFrameDecl d = new IrisFrameDecl();
        d.start = d.graph.raster("start:clear+gbuffers");
        Map<String, JsonObject> fullscreen = new LinkedHashMap<>();
        for (JsonElement e : arr(frame, "passes")) {
            JsonObject p = e.getAsJsonObject();
            if (p.get("kind").getAsString().equals("fullscreen"))
                fullscreen.putIfAbsent(p.get("program").getAsString(), p);
        }
        for (JsonElement e : arr(plan, "passes")) {
            JsonObject p = e.getAsJsonObject();
            if (p.get("computeOnly").getAsBoolean())
                continue; // compute-only passes: next slice
            String name = p.get("name").getAsString();
            Set<Integer> flipped = ints(arr(p, "flipped"));
            Pass pass = d.graph.raster(p.get("stage").getAsString() + ":" + name);
            d.order.add(name);
            for (String t : sampled(fullscreen.get(name))) {
                String h = flipped.contains(bufferIndex(t)) ? "alt" : "main"; // IrisPlan.Pass.readHalf
                pass.reads(d.half(t, h), Access.SAMPLED_FRAGMENT);
                d.uses.add(new Use(name, t, h, false));
            }
            for (int b : ints(arr(p, "drawBuffers"))) {
                String h = flipped.contains(b) ? "main" : "alt"; // IrisPlan.Pass.writeHalf
                pass.use(d.half("colortex" + b, h), Access.COLOR_WRITE);
                d.uses.add(new Use(name, "colortex" + b, h, true));
            }
            pass.sideEffect();
        }
        if (plan.has("hasFinal") && plan.get("hasFinal").getAsBoolean() && fullscreen.containsKey("final")) {
            Set<Integer> flipped = ints(arr(plan, "finalFlipped"));
            Pass pass = d.graph.raster("final:final");
            d.order.add("final");
            for (String t : sampled(fullscreen.get("final"))) {
                String h = flipped.contains(bufferIndex(t)) ? "alt" : "main";
                pass.reads(d.half(t, h), Access.SAMPLED_FRAGMENT);
                d.uses.add(new Use("final", t, h, false));
            }
            pass.use(d.half("output", "-"), Access.COLOR_WRITE);
            d.uses.add(new Use("final", "output", "-", true));
            pass.sideEffect();
        }
        d.compiled = d.graph.compile(1920, 1080);
        return d;
    }

    /** Differences between this declaration and vulkrow.graph.v1's fullscreen passes of the same folder (empty = equal). */
    public List<String> check(JsonObject frame) {
        List<String> diffs = new ArrayList<>();
        List<String> graphOrder = new ArrayList<>();
        List<Use> graphUses = new ArrayList<>();
        for (JsonElement e : arr(frame, "passes")) {
            JsonObject p = e.getAsJsonObject();
            if (!p.get("kind").getAsString().equals("fullscreen"))
                continue;
            if (p.has("stage") && p.get("stage").getAsString().equals("shadowcomp"))
                continue; // the shadowcomp chain is not declared yet (fixture d26 is the first with one)
            String name = p.get("program").getAsString();
            graphOrder.add(name);
            for (JsonElement r : arr(p, "reads")) {
                JsonObject o = r.getAsJsonObject();
                if (o.has("kind") && o.get("kind").getAsString().equals("colortex"))
                    graphUses.add(new Use(name, o.get("resource").getAsString(), o.get("half").getAsString(), false));
            }
            for (JsonElement w : arr(p, "writes")) {
                JsonObject o = w.getAsJsonObject();
                if (o.has("target"))
                    graphUses.add(new Use(name, o.get("target").getAsString(), o.get("half").getAsString(), true));
            }
        }
        if (!graphOrder.equals(order))
            diffs.add("order: decl " + order + " | graph " + graphOrder);
        Set<Use> a = new LinkedHashSet<>(uses), b = new LinkedHashSet<>(graphUses);
        for (Use u : a)
            if (!b.contains(u))
                diffs.add("decl only: " + u);
        for (Use u : b)
            if (!a.contains(u))
                diffs.add("graph only: " + u);
        return diffs;
    }
}
