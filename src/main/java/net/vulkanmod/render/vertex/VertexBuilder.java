package net.vulkanmod.render.vertex;

import org.lwjgl.system.MemoryUtil;

public interface VertexBuilder {
    void vertex(long ptr, float x, float y, float z, int color, float u, float v, int light, int packedNormal);

    void position(long ptr, float x, float y, float z);

    void color(long ptr, int color);

    void uv(long ptr, float u, float v);

    void light(long ptr, int light);

    void normal(long ptr, int normal);

    int getStride();

    class DefaultVertexBuilder implements VertexBuilder {
        private static final int VERTEX_SIZE = 32;

        public void vertex(long ptr, float x, float y, float z, int color, float u, float v, int light, int packedNormal) {
            MemoryUtil.memPutFloat(ptr + 0, x);
            MemoryUtil.memPutFloat(ptr + 4, y);
            MemoryUtil.memPutFloat(ptr + 8, z);

            MemoryUtil.memPutInt(ptr + 12, color);

            MemoryUtil.memPutFloat(ptr + 16, u);
            MemoryUtil.memPutFloat(ptr + 20, v);

            MemoryUtil.memPutShort(ptr + 24, (short) (light & '\uffff'));
            MemoryUtil.memPutShort(ptr + 26, (short) (light >> 16 & '\uffff'));

            MemoryUtil.memPutInt(ptr + 28, packedNormal);
        }

        // TODO
        @Override
        public void position(long ptr, float x, float y, float z) {

        }

        @Override
        public void color(long ptr, int color) {

        }

        @Override
        public void uv(long ptr, float u, float v) {

        }

        @Override
        public void light(long ptr, int light) {

        }

        @Override
        public void normal(long ptr, int normal) {

        }

        @Override
        public int getStride() {
            return VERTEX_SIZE;
        }
    }

    class CompressedVertexBuilder implements VertexBuilder {
        private static final int VERTEX_SIZE = 16;

        public static final float POS_CONV_MUL = 2048.0f;
        public static final float POS_OFFSET = -4.0f;
        public static final float POS_OFFSET_CONV = POS_OFFSET * POS_CONV_MUL;

        public static final float UV_CONV_MUL = 32768.0f;

        /** FSR-Q7b: set in the packed light int (a bit vanilla packing never uses) to mark an animated-sprite quad; see {@link #packLight} */
        public static final int SPRITE_LIGHT_BIT = 1 << 8;

        public void vertex(long ptr, float x, float y, float z, int color, float u, float v, int light, int packedNormal) {
            // rc10 (td-242adb): round to the grid without collapsing sub-step planes onto block planes (PlaneSnap);
            // the base truncated toward zero (round up below the +4 offset, down above it)
            final short sX = (short) Math.round(PlaneSnap.snap(x) * POS_CONV_MUL + POS_OFFSET_CONV);
            final short sY = (short) Math.round(PlaneSnap.snap(y) * POS_CONV_MUL + POS_OFFSET_CONV);
            final short sZ = (short) Math.round(PlaneSnap.snap(z) * POS_CONV_MUL + POS_OFFSET_CONV);

            MemoryUtil.memPutShort(ptr + 0, sX);
            MemoryUtil.memPutShort(ptr + 2, sY);
            MemoryUtil.memPutShort(ptr + 4, sZ);

            MemoryUtil.memPutShort(ptr + 6, packLight(light));

            MemoryUtil.memPutShort(ptr + 8, (short) (u * UV_CONV_MUL));
            MemoryUtil.memPutShort(ptr + 10, (short) (v * UV_CONV_MUL));

            MemoryUtil.memPutInt(ptr + 12, color);
        }

        @Override
        public void position(long ptr, float x, float y, float z) {
            // rc10 (td-242adb): round to the grid without collapsing sub-step planes onto block planes (PlaneSnap);
            // the base truncated toward zero (round up below the +4 offset, down above it)
            final short sX = (short) Math.round(PlaneSnap.snap(x) * POS_CONV_MUL + POS_OFFSET_CONV);
            final short sY = (short) Math.round(PlaneSnap.snap(y) * POS_CONV_MUL + POS_OFFSET_CONV);
            final short sZ = (short) Math.round(PlaneSnap.snap(z) * POS_CONV_MUL + POS_OFFSET_CONV);

            MemoryUtil.memPutShort(ptr + 0, sX);
            MemoryUtil.memPutShort(ptr + 2, sY);
            MemoryUtil.memPutShort(ptr + 4, sZ);
        }

        @Override
        public void color(long ptr, int color) {
            MemoryUtil.memPutInt(ptr + 12, color);
        }

        @Override
        public void uv(long ptr, float u, float v) {
            MemoryUtil.memPutShort(ptr + 8, (short) (u * UV_CONV_MUL));
            MemoryUtil.memPutShort(ptr + 10, (short) (v * UV_CONV_MUL));
        }

        @Override
        public void light(long ptr, int light) {
            MemoryUtil.memPutShort(ptr + 6, packLight(light));
        }

        /**
         * FSR-Q7b: the light short = sky byte (bits 8..15) | block byte (bits 0..7), except that bit 0 of the block byte carries
         * {@link #SPRITE_LIGHT_BIT} of the input (quad uses an animated atlas sprite; knowledge/fsr.md G.10) instead of the
         * smooth-light fraction bit it replaces. Default terrain shaders read bits 4..7 and 12..15 only (light.glsl
         * sample_lightmap2) and RT ignores the short, so the default image does not change.
         */
        public static short packLight(int light) {
            return (short) (((light >>> 8) & 0xFF00) | (light & 0xFE) | ((light >>> 8) & 1));
        }

        @Override
        public void normal(long ptr, int normal) {

        }

        @Override
        public int getStride() {
            return VERTEX_SIZE;
        }
    }

}