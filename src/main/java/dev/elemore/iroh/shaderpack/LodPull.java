// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.
package dev.elemore.iroh.shaderpack;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * VL-9: the vertex front end of a pack's {@code dh_*} programs on Iroh's LODs. Iris hands a pack's Distant Horizons
 * programs the LOD mesh as compatibility attributes; Iroh has no vertex buffers for LODs (the quads live in the LOD
 * renderer's paged quad heap and every LOD shader pulls them), so a {@code dh_*} vertex stage is compiled in "pull"
 * mode: no vertex inputs, and before the pack's {@code main} one call fills what the attributes would have held,
 * read from the LOD buffers at set 1 bindings 21..26 (the same buffers and bindings as the Vista contract).
 * <p>
 * The interface a pack sees (interoperability names only, written from the public behaviour packs rely on; no Iris or
 * Distant Horizons code): {@code gl_Vertex} = the vertex relative to the camera in world axes (so
 * {@code gbufferModelViewInverse * gl_ModelViewMatrix * gl_Vertex} is the player-space position, as packs compute it),
 * {@code gl_Color} = the face colour with its biome tint, unlit, alpha 1; {@code gl_Normal} = the face normal;
 * {@code gl_MultiTexCoord0} = (0, 0, 0, 1) (LODs carry no texture coordinate); {@code gl_MultiTexCoord1} and
 * {@code 2} = (block, sky) light normalised to texel centres, {@code (level + 0.5) / 16}, with
 * {@code gl_TextureMatrix[0..1]} the identity (the executor supplies them); {@code dhMaterialId} = the DH material
 * class ({@code DH_BLOCK_*} order of {@link StandardMacros}). Other vertex inputs a pack declares read zero.
 * <p>
 * The quad decode and material classes follow Navidson's {@code lib/vista/vertex.glsl} and Iroh's
 * {@code assets/iroh/shaders/lod/lod.vsh} (both owner code relicensed into Iroh under LGPL-3.0-only; NOTICE).
 */
public final class LodPull {

    /** set 1 bindings of the LOD buffers (Vista contract numbers): sections, page table, quads, materials, biomes, faces */
    public static final int SECTIONS = 21, PAGES = 22, QUADS = 23, MATERIALS = 24, BIOMES = 25, FACES = 26;
    /** VL-9 vista path: the coverage mask and fade read as buffers instead of usampler2D / usampler3D */
    public static final int LOADED = 27, FADE = 28;

    /** uniforms the pull reads (supplied per LOD pass by the executor) */
    public static final String CAM_BLOCK = "iroh_LodCamBlock", CAM_FRAC = "iroh_LodCamFrac", MIN_Y = "iroh_LodMinY";

    private static final String[][] BUFFERS = {
            {"IrohLodSections", "uint iroh_lodSections[];", String.valueOf(SECTIONS)},
            {"IrohLodPages", "uint iroh_lodPages[];", String.valueOf(PAGES)},
            {"IrohLodQuads", "uvec2 iroh_lodQuads[];", String.valueOf(QUADS)},
            {"IrohLodMaterials", "uvec4 iroh_lodMaterials[];", String.valueOf(MATERIALS)},
            {"IrohLodBiomes", "uvec4 iroh_lodBiomes[];", String.valueOf(BIOMES)},
            {"IrohLodFaces", "uvec4 iroh_lodFaces[];", String.valueOf(FACES)}};

    private LodPull() {}

    /** Marks a parsed {@code dh_*} vertex stage for pull mode and adds the buffers and uniforms the pull reads. */
    public static void apply(PackGlsl.Unit u) {
        if (u.stage != PackGlsl.Stage.VERTEX)
            return;
        u.lodPull = true;
        java.util.Set<String> declared = new java.util.HashSet<>();
        for (PackGlsl.Decl d : u.decls)
            declared.add(d.kind + ":" + d.type + ":" + d.name);
        for (String[] b : BUFFERS) {
            PackGlsl.Decl d = PackGlsl.implicitDecl("ssbo", b[0], "");
            d.init = "{ " + b[1] + " }";
            d.layout = "std430, binding = " + b[2];
            d.binding = Integer.parseInt(b[2]);
            d.quals.add("readonly");
            u.decls.add(d);
        }
        addUniform(u, "ivec3", CAM_BLOCK);
        addUniform(u, "vec3", CAM_FRAC);
        addUniform(u, "int", MIN_Y);
        boolean hasMaterial = false;
        for (PackGlsl.Decl d : u.decls)
            if (d.kind.equals("in") && d.name.equals("dhMaterialId"))
                hasMaterial = true;
        if (!hasMaterial && u.uses("dhMaterialId")) // Iris declares it for the pack: an int attribute
            u.decls.add(PackGlsl.implicitDecl("in", "int", "dhMaterialId"));
    }

    private static void addUniform(PackGlsl.Unit u, String type, String name) {
        for (PackGlsl.Decl d : u.decls)
            if (d.name.equals(name))
                return;
        u.decls.add(PackGlsl.implicitDecl("uniform", type, name));
    }

    /**
     * The pull function for one pull-mode vertex stage: fills the compatibility inputs it uses ({@code globals}: GLSL
     * name -> type, e.g. iris_Vertex -> vec4) and {@code iroh_lodMat}. {@code decode} false (vista_* programs: the pack
     * pulls its own quads): the compatibility inputs read zero. The pack's own {@code in} declarations sit in its body,
     * after this function: {@link #inputAssignments} fills them in main.
     */
    public static String function(Map<String, String> globals, boolean decode) {
        StringBuilder sb = new StringBuilder("int iroh_lodMat;\n");
        if (!decode) {
            sb.append("void iroh_LodPull() {\n    iroh_lodMat = 0;\n");
            globals.forEach((n, t) -> sb.append("    ").append(n).append(" = ").append(t).append("(0);\n"));
            return sb.append("}\n").toString();
        }
        sb.append("void iroh_LodPull() {\n");
        sb.append("    uint slot = uint(gl_InstanceIndex);\n");
        sb.append("    uint q = uint(gl_VertexIndex) >> 2u;\n");
        sb.append("    uint corner = uint(gl_VertexIndex) & 3u;\n");
        sb.append("    uint page = iroh_lodPages[slot * 128u + (q >> 10u)];\n");
        sb.append("    uvec2 d = iroh_lodQuads[page * 1024u + (q & 1023u)];\n");
        sb.append("    uint u0 = d.x & 31u, v0 = (d.x >> 5u) & 31u, s = (d.x >> 10u) & 31u;\n");
        sb.append("    uint w = ((d.x >> 15u) & 31u) + 1u, h = ((d.x >> 20u) & 31u) + 1u;\n");
        sb.append("    uint dir = (d.x >> 25u) & 7u;\n");
        sb.append("    uint axis = dir >> 1u;\n");
        sb.append("    bool pos = (dir & 1u) == 1u;\n");
        // corner order keeps every face counter-clockwise seen from outside (as Iroh's own LOD shaders)
        sb.append("    ivec2 cA[4] = ivec2[](ivec2(0, 0), ivec2(1, 0), ivec2(1, 1), ivec2(0, 1));\n");
        sb.append("    ivec2 cB[4] = ivec2[](ivec2(0, 0), ivec2(0, 1), ivec2(1, 1), ivec2(1, 0));\n");
        sb.append("    ivec2 c = ((axis == 2u) == pos) ? cA[corner] : cB[corner];\n");
        sb.append("    float plane = float(s + (pos ? 1u : 0u));\n");
        sb.append("    float uu = float(u0) + float(c.x) * float(w), vv = float(v0) + float(c.y) * float(h);\n");
        sb.append("    vec3 local = axis == 0u ? vec3(plane, vv, uu) : axis == 1u ? vec3(uu, plane, vv) : vec3(uu, vv, plane);\n");
        sb.append("    uint base = slot * 24u;\n");
        sb.append("    uint level = iroh_lodSections[base + 3u];\n");
        sb.append("    int span = 32 << int(level);\n");
        sb.append("    ivec3 origin = ivec3(int(iroh_lodSections[base]) * span, ").append(MIN_Y)
                .append(" + int(iroh_lodSections[base + 1u]) * span, int(iroh_lodSections[base + 2u]) * span);\n");
        sb.append("    vec3 rel = vec3(origin - ").append(CAM_BLOCK).append(") - ").append(CAM_FRAC).append(" + local * float(1 << int(level));\n");
        sb.append("    vec3 n = vec3(0.0);\n");
        sb.append("    n[axis] = pos ? 1.0 : -1.0;\n");
        sb.append("    uint block = d.y & 0xFFFFu;\n");
        sb.append("    uvec4 m = iroh_lodMaterials[block];\n");
        sb.append("    vec3 col = unpackUnorm4x8(dir == 3u ? m.x : dir == 2u ? m.z : m.y).rgb;\n");
        sb.append("    uint tint = (m.w >> 2u) & 3u;\n");
        sb.append("    uvec4 b = iroh_lodBiomes[d.y >> 24u];\n");
        sb.append("    uvec4 ft = iroh_lodFaces[(block * 6u + dir) * 2u + 1u];\n");
        sb.append("    vec3 own = unpackUnorm4x8(ft.x).rgb;\n");
        sb.append("    vec3 tc = tint != 0u && (ft.z & 1u) != 0u ? unpackUnorm4x8(tint == 1u ? b.x : tint == 2u ? b.y : b.z).rgb * own : own;\n");
        sb.append("    if (tint != 0u && (dir == 3u || (m.w & 64u) != 0u)) col *= tc;\n");
        sb.append("    uint light = (d.y >> 16u) & 0xFFu;\n");
        sb.append("    bool emissive = (m.w & 16u) != 0u;\n");
        sb.append("    vec2 lm = (vec2(emissive ? 15.0 : float((light >> 4u) & 15u), float(light & 15u)) + 0.5) / 16.0;\n");
        sb.append("    uint cls = m.w & 3u;\n");
        // DH_BLOCK_* values (StandardMacros order): LEAVES 1, STONE 2, LAVA 6, WATER 12, GRASS 13, ILLUMINATED 15
        sb.append("    iroh_lodMat = (m.w & 32u) != 0u ? 1 : cls == 3u ? 12 : (m.w & 128u) != 0u ? 6 : emissive ? 15 : tint == 1u ? 13 : 2;\n");
        for (Map.Entry<String, String> e : globals.entrySet()) {
            String v = switch (e.getKey()) {
                case "iris_Vertex" -> "vec4(rel, 1.0)";
                case "iris_Color" -> "vec4(col, 1.0)";
                case "iris_Normal" -> "n";
                case "iris_MultiTexCoord0" -> "vec4(0.0, 0.0, 0.0, 1.0)";
                case "iris_MultiTexCoord1", "iris_MultiTexCoord2" -> "vec4(lm, 0.0, 1.0)";
                default -> e.getValue() + "(0)";
            };
            sb.append("    ").append(e.getKey()).append(" = ").append(v).append(";\n");
        }
        sb.append("}\n");
        return sb.toString();
    }

    /** main() lines after the pull: the pack's own vertex inputs (now globals) get the material class or zero */
    public static List<String> inputAssignments(Map<String, String> inputs) {
        List<String> l = new ArrayList<>();
        for (Map.Entry<String, String> e : inputs.entrySet()) {
            String t = e.getValue();
            String v = e.getKey().equals("dhMaterialId") ? (t.equals("int") ? "iroh_lodMat" : t + "(iroh_lodMat)") : t + "(0)";
            l.add(e.getKey() + " = " + v + ";");
        }
        return l;
    }

    /** VL-9 vista path: a vista_* vertex stage has no vertex input either (it pulls its quads itself) */
    public static void noInputs(PackGlsl.Unit u) {
        if (u.stage == PackGlsl.Stage.VERTEX) {
            u.lodPull = true;
            u.lodPullDecode = false;
        }
    }

    // ------------------------------------------------------------------------------------------------ vista path

    private static final Pattern LOADED_DECL = Pattern.compile("\\buniform\\s+usampler2D\\s+vistaLoaded\\s*;");
    private static final Pattern FADE_DECL = Pattern.compile("\\buniform\\s+usampler3D\\s+vistaFade\\s*;");
    private static final Pattern LOADED_FETCH = Pattern.compile("\\btexelFetch\\s*\\(\\s*vistaLoaded\\s*,");
    private static final Pattern FADE_FETCH = Pattern.compile("\\btexelFetch\\s*\\(\\s*vistaFade\\s*,");

    /**
     * VL-9 vista path: Navidson reads the coverage mask and fade as {@code usampler2D vistaLoaded} /
     * {@code usampler3D vistaFade}; Iroh keeps them as buffers (the LOD renderer's coverage SSBOs), so the declarations
     * and their {@code texelFetch} calls become buffer reads (as Iroh's own LOD shaders do, coverage_buffers.glsl). Same
     * line count (the preprocessed text's line map stays valid). Returns the text unchanged when it reads neither.
     */
    public static String rewriteCoverage(String text, boolean[] used) {
        boolean l = LOADED_DECL.matcher(text).find(), f = FADE_DECL.matcher(text).find();
        if (!l && !f)
            return text;
        String t = text;
        if (l) {
            t = LOADED_DECL.matcher(t).replaceAll("");
            t = LOADED_FETCH.matcher(t).replaceAll("iroh_vistaLoadedFetch(");
        }
        if (f) {
            t = FADE_DECL.matcher(t).replaceAll("");
            t = FADE_FETCH.matcher(t).replaceAll("iroh_vistaFadeFetch(");
        }
        used[0] = l;
        used[1] = f;
        return t;
    }

    /** buffer declarations for a stage {@link #rewriteCoverage} rewrote */
    public static void addCoverage(PackGlsl.Unit u, boolean loaded, boolean fade) {
        if (loaded) {
            PackGlsl.Decl d = PackGlsl.implicitDecl("ssbo", "IrohVistaLoaded", "");
            d.init = "{ uvec2 iroh_vistaLoaded[]; }";
            d.layout = "std430, binding = " + LOADED;
            d.binding = LOADED;
            d.quals.add("readonly");
            u.decls.add(d);
        }
        if (fade) {
            PackGlsl.Decl d = PackGlsl.implicitDecl("ssbo", "IrohVistaFade", "");
            d.init = "{ uint iroh_vistaFade[]; }";
            d.layout = "std430, binding = " + FADE;
            d.binding = FADE;
            d.quals.add("readonly");
            u.decls.add(d);
        }
        u.lodCoverage = new boolean[]{loaded, fade};
    }

    /** the accessors (same contents and lookups as the textures: 256 x 256 uvec2 mask, 256 x 256 x 64 16-bit fade) */
    public static String coverageFunctions(boolean[] cov) {
        List<String> l = new ArrayList<>();
        if (cov[0])
            l.add("uvec4 iroh_vistaLoadedFetch(ivec2 p, int lod) { return uvec4(iroh_vistaLoaded[p.y * 256 + p.x], 0u, 0u); }");
        if (cov[1])
            l.add("uvec4 iroh_vistaFadeFetch(ivec3 p, int lod) { uint i = uint((p.z * 256 + p.y) * 256 + p.x); "
                    + "return uvec4((iroh_vistaFade[i >> 1u] >> ((i & 1u) * 16u)) & 0xFFFFu, 0u, 0u, 0u); }");
        return l.isEmpty() ? "" : String.join("\n", l) + "\n";
    }
}
