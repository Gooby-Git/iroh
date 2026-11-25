package dev.elemore.iroh.config;

/**
 * The one user-facing rendering quality setting (owner, DECISIONS "Rendering quality modes", 2026-11-25): Off = plain
 * Iroh raster, GLSL = the Iris-compatible shader pack path, Low / Medium / High = Iroh's own ray tracing. The shader
 * settings button on the Iroh page follows it: Off / GLSL show the shader pack list, the ray traced levels show the
 * advanced ray tracing options.
 */
public enum RenderingLevel {
    OFF, GLSL, LOW, MEDIUM, HIGH;

    /** true for the levels Iroh's own ray tracer draws */
    public boolean rayTraced() {
        return this == LOW || this == MEDIUM || this == HIGH;
    }

    /** the context button's target: shader pack menu (true) or ray tracing advanced options (false) */
    public boolean shaderPackMenu() {
        return !rayTraced();
    }

    public static RenderingLevel parse(String s) {
        try {
            return s == null ? OFF : valueOf(s.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return OFF;
        }
    }
}
