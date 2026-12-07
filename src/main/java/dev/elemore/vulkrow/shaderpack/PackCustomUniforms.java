// SPDX-License-Identifier: LGPL-3.0-only
package dev.elemore.vulkrow.shaderpack;

import dev.elemore.vulkrow.shaderpack.iris.uniforms.custom.CustomUniforms;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * the pack's {@code uniform.*} / {@code variable.*} declarations as Iris reads them (its
 * CustomUniforms.Builder, VULKROW decl list), for the {@code vulkrow.pack.v1} dump ({@code customUniforms}: kind, type, name,
 * expr, line, errors). Replaces Vulkrow's own parser and type checker: what Iris drops (duplicate name, bad type, parse
 * error, unresolvable name or function, dependency on a dropped one) carries Iris's reason in {@code errors}; values
 * are evaluated by Iris's code ({@link IrisCustomEval}). The line is the key's first line in shaders.properties (Iris keeps none).
 */
public final class PackCustomUniforms implements Json.Dumpable {

    public record Entry(String kind, String type, String name, String expr, int line, List<String> errors) {}

    public final List<Entry> entries = new ArrayList<>();

    private static final java.util.regex.Pattern DECL = java.util.regex.Pattern.compile("^\\s*((?:uniform|variable)\\.\\w+\\.\\w+)\\s*[=:]");

    /**
     * Iris's declarations; {@code properties} = the raw shaders.properties text (first line of each key, any branch),
     * {@code eval} = Iris's build over Vulkrow's inputs (null: no unresolved reasons).
     */
    public static PackCustomUniforms of(CustomUniforms.Builder iris, String properties, IrisCustomEval eval) {
        Map<String, Integer> lineOf = new LinkedHashMap<>();
        if (properties != null) {
            String[] raw = properties.split("\n");
            for (int i = 0; i < raw.length; i++) {
                java.util.regex.Matcher m = DECL.matcher(raw[i]);
                if (m.find())
                    lineOf.putIfAbsent(m.group(1), i + 1);
            }
        }
        PackCustomUniforms p = new PackCustomUniforms();
        for (CustomUniforms.Builder.VulkrowDecl d : iris.vulkrowDecls()) {
            String kind = d.uniform() ? "uniform" : "variable";
            List<String> errors = new ArrayList<>();
            if (d.dropped() != null)
                errors.add("dropped: " + d.dropped());
            else if (eval != null && eval.dropped.containsKey(d.name()))
                errors.add("unresolved: " + eval.dropped.get(d.name()));
            p.entries.add(new Entry(kind, d.type(), d.name(), d.expression(), lineOf.getOrDefault(kind + "." + d.type() + "." + d.name(), 0), errors));
        }
        return p;
    }

    /** the declaration list Iris's evaluator is built from (dump form without errors) */
    public com.google.gson.JsonArray declJson() {
        com.google.gson.JsonArray a = new com.google.gson.JsonArray();
        for (Entry e : entries) {
            com.google.gson.JsonObject o = new com.google.gson.JsonObject();
            o.addProperty("kind", e.kind());
            o.addProperty("type", e.type());
            o.addProperty("name", e.name());
            o.addProperty("expr", e.expr());
            a.add(o);
        }
        return a;
    }

    @Override
    public Object toJson() {
        List<Object> l = new ArrayList<>();
        for (Entry e : entries) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", e.kind());
            m.put("type", e.type());
            m.put("name", e.name());
            m.put("expr", e.expr());
            m.put("line", e.line());
            m.put("errors", e.errors());
            l.add(m);
        }
        return l;
    }
}
