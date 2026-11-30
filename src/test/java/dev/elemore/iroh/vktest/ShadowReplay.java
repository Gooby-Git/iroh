package dev.elemore.iroh.vktest;

import dev.elemore.iroh.api.*;
import dev.elemore.iroh.deferred.GBufferLayout;
import dev.elemore.iroh.deferred.ShadowMath;
import dev.elemore.iroh.deferred.ShadowPass;
import dev.elemore.iroh.deferred.ShadowRaster;
import dev.elemore.iroh.deferred.ShadowSettings;
import dev.elemore.iroh.gpu.DepthFormats;
import dev.elemore.iroh.gpu.GpuCore;
import dev.elemore.iroh.gpu.HeadlessGpuDevice;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.lwjgl.vulkan.VK10.*;

/**
 * NR-2 acceptance, offline: {@code ./gradlew shadowReplay}; last line "# shadow PASS|FAIL n/n".
 * <p>
 * lavapipe + validation (core + sync), api 4 on HeadlessGpuDevice, the PRODUCTION ShadowPass / ShadowRaster / ShadowMath
 * and shaders (shadow_terrain.vert, shadow_cutout.frag, shadow_entity.vert, shadow_apply.frag). Scene: a floor of 8x8
 * section tiles 10 blocks under the camera (G-buffer stand-in: valid, normal up, sky 15), a floating 3x3 slab (one area,
 * six faces as indirect commands), a cutout quad whose atlas is transparent on its left half, an entity box (float
 * vertices, entity pipeline, near cascades only) and a screen rectangle "entity" nearer than the floor (multiply path).
 * Per main depth format (D32F, D24S8) and shadow format (every one the device offers, D32F / X8_D24 / D16), MEDIUM and
 * HIGH (PCSS): CPU ray tests toward the light classify each pixel (full shadow / lit / edge); full-shadow floor pixels must
 * lose exactly albedo x k x (L(0,15) - L(0,0)), lit pixels stay byte-identical (no acne), the cutout casts only from its
 * opaque half, covered pixels are multiplied, strength 0 leaves the picture byte-identical, direct draws == indirect,
 * and the validation layer reports 0 errors. Prints "# shadow-format <fmt>" = DepthFormats.pickShadow on this device.
 */
public final class ShadowReplay {
    static int pass, fail;
    static final int W = 160, H = 120;
    static final String OWNER = "shadowreplay";

