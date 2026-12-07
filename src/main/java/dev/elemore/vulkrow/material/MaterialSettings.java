package dev.elemore.vulkrow.material;

import java.util.Map;

/**
 * material switches. Properties (no config UI yet): {@code vulkrow.material.generatedNormals} (default true),
 * {@code vulkrow.material.normalStrength} (0.1 to 4, default 1), {@code vulkrow.material.pbrFormat} (auto | labpbr | oldpbr),
 * {@code vulkrow.material.heuristics} (default true), {@code vulkrow.material.planes} (default true: build the {@code _s}/{@code _n}
 * atlas planes; false builds only the table and the id map).
 */
public record MaterialSettings(boolean generatedNormals, float normalStrength, PbrFormat format, boolean heuristics, boolean planes) {

    public static final MaterialSettings DEFAULTS = new MaterialSettings(true, 1f, PbrFormat.AUTO, true, true);

    public static MaterialSettings from(Map<?, ?> p) {
        return new MaterialSettings(bool(p, "vulkrow.material.generatedNormals", true), flt(p, "vulkrow.material.normalStrength", 1f),
                PbrFormat.parse(str(p, "vulkrow.material.pbrFormat")), bool(p, "vulkrow.material.heuristics", true), bool(p, "vulkrow.material.planes", true));
    }

    public static MaterialSettings fromSystemProperties() {
        return from(System.getProperties());
    }

    private static String str(Map<?, ?> p, String k) {
        Object v = p.get(k);
        return v == null ? null : String.valueOf(v);
    }

    private static boolean bool(Map<?, ?> p, String k, boolean d) {
        String s = str(p, k);
        return s == null ? d : !(s.equalsIgnoreCase("false") || s.equals("0") || s.equalsIgnoreCase("off"));
    }

    private static float flt(Map<?, ?> p, String k, float d) {
        String s = str(p, k);
        if (s == null) return d;
        try {
            float v = Float.parseFloat(s);
            return Float.isNaN(v) ? d : Math.max(0.1f, Math.min(4f, v));
        } catch (NumberFormatException e) {
            return d;
        }
    }
}
