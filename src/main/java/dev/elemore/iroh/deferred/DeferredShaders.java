package dev.elemore.iroh.deferred;

import dev.elemore.iroh.gpu.Glsl;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/**
 * NR-1: loads the deferred shaders ({@code /assets/iroh/shaders/deferred/}) and expands {@code #include "x"} once each, so the
 * compose pass runs the SAME code as the forward terrain shader and the RT look instead of copies:
 * <ul>
 *   <li>{@code "rt/<file>"}: the RT core's {@code /iroh/rt/<file>} (rt_frame.glsl, rt_look.glsl);</li>
 *   <li>{@code "rt/post.comp#functions"}: the function block of post.comp (luma .. grade, between {@link #POST_BEGIN} and
 *       {@link #POST_END}); post.comp itself stays untouched;</li>
 *   <li>{@code "vk/<file>"}: VulkanMod's shader include folder (fog.glsl: the forward terrain's linear_fog / fog_distance);</li>
 *   <li>anything else: this folder.</li>
 * </ul>
 * Minecraft-free (the lavapipe replay compiles through it too).
 */
public final class DeferredShaders {
    private DeferredShaders() {}

    public static final String POST_BEGIN = "float luma(", POST_END = "void main()";

    public static String source(String name) {
        return expand(name, new HashSet<>());
    }

    private static String expand(String name, Set<String> seen) {
        if (!seen.add(name)) return "";
        StringBuilder out = new StringBuilder();
        for (String line : read(name).split("\n", -1)) {
            String t = line.trim();
            if (t.startsWith("#include \"")) out.append(expand(t.substring(10, t.lastIndexOf('"')), seen)).append('\n');
            else out.append(line).append('\n');
        }
        return out.toString();
    }

    static String read(String name) {
        if (name.equals("rt/post.comp#functions")) {
            String post = resource("/iroh/rt/post.comp");
            int a = post.indexOf(POST_BEGIN), b = post.indexOf(POST_END);
            if (a < 0 || b < a) throw new IllegalStateException("post.comp no longer has its function block (" + POST_BEGIN + " .. " + POST_END + ")");
            return post.substring(a, b);
        }
        if (name.startsWith("rt/")) return resource("/iroh/rt/" + name.substring(3));
        if (name.startsWith("vk/")) return resource("/assets/vulkanmod/shaders/include/" + name.substring(3));
        return resource("/assets/iroh/shaders/deferred/" + name);
    }

    private static String resource(String path) {
        try (InputStream in = DeferredShaders.class.getResourceAsStream(path)) {
            if (in == null) throw new IllegalArgumentException("no shader " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** SPIR-V (caller frees with MemoryUtil.memFree); kind from the extension (.vert / .frag). */
    public static ByteBuffer spirv(String name) {
        return Glsl.compile("iroh_deferred_" + name, source(name), name.endsWith(".vert") ? Glsl.VERTEX : Glsl.FRAGMENT);
    }
}