    static void check(String what, boolean ok) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        if (ok) pass++; else fail++;
    }

    // scene, camera-relative unless noted
    static final double[] CAM = {100.25, 74.0, 50.75};
    static final float FLOOR = -10f;
    static final float[] ALBEDO = {0.6f, 0.5f, 0.4f};
    static final double TIME = 30.0 / 360.0; // sun 30 degrees from the zenith toward -X
    static final float K = ShadowSettings.SUN_SHARE;
    /** slab, cutout plane and entity box (min / max) */
    static final float[] SLAB = {-1.5f, FLOOR + 3f, -7.3f, 1.5f, FLOOR + 3.5f, -4.3f};
    static final float[] CUT = {-6f, FLOOR + 2f, -7.3f, -3f, FLOOR + 2f, -4.3f}; // opaque for x > -4.5 only
    static final float[] ENT = {-1.0f, FLOOR, -2.5f, 0.0f, FLOOR + 1.8f, -1.5f};
    /** screen rectangle drawn nearer than the floor after the terrain (pixels) */
    static final int RX0 = 95, RY0 = 30, RX1 = 130, RY1 = 70;

    static final String VS_FULL = """
            #version 450
            void main() { vec2 p = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2); gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0); }
            """;
    /** fixture: the floor (or, mode 1, the nearer rectangle) as the forward pass would leave colour and depth */
    static final String FS_FIXTURE = """
            #version 450
            layout(std430, set = 0, binding = 0) readonly buffer F { mat4 inv; mat4 vp; vec4 a; vec4 color; vec4 rect; } f;
            layout(location = 0) out vec4 o;
            void main() {
                vec2 ndc = gl_FragCoord.xy * vec2(1.0 / %d.0, 1.0 / %d.0) * 2.0 - 1.0;
                if (f.a.w > 0.5 && (gl_FragCoord.x < f.rect.x || gl_FragCoord.x > f.rect.z || gl_FragCoord.y < f.rect.y || gl_FragCoord.y > f.rect.w)) discard;
                vec4 p0 = f.inv * vec4(ndc, 0.0, 1.0), p1 = f.inv * vec4(ndc, 1.0, 1.0);
                vec3 a = p0.xyz / p0.w, b = p1.xyz / p1.w;
                float t = (f.a.x - a.y) / (b.y - a.y);
                vec3 hit = mix(a, b, t) * (f.a.w > 0.5 ? 0.97 : 1.0);
                vec4 c = f.vp * vec4(hit, 1.0);
                gl_FragDepth = c.z / c.w;
                o = f.color;
            }
            """.formatted(W, H);

    public static void main(String[] args) {
        int[] mains = {VK_FORMAT_D32_SFLOAT, VK_FORMAT_D24_UNORM_S8_UINT};
        HeadlessGpuDevice probe = new HeadlessGpuDevice(1L << 28, false);
        int pick = DepthFormats.pickShadow(probe::supportsDepthTarget);
        boolean[] sup = new boolean[DepthFormats.SHADOW_ORDER.length];
        for (int i = 0; i < sup.length; i++) sup[i] = probe.supportsDepthTarget(DepthFormats.SHADOW_ORDER[i]);
        boolean d24 = probe.supportsDepthTarget(VK_FORMAT_D24_UNORM_S8_UINT);
        probe.close();
        System.out.println("# shadow-format " + (pick == 0 ? "none" : DepthFormats.name(pick)));
        check("a shadow format exists on this device (" + DepthFormats.name(pick) + ")", pick != 0);
        for (int mi = 0; mi < mains.length; mi++) {
            if (mains[mi] == VK_FORMAT_D24_UNORM_S8_UINT && !d24) {
                System.out.println("skip main depth D24S8: not offered");
                continue;
            }
            for (int si = 0; si < sup.length; si++) {
                if (!sup[si]) continue;
                int sf = DepthFormats.SHADOW_ORDER[si];
                // the full matrix on the picked format; the fallbacks with MEDIUM on the first main format
                boolean full = sf == pick;
                if (!full && mi > 0) continue;
                run(mains[mi], sf, ShadowSettings.Quality.MEDIUM, full);
                if (full && mi == 0) run(mains[mi], sf, ShadowSettings.Quality.HIGH, false);
            }
        }
        System.out.println("# shadow " + (fail == 0 ? "PASS" : "FAIL") + " " + pass + "/" + (pass + fail));
        if (fail != 0) System.exit(1);
    }

    // ------------------------------------------------------------------------------------------------ CPU reference

    static double[] lightDir() {
        double[] l = new double[3];
        ShadowMath.lightDir(TIME, ShadowMath.SUN_STEP_DEG, l);
        return l;
    }

    /** ray from p toward the light: hits box b? (slab test) */
    static boolean hitsBox(double[] p, double[] l, float[] b) {
        double t0 = 1e-4, t1 = 1e4;
        for (int i = 0; i < 3; i++) {
            if (Math.abs(l[i]) < 1e-12) {
                if (p[i] < b[i] || p[i] > b[i + 3]) return false;
                continue;
            }
            double a = (b[i] - p[i]) / l[i], c = (b[i + 3] - p[i]) / l[i];
            t0 = Math.max(t0, Math.min(a, c));
            t1 = Math.min(t1, Math.max(a, c));
        }
        return t0 <= t1;
    }

    /** ray toward the light crosses the cutout plane's opaque half? */
    static boolean hitsCut(double[] p, double[] l) {
        if (Math.abs(l[1]) < 1e-9) return false;
        double t = (CUT[1] - p[1]) / l[1];
        if (t <= 0) return false;
        double x = p[0] + l[0] * t, z = p[2] + l[2] * t;
        return x >= -4.5 && x <= CUT[3] && z >= CUT[2] && z <= CUT[5];
    }

    static boolean shadowed(double[] p, double[] l, boolean entityCasts) {
        return hitsBox(p, l, SLAB) || hitsCut(p, l) || (entityCasts && hitsBox(p, l, ENT));
    }

    /** -1 edge (skip), 0 lit, 1 full shadow, over a +-margin cross on the floor */
    static int classify(double[] p, double[] l, double margin, boolean entityCasts) {
        int s = 0, n = 0;
        for (double[] o : new double[][]{{0, 0}, {margin, 0}, {-margin, 0}, {0, margin}, {0, -margin}, {margin, margin}, {-margin, -margin}}) {
            n++;
            if (shadowed(new double[]{p[0] + o[0], p[1], p[2] + o[1]}, l, entityCasts)) s++;
        }
        return s == 0 ? 0 : s == n ? 1 : -1;
    }

    /** the lightmap stand-in (16 x 16, row = sky level, column = block level), RGBA8 bytes */
    static int[][][] lightmap() {
        int[][][] t = new int[16][16][3];
        for (int s = 0; s < 16; s++)
            for (int b = 0; b < 16; b++) {
                double sk = Math.pow(s / 15.0, 1.3) * 0.85, bl = Math.pow(b / 15.0, 1.6) * 0.7;
                t[s][b][0] = (int) Math.round(255 * Math.min(1, 0.05 + sk * 0.95 + bl));
                t[s][b][1] = (int) Math.round(255 * Math.min(1, 0.05 + sk * 0.97 + bl * 0.8));
                t[s][b][2] = (int) Math.round(255 * Math.min(1, 0.06 + sk + bl * 0.5));
            }
        return t;
    }

    // ------------------------------------------------------------------------------------------------ geometry

    static void vtx(ByteBuffer b, float x, float y, float z, float u, float v) {
        b.putShort((short) Math.round(x * 2048f)).putShort((short) Math.round(y * 2048f)).putShort((short) Math.round(z * 2048f)).putShort((short) (15 << 12));
        b.putShort((short) Math.round(u * 32767f)).putShort((short) Math.round(v * 32767f)).putInt(0xFFFFFFFF);
    }

    /** a quad of the compressed vertex, corners local to its origin */
    static void quad(ByteBuffer b, float[][] c, float[][] uv) {
        for (int i = 0; i < 4; i++) vtx(b, c[i][0], c[i][1], c[i][2], uv[i][0], uv[i][1]);
    }

    static final float[][] UV_ALL = {{0, 0}, {0, 1}, {1, 1}, {1, 0}};

    /** the six faces of a box, local to its min corner */
    static float[][][] boxFaces(float sx, float sy, float sz) {
        return new float[][][]{
                {{0, sy, 0}, {0, sy, sz}, {sx, sy, sz}, {sx, sy, 0}}, {{0, 0, 0}, {sx, 0, 0}, {sx, 0, sz}, {0, 0, sz}},
                {{0, 0, 0}, {0, sy, 0}, {sx, sy, 0}, {sx, 0, 0}}, {{0, 0, sz}, {sx, 0, sz}, {sx, sy, sz}, {0, sy, sz}},
                {{0, 0, 0}, {0, 0, sz}, {0, sy, sz}, {0, sy, 0}}, {{sx, 0, 0}, {sx, sy, 0}, {sx, sy, sz}, {sx, 0, sz}}};
    }

    static final int TILES_X0 = -6, TILES_X1 = 6, TILES_Z0 = -6, TILES_Z1 = 3, TILE = 8;

    // ------------------------------------------------------------------------------------------------ one run

    static void run(int mainDepth, int shadowFormat, ShadowSettings.Quality q, boolean variants) {
        String tag = "[main " + DepthFormats.name(mainDepth) + ", shadow " + DepthFormats.name(shadowFormat) + ", " + q + "]";
        HeadlessGpuDevice dev = new HeadlessGpuDevice(1L << 30, false);
        GpuCore core = GpuCore.install(dev);
        core.resize(W, H);
        Object md = null;
        try {
            RenderTargetHandle mc = IrohTargets.create(OWNER, "main colour", IrohTargets.Format.RGBA8, W, H);
            md = dev.createImage("main depth " + DepthFormats.name(mainDepth), W, H, mainDepth, true);
            dev.setMainStandIn(core.nativeImage(mc), md);

            // camera: 60 degrees down toward -z
            double[] fwd = {0, -Math.sin(Math.toRadians(60)), -Math.cos(Math.toRadians(60))};
            Matrix4f view = new Matrix4f().lookAt(0, 0, 0, (float) fwd[0], (float) fwd[1], (float) fwd[2], 0, 1, 0);
            Matrix4f proj = new Matrix4f().setPerspective((float) Math.toRadians(70), (float) W / H, 0.05f, 512f, true);
            Matrix4f vp = new Matrix4f(proj).mul(view), inv = new Matrix4f(vp).invert();
            double tanY = 1.0 / proj.m11(), tanX = 1.0 / proj.m00();
            double[] l = lightDir();

            // lightmap, G-buffer stand-ins
            int[][][] lm = lightmap();
            ByteBuffer lmb = MemoryUtil.memAlloc(16 * 16 * 4);
            for (int s = 0; s < 16; s++)
                for (int b = 0; b < 16; b++) lmb.put((byte) lm[s][b][0]).put((byte) lm[s][b][1]).put((byte) lm[s][b][2]).put((byte) 255);
            lmb.flip();
            GpuTexture lmTex = IrohTextures.create(OWNER, "lightmap", 16, 16, 1, lmb, true);
            core.standIn(GpuCore.LIGHTMAP, lmTex);
            RenderTargetHandle gb = IrohTargets.create(OWNER, "gbuffer", IrohTargets.Format.RGBA32UI, W, H);
            int[] texel = GBufferLayout.packOpaque(new float[]{0, 1, 0}, new float[]{0, 1, 0}, ALBEDO, 0.8f, 0f, 1f, 0,
                    GBufferLayout.F_VALID | GBufferLayout.F_AXIS, 0);
            ByteBuffer gbb = MemoryUtil.memAlloc(W * H * 16).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < W * H; i++) for (int w : texel) gbb.putInt(w);
            gbb.flip();
            RenderTargetHandle atlas = IrohTargets.create(OWNER, "atlas", IrohTargets.Format.RGBA8, 16, 16);
            ByteBuffer ab = MemoryUtil.memAlloc(16 * 16 * 4);
            for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) ab.putInt(x < 8 ? 0x00FFFFFF : 0xFFFFFFFF);
            ab.flip();
            IrohTargets.runOutsideMainPass(() -> {
                IrohTargets.upload(gb, gbb);
                IrohTargets.upload(atlas, ab);
            });
            core.standIn("iroh:gbuffer", gb);

            // forward colour of the floor: albedo x L(0, 15) (the lightmap lookup of shadow_apply.frag: 50/50 rows 14, 15)
            double[] L = new double[3], L0 = new double[3];
            for (int ch = 0; ch < 3; ch++) {
                L[ch] = 0.5 * (lm[14][0][ch] + lm[15][0][ch]) / 255.0;
                L0[ch] = lm[0][0][ch] / 255.0;
            }
            int floorRgba = rgba(ALBEDO[0] * L[0], ALBEDO[1] * L[1], ALBEDO[2] * L[2]);
            int entRgba = rgba(0.8, 0.2, 0.2);

            ShadowPass sp = new ShadowPass(core, q, shadowFormat, false);
            sp.fitCascades(CAM, fwd, tanX, tanY, 1.0, 32, 96, l);

            // casters: vertex + index + indirect buffers (raw handles, as the game's area buffers)
            int floorQuads = (TILES_X1 - TILES_X0) * (TILES_Z1 - TILES_Z0);
            ByteBuffer vb = MemoryUtil.memAlloc((floorQuads + 6 + 1) * 64).order(ByteOrder.LITTLE_ENDIAN);
            for (int tz = TILES_Z0; tz < TILES_Z1; tz++)
                for (int tx = TILES_X0; tx < TILES_X1; tx++)
                    quad(vb, new float[][]{{0, 0, 0}, {0, 0, TILE}, {TILE, 0, TILE}, {TILE, 0, 0}}, UV_ALL);
            int slabFirst = floorQuads;
            for (float[][] f : boxFaces(SLAB[3] - SLAB[0], SLAB[4] - SLAB[1], SLAB[5] - SLAB[2])) quad(vb, f, UV_ALL);
            int cutQuad = slabFirst + 6;
            quad(vb, new float[][]{{0, 0, 0}, {0, 0, 3}, {3, 0, 3}, {3, 0, 0}}, new float[][]{{0, 0}, {0, 1}, {1, 1}, {1, 0}});
            vb.flip();
            int quads = cutQuad + 1;
            ByteBuffer ixb = MemoryUtil.memAlloc(quads * 12).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < quads; i++) for (int k : new int[]{0, 1, 2, 2, 3, 0}) ixb.putShort((short) (i * 4 + k));
            ixb.flip();
            ByteBuffer cmd = MemoryUtil.memAlloc(6 * 20).order(ByteOrder.LITTLE_ENDIAN); // the slab: six commands, one area
            for (int f = 0; f < 6; f++) cmd.putInt(6).putInt(1).putInt(0).putInt((slabFirst + f) * 4).putInt(0);
            cmd.flip();
            ByteBuffer eb = MemoryUtil.memAlloc(24 * 20).order(ByteOrder.LITTLE_ENDIAN); // entity box: float3 + float2, camera-relative
            for (float[][] f : boxFaces(ENT[3] - ENT[0], ENT[4] - ENT[1], ENT[5] - ENT[2]))
                for (float[] c : f) eb.putFloat(c[0] + ENT[0]).putFloat(c[1] + ENT[1]).putFloat(c[2] + ENT[2]).putFloat(0.75f).putFloat(0.5f);
            eb.flip();
            ByteBuffer eix = MemoryUtil.memAlloc(36 * 2).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < 6; i++) for (int k : new int[]{0, 1, 2, 2, 3, 0}) eix.putShort((short) (i * 4 + k));
            eix.flip();
            GpuBuffer gv = IrohBuffers.create(OWNER, "vertices", vb.remaining(), IrohBuffers.VERTEX);
            GpuBuffer gi = IrohBuffers.create(OWNER, "indices", ixb.remaining(), IrohBuffers.INDEX);
            GpuBuffer gc = IrohBuffers.create(OWNER, "commands", cmd.remaining(), IrohBuffers.INDIRECT);
            GpuBuffer gev = IrohBuffers.create(OWNER, "entity vertices", eb.remaining(), IrohBuffers.VERTEX);
            GpuBuffer gei = IrohBuffers.create(OWNER, "entity indices", eix.remaining(), IrohBuffers.INDEX);
            IrohBuffers.upload(gv, 0, vb);
            IrohBuffers.upload(gi, 0, ixb);
            IrohBuffers.upload(gc, 0, cmd);
            IrohBuffers.upload(gev, 0, eb);
            IrohBuffers.upload(gei, 0, eix);
            long hostCmds = MemoryUtil.memAddress(cmd);
            long atlasView = ((dev.elemore.iroh.gpu.VkGpuDevice.VkImg) core.nativeImage(atlas)).view;

            ByteBuffer[] images = new ByteBuffer[2];
            for (int variant = 0; variant < (variants ? 2 : 1); variant++) { // 0: indirect slab, 1: the same as direct draws
                final boolean multi = variant == 0;
                // the forward pass: floor colour + depth, then the depth copy after the "terrain"
                fixture(core, inv, vp, floorRgba, false);
                IrohTargets.runOutsideMainPass(() -> IrohTargets.mainDepthCopy(sp.depth0));
                sp.writeBlock(l, K, fwd, 200f, 300f, 0, 1f);
                IrohTargets.runOutsideMainPass(() -> {
                    VkCommandBuffer cb = sp.commands();
                    sp.raster.beginFrame(core.frameSlot());
                    ShadowRaster.barrierBeforeWrite(cb);
                    for (int c = 0; c < 4; c++) {
                        sp.raster.beginPass(cb, sp.cascadeView(c), sp.size, true);
                        sp.raster.bindTerrain(cb, false, 0L, 0);
                        int qi = 0;
                        for (int tz = TILES_Z0; tz < TILES_Z1; tz++)
                            for (int tx = TILES_X0; tx < TILES_X1; tx++, qi++) {
                                sp.raster.push(cb, sp.viewProj[c], tx * TILE, FLOOR, tz * TILE, 0f);
                                ShadowRaster.bindBuffers(cb, core.vkBuffer(gv), (long) qi * 64, core.vkBuffer(gi), 0L, VK_INDEX_TYPE_UINT16);
                                vkCmdDrawIndexed(cb, 6, 1, 0, 0, 0);
                            }
                        sp.raster.push(cb, sp.viewProj[c], SLAB[0], SLAB[1], SLAB[2], 0f);
                        ShadowRaster.bindBuffers(cb, core.vkBuffer(gv), 0L, core.vkBuffer(gi), 0L, VK_INDEX_TYPE_UINT16);
                        ShadowRaster.drawIndexed(cb, multi, core.vkBuffer(gc), 0L, hostCmds, 6, 20);
                        sp.raster.bindTerrain(cb, true, atlasView, VK_IMAGE_LAYOUT_GENERAL);
                        sp.raster.push(cb, sp.viewProj[c], CUT[0], CUT[1], CUT[2], 0.5f);
                        ShadowRaster.drawIndexed(cb, false, 0L, 0L, cutRecord(cutQuad), 1, 20);
                        sp.raster.endPass(cb);
                    }
                    ShadowRaster.barrierAfterWrite(cb);
                    // entities: near cascades only, LOAD (as ShadowFrame.drawEntities); model-view = the view: inverse x it = I
                    for (int c = 0; c < 2; c++) {
                        sp.raster.beginPass(cb, sp.cascadeView(c), sp.size, false);
                        sp.raster.bindEntity(cb, 20, 12, atlasView, VK_IMAGE_LAYOUT_GENERAL);
                        float[] m = new Matrix4f().set(sp.viewProj[c]).mul(new Matrix4f(view).invert()).mul(view).get(new float[16]);
                        sp.raster.push(cb, m, 0, 0, 0, 0.1f);
                        ShadowRaster.bindBuffers(cb, core.vkBuffer(gev), 0L, core.vkBuffer(gei), 0L, VK_INDEX_TYPE_UINT16);
                        vkCmdDrawIndexed(cb, 36, 1, 0, 0, 0);
                        sp.raster.endPass(cb);
                    }
                    ShadowRaster.barrierAfterWrite(cb);
                    sp.rawBound();
                });
                fixture(core, inv, vp, entRgba, true); // something drawn over the terrain after its phase
                IrohTargets.runOutsideMainPass(() -> IrohTargets.mainDepthCopy(sp.depth1));
                ByteBuffer before = copyOf(IrohTargets.readback(mc));
                sp.apply(proj, view, false, core.externalTexture("iroh:gbuffer"), core.externalTexture(GpuCore.LIGHTMAP));
                images[variant] = copyOf(IrohTargets.readback(mc));
                if (variant == 0) verify(tag, before, images[0], inv, l, q, sp, floorRgba, entRgba, L, L0);
            }
            if (variants)
                check(tag + " indirect slab commands == the same as direct draws (image identical)", images[0].equals(images[1]));

            // strength 0: the apply passes leave the picture byte-identical (Off-identity of the delta)
            fixture(core, inv, vp, floorRgba, false);
            IrohTargets.runOutsideMainPass(() -> IrohTargets.mainDepthCopy(sp.depth0));
            fixture(core, inv, vp, entRgba, true);
            IrohTargets.runOutsideMainPass(() -> IrohTargets.mainDepthCopy(sp.depth1));
            sp.writeBlock(l, 0f, fwd, 200f, 300f, 0, 1f);
            ByteBuffer before = copyOf(IrohTargets.readback(mc));
            sp.apply(proj, view, false, core.externalTexture("iroh:gbuffer"), core.externalTexture(GpuCore.LIGHTMAP));
            check(tag + " strength 0: picture byte-identical after the apply pass", before.equals(copyOf(IrohTargets.readback(mc))));
            sp.close();
            for (ByteBuffer b : new ByteBuffer[]{lmb, gbb, ab, vb, ixb, cmd, eb, eix}) MemoryUtil.memFree(b);
        } catch (RuntimeException e) {
            e.printStackTrace();
            check(tag + " threw " + e, false);
        } finally {
            if (md != null) dev.destroyImage(md);
            GpuCore.uninstall();
            dev.flush();
            dev.close();
            int errs = dev.validationErrors.size();
            for (int i = 0; i < Math.min(5, errs); i++) System.out.println("     " + dev.validationErrors.get(i));
            if (HeadlessGpuDevice.VALIDATION) check(tag + " validation (core + sync) errors " + errs, errs == 0);
            else check(tag + " validation layer on (-Diroh.headless.validation=true)", false);
        }
    }

    static long cutRecordPtr;

    /** host record for the cutout quad's direct draw (one command) */
    static long cutRecord(int quad) {
        if (cutRecordPtr == 0L) cutRecordPtr = MemoryUtil.nmemAlloc(20);
        MemoryUtil.memPutInt(cutRecordPtr, 6);
        MemoryUtil.memPutInt(cutRecordPtr + 4, 1);
        MemoryUtil.memPutInt(cutRecordPtr + 8, 0);
        MemoryUtil.memPutInt(cutRecordPtr + 12, quad * 4);
        MemoryUtil.memPutInt(cutRecordPtr + 16, 0);
        return cutRecordPtr;
    }

    static int rgba(double r, double g, double b) {
        return (int) Math.round(Math.min(1, r) * 255) | (int) Math.round(Math.min(1, g) * 255) << 8 | (int) Math.round(Math.min(1, b) * 255) << 16 | 0xFF << 24;
    }

    static ByteBuffer copyOf(ByteBuffer b) {
        ByteBuffer c = ByteBuffer.allocate(b.remaining()).order(ByteOrder.LITTLE_ENDIAN);
        c.put(b.duplicate());
        c.flip();
        return c;
    }

    static IndirectPipelineHandle fixturePipe;
    static GpuBuffer fixtureBuf;
    static GpuCore fixtureCore;

    /** the forward pass stand-in: floor colour + depth over the whole target (rect = only the nearer rectangle) */
    static void fixture(GpuCore core, Matrix4f inv, Matrix4f vp, int rgba, boolean rect) {
        if (fixtureCore != core) {
            fixtureCore = core;
            fixturePipe = IrohDraw.indirectPipeline(OWNER, "fixture", VS_FULL, FS_FIXTURE, 1, 0, 0, core.mainColor().format(), core.mainDepth().format(),
                    VK_COMPARE_OP_ALWAYS, true, IrohTargets.Blend.NONE);
            fixtureBuf = IrohBuffers.create(OWNER, "fixture", 128 + 48, IrohBuffers.STORAGE);
        }
        ByteBuffer b = MemoryUtil.memAlloc(176).order(ByteOrder.LITTLE_ENDIAN);
        inv.get(0, b);
        vp.get(64, b);
        b.putFloat(128, FLOOR).putFloat(132, 0).putFloat(136, 0).putFloat(140, rect ? 1 : 0);
        b.putFloat(144, (rgba & 255) / 255f).putFloat(148, (rgba >> 8 & 255) / 255f).putFloat(152, (rgba >> 16 & 255) / 255f).putFloat(156, 1f);
        b.putFloat(160, RX0).putFloat(164, RY0).putFloat(168, RX1).putFloat(172, RY1);
        b.position(0).limit(176);
        IrohBuffers.upload(fixtureBuf, 0, b);
        MemoryUtil.memFree(b);
        IrohTargets.beginRendering(core.mainColor(), core.mainDepth(), false, null, 1f, fixtureBuf);
        IrohDraw.draw(fixturePipe, new IrohCompute.Binding[]{IrohCompute.Binding.read(fixtureBuf)}, new GpuTexture[0], null, 3, 1);
        IrohTargets.endRendering();
    }

    /** camera-relative floor point of pixel (x, y) (GL row order), or null */
    static double[] floorPoint(Matrix4f inv, int x, int y, double scale) {
        double nx = (x + 0.5) / W * 2 - 1, ny = (y + 0.5) / H * 2 - 1;
        Vector4f a = inv.transform(new Vector4f((float) nx, (float) ny, 0f, 1f)), b = inv.transform(new Vector4f((float) nx, (float) ny, 1f, 1f));
        double ax = a.x / a.w, ay = a.y / a.w, az = a.z / a.w, bx = b.x / b.w, by = b.y / b.w, bz = b.z / b.w;
        double t = (FLOOR - ay) / (by - ay);
        if (t <= 0) return null;
        return new double[]{(ax + (bx - ax) * t) * scale, (ay + (by - ay) * t) * scale, (az + (bz - az) * t) * scale};
    }

    static void verify(String tag, ByteBuffer before, ByteBuffer after, Matrix4f inv, double[] l, ShadowSettings.Quality q, ShadowPass sp,
                       int floorRgba, int entRgba, double[] L, double[] L0) {
        double margin = q.pcss ? 0.7 : 0.25;
        int shadowPx = 0, shadowBad = 0, litPx = 0, litBad = 0, coverShadow = 0, coverBad = 0, coverLit = 0, coverLitBad = 0, cutPx = 0, cutLeftLit = 0, cutLeftBad = 0;
        int worst = 0;
        for (int y = 0; y < H; y++)
            for (int x = 0; x < W; x++) {
                int i = (y * W + x) * 4;
                int b = before.getInt(i), a = after.getInt(i);
                boolean covered = x + 0.5 >= RX0 && x + 0.5 <= RX1 && y + 0.5 >= RY0 && y + 0.5 <= RY1;
                double[] p = floorPoint(inv, x, y, covered ? 0.97 : 1.0);
                if (p == null) continue;
                double viewZ = p[0] * 0 + p[1] * -Math.sin(Math.toRadians(60)) + p[2] * -Math.cos(Math.toRadians(60));
                if (Math.abs(viewZ - sp.splits[1]) < 1.0) continue; // entity casts only up to cascade 1: skip the seam
                boolean ent = viewZ < sp.splits[1];
                int cls = covered ? classifyPoint(p, l, margin, ent) : classify(p, l, margin, ent);
                if (cls < 0) continue;
                if (!covered) {
                    if (cls == 0) {
                        litPx++;
                        if (a != b && litBad++ < DUMP) dump("lit changed", x, y, p, a, b, sp, l);
                    } else {
                        shadowPx++;
                        int d = 0;
                        for (int ch = 0; ch < 3; ch++) {
                            double want = ((floorRgba >> (ch * 8)) & 255) / 255.0 - ALBEDO[ch] * K * (L[ch] - L0[ch]);
                            d = Math.max(d, Math.abs(((a >> (ch * 8)) & 255) - (int) Math.round(want * 255)));
                        }
                        worst = Math.max(worst, d);
                        if (d > 2 && shadowBad++ < DUMP) dump("shadow off by " + d, x, y, p, a, b, sp, l);
                        if (hitsCut(p, l) && !hitsBox(p, l, SLAB) && !(ent && hitsBox(p, l, ENT))) cutPx++;
                    }
                    // the transparent half of the cutout casts nothing: points whose ray crosses only the left half stay lit
                    double t = (CUT[1] - p[1]) / l[1];
                    double cx = p[0] + l[0] * t, cz = p[2] + l[2] * t;
                    if (cls == 0 && cx > CUT[0] + margin && cx < -4.5 - margin && cz > CUT[2] + margin && cz < CUT[5] - margin) {
                        cutLeftLit++;
                        if (a != b) cutLeftBad++;
                    }
                } else {
                    if (cls == 0) {
                        coverLit++;
                        if (a != b) coverLitBad++;
                    } else {
                        coverShadow++;
                        int d = 0;
                        for (int ch = 0; ch < 3; ch++) {
                            double c = ((entRgba >> (ch * 8)) & 255) / 255.0;
                            double want = c * (1 - K * (L[ch] - L0[ch]) / L[ch]);
                            d = Math.max(d, Math.abs(((a >> (ch * 8)) & 255) - (int) Math.round(want * 255)));
                        }
                        if (d > 2) coverBad++;
                    }
                }
            }
        check(tag + " full-shadow floor pixels lose albedo x k x (L - L0): " + shadowPx + " pixels, " + shadowBad + " off (worst " + worst + "/255)",
                shadowPx > (q.pcss ? 50 : 100) && shadowBad == 0);
        check(tag + " lit floor pixels byte-identical (no acne): " + litPx + " pixels, " + litBad + " changed", litPx > 1000 && litBad == 0);
        check(tag + " cutout quad casts from its opaque half (" + cutPx + " shadow pixels) and not from its transparent half (" + cutLeftLit
                + " lit, " + cutLeftBad + " changed)", cutPx > (q.pcss ? 4 : 10) && cutLeftLit > (q.pcss ? 4 : 10) && cutLeftBad == 0); // PCSS: wider edges, smaller cores
        check(tag + " covered (entity) pixels: shadowed ones multiplied (" + coverShadow + ", " + coverBad + " off), lit ones unchanged ("
                + coverLit + ", " + coverLitBad + " changed)", coverShadow > 20 && coverBad == 0 && coverLit > 20 && coverLitBad == 0);
    }

    static final int DUMP = Integer.getInteger("sr.dump", 0);

    static void dump(String what, int x, int y, double[] p, int a, int b, ShadowPass sp, double[] l) {
        double viewZ = p[1] * -Math.sin(Math.toRadians(60)) + p[2] * -Math.cos(Math.toRadians(60));
        System.out.printf("     %s px %d,%d p=(%.2f %.2f %.2f) viewZ %.2f before %08x after %08x slab %b cut %b ent %b%n", what, x, y, p[0], p[1], p[2],
                viewZ, b, a, hitsBox(p, l, SLAB), hitsCut(p, l), hitsBox(p, l, ENT));
    }

    /** covered pixels: their point sits 3% nearer the camera (in the air), classified the same way */
    static int classifyPoint(double[] p, double[] l, double margin, boolean ent) {
        return classify(p, l, margin, ent);
    }
}
