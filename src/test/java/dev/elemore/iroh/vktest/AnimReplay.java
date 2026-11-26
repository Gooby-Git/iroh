package dev.elemore.iroh.vktest;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.elemore.iroh.anim.AnimEasing;
import dev.elemore.iroh.anim.AnimKind;
import dev.elemore.iroh.anim.AnimSectionMask;
import dev.elemore.iroh.anim.AnimState;
import dev.elemore.iroh.anim.render.AnimBatch;
import dev.elemore.iroh.anim.render.AnimOverlay;
import dev.elemore.iroh.anim.render.AnimParts;
import dev.elemore.iroh.anim.render.AnimQuads;
import net.vulkanmod.render.shader.ShaderLoadUtil;
import net.vulkanmod.render.vertex.VertexBuilder;
import net.vulkanmod.vulkan.shader.SPIRVUtils;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.ZipFile;

import static org.lwjgl.vulkan.VK12.*;

/**
 * FWA-3 acceptance, offline: ./gradlew animReplayTest [-Pvalidate=gpuav] ; last line "# animreplay PASS|FAIL|SKIP n/n".
 *
 * <p>Part 1, poses against the vanilla block models: the models and blockstates of oak door, oak trapdoor, oak fence gate,
 * lever and stone button are read from the Minecraft 1.21.1 client jar on the classpath (Mojang data, read at test time,
 * never copied into the repo) and baked to quad corners (elements, element rotation + rescale, variant x/y rotation). For
 * every facing / hinge / half / mount and both directions, the PRODUCTION overlay ({@link AnimOverlay} with
 * {@link AnimParts}) is started with the NEW state's model and its first frame (the hold pose) is decoded from the
 * written 16-byte terrain vertices: its quads must be the OLD state's model (corner sets, 2/2048 block), i.e. the
 * animation starts where the static block was (no pop at the start). Its last frame is the new model itself.
 *
 * <p>Part 2, lavapipe + VK_LAYER_KHRONOS_validation, production terrain.vsh / terrain.fsh (TerrainWorldReplay's device):
 * (a) a section mesh with a static OPEN oak door (both halves, as the mesher writes them) against the same section with
 * the door masked plus the overlay at progress 1.0 drawn by the overlay's draw seam (AnimRenderer.drawLayer: per-area
 * terrain pipeline, one indexed draw per animated block with its section's model offset, base instance 0): images
 * SHA-identical. (b) with a flat texel: the overlay's first frame against a static CLOSED door: pixel-identical up to
 * 1 in colour rounding (geometry and shade of the hold pose). Negative controls: mid-swing differs; the overlay drawn
 * with a wrong section origin differs. Zero validation errors.
 */
