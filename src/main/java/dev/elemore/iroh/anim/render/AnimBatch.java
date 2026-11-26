package dev.elemore.iroh.anim.render;

import net.vulkanmod.render.vertex.VertexBuilder;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

/**
 * FWA-3: the overlay vertices of one terrain layer for one frame, in the section mesher's own vertex format (written through
 * the same {@link VertexBuilder} the mesher uses, so a quad at rest is byte-identical to the static mesh). One run per
 * animated block: its first vertex, vertex count and section origin (block coordinates), drawn with the section's model
 * offset. Native scratch, grown only when an animation needs more room; reset every frame. No allocation in steady state.
 */
public final class AnimBatch {
    public final int layer;
    final int vertexSize;
    final VertexBuilder builder;

    long ptr;
    int capacity;
    public int bytes, vertices;
    private ByteBuffer view;

    public int runs;
    public final int[] runFirst = new int[AnimOverlay.MAX_ENTRIES], runVertices = new int[AnimOverlay.MAX_ENTRIES];
    public final int[] runX = new int[AnimOverlay.MAX_ENTRIES], runY = new int[AnimOverlay.MAX_ENTRIES], runZ = new int[AnimOverlay.MAX_ENTRIES];
    /** block id of the run's block (pack mode: the executor batch is per block) */
    public final int[] runBlockId = new int[AnimOverlay.MAX_ENTRIES];

    public AnimBatch(int layer, VertexBuilder builder, int vertexSize) {
        this.layer = layer;
        this.builder = builder;
        this.vertexSize = vertexSize;
    }

    public void reset() {
        bytes = 0;
        vertices = 0;
        runs = 0;
    }

    void ensure(int addBytes) {
        if (bytes + addBytes <= capacity)
            return;
        int n = Math.max(capacity * 2, Math.max(bytes + addBytes, 64 * 1024));
        ptr = ptr == 0 ? MemoryUtil.nmemAlloc(n) : MemoryUtil.nmemRealloc(ptr, n);
        if (ptr == 0)
            throw new OutOfMemoryError("anim overlay batch " + n + " bytes");
        capacity = n;
        view = null;
    }

    /** start of the next vertex */
    long cursor() {
        return ptr + bytes;
    }

    void advance(int verts) {
        bytes += verts * vertexSize;
        vertices += verts;
    }

    /** the written bytes as a buffer (the view object is reused until the scratch grows) */
    public ByteBuffer data() {
        if (view == null || MemoryUtil.memAddress0(view) != ptr || view.capacity() != capacity)
            view = MemoryUtil.memByteBuffer(ptr, capacity);
        view.clear();
        view.limit(bytes);
        return view;
    }

    public int vertexSize() {
        return vertexSize;
    }

    public long address() {
        return ptr;
    }

    public void free() {
        if (ptr != 0)
            MemoryUtil.nmemFree(ptr);
        ptr = 0;
        capacity = 0;
        view = null;
        reset();
    }
}
