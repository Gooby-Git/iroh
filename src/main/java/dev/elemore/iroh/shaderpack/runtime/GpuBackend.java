package dev.elemore.iroh.shaderpack.runtime;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The Vulkan operations the pack frame executor needs, behind an interface so the executor runs on: a recording fake
 * device (order/state tests, no Vulkan at all), a headless Vulkan device for offline replay (lavapipe), and later Iroh's
 * own renderer (VulkanImage, the staging ring, MemoryGuard, deferred frees by epoch; see knowledge/iris-loader.md
 * "P3-3 runtime"). Handles are small ints owned by the backend. Images are created zeroed. All images keep one layout
 * that allows attachment, sampling, storage and transfer (GENERAL) unless a backend chooses better; the executor
 * declares every hazard through {@link #barrier}.
 */
public interface GpuBackend extends AutoCloseable {

    /** usage words: COLOR_ATTACHMENT, SAMPLED, STORAGE, TRANSFER_SRC, TRANSFER_DST, DEPTH */
    record ImageDesc(String name, String vkFormat, int width, int height, int depth, int mips, Set<String> usage) {
        public long bytes() {
            long b = (long) width * height * depth * TexelCodec.bytes(vkFormat);
            return mips > 1 ? b * 4 / 3 : b;
        }
    }

    /** a vertex input the program declares: location, GLSL type (vec4, ivec2...), and what feeds it */
    record VertexInput(int location, String type, String feed) {}

    /** descriptor binding of set 0 (set 1 for SSBOs): kind UNIFORM_BUFFER, SAMPLER, STORAGE_IMAGE, STORAGE_BUFFER */
    record Slot(int set, int binding, String kind, String glslType, String name) {}

    record PipelineDesc(String id, byte[] vertexSpirv, byte[] fragmentSpirv, byte[] computeSpirv, List<VertexInput> inputs,
                        List<String> colourFormats, List<Object> blend, List<Slot> slots, Geo geo) {
        public PipelineDesc(String id, byte[] vertexSpirv, byte[] fragmentSpirv, byte[] computeSpirv, List<VertexInput> inputs,
                            List<String> colourFormats, List<Object> blend, List<Slot> slots) {
            this(id, vertexSpirv, fragmentSpirv, computeSpirv, inputs, colourFormats, blend, slots, null);
        }
    }

    /**
     * P3-5 geometry pipeline state (null = fullscreen quad). layout: {@code wide-terrain} (36-byte WideTerrainVertex,
     * indexed quads) or {@code float-entity} (later); VL-9 {@code lod-pull}: no vertex input at all (the vertex stage
     * pulls Iroh's LOD quads from storage buffers). depthFormat: the depth attachment's VkFormat name (null = none).
     */
    record Geo(String layout, String depthFormat, boolean depthTest, boolean depthWrite, boolean cullBack, boolean alphaBlend) {}

    /**
     * One geometry pass: ONE render pass instance over the colour + depth attachments, one indexed-quad draw per batch
     * (each with its own uniform block: model-view, vertex decode). Batches in one instance need no barriers between them.
     */
    record GeoDraw(String pass, int pipeline, int[] colour, int depth, int[] viewport, Map<Integer, Bind> set0,
                   Map<Integer, Bind> set1, List<GeoBatch> batches) {}

    /**
     * One batch. {@code vertexBuffer} = a buffer from {@link #createVertexBuffer} (replay), or -1 with
     * {@code externalBuffer} = a VkBuffer the renderer owns (in game: Iroh's section AreaBuffer) read from byte
     * {@code externalOffset} (P3-5 hookup point; the executor never frees external buffers).
     */
    record GeoBatch(byte[] uniforms, int vertexBuffer, int quads, long externalBuffer, long externalOffset,
                    PackFrameInputs.Indirect indirect) {
        public GeoBatch(byte[] uniforms, int vertexBuffer, int quads) {
            this(uniforms, vertexBuffer, quads, 0L, 0L, null);
        }

        public GeoBatch(byte[] uniforms, int vertexBuffer, int quads, long externalBuffer, long externalOffset) {
            this(uniforms, vertexBuffer, quads, externalBuffer, externalOffset, null);
        }
    }

    /**
     * what feeds one slot: an image (with a sampler kind LINEAR / NEAREST / COMPARE / STORAGE) or a buffer. VL-9:
     * {@code external} = a storage VkBuffer another renderer owns (Iroh's LOD buffers), bound whole; the executor never
     * frees it and its owner orders its writes before the pack reads them.
     */
    record Bind(int image, String sampler, int buffer, long external) {
        public Bind(int image, String sampler, int buffer) {
            this(image, sampler, buffer, 0L);
        }

        public static Bind image(int image, String sampler) {
            return new Bind(image, sampler, -1);
        }

        public static Bind buffer(int buffer) {
            return new Bind(-1, null, buffer);
        }

        public static Bind external(long vkBuffer) {
            return new Bind(-1, null, -1, vkBuffer);
        }
    }

    record Draw(String pass, int pipeline, int[] colour, int[] viewport, Map<Integer, Bind> set0, Map<Integer, Bind> set1, byte[] uniforms) {}

    record Dispatch(String pass, int pipeline, int[] groups, Map<Integer, Bind> set0, Map<Integer, Bind> set1, byte[] uniforms) {}

    /** access kinds for {@link #barrier}: ATTACHMENT_WRITE, SAMPLED_READ, STORAGE_WRITE, STORAGE_READ, TRANSFER_WRITE, TRANSFER_READ, HOST */
    String name();

    int createImage(ImageDesc d);

    /** rgba floats, 4 per texel of mip 0, encoded by {@link TexelCodec} */
    void upload(int image, float[] rgba);

    int createBuffer(String name, long bytes);

    /** P3-5: a device vertex buffer filled with {@code data} (geometry replay; in game the section buffers are Iroh's) */
    int createVertexBuffer(String name, java.nio.ByteBuffer data);

    void freeBuffer(int buffer);

    /** P3-5: records one geometry draw (render pass with depth, LOAD/STORE) */
    void drawGeometry(GeoDraw d);

    int createPipeline(PipelineDesc d);

    void beginFrame();

    /**
     * A FULL barrier (the global fallback): it orders EVERY earlier access of every image (earlier frames included)
     * before every later one; VkPackBackend records one ALL_COMMANDS -> ALL_COMMANDS, MEMORY_WRITE -> MEMORY_READ|WRITE
     * memory barrier. {@code image}/{@code from}/{@code to} only name it (logs). B-3B: FrameExecutor uses it only to
     * isolate a command its compiled schedule does not know yet and to fence after a recompile; its own hazards go
     * through {@link #barrier(Barrier)}.
     */
    void barrier(int image, String from, String to);

    /**
     * B-3B: one pipeline barrier with synchronization1 masks ({@link Sync}: VK_PIPELINE_STAGE_* / VK_ACCESS_* values).
     * Execution dependency {@code srcStages -> dstStages} for everything; memory dependencies only for the listed owned
     * images (GENERAL -> GENERAL, every level, both aspects of a depth/stencil format) and buffers (whole range). Empty
     * lists = an execution-only barrier (write after read).
     */
    record Barrier(int srcStages, int dstStages, int[] images, int[] imageSrc, int[] imageDst, int[] buffers, int[] bufferSrc, int[] bufferDst) {}

    /** B-3B: records {@code b}; a backend without masks falls back to the full barrier */
    default void barrier(Barrier b) {
        barrier(-1, "ANY", "ANY");
    }

    void clear(int image, float[] rgba);

    void generateMips(int image);

    void copy(int src, int dst);

    void draw(Draw d);

    void dispatch(Dispatch d);

    /** submits and waits */
    void endFrame();

    /** mip 0 decoded to rgba floats (synchronous; offline backends only) */
    float[] readback(int image);

    /**
     * Copy mip 0 of src into dst; formats may differ when both are colour (a blit converts) or equal depth formats.
     * Used to bring the raster path's scene colour/depth in (post mode) and to present the pack output.
     */
    void blit(int src, int dst);

    /** Destroys a pipeline after in-flight frames (dimension change, disable) */
    void freePipeline(int pipeline);

    /** Frees an image the backend created (deferred until no in-flight frame uses it); imported images are only forgotten. */
    void freeImage(int image);

    /** An image the backend does not own (the raster path's scene colour / depth), for blit sources/destinations. */
    /** GPU timestamp before / after one pass (in game: timestamp queries, read without waiting two frames later) */
    default void timeBegin(String pass) {
    }

    default void timeEnd(String pass) {
    }

    /**
     * P3-11 (S) world pass: opens ONE render pass instance over a pack pass's colour attachments (its DRAWBUFFERS halves)
     * + depth, LOAD/STORE, for draws the RENDERER issues (substituted vanilla draws: Iroh's Drawer binds the vertex
     * buffer and draws). Nothing but {@link #bindExternalDraw} may be recorded until {@link #endAttachments}.
     */
    default void beginAttachments(String pass, int[] colour, int depth, int[] viewport) {
        throw new UnsupportedOperationException(name() + " has no external-draw attachments");
    }

    /** P3-11: binds a pack pipeline + its descriptor sets (uniform block copied now) + the zero vertex binding 1 for the renderer's next draw */
    default void bindExternalDraw(String pass, int pipeline, Map<Integer, Bind> set0, Map<Integer, Bind> set1, byte[] uniforms) {
        throw new UnsupportedOperationException(name() + " has no external draws");
    }

    /** P3-11: closes the render pass instance {@link #beginAttachments} opened */
    default void endAttachments() {
        throw new UnsupportedOperationException(name() + " has no external-draw attachments");
    }

    default int importImage(Object external, String name) {
        throw new UnsupportedOperationException(name() + " cannot import " + name);
    }

    /**
     * PACK-FULL: an imported image (a renderer texture: draw texture, block atlas) can be named in a pack descriptor
     * now: its owner keeps it in a sampling layout (SHADER_READ_ONLY, GENERAL or depth read-only). False = it is still in
     * a transfer layout (uploaded this frame) and {@link #prepareSample} must run first.
     */
    default boolean sampleReady(int image) {
        return true;
    }

    /**
     * PACK-FULL: moves an imported image to its sampling layout the way its owner does (game: VulkanImage.readOnlyLayout:
     * the upload buffer when the pending change is there, else the frame buffer). Records a barrier: the caller must be
     * OUTSIDE every render pass (Iroh's and the world pass's attachments).
     */
    default void prepareSample(int image) {
    }

    /** PACK-FULL (review #3): an imported image that needed no preparation is sampled by this frame (owner bookkeeping only) */
    default void noteSampled(int image) {
    }

    /** PACK-FULL: frees a {@link #createBuffer} storage buffer (deferred like images); executor rebuilds leaked them */
    default void freeStorageBuffer(int buffer) {
    }

    ImageDesc desc(int image);

    @Override
    void close();
}
