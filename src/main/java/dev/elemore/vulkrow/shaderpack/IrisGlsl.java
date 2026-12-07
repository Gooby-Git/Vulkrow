// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/shaderpack/{include/IncludeProcessor,
//   include/FileNode (findIncludes), ShaderPack (sourceProvider)}.java: #include lines replaced by the included file before
//   the preprocessor, then JcppProcessor with the environment defines
// Modified by Vulkrow contributors (e, 2026-12-03): one origin (file, line) per output line, jcpp diagnostics as notes,
//   Vulkrow's include resolver (PackSource), include depth / line budgets
package dev.elemore.vulkrow.shaderpack;

import dev.elemore.vulkrow.shaderpack.iris.helpers.StringPair;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.preprocessor.GlslCollectingListener;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.preprocessor.JcppProcessor;
import org.anarres.cpp.LexerException;
import org.anarres.cpp.Source;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * a program stage's GLSL preprocessed the way Iris does it (ShaderPack.sourceProvider): every
 * {@code #include} line of the option-applied files is replaced by the included file (Iris's IncludeProcessor, taken
 * branch or not: includes are expanded BEFORE the preprocessor), then Iris's {@link JcppProcessor} runs with the
 * environment macros ({@code #version} / {@code #extension} hoisted to the top, comments kept). Vulkrow adds what Iris
 * does not keep: an origin (file, line) for every output line, for error messages ({@link Cpp.Origin}), and jcpp's
 * diagnostics as notes (Iris only logs them).
 * <p>
 * Iris behaviour this reproduces, unlike Vulkrow's own {@link Cpp} (kept as the reference with {@code -Dvulkrow.pack.cpp=true}):
 * {@code #ifdef} without a name is false (jcpp error, the branch is skipped); a live {@code #error} is reported and
 * dropped, the program still compiles; {@code #pragma} and {@code #line} are consumed; an unterminated {@code #if} is
 * accepted; {@code __VERSION__} and {@code GL_*_profile} are not preprocessor macros; every {@code #version} line is
 * hoisted (Vulkrow notes a second one); an {@code #include <x>} (angle brackets) is not found.
 */
public final class IrisGlsl {

    public record Result(String text, List<Cpp.Origin> origins, List<String> includes, List<String> notes) {}

    private IrisGlsl() {}

    /** Runs Iris's preprocessing on {@code text} (the stage file {@code file}); includes resolve through {@code resolver}. */
    public static Result run(String file, String text, Map<String, String> macros, Cpp.IncludeResolver resolver) {
        List<String> lines = new ArrayList<>();
        List<Cpp.Origin> exp = new ArrayList<>();
        Set<String> includes = new LinkedHashSet<>();
        expand(file, text, resolver, lines, exp, includes, 0);
        StringBuilder src = new StringBuilder();
        boolean inBlock = false;
        for (String l : lines) {
            // VULKROW (kept under jcpp): a '//' comment ending in a backslash does not swallow the next line.
            // Under Iris the GL driver compiles the comment as written and keeps the next line (Bliss 2.1.2's VL_SAMPLES
            // line); spliced here it would vanish in jcpp or glslang. Dropping the backslash keeps the line count.
            if (l.endsWith("\\") && Cpp.endsInLineComment(l, inBlock))
                l = l.substring(0, l.length() - 1);
            inBlock = Cpp.commentStateAfter(l, inBlock);
            src.append(l).append('\n');
        }

        List<String> notes = new ArrayList<>();
        Listener listener = new Listener(notes, exp);
        List<StringPair> env = new ArrayList<>();
        macros.forEach((k, v) -> env.add(new StringPair(k, v == null ? "" : v)));
        List<Integer> body = new ArrayList<>();
        String out;
        try {
            out = JcppProcessor.glslPreprocessSource(src.toString(), env, listener, body);
        } catch (RuntimeException e) {
            String why = e.getCause() != null ? e.getMessage() + ": " + e.getCause().getMessage() : e.getMessage();
            throw new Cpp.CppException(file, 0, "Iris preprocessor: " + why);
        }
        List<Cpp.Origin> origins = new ArrayList<>();
        int versions = 0;
        String[] hoistedText = listener.collectLines().split("\n");
        for (int i = 0; i < listener.hoistedLines().size(); i++) {
            Cpp.Origin o = at(exp, listener.hoistedLines().get(i));
            origins.add(o);
            if (i < hoistedText.length && hoistedText[i].startsWith("#version") && ++versions == 2)
                notes.add(o.file() + ":" + o.line() + ": second #version hoisted as well (Iris hands both to the driver; Vulkrow compiles with the last)");
        }
        for (int l : body)
            origins.add(at(exp, l));
        long outLines = out.chars().filter(ch -> ch == '\n').count(); // Iris appends a newline after the body
        while (origins.size() < outLines)
            origins.add(origins.isEmpty() ? at(exp, 1) : origins.get(origins.size() - 1));
        return new Result(out, origins, new ArrayList<>(includes), notes);
    }

    private static Cpp.Origin at(List<Cpp.Origin> exp, int line) {
        if (exp.isEmpty())
            return new Cpp.Origin("?", line);
        return exp.get(Math.max(0, Math.min(exp.size(), line) - 1));
    }

    /** Iris's FileNode include rule: a line whose trimmed text starts with {@code #include}; quotes stripped if present. */
    static String includeTarget(String line) {
        String t = line.trim();
        if (!t.startsWith("#include"))
            return null;
        String target = t.length() > "#include ".length() ? t.substring("#include ".length()).trim() : "";
        if (target.startsWith("\""))
            target = target.substring(1);
        if (target.endsWith("\""))
            target = target.substring(0, target.length() - 1);
        return target;
    }

    private static void expand(String file, String text, Cpp.IncludeResolver resolver, List<String> out,
                               List<Cpp.Origin> origins, Set<String> includes, int depth) {
        if (depth > Cpp.MAX_DEPTH)
            throw new Cpp.CppException(file, 0, "#include nested deeper than " + Cpp.MAX_DEPTH + " (Iris: include cycle)");
        String[] ls = text.split("\r?\n", -1);
        int n = ls.length;
        if (n > 0 && ls[n - 1].isEmpty())
            n--;
        for (int i = 0; i < n; i++) {
            String target = includeTarget(ls[i]);
            if (target == null) {
                if (out.size() >= Cpp.MAX_LINES)
                    throw new Cpp.CppException(file, i + 1, "more than " + Cpp.MAX_LINES + " lines read (include budget)");
                out.add(ls[i]);
                origins.add(new Cpp.Origin(file, i + 1));
                continue;
            }
            String[] r = resolver == null || target.isEmpty() ? null : resolver.resolve(file, target);
            if (r == null)
                throw new Cpp.CppException(file, i + 1, "#include \"" + target + "\": file not found");
            includes.add(r[0]);
            expand(r[0], r[1], resolver, out, origins, includes, depth + 1);
        }
    }

    /** Iris's collecting listener; jcpp's errors and other warnings become notes at their pack file and line. */
    private static final class Listener extends GlslCollectingListener {
        private final List<String> notes;
        private final List<Cpp.Origin> exp;

        Listener(List<String> notes, List<Cpp.Origin> exp) {
            this.notes = notes;
            this.exp = exp;
        }

        private void note(int line, String kind, String msg) {
            Cpp.Origin o = at(exp, line);
            notes.add(o.file() + ":" + o.line() + ": jcpp " + kind + ": " + msg.strip());
        }

        @Override
        public void handleWarning(Source source, int line, int column, String msg) throws LexerException {
            if (msg.startsWith(VERSION_MARKER) || msg.startsWith(EXTENSION_MARKER))
                super.handleWarning(source, line, column, msg);
            else
                note(line, "warning", msg);
        }

        @Override
        public void handleError(Source source, int line, int column, String msg) {
            note(line, "error", msg);
        }
    }
}
