package dev.elemore.vulkrow.shaderpack;

import dev.elemore.vulkrow.shaderpack.GlslLex.T;
import dev.elemore.vulkrow.shaderpack.GlslLex.Tok;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * an iteration cap on every shader-pack loop whose trip count is not a compile-time constant, so a pack bug (or a
 * value Vulkrow supplies differently from Iris: 0, NaN, huge) can end in a wrong pixel but never in a GPU hang that takes
 * the desktop down (a ring timeout on RADV became a full MODE1 GPU reset).
 * <pre>
 *   for (A; B; C) S      ->  { int vulkrow_lgN = 0; for (A; (B) &amp;&amp; (vulkrow_lgN &lt; CAP); C, vulkrow_lgN++) S }
 *   while (B) S          ->  { int vulkrow_lgN = 0; for (; (B) &amp;&amp; (vulkrow_lgN &lt; CAP); vulkrow_lgN++) S }
 *   do S while (B);      ->  { int vulkrow_lgN = 0; do S while ((B) &amp;&amp; (vulkrow_lgN++ &lt; CAP)); }
 * </pre>
 * The counter is reset each time the loop is entered (its own block). {@code B} is evaluated first and short-circuits,
 * so side effects and break / continue are unchanged; below the cap the loop runs exactly as written. Left alone: a
 * {@code for} whose variable starts at a literal expression, is compared with one (or {@code x.length()}) and steps by
 * ++ / -- / += one, where a literal expression may name variables whose every write is a literal initialiser
 * ({@code int samples = 4;}, see {@link #literalNames}): the compiler unrolls those, and a guard there changed llvmpipe's
 * rounding (Navidson replay: 29 bytes of the final image by up to 9/255 before this rule; identical after). No newline is
 * inserted (line numbers of compile errors stay). {@code -Dvulkrow.pack.loopCap=N} (default 65536; 0 = off).
 */
public final class LoopGuard {

    private LoopGuard() {}

    public static final int DEFAULT_CAP = 65536;

    /** the configured cap (0 = guards off) */
    public static int cap() {
        return Math.max(0, Integer.getInteger("vulkrow.pack.loopCap", DEFAULT_CAP));
    }

    /** result: the guarded text and how many loops got a guard / were left alone as constant */
    public record Result(String text, int guarded, int constant, boolean unparsed) {}

    public static Result apply(String src, int cap) {
        if (cap <= 0)
            return new Result(src, 0, 0, false);
        List<Tok> t = GlslLex.lex(src);
        Set<String> lit = literalNames(t);
        List<int[]> ins = new ArrayList<>();   // {offset, order}
        List<String> txt = new ArrayList<>();
        Set<Integer> doWhile = new HashSet<>();
        int guarded = 0, constant = 0, n = 0;
        for (int i = 0; i < t.size(); i++) {
            Tok k = t.get(i);
            if (k.kind() != T.IDENT)
                continue;
            String w = k.text();
            if (!(w.equals("for") || w.equals("while") || w.equals("do")) || doWhile.contains(i))
                continue;
            if (w.equals("do")) {
                int body = i + 1;
                int bodyEnd = statementEnd(t, body);
                int wi = bodyEnd + 1;
                if (bodyEnd < 0 || wi >= t.size() || !t.get(wi).is("while") || wi + 1 >= t.size() || !t.get(wi + 1).is("("))
                    return new Result(src, 0, 0, true); // not understood: the text stays as written
                doWhile.add(wi);
                int open = wi + 1, close = match(t, open);
                if (close < 0 || close + 1 >= t.size() || !t.get(close + 1).is(";"))
                    return new Result(src, 0, 0, true);
                String c = "vulkrow_lg" + n++;
                add(ins, txt, k.start(), 0, "{ int " + c + " = 0; ");
                add(ins, txt, t.get(open).end(), 1, "(");
                add(ins, txt, t.get(close).start(), 1, ") && (" + c + "++ < " + cap + ")");
                add(ins, txt, t.get(close + 1).end(), 2, " }");
                guarded++;
                continue;
            }
            if (i + 1 >= t.size() || !t.get(i + 1).is("("))
                return new Result(src, 0, 0, true);
            int open = i + 1, close = match(t, open);
            int end = close < 0 ? -1 : statementEnd(t, close + 1);
            if (end < 0)
                return new Result(src, 0, 0, true);
            String c = "vulkrow_lg" + n;
            if (w.equals("for")) {
                int s1 = -1, s2 = -1, depth = 0;
                for (int j = open + 1; j < close; j++) {
                    Tok x = t.get(j);
                    if (x.is("(") || x.is("[") || x.is("{")) depth++;
                    else if (x.is(")") || x.is("]") || x.is("}")) depth--;
                    else if (x.is(";") && depth == 0) {
                        if (s1 < 0) s1 = j;
                        else if (s2 < 0) s2 = j;
                    }
                }
                if (s1 < 0 || s2 < 0)
                    return new Result(src, 0, 0, true);
                if (constantFor(t, open + 1, s1, s2, close, withLocals(t, lit, i, open + 1, end))) {
                    constant++;
                    continue;
                }
                n++;
                add(ins, txt, k.start(), 0, "{ int " + c + " = 0; ");
                // the counter is compared in the condition (no side effect there: a plain && the compiler can fold when
                // the trip count is known, so unrolling and rounding stay as without the guard) and stepped with C
                if (s2 == s1 + 1) {
                    add(ins, txt, t.get(s2).start(), 1, "(" + c + " < " + cap + ")");
                } else {
                    add(ins, txt, t.get(s1).end(), 1, " (");
                    add(ins, txt, t.get(s2).start(), 1, ") && (" + c + " < " + cap + ")");
                }
                add(ins, txt, t.get(close).start(), 1, close == s2 + 1 ? c + "++" : ", " + c + "++");
            } else { // while (B) S -> for (; (B) && (c < CAP); c++) S (continue still re-tests B, as in a while)
                n++;
                add(ins, txt, k.start(), 0, "{ int " + c + " = 0; ");
                rep(ins, txt, k.start(), t.get(open).end(), -1, "for (; ("); // after the block opening at the same offset
                add(ins, txt, t.get(close).start(), 1, ") && (" + c + " < " + cap + "); " + c + "++");
            }
            add(ins, txt, t.get(end).end(), 2, " }");
            guarded++;
        }
        if (ins.isEmpty())
            return new Result(src, 0, constant, false);
        Integer[] idx = new Integer[ins.size()];
        for (int i = 0; i < idx.length; i++) idx[i] = i;
        // by offset; at one offset: closing braces (2) first, then condition text (1), then openings (0); stable otherwise
        java.util.Arrays.sort(idx, (a, b) -> {
            int c = Integer.compare(ins.get(a)[0], ins.get(b)[0]);
            if (c != 0) return c;
            return Integer.compare(-ins.get(a)[1], -ins.get(b)[1]);
        });
        StringBuilder out = new StringBuilder(src.length() + 48 * idx.length);
        int pos = 0;
        for (Integer x : idx) {
            int off = ins.get(x)[0];
            out.append(src, pos, off).append(txt.get(x));
            pos = Math.max(off, ins.get(x)[2]);
        }
        out.append(src, pos, src.length());
        return new Result(out.toString(), guarded, constant, false);
    }

    private static void add(List<int[]> ins, List<String> txt, int off, int order, String s) {
        ins.add(new int[]{off, order, off});
        txt.add(s);
    }

    /** replaces [from, to) with {@code s} */
    private static void rep(List<int[]> ins, List<String> txt, int from, int to, int order, String s) {
        ins.add(new int[]{from, order, to});
        txt.add(s);
    }

    /** index of the token closing the bracket at {@code open}, or -1 */
    static int match(List<Tok> t, int open) {
        String o = t.get(open).text(), c = o.equals("(") ? ")" : o.equals("{") ? "}" : "]";
        int d = 0;
        for (int j = open; j < t.size(); j++) {
            if (t.get(j).is(o)) d++;
            else if (t.get(j).is(c) && --d == 0) return j;
        }
        return -1;
    }

    /** last token of the statement starting at {@code i}, or -1 */
    static int statementEnd(List<Tok> t, int i) {
        while (i < t.size() && t.get(i).kind() == T.PREPROC)
            i++;
        if (i >= t.size())
            return -1;
        Tok k = t.get(i);
        if (k.is("{"))
            return match(t, i);
        if (k.is(";"))
            return i;
        if (k.kind() == T.IDENT) {
            switch (k.text()) {
                case "if" -> {
                    int close = i + 1 < t.size() && t.get(i + 1).is("(") ? match(t, i + 1) : -1;
                    if (close < 0) return -1;
                    int e = statementEnd(t, close + 1);
                    if (e < 0) return -1;
                    if (e + 1 < t.size() && t.get(e + 1).is("else"))
                        return statementEnd(t, e + 2);
                    return e;
                }
                case "for", "while", "switch" -> {
                    int close = i + 1 < t.size() && t.get(i + 1).is("(") ? match(t, i + 1) : -1;
                    if (close < 0) return -1;
                    return statementEnd(t, close + 1);
                }
                case "do" -> {
                    int e = statementEnd(t, i + 1);
                    if (e < 0 || e + 2 >= t.size() || !t.get(e + 1).is("while")) return -1;
                    int close = match(t, e + 2);
                    return close < 0 || close + 1 >= t.size() ? -1 : close + 1;
                }
                default -> { }
            }
        }
        int dp = 0, db = 0;   // an expression / declaration statement: up to ';' outside brackets and braces
        for (int j = i; j < t.size(); j++) {
            Tok x = t.get(j);
            if (x.is("(") || x.is("[")) dp++;
            else if (x.is(")") || x.is("]")) dp--;
            else if (x.is("{")) db++;
            else if (x.is("}")) {
                if (--db < 0) return -1;
            } else if (x.is(";") && dp == 0 && db == 0) return j;
        }
        return -1;
    }

    /**
     * {@code lit} plus the names the loop reads whose NEAREST preceding declaration is a literal initialiser and which
     * nothing writes between that declaration and the loop's end (a name declared in several functions, e.g.
     * {@code int sampleCount = 4;} here and {@code = int(d / step)} there). A parameter is a declaration without
     * initialiser: not literal.
     */
    static Set<String> withLocals(List<Tok> t, Set<String> lit, int loop, int from, int end) {
        Set<String> out = null;
        for (int x = from; x <= end && x < t.size(); x++) {
            Tok k = t.get(x);
            if (k.kind() != T.IDENT || lit.contains(k.text()) || (out != null && out.contains(k.text())))
                continue;
            String nm = k.text();
            int d = -1;
            for (int y = loop - 1; y > 0; y--)
                if (t.get(y).is(nm) && t.get(y - 1).kind() == T.IDENT && !t.get(y - 1).is("return")
                        && y + 1 < t.size() && (t.get(y + 1).is("=") || t.get(y + 1).is(",") || t.get(y + 1).is(")") || t.get(y + 1).is(";"))) {
                    d = y;
                    break;
                }
            if (d < 0 || !t.get(d + 1).is("=") || (d + 2 < t.size() && t.get(d + 2).is("=")))
                continue;
            int e = d + 2;
            while (e < t.size() && !t.get(e).is(";") && !t.get(e).is(","))
                e++;
            if (!literalExpr(t, d + 2, e, lit) || written(t, nm, e, end))
                continue;
            if (out == null) out = new HashSet<>(lit);
            out.add(nm);
        }
        return out == null ? lit : out;
    }

    /** {@code nm} is assigned (=, compound, ++ / --, element or swizzle) in tokens (from, to] */
    static boolean written(List<Tok> t, String nm, int from, int to) {
        for (int i = from + 1; i <= to && i < t.size(); i++) {
            if (!t.get(i).is(nm) || (i > 0 && t.get(i - 1).is("."))) continue;
            if (i >= 2 && (t.get(i - 1).is("+") && t.get(i - 2).is("+") || t.get(i - 1).is("-") && t.get(i - 2).is("-"))) return true;
            int j = i + 1;
            if (j < t.size() && t.get(j).is("[")) j = match(t, j) + 1;
            else if (j + 1 < t.size() && t.get(j).is(".")) j += 2;
            if (j <= 0 || j >= t.size()) continue;
            Tok a = t.get(j), b = j + 1 < t.size() ? t.get(j + 1) : a;
            if (a.is("=") && !b.is("=")) return true;
            if (a.text().length() == 1 && "+-*/%&|^".contains(a.text()) && b.is("=") && !(j + 2 < t.size() && t.get(j + 2).is("="))) return true;
            if ((a.is("+") && b.is("+")) || (a.is("-") && b.is("-"))) return true;
            if ((a.is("<") && b.is("<") || a.is(">") && b.is(">")) && j + 2 < t.size() && t.get(j + 2).is("=")) return true;
        }
        return false;
    }

    /**
     * Names whose every assignment in the text is a declaration initialised from a literal expression (numbers, operators,
     * other such names): {@code int samples = 4;}, {@code const int OCTAVE = 6;}, {@code float half = 8 / 2.0;}. Any other
     * write (=, compound, ++/--, element or swizzle) disqualifies a name; a name never assigned (uniform, input,
     * parameter) is not in the set.
     */
    static Set<String> literalNames(List<Tok> t) {
        Set<String> cand = new HashSet<>(), bad = new HashSet<>();
        List<int[]> inits = new ArrayList<>(); // {name token, rhs start, rhs end (exclusive)}
        for (int i = 0; i < t.size(); i++) {
            Tok k = t.get(i);
            if (k.kind() != T.IDENT || (i > 0 && t.get(i - 1).is(".")))
                continue;
            String nm = k.text();
            int j = i + 1;
            if (j < t.size() && (t.get(j).is("[") || t.get(j).is("."))) { // element / swizzle write disqualifies
                int e = t.get(j).is("[") ? match(t, j) : j + 1;
                if (e > 0 && e + 1 < t.size() && t.get(e + 1).is("=") && !(e + 2 < t.size() && t.get(e + 2).is("=")))
                    bad.add(nm);
                continue;
            }
            if (j + 1 < t.size() && (t.get(j).is("+") && t.get(j + 1).is("+") || t.get(j).is("-") && t.get(j + 1).is("-")))
                bad.add(nm);
            if (i >= 2 && (t.get(i - 1).is("+") && t.get(i - 2).is("+") || t.get(i - 1).is("-") && t.get(i - 2).is("-")))
                bad.add(nm);
            if (j + 1 < t.size() && "+-*/%&|^".contains(t.get(j).text()) && t.get(j).text().length() == 1 && t.get(j + 1).is("=")
                    && !(j + 2 < t.size() && t.get(j + 2).is("=")))
                bad.add(nm);
            if (j + 2 < t.size() && (t.get(j).is("<") && t.get(j + 1).is("<") || t.get(j).is(">") && t.get(j + 1).is(">")) && t.get(j + 2).is("="))
                bad.add(nm);
            if (j < t.size() && t.get(j).is("=") && !(j + 1 < t.size() && t.get(j + 1).is("="))
                    && !(i > 0 && (t.get(i - 1).is("=") || t.get(i - 1).is("!") || t.get(i - 1).is("<") || t.get(i - 1).is(">")))) {
                // a declaration ("<type> name = ...") or a plain assignment; the right side up to ';' or ',' at depth 0
                boolean decl = i > 0 && t.get(i - 1).kind() == T.IDENT && !t.get(i - 1).is("return");
                int e = j + 1, d = 0;
                while (e < t.size()) {
                    Tok x = t.get(e);
                    if (x.is("(") || x.is("[")) d++;
                    else if (x.is(")") || x.is("]")) {
                        if (--d < 0) break;
                    } else if ((x.is(";") || x.is(",")) && d == 0) break;
                    e++;
                }
                if (decl) {
                    cand.add(nm);
                    inits.add(new int[]{i, j + 1, e});
                } else {
                    bad.add(nm);
                }
            }
        }
        Set<String> lit = new HashSet<>();
        for (boolean grew = true; grew; ) { // names initialised from other literal names: a few rounds
            grew = false;
            for (String nm : cand) {
                if (bad.contains(nm) || lit.contains(nm))
                    continue;
                boolean all = true;
                for (int[] in : inits)
                    if (t.get(in[0]).is(nm) && !literalExpr(t, in[1], in[2], lit)) {
                        all = false;
                        break;
                    }
                if (all) {
                    lit.add(nm);
                    grew = true;
                }
            }
        }
        return lit;
    }

    /** tokens [a, b) are numbers, + - * / ( ) and literal names (a type constructor around them is not accepted) */
    static boolean literalExpr(List<Tok> t, int a, int b, Set<String> lit) {
        if (a >= b) return false;
        for (int x = a; x < b; x++) {
            Tok k = t.get(x);
            if (k.kind() == T.NUMBER || k.is("+") || k.is("-") || k.is("*") || k.is("/") || k.is("(") || k.is(")"))
                continue;
            if (k.kind() == T.IDENT && lit.contains(k.text()))
                continue;
            return false;
        }
        return true;
    }

    /**
     * for ([type] i = LITEXPR; i CMP LITEXPR | x.length(); i++ | ++i | i-- | --i | i += LITEXPR | i -= LITEXPR): a
     * compile-time trip count (LITEXPR: numbers, operators and {@link #literalNames})
     */
    static boolean constantFor(List<Tok> t, int a, int s1, int s2, int close, Set<String> lit) {
        int eq = -1;
        for (int x = a; x < s1; x++)
            if (t.get(x).is("=")) {
                eq = x;
                break;
            }
        if (eq < a + 1 || t.get(eq - 1).kind() != T.IDENT || !literalExpr(t, eq + 1, s1, lit)) return false;
        String var = t.get(eq - 1).text();
        for (int x = a; x < eq - 1; x++)
            if (t.get(x).kind() != T.IDENT) return false; // the type ("int", "const uint", ...)
        int j = s1 + 1;
        if (j >= s2 || !t.get(j).is(var)) return false;
        j++;
        int cmpEnd = j;
        while (cmpEnd < s2 && (t.get(cmpEnd).is("<") || t.get(cmpEnd).is(">") || t.get(cmpEnd).is("=") || t.get(cmpEnd).is("!")))
            cmpEnd++;
        if (cmpEnd == j || cmpEnd >= s2) return false;
        boolean length = cmpEnd + 5 == s2 && t.get(cmpEnd).kind() == T.IDENT && t.get(cmpEnd + 1).is(".") && t.get(cmpEnd + 2).is("length")
                && t.get(cmpEnd + 3).is("(") && t.get(cmpEnd + 4).is(")"); // an array's .length(): a constant
        if (!length && !literalExpr(t, cmpEnd, s2, lit)) return false;
        List<String> st = new ArrayList<>();
        for (int x = s2 + 1; x < close; x++) st.add(t.get(x).text());
        String step = String.join(" ", st);
        if (step.equals(var + " + +") || step.equals("+ + " + var) || step.equals(var + " - -") || step.equals("- - " + var))
            return true;
        return st.size() >= 4 && st.get(0).equals(var) && (st.get(1).equals("+") || st.get(1).equals("-")) && st.get(2).equals("=")
                && literalExpr(t, s2 + 4, close, lit);
    }
}
