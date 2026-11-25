// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista's VkShaderSource (owner code), relicensed into Iroh (card VL-6).

package dev.elemore.iroh.lod.render;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * VL-6: Distant Terrain's programs (GLSL 450 for Iroh's gpu layer), generated from Vista's GL shader files, carried into
 * Iroh unchanged under {@code assets/iroh/shaders/lod} (so the shaders keep their GL form for the shader-pack path, VL-9).
 * Pure Java (no GL, no device).
 * <p>Rewrites, in order:</p>
 * <ol>
 *   <li>{@code #include} expanded like {@link Shader}; {@code #version 460} -> 450; extra {@code #define}s after it and
 *       {@code #define NAME value} overrides (e.g. a smaller {@code REGION} on a memory rung).</li>
 *   <li>Vulkan built-ins: {@code gl_VertexID} -> {@code gl_VertexIndex}; {@code gl_BaseInstance} / {@code gl_InstanceID}
 *       -> {@code gl_InstanceIndex} (every LOD command draws one instance, so the instance index IS the base instance).</li>
 *   <li>Textures api 4 v1 has no counterpart for become storage buffers with accessors: the loaded-chunk mask and the
 *       section fade (usampler2D / usampler3D, {@code vk/coverage_buffers.glsl}), the Hi-Z pyramid (sampler2D with mips,
 *       {@code vk/hiz.glsl}: a float buffer, level after level).</li>
 *   <li>Storage buffers remapped to the dense {@code set 0} order Iroh binds (the program's list); declared but unused
 *       ones get slots past the layout (never statically used, so never bound).</li>
 *   <li>Loose uniforms (GL default block; illegal in Vulkan GLSL) gathered into ONE std430 struct per program (the same
 *       in every stage), read from a storage buffer {@code vistaU[]} indexed by a 4-byte push constant: each dispatch / draw
 *       writes its own element, so several uses per frame never overwrite each other ({@link Layout} writes them).</li>
 *   <li>Samplers get bindings after the storage buffers, in first-seen order across the stages.</li>
 *   <li>Varyings get locations by name (vertex outputs in order, fragment inputs matched by name).</li>
 * </ol>
 */
public final class LodShaderSource {
    private LodShaderSource() {}

    /** The mesh program alone (lodMeshTest): {@link LodPrograms#MESH} bindings. */
    public static Program meshProgram() {
        return compute("mesh", "mesh.comp", LodPrograms.MESH, Map.of());
    }

    // ------------------------------------------------------------------------------------------------ programs

    /** A generated program: one source per stage, the uniform layout (null when none), storage and sampler counts. */
    public static final class Program {
        public final String name;
        public final String[] stages;
        public final Layout uniforms;
        /** Storage buffers of the program's list, plus one for the uniform block when {@link #uniforms} is set (the last). */
        public final int storage;
        public final List<String> samplers;

        Program(String name, String[] stages, Layout uniforms, int storage, List<String> samplers) {
            this.name = name;
            this.stages = stages;
            this.uniforms = uniforms;
            this.storage = storage;
            this.samplers = samplers;
        }

        public int pushBytes() {
            return uniforms == null ? 0 : 4;
        }
    }

    /**
     * @param glBindings the GL binding numbers of the storage buffers in the order they will be bound
     * @param defines    extra defines ({@code NAME -> value}, value may be empty); an existing {@code #define NAME} is replaced
     */
    public static Program compute(String name, String file, int[] glBindings, Map<String, String> defines) {
        return build(name, new String[]{file}, glBindings, defines);
    }

    public static Program graphics(String name, String vertexFile, String fragmentFile, int[] glBindings, Map<String, String> defines) {
        return build(name, new String[]{vertexFile, fragmentFile}, glBindings, defines);
    }

    private static final Pattern UNIFORM = Pattern.compile("(?m)^\\s*uniform\\s+(\\w+)\\s+(\\w+)\\s*(\\[\\s*(\\d+)\\s*\\])?\\s*;[^\\n]*$");
    private static final Pattern BINDING = Pattern.compile("layout\\s*\\(\\s*std430\\s*,\\s*binding\\s*=\\s*(\\d+)\\s*\\)");
    private static final Pattern VARYING = Pattern.compile("(?m)^\\s*((?:flat|smooth|noperspective)\\s+)?(in|out)\\s+(\\w+)\\s+(\\w+)\\s*;");
    private static final Set<String> OPAQUE = Set.of("sampler2D", "usampler2D", "isampler2D", "sampler3D", "usampler3D", "isampler3D",
            "image2D", "uimage2D");

    static Program build(String name, String[] files, int[] glBindings, Map<String, String> defines) {
        int n = files.length;
        String[] src = new String[n];
        for (int i = 0; i < n; i++) src[i] = vulkanize(expand(files[i]), defines);
        // uniforms and samplers, program-wide (first-seen order)
        LinkedHashMap<String, String[]> uniforms = new LinkedHashMap<>(); // name -> {type, count}
        List<String> samplers = new ArrayList<>();
        for (String s : src) {
            Matcher m = UNIFORM.matcher(s);
            while (m.find()) {
                String type = m.group(1), nm = m.group(2), cnt = m.group(4) == null ? "0" : m.group(4);
                if (OPAQUE.contains(type)) {
                    if (type.startsWith("image") || type.startsWith("uimage")) throw new IllegalStateException(name + ": storage image " + nm + " has no api 4 path");
                    if (!samplers.contains(nm)) samplers.add(nm);
                    continue;
                }
                String[] prev = uniforms.putIfAbsent(nm, new String[]{type, cnt});
                if (prev != null && (!prev[0].equals(type) || !prev[1].equals(cnt)))
                    throw new IllegalStateException(name + ": uniform " + nm + " declared differently in two stages");
            }
        }
        Layout layout = uniforms.isEmpty() ? null : Layout.of(uniforms);
        int storage = glBindings.length + (layout == null ? 0 : 1);
        Map<Integer, Integer> map = new HashMap<>();
        for (int i = 0; i < glBindings.length; i++) map.put(glBindings[i], i);
        Map<String, Integer> vsOut = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            String s = src[i];
            // storage buffers
            Matcher b = BINDING.matcher(s);
            StringBuilder out = new StringBuilder();
            while (b.find()) {
                int from = Integer.parseInt(b.group(1));
                Integer to = map.get(from);
                int slot = to != null ? to : 40 + from; // declared, not bound by this program
                b.appendReplacement(out, "layout(std430, set = 0, binding = " + slot + ")");
            }
            b.appendTail(out);
            s = out.toString();
            // uniforms out, samplers bound
            Matcher u = UNIFORM.matcher(s);
            out = new StringBuilder();
            while (u.find()) {
                String type = u.group(1), nm = u.group(2);
                String repl = OPAQUE.contains(type) ? "layout(set = 0, binding = " + (storage + samplers.indexOf(nm)) + ") uniform " + type + " " + nm + ";" : "";
                u.appendReplacement(out, Matcher.quoteReplacement(repl));
            }
            u.appendTail(out);
            s = out.toString();
            // varyings
            boolean vertex = n == 2 && i == 0, fragment = n == 2 && i == 1;
            if (vertex || fragment) {
                Matcher v = VARYING.matcher(s);
                out = new StringBuilder();
                int fragOut = 0;
                while (v.find()) {
                    String dir = v.group(2), nm = v.group(4);
                    int loc;
                    if (vertex && dir.equals("out")) {
                        loc = vsOut.size();
                        vsOut.put(nm, loc);
                    } else if (fragment && dir.equals("in")) {
                        Integer l = vsOut.get(nm);
                        if (l == null) throw new IllegalStateException(name + ": fragment input " + nm + " is not a vertex output");
                        loc = l;
                    } else if (fragment) loc = fragOut++;
                    else throw new IllegalStateException(name + ": vertex input " + nm + " (vertex pulling only)");
                    v.appendReplacement(out, Matcher.quoteReplacement("layout(location = " + loc + ") " + v.group(0).trim()));
                }
                v.appendTail(out);
                s = out.toString();
            }
            // VL-6: graphics stages only read storage buffers (vertex pulling); without NonWritable a vertex stage needs
            // vertexPipelineStoresAndAtomics (validation, every device Iroh does not enable it on)
            if (vertex || fragment) s = s.replaceAll("(layout\\(std430, set = 0, binding = \\d+\\)) buffer", "$1 readonly buffer");
            if (layout != null) s = insertAfterVersion(s, layout.glsl(glBindings.length));
            src[i] = s;
        }
        return new Program(name, src, layout, storage, List.copyOf(samplers));
    }

    static String vulkanize(String s, Map<String, String> defines) {
        s = s.replace("#version 460", "#version 450");
        StringBuilder extra = new StringBuilder();
        for (var e : defines.entrySet()) {
            Pattern p = Pattern.compile("(?m)^#define\\s+" + Pattern.quote(e.getKey()) + "\\b[^\\n]*$");
            Matcher m = p.matcher(s);
            if (m.find()) s = m.replaceAll(Matcher.quoteReplacement("#define " + e.getKey() + " " + e.getValue()));
            else extra.append("#define ").append(e.getKey()).append(' ').append(e.getValue()).append('\n');
        }
        if (extra.length() > 0) s = insertAfterVersion(s, extra.toString());
        s = s.replaceAll("\\bgl_VertexID\\b", "gl_VertexIndex").replaceAll("\\bgl_BaseInstance\\b", "gl_InstanceIndex")
                .replaceAll("\\bgl_InstanceID\\b", "gl_InstanceIndex");
        // textures api 4 v1 cannot bind -> buffers with accessors
        if (s.contains("uniform usampler2D loadedChunks;")) {
            s = s.replace("uniform usampler2D loadedChunks;", expand("vk/coverage_buffers.glsl"));
            s = s.replaceAll("uniform usampler3D sectionFade;[^\\n]*", "");
            s = s.replace("texelFetch(loadedChunks, ", "loadedFetch(").replace("texelFetch(sectionFade, ", "fadeFetch(");
        }
        if (s.contains("uniform sampler2D hiz;")) {
            s = s.replaceAll("uniform sampler2D hiz;[^\\n]*", Matcher.quoteReplacement(expand("vk/hiz.glsl")));
            s = s.replace("texelFetch(hiz, ", "hizFetch(").replace("textureSize(hiz, ", "hizSize(");
        }
        return s;
    }

    static String insertAfterVersion(String s, String text) {
        int v = s.indexOf("#version");
        int eol = s.indexOf('\n', v);
        return s.substring(0, eol + 1) + text + s.substring(eol + 1);
    }

    static String expand(String file) {
        StringBuilder out = new StringBuilder();
        for (String line : read(file).split("\n", -1)) {
            String t = line.trim();
            if (t.startsWith("#include \"")) out.append(expand(t.substring(10, t.length() - 1))).append('\n');
            else out.append(line).append('\n');
        }
        return out.toString();
    }

    private static String read(String file) {
        try (InputStream in = LodShaderSource.class.getResourceAsStream("/assets/iroh/shaders/lod/" + file)) {
            if (in == null) throw new IllegalStateException("missing shader " + file);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------------------------------------ uniform layout

    /** std430 layout of a program's gathered uniforms, and a writer for one element. */
    public static final class Layout {
        public record Field(String type, int offset, int count, int stride, int size) {}

        public final Map<String, Field> fields;
        public final int stride;
        final String struct;

        private Layout(Map<String, Field> fields, int stride, String struct) {
            this.fields = fields;
            this.stride = stride;
            this.struct = struct;
        }

        static int[] alignSize(String type) {
            return switch (type) {
                case "float", "int", "uint", "bool" -> new int[]{4, 4};
                case "vec2", "ivec2", "uvec2" -> new int[]{8, 8};
                case "vec3", "ivec3", "uvec3" -> new int[]{16, 12};
                case "vec4", "ivec4", "uvec4" -> new int[]{16, 16};
                case "mat4" -> new int[]{16, 64};
                default -> throw new IllegalStateException("uniform type " + type + " has no std430 rule here");
            };
        }

        static Layout of(LinkedHashMap<String, String[]> uniforms) {
            Map<String, Field> f = new LinkedHashMap<>();
            StringBuilder st = new StringBuilder("struct VistaU {\n");
            int off = 0, maxAlign = 4;
            for (var e : uniforms.entrySet()) {
                String type = e.getValue()[0];
                int count = Integer.parseInt(e.getValue()[1]);
                int[] as = alignSize(type);
                int align = as[0], size = as[1];
                int stride = count > 0 ? (size + align - 1) / align * align : 0;
                off = (off + align - 1) / align * align;
                f.put(e.getKey(), new Field(type, off, count, stride, size));
                off += count > 0 ? stride * count : size;
                maxAlign = Math.max(maxAlign, align);
                st.append("    ").append(type.equals("bool") ? "uint" : type).append(' ').append(e.getKey()).append(count > 0 ? "[" + count + "]" : "").append(";\n");
            }
            st.append("};\n");
            int stride = (off + maxAlign - 1) / maxAlign * maxAlign;
            return new Layout(Collections.unmodifiableMap(f), stride, st.toString());
        }

        String glsl(int binding) {
            StringBuilder b = new StringBuilder(struct);
            b.append("layout(std430, set = 0, binding = ").append(binding).append(") readonly buffer VistaUniforms { VistaU vistaU[]; };\n");
            b.append("layout(push_constant) uniform VistaPush { uint uix; } vistaPC;\n");
            for (String nm : fields.keySet()) b.append("#define ").append(nm).append(" (vistaU[vistaPC.uix].").append(nm).append(")\n");
            return b.toString();
        }

        /** One element's bytes; unknown names are ignored (a uniform the generated program optimised away is still listed). */
        public Writer writer() {
            return new Writer(this);
        }
    }

    public static final class Writer {
        final Layout l;
        public final ByteBuffer data;

        Writer(Layout l) {
            this.l = l;
            this.data = ByteBuffer.allocate(l.stride).order(ByteOrder.LITTLE_ENDIAN);
        }

        private int at(String name, int index) {
            Layout.Field f = l.fields.get(name);
            if (f == null) return -1;
            if (f.count() > 0 && (index < 0 || index >= f.count())) throw new IndexOutOfBoundsException(name + "[" + index + "]");
            return f.offset() + index * f.stride();
        }

        public Writer i(String name, int... v) {
            return iAt(name, 0, v);
        }

        public Writer iAt(String name, int index, int... v) {
            int o = at(name, index);
            if (o >= 0) for (int k = 0; k < v.length; k++) data.putInt(o + 4 * k, v[k]);
            return this;
        }

        public Writer f(String name, float... v) {
            return fAt(name, 0, v);
        }

        public Writer fAt(String name, int index, float... v) {
            int o = at(name, index);
            if (o >= 0) for (int k = 0; k < v.length; k++) data.putFloat(o + 4 * k, v[k]);
            return this;
        }

        /** Column-major, like glUniformMatrix4fv(transpose = false). */
        public Writer mat4(String name, float[] m) {
            return f(name, m);
        }

        public boolean has(String name) {
            return l.fields.containsKey(name);
        }
    }
}
