package dev.elemore.iroh.material;

/**
 * NR-4: normals for packs without {@code _n}: a height field from the albedo luminance, differenced over the sprite
 * (wrapping at its edges, sprites tile), written as LabPBR {@code _n} texels (AO 255, height 0 so nothing parallaxes
 * generated detail). Deterministic, no allocation beyond the output array.
 * <p>
 * Convention: LabPBR +Y points up the texture, so with image rows going down the slope toward a brighter neighbour above
 * tilts the normal down: {@code n = normalize(-dh/dx, +dh/dy_image, 1/k)}. Transparent texels take their neighbours'
 * luminance weight of 0, so cutout edges do not raise a ridge.
 */
public final class GeneratedNormals {
    private GeneratedNormals() {}

    /** Slope gain at strength 1: a full black-to-white step across one texel tilts the normal about 56 degrees. */
    public static final float GAIN = 1.5f;

    static float lum(int argb) {
        int a = argb >>> 24;
        if (a < 8) return Float.NaN;
        // Rec.709 weights on the stored (sRGB-coded) values: a perceptual height, not a radiometric one
        return (0.2126f * (argb >> 16 & 255) + 0.7152f * (argb >> 8 & 255) + 0.0722f * (argb & 255)) / 255f;
    }

    /**
     * @param albedo ARGB texels of one sprite, row-major, {@code w * h}
     * @param out    {@code w * h} {@code _n} texels, filled
     */
    public static void generate(int[] albedo, int off, int w, int h, float strength, int[] out, int outOff) {
        float k = GAIN * strength;
        for (int y = 0; y < h; y++) {
            int ym = (y + h - 1) % h, yp = (y + 1) % h;
            for (int x = 0; x < w; x++) {
                int xm = (x + w - 1) % w, xp = (x + 1) % w;
                float c = lum(albedo[off + y * w + x]);
                if (Float.isNaN(c)) { out[outOff + y * w + x] = LabPbr.FLAT_NORMAL; continue; }
                float l = nz(lum(albedo[off + y * w + xm]), c), r = nz(lum(albedo[off + y * w + xp]), c);
                float u = nz(lum(albedo[off + ym * w + x]), c), d = nz(lum(albedo[off + yp * w + x]), c);
                float nx = -(r - l) * 0.5f * k * 2f, ny = (d - u) * 0.5f * k * 2f;
                float inv = (float) (1.0 / Math.sqrt(nx * nx + ny * ny + 1f));
                out[outOff + y * w + x] = LabPbr.encodeNormal(nx * inv, ny * inv, 255, 0);
            }
        }
    }

    private static float nz(float v, float fallback) {
        return Float.isNaN(v) ? fallback : v;
    }
}
