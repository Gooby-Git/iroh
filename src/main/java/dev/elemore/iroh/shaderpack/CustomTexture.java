package dev.elemore.iroh.shaderpack;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/**
 * A pack custom texture line from shaders.properties ({@code texture.<stage>.<sampler>} / {@code customTexture.<name>}),
 * as the public Iris shaders.properties documentation writes it:
 * <pre>path [TEXTURE_1D|TEXTURE_2D|TEXTURE_3D internalFormat sizeX [sizeY [sizeZ]] pixelFormat pixelType]</pre>
 * A bare path is an image file (PNG); with the format words the file holds raw texels (x fastest, then y, then z, little
 * endian, no header) that are uploaded as given. Pure parsing and decoding: no GPU, no file access.
 *
 * @param path   pack-relative file
 * @param dim    1, 2 or 3 (a bare path is 2)
 * @param raw    true when the line carries format words
 * @param vk     Vulkan format the decoded texels are stored in (raw only)
 * @param w,h,d  size (raw only; 1 for unused axes)
 */
public record CustomTexture(String path, int dim, boolean raw, String vk, int w, int h, int d, int channels, String pixelType) {

    /** @return the parsed line, or null when it is not a pack file line (resource location, fallback, empty) */
    public static CustomTexture parse(String line) {
        String[] t = line.strip().split("\\s+");
        if (t.length == 0 || t[0].isEmpty() || t[0].contains(":") || t[0].startsWith("fallback"))
            return null;
        if (t.length == 1)
            return new CustomTexture(t[0], 2, false, null, 0, 0, 0, 0, null);
        int dim = switch (t[1].toUpperCase(Locale.ROOT)) {
            case "TEXTURE_1D" -> 1;
            case "TEXTURE_2D" -> 2;
            case "TEXTURE_3D" -> 3;
            default -> 0;
        };
        if (dim == 0)
            return new CustomTexture(t[0], 2, false, null, 0, 0, 0, 0, null); // unknown target word: treat as an image file
        int need = 2 + 1 + dim + 2; // target, internal format, sizes, pixel format, pixel type
        if (t.length < need)
            return new CustomTexture(t[0], dim, true, null, 0, 0, 0, 0, null);
        int[] size = {1, 1, 1};
        try {
            for (int i = 0; i < dim; i++)
                size[i] = Integer.parseInt(t[3 + i]);
        } catch (NumberFormatException e) {
            return new CustomTexture(t[0], dim, true, null, 0, 0, 0, 0, null);
        }
        int channels = switch (t[3 + dim].toUpperCase(Locale.ROOT)) {
            case "RED" -> 1;
            case "RG" -> 2;
            case "RGB" -> 3;
            case "RGBA" -> 4;
            default -> 0;
        };
        String type = t[4 + dim].toUpperCase(Locale.ROOT);
        return new CustomTexture(t[0], dim, true, vkOf(t[2].toUpperCase(Locale.ROOT)), size[0], size[1], size[2], channels, type);
    }

    private static String vkOf(String f) {
        return switch (f) {
            case "R8" -> "R8_UNORM";
            case "RG8" -> "R8G8_UNORM";
            case "RGB8", "RGBA8" -> "R8G8B8A8_UNORM";
            case "R16F" -> "R16_SFLOAT";
            case "RG16F" -> "R16G16_SFLOAT";
            case "RGB16F", "RGBA16F" -> "R16G16B16A16_SFLOAT";
            case "R32F" -> "R32_SFLOAT";
            case "RG32F" -> "R32G32_SFLOAT";
            case "RGB32F", "RGBA32F" -> "R32G32B32A32_SFLOAT";
            case "R16" -> "R16_UNORM";
            case "RG16" -> "R16G16_UNORM";
            case "RGB16", "RGBA16" -> "R16G16B16A16_UNORM";
            default -> null;
        };
    }

    private int typeBytes() {
        return switch (pixelType == null ? "" : pixelType) {
            case "UNSIGNED_BYTE", "BYTE" -> 1;
            case "UNSIGNED_SHORT", "SHORT", "HALF_FLOAT" -> 2;
            case "FLOAT" -> 4;
            default -> 0;
        };
    }

    /** @return why the raw line cannot be used, or null when it can */
    public String problem() {
        if (!raw)
            return null;
        if (vk == null)
            return "raw texture format of " + path + " is not supported (internal format or line incomplete)";
        if (channels == 0 || typeBytes() == 0)
            return "raw texture pixel format / type of " + path + " is not supported (" + pixelType + ")";
        if (w <= 0 || h <= 0 || d <= 0 || (long) w * h * d > 64L << 20)
            return "raw texture size of " + path + " is not usable";
        return null;
    }

    /** bytes the file must hold */
    public long expectedBytes() {
        return (long) w * h * d * channels * typeBytes();
    }

    /** Decodes the file into RGBA floats (x fastest, then y, then z); missing channels read 0,0,0 and alpha 1 as GL does. */
    public float[] decode(byte[] data) {
        String p = problem();
        if (p != null)
            throw new IllegalArgumentException(p);
        if (data.length != expectedBytes())
            throw new IllegalArgumentException(path + ": " + data.length + " bytes, the format words need " + expectedBytes());
        int n = w * h * d;
        float[] out = new float[n * 4];
        ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < n; i++) {
            for (int c = 0; c < 4; c++) {
                float v = c == 3 ? 1f : 0f;
                if (c < channels) {
                    v = switch (pixelType) {
                        case "UNSIGNED_BYTE" -> (b.get() & 0xff) / 255f;
                        case "BYTE" -> Math.max(-1f, b.get() / 127f);
                        case "UNSIGNED_SHORT" -> (b.getShort() & 0xffff) / 65535f;
                        case "SHORT" -> Math.max(-1f, b.getShort() / 32767f);
                        case "HALF_FLOAT" -> Float.float16ToFloat(b.getShort());
                        default -> b.getFloat();
                    };
                }
                out[4 * i + c] = v;
            }
        }
        return out;
    }
}
