package dev.elemore.iroh.material;

import java.util.Map;

/**
 * NR-4: material switches. Properties (config UI is another card): {@code iroh.material.generatedNormals} (default true),
 * {@code iroh.material.normalStrength} (0.1 to 4, default 1), {@code iroh.material.pbrFormat} (auto | labpbr | oldpbr),
 * {@code iroh.material.heuristics} (default true), {@code iroh.material.planes} (default true: build the {@code _s}/{@code _n}
 * atlas planes; false builds only the table and the id map).
 */
public record MaterialSettings(boolean generatedNormals, float normalStrength, PbrFormat format, boolean heuristics, boolean planes) {

    public static final MaterialSettings DEFAULTS = new MaterialSettings(true, 1f, PbrFormat.AUTO, true, true);

    public static MaterialSettings from(Map<?, ?> p) {
        return new MaterialSettings(bool(p, "iroh.material.generatedNormals", true), flt(p, "iroh.material.normalStrength", 1f),
                PbrFormat.parse(str(p, "iroh.material.pbrFormat")), bool(p, "iroh.material.heuristics", true), bool(p, "iroh.material.planes", true));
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