public final class AnimReplay {
    static int pass, fail;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        if (ok) pass++; else fail++;
    }

    // ------------------------------------------------------------------------------------------------ vanilla models

    static ZipFile clientJar;

    static String read(String path) throws Exception {
        try (InputStream in = AnimReplay.class.getClassLoader().getResourceAsStream(path)) {
            if (in != null) return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        if (clientJar == null) {
            java.io.File f = new java.io.File(System.getProperty("user.home"), ".gradle/caches/fabric-loom/1.21.1/minecraft-client.jar");
            if (!f.isFile()) return null;
            clientJar = new ZipFile(f);
        }
        var e = clientJar.getEntry(path);
        if (e == null) return null;
        try (InputStream in = clientJar.getInputStream(e)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static String id(String ref) {
        return ref.contains(":") ? ref.substring(ref.indexOf(':') + 1) : ref;
    }

    /** baked quads of one model: corners (12 floats, block units) and face uv rect (u0,v0,u1,v1 in 0..16) */
    static final class Baked {
        final List<float[]> quads = new ArrayList<>(), uvs = new ArrayList<>();
        final List<Boolean> tints = new ArrayList<>(); // the face has a tintindex (redstone dust line quads)
        final List<Integer> texs = new ArrayList<>(); // hash of the resolved texture name of the face: the test atlas has ONE pattern, so
        // the vertex colour is scaled per texture, which makes content of another texture (water, compost, flames) visible in the images
        final List<Integer> dirs = new ArrayList<>(); // face direction after rotation: 0 down 1 up 2 north 3 south 4 west 5 east
    }

    static final String[] DIRS = {"down", "up", "north", "south", "west", "east"};

    /** the texture variables of a model, child over parent, "#a" references not yet resolved */
    static Map<String, String> textures(String model) throws Exception {
        String src = read("assets/minecraft/models/" + id(model) + ".json");
        if (src == null) return new HashMap<>();
        JsonObject o = JsonParser.parseString(src).getAsJsonObject();
        Map<String, String> m = o.has("parent") ? textures(o.get("parent").getAsString()) : new HashMap<>();
        if (o.has("textures")) for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("textures").entrySet()) m.put(e.getKey(), e.getValue().getAsString());
        return m;
    }

    static String resolveTexture(Map<String, String> m, String ref) {
        for (int i = 0; i < 8 && ref != null && ref.startsWith("#"); i++) ref = m.get(ref.substring(1));
        return ref == null ? "?" : id(ref);
    }

    /** vertex colour factor of a texture (1.0 .. 0.4 in steps of 0.05, by name hash) */
    static float texFactor(int hash) {
        return 1f - 0.05f * Math.floorMod(hash, 13);
    }

    static JsonArray elements(String model) throws Exception {
        String src = read("assets/minecraft/models/" + id(model) + ".json");
        if (src == null) throw new IllegalStateException("model " + model + " not found");
        JsonObject o = JsonParser.parseString(src).getAsJsonObject();
        if (o.has("elements")) return o.getAsJsonArray("elements");
        if (o.has("parent")) return elements(o.get("parent").getAsString());
        throw new IllegalStateException("no elements in " + model);
    }

    /** variant of a blockstate matching the properties: {model, x, y} */
    static Object[] variant(String block, Map<String, String> props) throws Exception {
        JsonObject vs = JsonParser.parseString(read("assets/minecraft/blockstates/" + block + ".json")).getAsJsonObject().getAsJsonObject("variants");
        for (Map.Entry<String, JsonElement> e : vs.entrySet()) {
            boolean ok = true;
            if (!e.getKey().isEmpty())
                for (String kv : e.getKey().split(",")) {
                    String[] p = kv.split("=");
                    if (!p[1].equals(props.get(p[0]))) { ok = false; break; }
                }
            if (!ok) continue;
            JsonElement v = e.getValue();
            JsonObject vo = v.isJsonArray() ? v.getAsJsonArray().get(0).getAsJsonObject() : v.getAsJsonObject();
            return new Object[]{vo.get("model").getAsString(), vo.has("x") ? vo.get("x").getAsInt() : 0, vo.has("y") ? vo.get("y").getAsInt() : 0};
        }
        throw new IllegalStateException("no variant of " + block + " for " + props);
    }

    /** blockstate "when" of a multipart entry: AND / OR lists, else every key must equal one of its "a|b" alternatives */
    static boolean when(JsonObject w, Map<String, String> props) {
        if (w.has("OR")) {
            for (JsonElement e : w.getAsJsonArray("OR")) if (when(e.getAsJsonObject(), props)) return true;
            return false;
        }
        if (w.has("AND")) {
            for (JsonElement e : w.getAsJsonArray("AND")) if (!when(e.getAsJsonObject(), props)) return false;
            return true;
        }
        for (Map.Entry<String, JsonElement> e : w.entrySet()) {
            boolean ok = false;
            for (String alt : e.getValue().getAsString().split("\\|")) ok |= alt.equals(props.get(e.getKey()));
            if (!ok) return false;
        }
        return true;
    }

    /** the models a blockstate applies for the properties: one for "variants", every matching entry for "multipart" */
    static List<Object[]> variants(String block, Map<String, String> props) throws Exception {
        JsonObject root = JsonParser.parseString(read("assets/minecraft/blockstates/" + block + ".json")).getAsJsonObject();
        if (root.has("variants")) return List.<Object[]>of(variant(block, props));
        List<Object[]> out = new ArrayList<>();
        for (JsonElement pe : root.getAsJsonArray("multipart")) {
            JsonObject po = pe.getAsJsonObject();
            if (po.has("when") && !when(po.getAsJsonObject("when"), props)) continue;
            JsonElement a = po.get("apply");
            JsonObject vo = a.isJsonArray() ? a.getAsJsonArray().get(0).getAsJsonObject() : a.getAsJsonObject();
            out.add(new Object[]{vo.get("model").getAsString(), vo.has("x") ? vo.get("x").getAsInt() : 0, vo.has("y") ? vo.get("y").getAsInt() : 0});
        }
        return out;
    }

    static Baked bake(String block, Map<String, String> props) throws Exception {
        Baked b = new Baked();
        for (Object[] v : variants(block, props)) bakeModel(b, v);
        return b;
    }

    static void bakeModel(Baked b, Object[] v) throws Exception {
        int vx = (Integer) v[1], vy = (Integer) v[2];
        Map<String, String> tex = textures((String) v[0]);
        for (JsonElement el : elements((String) v[0])) {
            JsonObject e = el.getAsJsonObject();
            float[] from = floats(e.getAsJsonArray("from")), to = floats(e.getAsJsonArray("to"));
            JsonObject rot = e.has("rotation") ? e.getAsJsonObject("rotation") : null;
            JsonObject faces = e.getAsJsonObject("faces");
            for (int d = 0; d < 6; d++) {
                if (!faces.has(DIRS[d])) continue;
                JsonObject f = faces.getAsJsonObject(DIRS[d]);
                float[] c = corners(d, from, to);
                if (rot != null) elementRotation(c, rot);
                for (int i = 0; i < 12; i++) c[i] /= 16f;
                variantRotation(c, vx, vy);
                float[] uv = f.has("uv") ? floats(f.getAsJsonArray("uv")) : new float[]{0, 0, 16, 16};
                b.quads.add(c);
                b.uvs.add(uv);
                b.dirs.add(rotateDir(d, vx, vy));
                b.tints.add(f.has("tintindex"));
                b.texs.add(resolveTexture(tex, f.has("texture") ? f.get("texture").getAsString() : null).hashCode());
            }
        }
    }

    static float[] floats(JsonArray a) {
        float[] r = new float[a.size()];
        for (int i = 0; i < r.length; i++) r[i] = a.get(i).getAsFloat();
        return r;
    }

    /** the 4 corners of face d of box [from, to] (counter-clockwise seen from outside) */
    static float[] corners(int d, float[] a, float[] b) {
        float x0 = a[0], y0 = a[1], z0 = a[2], x1 = b[0], y1 = b[1], z1 = b[2];
        return switch (d) {
            case 0 -> new float[]{x0, y0, z1, x0, y0, z0, x1, y0, z0, x1, y0, z1};
            case 1 -> new float[]{x0, y1, z0, x0, y1, z1, x1, y1, z1, x1, y1, z0};
            case 2 -> new float[]{x1, y1, z0, x1, y0, z0, x0, y0, z0, x0, y1, z0};
            case 3 -> new float[]{x0, y1, z1, x0, y0, z1, x1, y0, z1, x1, y1, z1};
            case 4 -> new float[]{x0, y1, z0, x0, y0, z0, x0, y0, z1, x0, y1, z1};
            default -> new float[]{x1, y1, z1, x1, y0, z1, x1, y0, z0, x1, y1, z0};
        };
    }

    /** element "rotation": right-handed about axis through origin (16ths), rescale = stretch the two other axes by 1/cos */
    static void elementRotation(float[] c, JsonObject r) {
        float[] o = floats(r.getAsJsonArray("origin"));
        String axis = r.get("axis").getAsString();
        double a = Math.toRadians(r.get("angle").getAsDouble()), cs = Math.cos(a), sn = Math.sin(a);
        boolean rescale = r.has("rescale") && r.get("rescale").getAsBoolean();
        double sc = rescale ? 1 / Math.cos(a) : 1;
        for (int i = 0; i < 4; i++) {
            double x = c[i * 3] - o[0], y = c[i * 3 + 1] - o[1], z = c[i * 3 + 2] - o[2], nx = x, ny = y, nz = z;
            switch (axis) {
                case "x" -> { ny = y * cs - z * sn; nz = y * sn + z * cs; ny *= sc; nz *= sc; }
                case "y" -> { nx = x * cs + z * sn; nz = -x * sn + z * cs; nx *= sc; nz *= sc; }
                default -> { nx = x * cs - y * sn; ny = x * sn + y * cs; nx *= sc; ny *= sc; }
            }
            c[i * 3] = (float) (nx + o[0]);
            c[i * 3 + 1] = (float) (ny + o[1]);
            c[i * 3 + 2] = (float) (nz + o[2]);
        }
    }

    /** blockstate x then y rotation about the block centre (vanilla: rotateYXZ(-y, -x, 0)), snapped to 1e-6 */
    static void variantRotation(float[] c, int xDeg, int yDeg) {
        double ax = Math.toRadians(-xDeg), ay = Math.toRadians(-yDeg);
        for (int i = 0; i < 4; i++) {
            double x = c[i * 3] - 0.5, y = c[i * 3 + 1] - 0.5, z = c[i * 3 + 2] - 0.5;
            double y1 = y * Math.cos(ax) - z * Math.sin(ax), z1 = y * Math.sin(ax) + z * Math.cos(ax);
            double x2 = x * Math.cos(ay) + z1 * Math.sin(ay), z2 = -x * Math.sin(ay) + z1 * Math.cos(ay);
            c[i * 3] = snap(x2 + 0.5);
            c[i * 3 + 1] = snap(y1 + 0.5);
            c[i * 3 + 2] = snap(z2 + 0.5);
        }
    }

    static float snap(double v) {
        return (float) (Math.round(v * 1e6) / 1e6);
    }

    static final double[][] DIRV = {{0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}};

    static int rotateDir(int d, int xDeg, int yDeg) {
        float[] p = {(float) DIRV[d][0] + 0.5f, (float) DIRV[d][1] + 0.5f, (float) DIRV[d][2] + 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f};
        variantRotation(p, xDeg, yDeg);
        double x = p[0] - 0.5, y = p[1] - 0.5, z = p[2] - 0.5;
        for (int i = 0; i < 6; i++)
            if (Math.abs(DIRV[i][0] - x) < 1e-4 && Math.abs(DIRV[i][1] - y) < 1e-4 && Math.abs(DIRV[i][2] - z) < 1e-4) return i;
        throw new IllegalStateException("dir");
    }

    /** overworld Level.getShade per direction (down, up, north, south, west, east) */
    static final float[] SHADE = {0.5f, 1f, 0.8f, 0.8f, 0.6f, 0.6f};
    static final int LIGHT = 3 << 4 | 12 << 20; // block 3, sky 12 (LightTexture.pack)
    static boolean flatTexel;
    /** redstone power the tinted quads of the next capture are coloured for (-1: no tint applied) */
    static int tintPower = -1;

    /** what AnimCapture records for this model at rest (the mesher's flat light, white tint x face shade) */
    static AnimQuads capture(Baked m, int bx, int by, int bz, int layer) {
        AnimQuads q = new AnimQuads(m.quads.size());
        for (int k = 0; k < m.quads.size(); k++) {
            // dust: the untinted overlay element is coplanar with the tinted line and opaque in this atlas, so it would hide the tint
            if (tintPower >= 0 && !m.tints.get(k)) continue;
            int i = q.add();
            System.arraycopy(m.quads.get(k), 0, q.pos, i * 12, 12);
            float[] uv = m.uvs.get(k);
            float shade = SHADE[m.dirs.get(k)] * texFactor(m.texs.get(k));
            int col = rgba(shade);
            boolean tinted = tintPower >= 0 && m.tints.get(k);
            if (tinted) col = tinted(shade, tintPower);
            q.tinted[i] = tinted;
            for (int v = 0; v < 4; v++) {
                q.color[i * 4 + v] = col;
                q.light[i * 4 + v] = LIGHT;
                q.uv[(i * 4 + v) * 2] = texU(v == 2 || v == 3 ? uv[2] : uv[0]);
                q.uv[(i * 4 + v) * 2 + 1] = texV(v == 1 || v == 2 ? uv[3] : uv[1]);
            }
            q.cull[i] = -1;
            q.layer[i] = (byte) layer;
            q.shaded[i] = true;
            q.computeFaceNormal(i);
        }
        q.baseX = bx & 15;
        q.baseY = by & 15;
        q.baseZ = bz & 15;
        return q;
    }

    /** the test atlas: the model's 0..16 uv on the opaque left half (u 0..0.5), or one flat texel */
    static float texU(float u16) { return flatTexel ? 1f / 32 : u16 / 16f * 0.5f; }
    static float texV(float v16) { return flatTexel ? 1f / 32 : v16 / 16f; }

    /** shade x the redstone dust colour at a power, as RGBA (memory order) */
    static int tinted(float shade, int power) {
        double[] t = new double[3];
        dev.elemore.iroh.anim.kinds.RedstoneTint.rgb(power, t);
        int r = (int) Math.round(255 * shade * t[0]), g = (int) Math.round(255 * shade * t[1]), b = (int) Math.round(255 * shade * t[2]);
        return 0xFF000000 | b << 16 | g << 8 | r;
    }

    /** ColorHelper.multiplyRGB(0xFFFFFFFF, shade) as RGBA (memory order) */
    static int rgba(float shade) {
        int c = Math.min(255, (int) (255 * shade));
        return 0xFF000000 | c << 16 | c << 8 | c;
    }

    // ------------------------------------------------------------------------------------------------ part 1: poses

    static final AnimOverlay.Remesher NO_REMESH = (x, y, z) -> {};

    /** decoded quads (block-local corners) of a batch run written in the 16-byte compressed terrain vertex */
    static List<float[]> decode(AnimBatch b, float baseX, float baseY, float baseZ) {
        List<float[]> out = new ArrayList<>();
        for (int v = 0; v < b.vertices; v += 4) {
            float[] c = new float[12];
            for (int i = 0; i < 4; i++) {
                long p = b.address() + (long) (v + i) * 16;
                c[i * 3] = MemoryUtil.memGetShort(p) / 2048f + 4f - baseX;
                c[i * 3 + 1] = MemoryUtil.memGetShort(p + 2) / 2048f + 4f - baseY;
                c[i * 3 + 2] = MemoryUtil.memGetShort(p + 4) / 2048f + 4f - baseZ;
            }
            out.add(c);
        }
        return out;
    }

    /** every quad of a has a quad in b with the same corner set (and the counts match) */
    static boolean sameQuads(List<float[]> a, List<float[]> b, double tol) {
        if (a.size() != b.size()) return false;
        boolean[] used = new boolean[b.size()];
        outer:
        for (float[] qa : a) {
            for (int j = 0; j < b.size(); j++) {
                if (used[j]) continue;
                if (sameCorners(qa, b.get(j), tol)) { used[j] = true; continue outer; }
            }
            return false;
        }
        return true;
    }

    static boolean sameCorners(float[] a, float[] b, double tol) {
        for (int i = 0; i < 4; i++) {
            boolean found = false;
            for (int j = 0; j < 4 && !found; j++)
                found = Math.abs(a[i * 3] - b[j * 3]) <= tol && Math.abs(a[i * 3 + 1] - b[j * 3 + 1]) <= tol && Math.abs(a[i * 3 + 2] - b[j * 3 + 2]) <= tol;
            if (!found) return false;
        }
        return true;
    }

    static Map<String, String> props(String... kv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    static AnimState state(String id, AnimKind k, Map<String, String> p) {
        return new AnimState(id, k, p);
    }

    /** the overlay's first frame for old -> new: hold pose quads; and its frame at progress 1.0: rest quads */
    static List<float[]>[] overlayFrames(AnimKind k, String block, Map<String, String> oldP, Map<String, String> newP) throws Exception {
        Baked nb = bake(block, newP);
        AnimQuads q = capture(nb, 0, 64, 0, 1);
        AnimParts parts = new AnimParts();
        if (!parts.set(k, state("minecraft:" + block, k, oldP), state("minecraft:" + block, k, newP)))
            throw new IllegalStateException("parts " + block + " " + newP);
        q = parts.assemble(q, null);
        return framesOf(q, parts);
    }

    /** hold frame (first) and the frame at progress 1.0 (last) of an overlay over {@code q} / {@code parts}, decoded */
    static List<float[]>[] framesOf(AnimQuads q, AnimParts parts) {
        AnimSectionMask.clear();
        AnimOverlay o = new AnimOverlay(new VertexBuilder.CompressedVertexBuilder(), 16, false, NO_REMESH);
        o.start(0, 64, 0, q, parts, 10, AnimEasing.LINEAR, 0);
        o.frame(0);
        List<float[]> hold = decode(o.batches[1], q.baseX, q.baseY, q.baseZ);
        o.onSectionBuilt(0, 64, 0, AnimSectionMask.bitsFor(0, 64, 0));
        o.frame(1); // the masked build landed: RUNNING from tick 1
        for (int i = 2; i < 40 && o.stateOf(0, 64, 0) == 1; i++) o.frame(i); // the frame that ends the track rests at fNew
        List<float[]> rest = decode(o.batches[1], q.baseX, q.baseY, q.baseZ);
        o.free();
        AnimSectionMask.clear();
        @SuppressWarnings("unchecked") List<float[]>[] r = new List[]{hold, rest};
        return r;
    }

    static final double TOL = 2.0 / 2048;
    static final Set<String> DUMPED = new HashSet<>();

    static String box(float[] q) {
        float[] r = {9, 9, 9, -9, -9, -9};
        for (int i = 0; i < 4; i++) for (int a = 0; a < 3; a++) { r[a] = Math.min(r[a], q[i * 3 + a]); r[a + 3] = Math.max(r[a + 3], q[i * 3 + a]); }
        StringBuilder b = new StringBuilder();
        for (float v : r) b.append(String.format(Locale.ROOT, "%7.4f ", v * 16));
        return b.toString();
    }
    static final List<String> MISMATCH = new ArrayList<>();

    static int[] poseCase(AnimKind k, String block, Map<String, String> oldP, Map<String, String> newP, int[] tally) throws Exception {
        List<float[]>[] fr = overlayFrames(k, block, oldP, newP);
        boolean start = sameQuads(fr[0], bake(block, oldP).quads, TOL);
        boolean end = sameQuads(fr[1], bake(block, newP).quads, TOL);
        tally[0]++;
        if (start && end) tally[1]++;
        else {
            if (MISMATCH.size() < 12) MISMATCH.add(block + " " + oldP + " -> " + newP + (start ? "" : " START") + (end ? "" : " END"));
            if (Boolean.getBoolean("anim.debug") && DUMPED.add(block)) {
                System.out.println("  dump " + block + " " + oldP + " -> " + newP);
                for (float[] q : bake(block, oldP).quads) System.out.println("    old  " + box(q));
                for (float[] q : fr[0]) System.out.println("    hold " + box(q));
            }
        }
        return tally;
    }

    static final String[] FACINGS = {"north", "east", "south", "west"};

    static void poses() throws Exception {
        if (read("assets/minecraft/blockstates/oak_door.json") == null) {
            System.out.println("# animreplay SKIP: no Minecraft client assets on the classpath or in the Loom cache");
            System.exit(0);
        }
        int[] door = new int[2], trap = new int[2], gate = new int[2], lever = new int[2], button = new int[2];
        for (String f : FACINGS) {
            for (String hinge : new String[]{"left", "right"})
                for (String half : new String[]{"lower", "upper"})
                    for (boolean open : new boolean[]{false, true})
                        poseCase(AnimKind.DOOR, "oak_door", props("facing", f, "hinge", hinge, "half", half, "open", "" + open, "powered", "false"),
                                props("facing", f, "hinge", hinge, "half", half, "open", "" + !open, "powered", "false"), door);
            for (String half : new String[]{"bottom", "top"})
                for (boolean open : new boolean[]{false, true})
                    poseCase(AnimKind.TRAPDOOR, "oak_trapdoor", props("facing", f, "half", half, "open", "" + open, "powered", "false", "waterlogged", "false"),
                            props("facing", f, "half", half, "open", "" + !open, "powered", "false", "waterlogged", "false"), trap);
            int fi = Arrays.asList(FACINGS).indexOf(f);
            for (String closedFacing : new String[]{f, FACINGS[(fi + 2) & 3]}) { // vanilla re-faces a gate opened from the other side
                poseCase(AnimKind.FENCE_GATE, "oak_fence_gate", props("facing", closedFacing, "in_wall", "false", "open", "false", "powered", "false"),
                        props("facing", f, "in_wall", "false", "open", "true", "powered", "false"), gate);
                poseCase(AnimKind.FENCE_GATE, "oak_fence_gate", props("facing", f, "in_wall", "false", "open", "true", "powered", "false"),
                        props("facing", closedFacing, "in_wall", "false", "open", "false", "powered", "false"), gate);
            }
            for (String face : new String[]{"floor", "wall", "ceiling"})
                for (boolean on : new boolean[]{false, true}) {
                    poseCase(AnimKind.LEVER, "lever", props("face", face, "facing", f, "powered", "" + on), props("face", face, "facing", f, "powered", "" + !on), lever);
                    poseCase(AnimKind.BUTTON, "stone_button", props("face", face, "facing", f, "powered", "" + on), props("face", face, "facing", f, "powered", "" + !on), button);
                }
        }
        report("door", door);
        report("trapdoor", trap);
        report("fence gate", gate);
        report("lever", lever);
        report("button", button);
        for (String m : MISMATCH) System.out.println("  mismatch: " + m);
        MISMATCH.clear();
        stateKinds();
    }


    // ------------------------------------------------------------------------------------------------ FWA-4 state kinds

    /** old -> new of a state kind: the assembled overlay's first frame is the OLD model, its frame at progress 1.0 the NEW one */
    static void stateCase(AnimKind k, String oldBlock, Map<String, String> oldP, String newBlock, Map<String, String> newP, int[] tally) throws Exception {
        tally[0]++;
        Baked nb = bake(newBlock, newP), ob = bake(oldBlock, oldP);
        tintPower = -1;
        AnimQuads nq = capture(nb, 0, 64, 0, 1), oq = capture(ob, 0, 64, 0, 1);
        AnimParts parts = new AnimParts();
        String what = k + " " + oldBlock + oldP + " -> " + newBlock + newP;
        if (!parts.set(k, state("minecraft:" + oldBlock, k, oldP), state("minecraft:" + newBlock, k, newP))) {
            if (MISMATCH.size() < 12) MISMATCH.add(what + " NO PARTS");
            return;
        }
        AnimQuads q = parts.assemble(nq, oq);
        if (q == null) {
            if (MISMATCH.size() < 12) MISMATCH.add(what + " NO QUADS");
            return;
        }
        List<float[]>[] fr = framesOf(q, parts);
        boolean start = sameQuads(fr[0], ob.quads, TOL), end = sameQuads(fr[1], nb.quads, TOL);
        if (start && end) tally[1]++;
        else {
            if (MISMATCH.size() < 12) MISMATCH.add(what + (start ? "" : " START") + (end ? "" : " END") + " (" + fr[0].size() + "/" + ob.quads.size() + " hold, " + fr[1].size() + "/" + nb.quads.size() + " rest)");
            if (Boolean.getBoolean("anim.debug") && DUMPED.add(k.name())) {
                System.out.println("  dump " + what);
                for (float[] c : ob.quads) System.out.println("    old  " + box(c));
                for (float[] c : fr[0]) System.out.println("    hold " + box(c));
            }
        }
    }

    /** a state change with nothing to move: the plan is refused (the renderer then leaves the static mesh alone) */
    static void noPlan(AnimKind k, String block, Map<String, String> oldP, Map<String, String> newP, int[] tally) {
        tally[0]++;
        AnimParts parts = new AnimParts();
        if (!parts.set(k, state("minecraft:" + block, k, oldP), state("minecraft:" + block, k, newP))) tally[1]++;
        else if (MISMATCH.size() < 12) MISMATCH.add(k + " " + oldP + " -> " + newP + " should have no plan");
    }

    static String b(boolean v) { return Boolean.toString(v); }

    static void stateKinds() throws Exception {
        int[] cauldron = new int[2], composter = new int[2], dripleaf = new int[2], dust = new int[2], shelf = new int[2], campfire = new int[2],
                eye = new int[2], repeater = new int[2], none = new int[2];
        // cauldron: level 1..3 of water and powder snow (content = one up quad, frame identical), and filling / emptying
        // through the plain cauldron block (the content exists in one model only) and lava (the level-3 geometry)
        for (String id : new String[]{"water_cauldron", "powder_snow_cauldron"}) {
            for (int a = 1; a <= 3; a++) {
                for (int c = 1; c <= 3; c++) if (a != c) stateCase(AnimKind.CAULDRON, id, props("level", "" + a), id, props("level", "" + c), cauldron);
                stateCase(AnimKind.CAULDRON, "cauldron", props(), id, props("level", "" + a), cauldron);
                stateCase(AnimKind.CAULDRON, id, props("level", "" + a), "cauldron", props(), cauldron);
            }
        }
        stateCase(AnimKind.CAULDRON, "cauldron", props(), "lava_cauldron", props(), cauldron);
        stateCase(AnimKind.CAULDRON, "lava_cauldron", props(), "cauldron", props(), cauldron);
        // composter: level 0..8 (contents1..7 and "ready"); 7 <-> 8 has the same geometry and is refused
        int[][] cp = {{0, 1}, {1, 0}, {0, 4}, {4, 0}, {0, 7}, {7, 0}, {0, 8}, {8, 0}, {1, 2}, {2, 1}, {3, 6}, {6, 2}, {1, 7}, {8, 3}, {5, 8}};
        for (int[] c : cp) stateCase(AnimKind.COMPOSTER, "composter", props("level", "" + c[0]), "composter", props("level", "" + c[1]), composter);
        noPlan(AnimKind.COMPOSTER, "composter", props("level", "7"), props("level", "8"), none);
        noPlan(AnimKind.COMPOSTER, "composter", props("level", "8"), props("level", "7"), none);
        // big dripleaf: four facings, every tilt pair; none <-> unstable is the same model
        String[][] tp = {{"none", "partial"}, {"none", "full"}, {"partial", "full"}, {"partial", "none"}, {"full", "none"}, {"full", "partial"}, {"unstable", "partial"}, {"partial", "unstable"}, {"unstable", "full"}, {"full", "unstable"}};
        for (String f : FACINGS) {
            for (String[] t : tp) stateCase(AnimKind.DRIPLEAF, "big_dripleaf", props("facing", f, "tilt", t[0], "waterlogged", "false"), "big_dripleaf", props("facing", f, "tilt", t[1], "waterlogged", "false"), dripleaf);
            noPlan(AnimKind.DRIPLEAF, "big_dripleaf", props("facing", f, "tilt", "none"), props("facing", f, "tilt", "unstable"), none);
            noPlan(AnimKind.DRIPLEAF, "big_dripleaf", props("facing", f, "tilt", "unstable"), props("facing", f, "tilt", "none"), none);
        }
        // redstone dust: the geometry never changes with the power (a dot, a line, a corner with an upward step)
        String[][] conn = {{"none", "none", "none", "none"}, {"side", "none", "side", "none"}, {"side", "side", "none", "none"}, {"up", "none", "side", "side"}};
        for (String[] c : conn)
            for (int[] pw : new int[][]{{0, 15}, {15, 0}, {3, 4}, {9, 2}, {0, 1}, {14, 15}})
                stateCase(AnimKind.REDSTONE_DUST, "redstone_wire", props("north", c[0], "east", c[1], "south", c[2], "west", c[3], "power", "" + pw[0]),
                        "redstone_wire", props("north", c[0], "east", c[1], "south", c[2], "west", c[3], "power", "" + pw[1]), dust);
        // chiseled bookshelf: every facing, every slot gained and lost over a few fill patterns, two changes at once (one gained,
        // one lost: books of the new AND the old model are drawn), three at once; four at once is refused
        for (String f : FACINGS) {
            for (int pattern : new int[]{0, 0b101010, 0b111111, 0b010011}) {
                for (int slot = 0; slot < 6; slot++) {
                    int a = pattern, c = pattern ^ 1 << slot;
                    stateCase(AnimKind.BOOKSHELF, "chiseled_bookshelf", shelfProps(f, a), "chiseled_bookshelf", shelfProps(f, c), shelf);
                    stateCase(AnimKind.BOOKSHELF, "chiseled_bookshelf", shelfProps(f, c), "chiseled_bookshelf", shelfProps(f, a), shelf);
                }
            }
            stateCase(AnimKind.BOOKSHELF, "chiseled_bookshelf", shelfProps(f, 0b000011), "chiseled_bookshelf", shelfProps(f, 0b000110), shelf);
            stateCase(AnimKind.BOOKSHELF, "chiseled_bookshelf", shelfProps(f, 0b010101), "chiseled_bookshelf", shelfProps(f, 0b010010), shelf);
            noPlan(AnimKind.BOOKSHELF, "chiseled_bookshelf", shelfProps(f, 0b010101), shelfProps(f, 0b101010), none); // six slots at once: refused
            stateCase(AnimKind.BOOKSHELF, "chiseled_bookshelf", shelfProps(f, 0), "chiseled_bookshelf", shelfProps(f, 0b001011), shelf);
            noPlan(AnimKind.BOOKSHELF, "chiseled_bookshelf", shelfProps(f, 0), shelfProps(f, 0b001111), none);
        }
        // campfire and end portal frame: the flames / the eye exist in the lit / filled model only
        for (String f : FACINGS)
            for (boolean lit : new boolean[]{false, true}) {
                stateCase(AnimKind.CAMPFIRE, "campfire", props("facing", f, "lit", b(lit)), "campfire", props("facing", f, "lit", b(!lit)), campfire);
                stateCase(AnimKind.CAMPFIRE, "soul_campfire", props("facing", f, "lit", b(lit)), "soul_campfire", props("facing", f, "lit", b(!lit)), campfire);
                stateCase(AnimKind.END_FRAME, "end_portal_frame", props("facing", f, "eye", b(lit)), "end_portal_frame", props("facing", f, "eye", b(!lit)), eye);
            }
        // repeater: the sliding torch, every facing and delay pair, lit or not
        for (String f : FACINGS)
            for (int a = 1; a <= 4; a++)
                for (int c = 1; c <= 4; c++)
                    if (a != c)
                        for (boolean on : new boolean[]{false, true})
                            stateCase(AnimKind.REPEATER, "repeater", props("facing", f, "delay", "" + a, "locked", "false", "powered", b(on)),
                                    "repeater", props("facing", f, "delay", "" + c, "locked", "false", "powered", b(on)), repeater);
        report("cauldron (water, powder snow, empty, lava)", cauldron);
        report("composter", composter);
        report("big dripleaf", dripleaf);
        report("redstone dust (geometry)", dust);
        report("chiseled bookshelf", shelf);
        report("campfire", campfire);
        report("end portal frame eye", eye);
        report("repeater", repeater);
        check("state changes with the same geometry are refused (composter 7 <-> 8, dripleaf none <-> unstable, bookshelf with 4 changes): " + none[1] + "/" + none[0], none[0] > 0 && none[1] == none[0]);
        for (String m : MISMATCH) System.out.println("  mismatch: " + m);
        MISMATCH.clear();
    }

    static Map<String, String> shelfProps(String facing, int mask) {
        Map<String, String> m = props("facing", facing);
        for (int i = 0; i < 6; i++) m.put("slot_" + i + "_occupied", b((mask >> i & 1) != 0));
        return m;
    }

    static void report(String what, int[] t) {
        check("poses vs vanilla models, " + what + ": first overlay frame = old model, last = new model (" + t[1] + "/" + t[0] + ")", t[0] > 0 && t[1] == t[0]);
    }


    // ------------------------------------------------------------------------------------------------ FWA-4 pixel scenes

    /** one state change drawn on the lavapipe scene: block at (8, 65, 8), static meshes of both states, overlay of the change */
    record Scene(String name, AnimKind kind, String oldBlock, Map<String, String> oldP, String newBlock, Map<String, String> newP, int tintOld, int tintNew, int tol) {
        boolean top() { return kind == AnimKind.CAULDRON || kind == AnimKind.COMPOSTER; }
    }

    static List<Scene> scenes() {
        List<Scene> l = new ArrayList<>();
        l.add(new Scene("cauldron level 1 -> 3", AnimKind.CAULDRON, "water_cauldron", props("level", "1"), "water_cauldron", props("level", "3"), -1, -1, 1));
        l.add(new Scene("cauldron emptied (level 2 -> cauldron)", AnimKind.CAULDRON, "water_cauldron", props("level", "2"), "cauldron", props(), -1, -1, 1));
        l.add(new Scene("composter level 5 -> 0 (content from the old model)", AnimKind.COMPOSTER, "composter", props("level", "5"), "composter", props("level", "0"), -1, -1, 1));
        l.add(new Scene("big dripleaf partial -> full tilt", AnimKind.DRIPLEAF, "big_dripleaf", props("facing", "south", "tilt", "partial"), "big_dripleaf", props("facing", "south", "tilt", "full"), -1, -1, 24));
        // tol 24: a tilted leaf is not on the 1/2048 vertex grid (POS_CONV_MUL), so the posed full model and the baked partial model round to
        // grid points one step apart on the leaf edges (<= 0.2 px, edge pixels differ by up to ~17 / 255); the pose itself is checked at TOL above
        l.add(new Scene("redstone dust power 0 -> 15", AnimKind.REDSTONE_DUST, "redstone_wire", props("north", "side", "east", "none", "south", "side", "west", "none", "power", "0"),
                "redstone_wire", props("north", "side", "east", "none", "south", "side", "west", "none", "power", "15"), 0, 15, 4));
        l.add(new Scene("chiseled bookshelf: a book put in (slot 1)", AnimKind.BOOKSHELF, "chiseled_bookshelf", shelfProps("south", 0b000001), "chiseled_bookshelf", shelfProps("south", 0b000011), -1, -1, 1));
        l.add(new Scene("chiseled bookshelf: a book taken out (slot 4)", AnimKind.BOOKSHELF, "chiseled_bookshelf", shelfProps("south", 0b010010), "chiseled_bookshelf", shelfProps("south", 0b000010), -1, -1, 1));
        l.add(new Scene("campfire lit", AnimKind.CAMPFIRE, "campfire", props("facing", "south", "lit", "false"), "campfire", props("facing", "south", "lit", "true"), -1, -1, 1));
        l.add(new Scene("campfire put out (flames from the old model)", AnimKind.CAMPFIRE, "campfire", props("facing", "south", "lit", "true"), "campfire", props("facing", "south", "lit", "false"), -1, -1, 1));
        l.add(new Scene("end portal frame eye", AnimKind.END_FRAME, "end_portal_frame", props("facing", "south", "eye", "false"), "end_portal_frame", props("facing", "south", "eye", "true"), -1, -1, 1));
        l.add(new Scene("repeater delay 1 -> 3", AnimKind.REPEATER, "repeater", props("facing", "south", "delay", "1", "locked", "false", "powered", "false"),
                "repeater", props("facing", "south", "delay", "3", "locked", "false", "powered", "false"), -1, -1, 1));
        l.add(new Scene("repeater delay 4 -> 2", AnimKind.REPEATER, "repeater", props("facing", "west", "delay", "4", "locked", "false", "powered", "true"),
                "repeater", props("facing", "west", "delay", "2", "locked", "false", "powered", "true"), -1, -1, 1));
        return l;
    }

    static AnimParts sceneParts(Scene sc) {
        AnimParts p = new AnimParts();
        if (!p.set(sc.kind(), state("minecraft:" + sc.oldBlock(), sc.kind(), sc.oldP()), state("minecraft:" + sc.newBlock(), sc.kind(), sc.newP())))
            throw new IllegalStateException("scene " + sc.name());
        return p;
    }

    /** the scene's overlay: hold frame (hold = true), or advanced to progress 0..1 (>= 1: the frame that rests at the new state) */
    static AnimOverlay sceneOverlay(Scene sc, double progress, boolean hold) throws Exception {
        AnimSectionMask.clear();
        tintPower = sc.tintNew();
        AnimQuads nq = capture(bake(sc.newBlock(), sc.newP()), 8, 65, 8, 1);
        tintPower = sc.tintOld();
        AnimQuads oq = capture(bake(sc.oldBlock(), sc.oldP()), 8, 65, 8, 1);
        tintPower = -1;
        AnimParts p = sceneParts(sc);
        AnimQuads q = p.assemble(nq, oq);
        AnimOverlay o = new AnimOverlay(new VertexBuilder.CompressedVertexBuilder(), 16, false, NO_REMESH);
        o.start(8, 65, 8, q, p, 10, AnimEasing.LINEAR, 0);
        o.frame(0);
        if (!hold) {
            double dur = 10 * Math.abs(p.fNew - p.fOld);
            o.onSectionBuilt(0, 64, 0, AnimSectionMask.bitsFor(0, 64, 0));
            o.frame(1);
            o.frame(1 + (progress >= 1 ? dur + 1 : dur * progress));
        }
        return o;
    }

    static void sceneChecks(MemoryStack s, TerrainWorldReplay.Dev d, boolean flat, Scene sc, List<float[]> fp, List<float[]> fu, List<Integer> fc,
                            long[] floorOnly, byte[] floorImg0) throws Exception {
        if (sc.top()) {
            CY = 72;
            PITCH = 0.99f;
        }
        try {
            sceneChecks2(s, d, flat, sc, fp, fu, fc, floorOnly, sc.top() ? image(s, d, floorOnly, null, 0, 0) : floorImg0);
        } finally {
            CY = 66.5;
            PITCH = 0.15f;
        }
    }

    static void sceneChecks2(MemoryStack s, TerrainWorldReplay.Dev d, boolean flat, Scene sc, List<float[]> fp, List<float[]> fu, List<Integer> fc,
                             long[] floorOnly, byte[] floorImg) throws Exception {
        List<float[]> op = new ArrayList<>(fp), ou = new ArrayList<>(fu), np = new ArrayList<>(fp), nu = new ArrayList<>(fu);
        List<Integer> oc = new ArrayList<>(fc), nc = new ArrayList<>(fc);
        tintPower = sc.tintOld();
        staticModel(bake(sc.oldBlock(), sc.oldP()), 8, 65, 8, op, ou, oc);
        tintPower = sc.tintNew();
        staticModel(bake(sc.newBlock(), sc.newP()), 8, 65, 8, np, nu, nc);
        tintPower = -1;
        if (!flat) {
            byte[] ref = image(s, d, mesh(s, d, np, nu, nc), null, 0, 0);
            AnimOverlay rest = sceneOverlay(sc, 1.0, false);
            byte[] ov = image(s, d, floorOnly, rest.batches[1], overlayBuffer(s, d, rest.batches[1]), 0);
            int px = TerrainWorldReplay.diffPixels(ref, floorImg);
            check("scene " + sc.name() + ": static new state (" + px + " px over the floor) == masked section + overlay at progress 1.0, SHA-identical ("
                    + TerrainWorldReplay.diffPixels(ref, ov) + " px differ)", px > 0 && Arrays.equals(TerrainWorldReplay.sha(ref), TerrainWorldReplay.sha(ov)));
            AnimOverlay mid = sceneOverlay(sc, 0.5, false);
            byte[] mi = image(s, d, floorOnly, mid.batches[1], overlayBuffer(s, d, mid.batches[1]), 0);
            byte[] refOld = image(s, d, mesh(s, d, op, ou, oc), null, 0, 0);
            System.out.println("  diag " + sc.name() + ": old vs new states " + TerrainWorldReplay.diffPixels(ref, refOld) + " px, mid vs masked floor "
                    + TerrainWorldReplay.diffPixels(floorImg, mi) + " px, mid batch quads " + mid.batches[1].vertices);
            check("scene " + sc.name() + ": negative control, mid-way differs from both states (" + TerrainWorldReplay.diffPixels(ref, mi) + " / "
                    + TerrainWorldReplay.diffPixels(refOld, mi) + " px)", TerrainWorldReplay.diffPixels(ref, mi) > 0 && TerrainWorldReplay.diffPixels(refOld, mi) > 0);
            rest.free();
            mid.free();
        } else {
            byte[] ref = image(s, d, mesh(s, d, op, ou, oc), null, 0, 0);
            AnimOverlay hold = sceneOverlay(sc, 0, true);
            byte[] ov = image(s, d, floorOnly, hold.batches[1], overlayBuffer(s, d, hold.batches[1]), 0);
            int diff = maxChannelDiff(ref, ov);
            check("scene " + sc.name() + " (flat texel): the old state == the overlay's first frame, max channel diff " + diff + " in " + TerrainWorldReplay.diffPixels(ref, ov) + " px (<= " + sc.tol() + ")", diff <= sc.tol());
            hold.free();
        }
    }

    // ------------------------------------------------------------------------------------------------ part 2: pixels

    static final int SX = 0, SY = 64, SZ = 0; // the section
    static final double CX = 11, CZ = 12; // camera (exactly representable)
    static double CY = 66.5;
    static float PITCH = 0.15f; // a scene whose content sits inside a block (cauldron) looks down from CY = 72, PITCH 0.99, else the near wall hides it

    /** floor: top faces of the blocks y = 64, x/z 4..12 of the section, flat-lit, up shade */
    static void floor(List<float[]> pos, List<float[]> uv, List<Integer> col) {
        for (int x = 4; x <= 12; x++)
            for (int z = 4; z <= 12; z++) {
                pos.add(new float[]{x, 1, z, x, 1, z + 1, x + 1, 1, z + 1, x + 1, 1, z});
                uv.add(new float[]{texU(0), texV(0), texU(0), texV(16), texU(16), texV(16), texU(16), texV(0)});
                col.add(rgba(1f));
            }
    }

    /** the mesher's write of a static model at block (bx, by, bz): x = (bx & 15) + model x, flat light, face shade */
    static void staticModel(Baked m, int bx, int by, int bz, List<float[]> pos, List<float[]> uv, List<Integer> col) {
        AnimQuads q = capture(m, bx, by, bz, 1);
        for (int k = 0; k < q.count; k++) {
            float[] p = new float[12], t = new float[8];
            for (int i = 0; i < 4; i++) {
                p[i * 3] = q.baseX + q.pos[k * 12 + i * 3];
                p[i * 3 + 1] = q.baseY + q.pos[k * 12 + i * 3 + 1];
                p[i * 3 + 2] = q.baseZ + q.pos[k * 12 + i * 3 + 2];
                t[i * 2] = q.uv[(k * 4 + i) * 2];
                t[i * 2 + 1] = q.uv[(k * 4 + i) * 2 + 1];
            }
            pos.add(p);
            uv.add(t);
            col.add(q.color[k * 4]);
        }
    }

    /** CompressedVertexBuilder.vertex for every quad into a new host buffer; returns {buffer, quads} */
    static long[] mesh(MemoryStack s, TerrainWorldReplay.Dev d, List<float[]> pos, List<float[]> uv, List<Integer> col) {
        int n = Math.max(1, pos.size());
        TerrainWorldReplay.HostBuf h = TerrainWorldReplay.hostBuf(s, d, n * 64L, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
        VertexBuilder.CompressedVertexBuilder vb = new VertexBuilder.CompressedVertexBuilder();
        for (int k = 0; k < pos.size(); k++)
            for (int i = 0; i < 4; i++)
                vb.vertex(h.ptr() + (k * 4L + i) * 16, pos.get(k)[i * 3], pos.get(k)[i * 3 + 1], pos.get(k)[i * 3 + 2], col.get(k),
                        uv.get(k)[i * 2], uv.get(k)[i * 2 + 1], LIGHT, 0);
        return new long[]{h.buf(), pos.size()};
    }

    /** the overlay batch copied into a host buffer (Drawer's vertex ring stand-in) */
    static long overlayBuffer(MemoryStack s, TerrainWorldReplay.Dev d, AnimBatch b) {
        TerrainWorldReplay.HostBuf h = TerrainWorldReplay.hostBuf(s, d, Math.max(64, b.bytes), VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
        MemoryUtil.memCopy(b.address(), h.ptr(), b.bytes);
        return h.buf();
    }

    /** one image: section mesh (per-area draw, origin = section) then optionally the overlay as AnimRenderer.drawLayer draws it */
    static byte[] image(MemoryStack outer, TerrainWorldReplay.Dev d, long[] mesh, AnimBatch overlay, long overlayBuf, int originShift) {
        try (MemoryStack s = outer.push()) {
            TerrainWorldReplay.Frame fr = new TerrainWorldReplay.Frame();
            double dx = 8.5 - (CX - SX), dz = 8.5 - (CZ - SZ);
            float yaw = (float) Math.atan2(-dx, dz) + (float) Math.PI;
            fr.mvp = new Matrix4f().perspective((float) Math.toRadians(70), 1f, 0.05f, 1200f, true).rotateX(PITCH).rotateY(yaw);
            fr.uboOffset = 0;
            TerrainWorldReplay.Counts c = new TerrainWorldReplay.Counts();
            VkCommandBuffer cmd = TerrainWorldReplay.beginOnce(s, d);
            VkClearValue.Buffer clear = VkClearValue.calloc(2, s);
            clear.get(0).color().float32(3, 1f);
            clear.get(1).depthStencil().depth(1f);
            VkRenderPassBeginInfo rb = VkRenderPassBeginInfo.calloc(s).sType$Default().renderPass(d.rp).framebuffer(d.fb).pClearValues(clear);
            rb.renderArea().extent().set(TerrainWorldReplay.W, TerrainWorldReplay.H);
            vkCmdBeginRenderPass(cmd, rb, VK_SUBPASS_CONTENTS_INLINE);
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, d.pipeOldOpaque);
            vkCmdBindIndexBuffer(cmd, d.quadsIdx.buf(), 0, VK_INDEX_TYPE_UINT16);
            float po = TerrainWorldReplay.POS_BASE;
            // the static section: per-area path, the section as its own area (offset 0)
            nvkCmdBindVertexBuffers(cmd, 0, 1, s.npointer(mesh[0]), s.npointer(0));
            TerrainWorldReplay.push(s, d, SX + po - CX, SY + po - CY, SZ + po - CZ, c);
            TerrainWorldReplay.bindUbos(s, d, fr, TerrainWorldReplay.L_CUTOUT_MIPPED, c);
            if (mesh[1] > 0) vkCmdDrawIndexed(cmd, (int) mesh[1] * 6, 1, 0, 0, 0);
            if (overlay != null && overlay.vertices > 0) { // = AnimRenderer.drawLayer
                TerrainWorldReplay.bindUbos(s, d, fr, TerrainWorldReplay.L_CUTOUT_MIPPED, c);
                nvkCmdBindVertexBuffers(cmd, 0, 1, s.npointer(overlayBuf), s.npointer(0));
                for (int r = 0; r < overlay.runs; r++) {
                    TerrainWorldReplay.push(s, d, overlay.runX[r] + originShift + po - CX, overlay.runY[r] + po - CY, overlay.runZ[r] + po - CZ, c);
                    vkCmdDrawIndexed(cmd, overlay.runVertices[r] / 4 * 6, 1, 0, overlay.runFirst[r], 0);
                }
            }
            vkCmdEndRenderPass(cmd);
            VkBufferImageCopy.Buffer r = VkBufferImageCopy.calloc(1, s);
            r.get(0).imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            r.get(0).imageExtent().set(TerrainWorldReplay.W, TerrainWorldReplay.H, 1);
            vkCmdCopyImageToBuffer(cmd, d.color[0], VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, d.readback.buf(), r);
            VkBufferMemoryBarrier.Buffer hb = VkBufferMemoryBarrier.calloc(1, s).sType$Default().srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).buffer(d.readback.buf()).size(VK_WHOLE_SIZE);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, null, hb, null);
            TerrainWorldReplay.submitWait(s, d, cmd);
            byte[] px = new byte[TerrainWorldReplay.W * TerrainWorldReplay.H * 4];
            MemoryUtil.memByteBuffer(d.readback.ptr(), px.length).get(px);
            return px;
        }
    }

    static int maxChannelDiff(byte[] a, byte[] b) {
        int m = 0;
        for (int i = 0; i < a.length; i++) m = Math.max(m, Math.abs((a[i] & 0xFF) - (b[i] & 0xFF)));
        return m;
    }

    static Map<String, String> door(String half, boolean open) {
        return props("facing", "east", "hinge", "left", "half", half, "open", "" + open, "powered", "false");
    }

    /** the overlay of both door halves (closed -> open) advanced to the hold frame (hold = true) or to f (progress 0..1) */
    static AnimOverlay doorOverlay(double progress, boolean hold) throws Exception {
        AnimSectionMask.clear();
        AnimOverlay o = new AnimOverlay(new VertexBuilder.CompressedVertexBuilder(), 16, false, NO_REMESH);
        for (String half : new String[]{"lower", "upper"}) {
            int by = half.equals("lower") ? 65 : 66;
            AnimQuads q = capture(bake("oak_door", door(half, true)), 8, by, 8, 1);
            AnimParts p = new AnimParts();
            p.set(AnimKind.DOOR, state("minecraft:oak_door", AnimKind.DOOR, door(half, false)), state("minecraft:oak_door", AnimKind.DOOR, door(half, true)));
            o.start(8, by, 8, q, p, 10, AnimEasing.LINEAR, 0);
        }
        o.frame(0);
        if (!hold) {
            o.onSectionBuilt(0, 64, 0, AnimSectionMask.bitsFor(0, 64, 0));
            o.frame(1); // RUNNING from tick 1, 10 ticks, linear
            if (progress > 0) o.frame(1 + 10 * progress);
        }
        return o;
    }

    static void pixels() throws Exception {
        String icd = System.getenv("VK_DRIVER_FILES");
        if (icd == null || !icd.toLowerCase().contains("lvp")) throw new IllegalStateException("refusing to run: VK_DRIVER_FILES must point at lavapipe");
        String base = ShaderLoadUtil.class.getResource("/assets/vulkanmod").toExternalForm() + "/shaders/basic";
        ByteBuffer[] code = {
                TerrainWorldReplay.spirv(base, "terrain", "terrain", SPIRVUtils.ShaderKind.VERTEX_SHADER),
                TerrainWorldReplay.spirv(base, "terrain_world", "terrain_world", SPIRVUtils.ShaderKind.VERTEX_SHADER),
                TerrainWorldReplay.spirv(base, "terrain", "terrain", SPIRVUtils.ShaderKind.FRAGMENT_SHADER),
                TerrainWorldReplay.spirv(base, "terrain_early_z", "terrain_early_z", SPIRVUtils.ShaderKind.FRAGMENT_SHADER)};
        try (MemoryStack s = MemoryStack.stackPush()) {
            Float16Repro.init(s);
            TerrainWorldReplay.Dev d = TerrainWorldReplay.device(s, Float16Repro.phys, code, 0);
            if (d.dev == null) {
                System.out.println("# animreplay pixels SKIP tier=" + d.tier);
                return;
            }
            int before = Float16Repro.ERRORS.size();
            for (boolean flat : new boolean[]{false, true}) {
                flatTexel = flat;
                List<float[]> fp = new ArrayList<>(), fu = new ArrayList<>();
                List<Integer> fc = new ArrayList<>();
                floor(fp, fu, fc);
                long[] floorOnly = mesh(s, d, fp, fu, fc);
                List<float[]> op = new ArrayList<>(fp), ou = new ArrayList<>(fu);
                List<Integer> oc = new ArrayList<>(fc);
                List<float[]> cp = new ArrayList<>(fp), cu = new ArrayList<>(fu);
                List<Integer> cc = new ArrayList<>(fc);
                for (String half : new String[]{"lower", "upper"}) {
                    int by = half.equals("lower") ? 65 : 66;
                    staticModel(bake("oak_door", door(half, true)), 8, by, 8, op, ou, oc);
                    staticModel(bake("oak_door", door(half, false)), 8, by, 8, cp, cu, cc);
                }
                long[] openMesh = mesh(s, d, op, ou, oc), closedMesh = mesh(s, d, cp, cu, cc);
                byte[] floorImg = image(s, d, floorOnly, null, 0, 0);
                if (!flat) {
                    byte[] ref = image(s, d, openMesh, null, 0, 0);
                    AnimOverlay rest = doorOverlay(1.0, false);
                    AnimBatch rb = rest.batches[1];
                    byte[] ov = image(s, d, floorOnly, rb, overlayBuffer(s, d, rb), 0);
                    int doorPx = TerrainWorldReplay.diffPixels(ref, floorImg);
                    check("scene: the open door covers " + doorPx + " px over the floor", doorPx > 2000);
                    check("static open door == masked section + overlay at progress 1.0, SHA-identical (" + TerrainWorldReplay.diffPixels(ref, ov) + " px differ)",
                            Arrays.equals(TerrainWorldReplay.sha(ref), TerrainWorldReplay.sha(ov)));
                    byte[] shifted = image(s, d, floorOnly, rb, overlayBuffer(s, d, rb), 1);
                    check("negative control: overlay with a section origin one block off differs (" + TerrainWorldReplay.diffPixels(ref, shifted) + " px)",
                            TerrainWorldReplay.diffPixels(ref, shifted) > 100);
                    AnimOverlay mid = doorOverlay(0.5, false);
                    byte[] mi = image(s, d, floorOnly, mid.batches[1], overlayBuffer(s, d, mid.batches[1]), 0);
                    check("negative control: mid-swing differs from both end states (" + TerrainWorldReplay.diffPixels(ref, mi) + " px)",
                            TerrainWorldReplay.diffPixels(ref, mi) > 500);
                    rest.free();
                    mid.free();
                } else {
                    byte[] ref = image(s, d, closedMesh, null, 0, 0);
                    AnimOverlay hold = doorOverlay(0, true);
                    AnimBatch hb = hold.batches[1];
                    byte[] ov = image(s, d, floorOnly, hb, overlayBuffer(s, d, hb), 0);
                    int diff = maxChannelDiff(ref, ov);
                    check("flat texel: static closed door == overlay's first frame (open model at the hold pose), max channel diff "
                            + diff + " (<= 1: colour rounding of the shade ratio), " + TerrainWorldReplay.diffPixels(ref, ov) + " px not bit-equal", diff <= 1);
                    AnimOverlay rest = doorOverlay(1.0, false);
                    byte[] ref2 = image(s, d, openMesh, null, 0, 0);
                    byte[] ov2 = image(s, d, floorOnly, rest.batches[1], overlayBuffer(s, d, rest.batches[1]), 0);
                    check("flat texel: static open door == overlay at progress 1.0, SHA-identical", Arrays.equals(TerrainWorldReplay.sha(ref2), TerrainWorldReplay.sha(ov2)));
                    hold.free();
                    rest.free();
                }
                for (Scene sc : scenes()) sceneChecks(s, d, flat, sc, fp, fu, fc, floorOnly, floorImg);
            }
            d.close();
            int errs = Float16Repro.ERRORS.size() - before;
            for (String e : Float16Repro.ERRORS.subList(before, Math.min(Float16Repro.ERRORS.size(), before + 5)))
                System.out.println("  ! vk " + e.substring(0, Math.min(240, e.length())).replace("\n", " "));
            check("validation (" + TerrainWorldReplay.MODE + "): 0 errors (" + errs + ")", errs == 0);
        }
    }

    public static void main(String[] args) throws Exception {
        poses();
        pixels();
        System.out.println("# animreplay " + (fail == 0 ? "PASS " : "FAIL ") + pass + "/" + (pass + fail));
        System.exit(fail == 0 ? 0 : 1);
    }
}
