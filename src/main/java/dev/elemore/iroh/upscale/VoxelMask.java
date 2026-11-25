package dev.elemore.iroh.upscale;

/**
 * FSR-Q7: the Voxel-Aware reactive / transparency-and-composition mask. Class by WHICH draw phase wrote the pixel's
 * depth, read from three depth snapshots the renderer already takes or now takes once more:
 * <pre>
 *   opaque copy (AFTER_ENTITIES)  od      terrain solid / cutout, entities, block entities (+ lava, fire: solid layer)
 *   phase copy  (AFTER_TRANSLUCENT) ph    + translucent terrain (water, stained glass, ice), tripwire, particles
 *   scene depth (before the hand)  sd     + clouds, weather
 * </pre>
 * band A  sd == ph &lt; od   translucent terrain, tripwire, particles: reactive = min(maxA, scaleA * colourDiff), T&amp;C tcA
 * band B  sd &lt; ph &lt; od  clouds, weather:                        reactive = min(maxB, scaleB * colourDiff), T&amp;C tcB
 * other   sd == od         a draw after the copy that wrote no depth (outline, GUI-in-world): reactive = scaleOther * diff
 * sprite  sd == od, opaque colour alpha byte == {@link #SPRITE_ALPHA}: an animated atlas sprite drawn by the voxel terrain
 *         variant (FSR-Q7b, knowledge/fsr.md G.10: lava, fire, magma, sea lantern, prismarine ...):
 *         reactive = max(other, spriteReactive), T&amp;C spriteTc
 * Without the phase copy every pixel in front of the opaque depth is band A. This class is the CPU twin of
 * {@code temporal/velocity.comp} (F_VOXEL, F_SPRITE): the harness (FsrMetrics) uses it to build masks. Foliage in the terrain
 * pass has no class (G.9: the mip clamp handles it).
 */
public final class VoxelMask {
    private VoxelMask() {}

    public enum Cls { OTHER, BAND_A, BAND_B, SPRITE }

    /** FSR-Q7b: the alpha byte the voxel terrain variant writes for an animated-sprite fragment (a natural 1 becomes 2) */
    public static final int SPRITE_ALPHA = 1;

    /** The class values; DEFAULT is the data-picked set (knowledge/fsr.md G.9, sprite values G.10). */
    public record Params(float scaleA, float maxA, float tcA, float scaleB, float maxB, float tcB, float scaleOther,
                         float spriteReactive, float spriteTc) {
        public static final Params DEFAULT = new Params(2f, 0.9f, 0.8f, 8f, 0.9f, 0f, 2f, 0f, 0.8f);

        /** the pre-Q7b seven values, sprite values of DEFAULT */
        public Params(float scaleA, float maxA, float tcA, float scaleB, float maxB, float tcB, float scaleOther) {
            this(scaleA, maxA, tcA, scaleB, maxB, tcB, scaleOther, 0f, 0.8f);
        }
    }

    /** the opaque copy's alpha (0..1) carries the sprite marker */
    public static boolean marked(float opaqueAlpha) {
        return Math.abs(opaqueAlpha * 255f - SPRITE_ALPHA) < 0.5f;
    }

    /** FSR-Q7b: the alpha a voxel-variant terrain fragment writes (twin of terrain.fsh IROH_VOXEL_SPRITES) */
    public static float terrainAlpha(float alpha, boolean sprite) {
        if (sprite)
            return SPRITE_ALPHA / 255f;
        return Math.abs(alpha * 255f - SPRITE_ALPHA) <= 0.501f ? (SPRITE_ALPHA + 1) / 255f : alpha;   // a tie at 0.5 / 1.5 may round to 1
    }

    /** depths are 0..1 standard Z (smaller = nearer); ph NaN = no phase copy */
    public static Cls classify(float od, float ph, float sd) {
        return classify(od, ph, sd, false);
    }

    /** sprite = the opaque copy carries the marker ({@link #marked}) and the frame was drawn by the voxel terrain variant */
    public static Cls classify(float od, float ph, float sd, boolean sprite) {
        boolean front = sd < od - 1e-7f;
        if (!front)
            return sprite && sd < 0.999999f ? Cls.SPRITE : Cls.OTHER;
        if (!Float.isNaN(ph) && sd < ph - 1e-7f)
            return Cls.BAND_B;
        return Cls.BAND_A;
    }

    public static float reactive(Params p, Cls c, float diff) {
        return switch (c) {
            case BAND_A -> Math.min(p.maxA(), p.scaleA() * diff);
            case BAND_B -> Math.min(p.maxB(), p.scaleB() * diff);
            case OTHER -> Math.min(0.9f, p.scaleOther() * diff);
            case SPRITE -> Math.max(Math.min(0.9f, p.scaleOther() * diff), p.spriteReactive());
        };
    }

    public static float tc(Params p, Cls c) {
        return switch (c) {
            case BAND_A -> p.tcA();
            case BAND_B -> p.tcB();
            case OTHER -> 0f;
            case SPRITE -> p.spriteTc();
        };
    }
}
