package dev.elemore.iroh.lod.seed;

import net.minecraft.util.CubicSpline;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import net.minecraft.world.level.levelgen.synth.ImprovedNoise;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * A dimension's density functions as the flat program the native backend evaluates (docs/RUST_PLAN.md R4,
 * {@code native/vista-native/src/density.rs}). It is taken from the game's own <em>wired</em> router, after
 * {@link RandomState} bound every noise to its seeded instance, so the program carries each octave's offsets and
 * permutation exactly as the game made them; nothing is re-derived from the seed on the native side.
 *
 * <p>Function types the native side doesn't know (other mods' own types, or a router another mod replaced with
 * compiled classes) make {@link #export} throw {@link Unsupported}; that dimension then keeps the Java generator.</p>
 */
public final class GraphExport {
    /** Roots in the program, by index. */
    public static final int ROOT_FINAL = 0, ROOT_INITIAL_NO_JAGGEDNESS = 1;
    /** How each root is evaluated: the final density per block in a noise chunk (1), the initial one per point (0). */
    private static final int[] ROOT_CONTEXT = {1, 0};

    public static final class Unsupported extends Exception {
        public Unsupported(String what) {
            super(what);
        }
    }

    private final Map<PerlinNoise, Integer> perlins = new IdentityHashMap<>();
    private final List<PerlinNoise> perlinList = new ArrayList<>();
    private final Map<NormalNoise, Integer> normals = new IdentityHashMap<>();
    private final List<NormalNoise> normalList = new ArrayList<>();
    private final Map<BlendedNoise, Integer> blended = new IdentityHashMap<>();
    private final List<BlendedNoise> blendedList = new ArrayList<>();
    private final Map<DensityFunction, Integer> nodes = new IdentityHashMap<>();
    private final ByteArrayOutputStream nodeBytes = new ByteArrayOutputStream();
    private int nodeCount;

    private GraphExport() {}

    /** The program for a random state's router: roots {@link #ROOT_FINAL} and {@link #ROOT_INITIAL_NO_JAGGEDNESS}. */
    public static byte[] export(RandomState rs) throws Unsupported {
        return export(new DensityFunction[]{rs.router().finalDensity(), rs.router().initialDensityWithoutJaggedness()}, ROOT_CONTEXT);
    }

    /** Any functions as roots, each with its context (0 per point, 1 per block in a noise chunk): tests. */
    static byte[] export(DensityFunction[] roots, int[] contexts) throws Unsupported {
        GraphExport e = new GraphExport();
        int[] ids = new int[roots.length];
        for (int i = 0; i < roots.length; i++) ids[i] = e.node(roots[i], 0);
        return e.finish(ids, contexts);
    }

    // ---------------------------------------------------------------- nodes (children first)

    private int node(DensityFunction f, int depth) throws Unsupported {
        if (depth > 512) throw new Unsupported("density graph deeper than 512");
        f = unwrap(f);
        Integer known = nodes.get(f);
        if (known != null) return known;
        Out o = new Out();
        int d = depth + 1;
        if (f instanceof DensityFunctions.Constant c) o.u8(0).f64(c.value());
        else if (f == DensityFunctions.BlendAlpha.INSTANCE) o.u8(0).f64(1.0);
        else if (f == DensityFunctions.BlendOffset.INSTANCE || f == DensityFunctions.BeardifierMarker.INSTANCE) o.u8(0).f64(0.0);
        else if (f instanceof DensityFunctions.YClampedGradient y) o.u8(1).i32(y.fromY()).i32(y.toY()).f64(y.fromValue()).f64(y.toValue());
        else if (f instanceof DensityFunctions.Noise n) {
            if (n.noise().noise() == null) o.u8(0).f64(0.0);
            else o.u8(2).u32(normal(n.noise().noise())).f64(n.xzScale()).f64(n.yScale());
        } else if (f instanceof DensityFunctions.ShiftA s) shift(o, 3, s.offsetNoise());
        else if (f instanceof DensityFunctions.ShiftB s) shift(o, 4, s.offsetNoise());
        else if (f instanceof DensityFunctions.Shift s) shift(o, 5, s.offsetNoise());
        else if (f instanceof DensityFunctions.ShiftedNoise s) {
            int sx = node(s.shiftX(), d), sy = node(s.shiftY(), d), sz = node(s.shiftZ(), d);
            if (s.noise().noise() == null) o.u8(0).f64(0.0);
            else o.u8(6).u32(sx).u32(sy).u32(sz).f64(s.xzScale()).f64(s.yScale()).u32(normal(s.noise().noise()));
        } else if (f instanceof DensityFunctions.Ap2 a) {
            int x = node(a.argument1(), d), y = node(a.argument2(), d);
            int type = switch (a.type()) {
                case ADD -> 0;
                case MUL -> 1;
                case MIN -> 2;
                case MAX -> 3;
            };
            o.u8(7).u8(type).u32(x).u32(y).f64(a.argument2().minValue()).f64(a.argument2().maxValue());
        } else if (f instanceof DensityFunctions.MulOrAdd m) {
            int in = node(m.input(), d);
            o.u8(8).u8(m.specificType() == DensityFunctions.MulOrAdd.Type.MUL ? 0 : 1).u32(in).f64(m.argument());
        } else if (f instanceof DensityFunctions.Mapped m) {
            int in = node(m.input(), d);
            o.u8(9).u8(m.type().ordinal()).u32(in);
        } else if (f instanceof DensityFunctions.Clamp c) {
            int in = node(c.input(), d);
            o.u8(10).u32(in).f64(c.minValue()).f64(c.maxValue());
        } else if (f instanceof DensityFunctions.RangeChoice r) {
            int in = node(r.input(), d), a = node(r.whenInRange(), d), b = node(r.whenOutOfRange(), d);
            o.u8(11).u32(in).f64(r.minInclusive()).f64(r.maxExclusive()).u32(a).u32(b);
        } else if (f instanceof DensityFunctions.Spline s) {
            Out sp = new Out();
            spline(sp, s.spline(), d);
            o.u8(12).raw(sp);
        } else if (f instanceof DensityFunctions.Marker m) {
            int in = node(m.wrapped(), d);
            int op = switch (m.type()) {
                case Interpolated -> 13;
                case FlatCache -> 14;
                case Cache2D -> 15;
                case CacheOnce -> 16;
                case CacheAllInCell -> 17;
            };
            o.u8(op).u32(in);
        } else if (f instanceof DensityFunctions.BlendDensity b) o.u8(18).u32(node(b.input(), d));
        else if (f instanceof DensityFunctions.WeirdScaledSampler w) {
            int in = node(w.input(), d);
            if (w.noise().noise() == null) o.u8(0).f64(0.0);
            else o.u8(19).u32(in).u32(normal(w.noise().noise())).u8("type_2".equals(w.rarityValueMapper().getSerializedName()) ? 2 : 1);
        } else if (f instanceof BlendedNoise b) o.u8(20).u32(blended(b));
        else if (!larion(f, o, d)) throw new Unsupported(f.getClass().getName());
        int id = nodeCount++;
        nodeBytes.writeBytes(o.bytes());
        nodes.put(f, id);
        return id;
    }

    /**
     * Holders, and C2ME's compiled functions (its density compiler, MIT): C2ME compiles the wired router after the game
     * seeded it and keeps each function's original as {@code blendingFallback}, which is the tree exported here.
     */
    private static DensityFunction unwrap(DensityFunction f) throws Unsupported {
        for (int guard = 0; guard < 64; guard++) {
            if (f instanceof DensityFunctions.HolderHolder h) {
                f = h.function().value();
                continue;
            }
            if (!f.getClass().getName().startsWith("com.ishland.c2me.")) return f;
            DensityFunction original = null;
            for (Class<?> c = f.getClass(); c != null && original == null; c = c.getSuperclass()) {
                try {
                    java.lang.reflect.Field fb = c.getDeclaredField("blendingFallback");
                    fb.setAccessible(true);
                    if (fb.get(f) instanceof java.util.function.Supplier<?> sup && sup.get() instanceof DensityFunction df) original = df;
                } catch (NoSuchFieldException ignored) {
                } catch (ReflectiveOperationException | RuntimeException e) {
                    throw new Unsupported(f.getClass().getName() + " (no original: " + e + ")");
                }
            }
            if (original == null || original == f) throw new Unsupported(f.getClass().getName());
            f = original;
        }
        throw new Unsupported("density function wrapped more than 64 deep");
    }

    /**
     * Larion's density types (Apache-2.0; the pack's overworld terrain is Larion's). Matched by class name and read
     * through their record components, so Vista needs no compile-time dependency on Larion.
     */
    private boolean larion(DensityFunction f, Out o, int d) throws Unsupported {
        String cn = f.getClass().getName();
        if (!cn.startsWith("com.badgerson.larion.density_function_types.")) return false;
        String type = cn.substring(cn.lastIndexOf('.') + 1);
        DensityFunction[] c = components(f);
        switch (type) {
            case "Division" -> {
                int a = node(c[0], d), b = node(c[1], d);
                o.u8(40).u32(a).u32(b);
            }
            case "FlatDomainWarp" -> {
                int in = node(c[0], d), wx = node(c[1], d), wz = node(c[2], d);
                o.u8(41).u32(in).u32(wx).u32(wz);
            }
            case "Signum" -> o.u8(42).u32(node(c[0], d));
            case "Sine" -> o.u8(43).u32(node(c[0], d));
            case "Sqrt" -> o.u8(44).u32(node(c[0], d));
            case "XCoord" -> o.u8(45);
            case "ZCoord" -> o.u8(46);
            default -> {
                return false;
            }
        }
        return true;
    }

    /** A record density function's density-function components, in declaration order. */
    private static DensityFunction[] components(DensityFunction f) throws Unsupported {
        var rc = f.getClass().getRecordComponents();
        if (rc == null) throw new Unsupported(f.getClass().getName() + " (not a record)");
        List<DensityFunction> out = new ArrayList<>();
        for (var r : rc) {
            try {
                Object v = r.getAccessor().invoke(f);
                if (v instanceof DensityFunction df) out.add(df);
                else throw new Unsupported(f.getClass().getName() + "." + r.getName() + " is not a density function");
            } catch (ReflectiveOperationException e) {
                throw new Unsupported(f.getClass().getName() + ": " + e);
            }
        }
        return out.toArray(DensityFunction[]::new);
    }

    private void shift(Out o, int op, DensityFunction.NoiseHolder h) {
        if (h.noise() == null) o.u8(0).f64(0.0);
        else o.u8(op).u32(normal(h.noise()));
    }

    private void spline(Out o, CubicSpline<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate> s, int depth) throws Unsupported {
        if (s instanceof CubicSpline.Constant<?, ?> c) {
            o.u8(0).f32(c.value());
        } else if (s instanceof CubicSpline.Multipoint<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate> m) {
            int coord = node(m.coordinate().function().value(), depth + 1);
            float[] loc = m.locations(), der = m.derivatives();
            o.u8(1).u32(coord).u32(loc.length);
            for (float v : loc) o.f32(v);
            for (float v : der) o.f32(v);
            for (CubicSpline<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate> v : m.values()) spline(o, v, depth + 1);
        } else throw new Unsupported("spline " + s.getClass().getName());
    }

    // ---------------------------------------------------------------- noises

    private int perlin(PerlinNoise p) {
        Integer known = perlins.get(p);
        if (known != null) return known;
        perlins.put(p, perlinList.size());
        perlinList.add(p);
        return perlinList.size() - 1;
    }

    private int normal(NormalNoise n) {
        Integer known = normals.get(n);
        if (known != null) return known;
        perlin(n.first);
        perlin(n.second);
        normals.put(n, normalList.size());
        normalList.add(n);
        return normalList.size() - 1;
    }

    private int blended(BlendedNoise b) {
        Integer known = blended.get(b);
        if (known != null) return known;
        perlin(b.minLimitNoise);
        perlin(b.maxLimitNoise);
        perlin(b.mainNoise);
        blended.put(b, blendedList.size());
        blendedList.add(b);
        return blendedList.size() - 1;
    }

    private byte[] finish(int[] roots, int[] contexts) {
        Out o = new Out();
        o.u32(0x3147_4456); // "VDG1"
        o.u32(perlinList.size());
        for (PerlinNoise p : perlinList) {
            o.f64(p.lowestFreqInputFactor).f64(p.lowestFreqValueFactor);
            ImprovedNoise[] levels = p.noiseLevels;
            o.u32(levels.length);
            for (int i = 0; i < levels.length; i++) {
                ImprovedNoise n = levels[i];
                if (n == null) {
                    o.u8(0);
                    continue;
                }
                o.u8(1).f64(p.amplitudes.getDouble(i)).f64(n.xo).f64(n.yo).f64(n.zo);
                o.raw(n.p);
            }
        }
        o.u32(normalList.size());
        for (NormalNoise n : normalList) o.f64(n.valueFactor).u32(perlins.get(n.first)).u32(perlins.get(n.second));
        o.u32(blendedList.size());
        for (BlendedNoise b : blendedList)
            o.u32(perlins.get(b.minLimitNoise)).u32(perlins.get(b.maxLimitNoise)).u32(perlins.get(b.mainNoise))
                    .f64(b.xzMultiplier).f64(b.yMultiplier).f64(b.xzFactor).f64(b.yFactor).f64(b.smearScaleMultiplier);
        o.u32(nodeCount);
        o.raw(nodeBytes.toByteArray());
        o.u32(roots.length);
        for (int i = 0; i < roots.length; i++) o.u32(roots[i]).u8(contexts[i]);
        return o.bytes();
    }

    /** Little-endian writer. */
    private static final class Out {
        private final ByteArrayOutputStream b = new ByteArrayOutputStream();
        private final ByteBuffer scratch = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);

        Out u8(int v) {
            b.write(v);
            return this;
        }

        Out u32(int v) {
            scratch.clear();
            b.write(scratch.putInt(v).array(), 0, 4);
            return this;
        }

        Out i32(int v) {
            return u32(v);
        }

        Out f32(float v) {
            return u32(Float.floatToRawIntBits(v));
        }

        Out f64(double v) {
            scratch.clear();
            b.write(scratch.putLong(Double.doubleToRawLongBits(v)).array(), 0, 8);
            return this;
        }

        Out raw(byte[] v) {
            b.writeBytes(v);
            return this;
        }

        Out raw(Out o) {
            return raw(o.bytes());
        }

        byte[] bytes() {
            return b.toByteArray();
        }
    }
}
