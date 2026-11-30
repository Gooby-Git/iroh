package dev.elemore.iroh.tier;

import java.util.Locale;

/**
 * The ONE user-facing render setting {@code renderTier} (DECISIONS "Rendering tiers: SEVEN levels"; docs/RT-TIERS.md).
 * Minecraft-free and RT-free on purpose: the RT classes and the game read this enum, never the other way round.
 * <p>
 * {@link #implemented}: whether the ladder rung that builds this tier has landed. A tier that is not implemented is
 * listed as "in development" and can only be picked with {@code -Diroh.dev=true} ({@link TierGate}). Each rung card
 * flips the one boolean of its tier below; nothing else changes.
 */
public enum RenderTier {
    /** plain Iroh raster, no shader effects */
    OFF(true, false),
    /** the Iris-compatible shader pack path (Navidson or the user's pack) */
    GLSL(true, false),
    /** Iroh's own Vulkan deferred shader, no ray tracing (NR-1..NR-5); any Vulkan 1.2 GPU */
    NO_RT(true, false), // NR-1: deferred base landed (G-buffer, look passes); NR-2..5 add shadows, AO/SSR, materials, fog
    /** RT sun/moon shadows + RTAO (LOW-1/2) */
    LOW(false, true),
    /** + roughness-gated RT reflections (MED-1) */
    MEDIUM(false, true),
    /** + ReSTIR DI, 1-bounce GI, soft sun (HIGH-1) */
    HIGH(false, true),
    /** full path tracing (CRAZY-1) */
    CRAZY(false, true);

    /** The rung landed: flip this (the constructor's first argument) in the rung's card. */
    public final boolean implemented;
    /** Needs ray query + acceleration structures. */
    public final boolean needsRayQuery;

    RenderTier(boolean implemented, boolean needsRayQuery) {
        this.implemented = implemented;
        this.needsRayQuery = needsRayQuery;
    }

    /** Iroh's own ray tracer runs (LOW..CRAZY). */
    public boolean rt() {
        return needsRayQuery;
    }

    /** NO_RT..CRAZY: Iroh's own render path (its Advanced Options); OFF/GLSL use the shader pack screen. */
    public boolean ownShader() {
        return this.ordinal() >= NO_RT.ordinal();
    }

    /** The options button for this tier: "Shader Settings" on OFF/GLSL, "Advanced Options" on NO_RT..CRAZY. */
    public boolean advancedOptionsButton() {
        return ownShader();
    }

    /** Lang key of the context button: "Shader Settings" (OFF/GLSL) or "Advanced Options" (NO_RT..CRAZY). */
    public String buttonKey() {
        return advancedOptionsButton() ? "iroh.shaders.advancedOptions" : "iroh.shaders.shaderSettings";
    }

    /** Resource-bundle key of the tier's name: {@code iroh.options.renderTier.<lower>}. */
    public String labelKey() {
        return "iroh.options.renderTier." + name().toLowerCase(Locale.ROOT);
    }

    /** Parse a stored / typed value: any case, '-' or ' ' as '_' ("No-RT", "no rt"); null when unknown. */
    public static RenderTier parse(String s) {
        if (s == null) return null;
        String k = s.trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        if (k.equals("NORT")) k = "NO_RT";
        for (RenderTier t : values()) if (t.name().equals(k)) return t;
        return null;
    }
}
