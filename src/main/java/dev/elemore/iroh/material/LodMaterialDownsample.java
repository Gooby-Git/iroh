package dev.elemore.iroh.material;

/**
 * NR-4 helper for the LOD builder (lod/** calls it; it stays untouched): average a block of source texels into one coarser
 * texel the way light would see it.
 * <ul>
 *   <li>Albedo: averaged in LINEAR light (sRGB decoded, mean, re-encoded), alpha-weighted so cutouts do not darken.</li>
 *   <li>Roughness: the GGX alpha is inflated by the spread of the normals ({@code alpha'^2 = alpha_mean^2 + variance}, with
 *       {@code variance = (1 - l) / l} halved and clamped to 1, where l = length of the mean normal), so a bumpy surface
 *       that is averaged flat still scatters light wide (Toksvig / LEAN idea, own formulation).</li>
 *   <li>Emission: the emitted FLUX is preserved: mean(emission x luminance) is divided by the mean luminance, so a coarse texel
 *       containing one lit texel in four emits a quarter of the radiance, not the full radiance of the one nor zero.
 *       The flux is also reported unclamped ({@link Out#emissionFlux}) for the HDR path.</li>
 *   <li>F0 / SSS / AO: plain means. Metal: the majority.</li>
 * </ul>
 * Usage: {@code reset(); add(...) per source texel; resolve(out)}. No allocation.
 */
public final class LodMaterialDownsample {
    private static final float[] SRGB_TO_LINEAR = new float[256];
    static {
        for (int i = 0; i < 256; i++) {
            float c = i / 255f;
            SRGB_TO_LINEAR[i] = c <= 0.04045f ? c / 12.92f : (float) Math.pow((c + 0.055f) / 1.055f, 2.4f);
        }
    }

    public static final class Out {
        public int albedoArgb, specTexel, normalTexel;
        /** mean emitted radiance in albedo-luminance units, not clamped to 1 */
        public float emissionFlux;
    }

    private double lr, lg, lb, aSum, nx, ny, nz, alphaGgx, f0, sss, ao, flux, lumSum, metal, smooth;
    private int n;
    private final LabPbr.Specular spec = new LabPbr.Specular();
    private final LabPbr.Normal nrm = new LabPbr.Normal();

    public void reset() {
        lr = lg = lb = aSum = nx = ny = nz = alphaGgx = f0 = sss = ao = flux = lumSum = metal = smooth = 0;
        n = 0;
    }

    public int count() {
        return n;
    }

    public void add(int albedoArgb, int specTexel, int normalTexel) {
        float a = (albedoArgb >>> 24) / 255f;
        float r = SRGB_TO_LINEAR[albedoArgb >> 16 & 255], g = SRGB_TO_LINEAR[albedoArgb >> 8 & 255], b = SRGB_TO_LINEAR[albedoArgb & 255];
        LabPbr.decodeSpec(specTexel, r, g, b, spec);
        LabPbr.decodeNormal(normalTexel, nrm);
        lr += r * a; lg += g * a; lb += b * a; aSum += a;
        nx += nrm.x; ny += nrm.y; nz += nrm.z; ao += nrm.ao;
        alphaGgx += spec.alpha; smooth += spec.smoothness; f0 += spec.f0g; sss += spec.sss; metal += spec.metalness;
        float lum = 0.2126f * r + 0.7152f * g + 0.0722f * b;
        flux += spec.emission * lum * a; lumSum += lum * a;
        n++;
    }

    public void resolve(Out o) {
        if (n == 0) { o.albedoArgb = 0; o.specTexel = LabPbr.encodeSpec(0, 10, 0, 255); o.normalTexel = LabPbr.FLAT_NORMAL; o.emissionFlux = 0; return; }
        double inv = 1.0 / n;
        double aw = aSum > 1e-9 ? 1.0 / aSum : 0;
        o.albedoArgb = encodeLinear(lr * aw, lg * aw, lb * aw, aSum * inv);
        double mx = nx * inv, my = ny * inv, mz = nz * inv;
        double l = Math.sqrt(mx * mx + my * my + mz * mz);
        double meanAlpha = alphaGgx * inv;
        double var = l > 1e-4 ? Math.min(1.0, 0.5 * (1.0 - l) / l) : 1.0;
        double alpha = Math.min(1.0, Math.sqrt(meanAlpha * meanAlpha + var));
        int smoothness = (int) Math.round((1.0 - Math.sqrt(alpha)) * 255.0);
        boolean isMetal = metal * inv >= 0.5;
        int green = isMetal ? 255 : (int) Math.round(Math.min(229.0, f0 * inv * 255.0));
        int blue = sss > 1e-6 ? LabPbr.sssByte((float) (sss * inv)) : 0;
        o.emissionFlux = lumSum > 1e-9 ? (float) (flux / lumSum) : 0f;
        o.specTexel = LabPbr.encodeSpec(smoothness, green, blue, LabPbr.emissionByte(o.emissionFlux));
        double s = l > 1e-4 ? 1.0 / l : 0;
        o.normalTexel = LabPbr.encodeNormal((float) (mx * s), (float) (my * s), (int) Math.round(ao * inv * 255.0), 0);
    }

    private static int encodeLinear(double r, double g, double b, double a) {
        return (int) Math.round(a * 255.0) << 24 | enc(r) << 16 | enc(g) << 8 | enc(b);
    }

    private static int enc(double c) {
        c = Math.max(0.0, Math.min(1.0, c));
        double s = c <= 0.0031308 ? c * 12.92 : 1.055 * Math.pow(c, 1.0 / 2.4) - 0.055;
        return (int) Math.round(s * 255.0);
    }
}
