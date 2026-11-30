package dev.elemore.iroh.gpu;

import java.nio.ByteBuffer;

/**
 * Iroh api 4 (card V-M1): the Vulkan operations behind IrohBuffers / IrohCompute / IrohTargets /
 * IrohDraw.multiDrawIndirectCount. Two implementations: {@link HeadlessGpuDevice} (lavapipe, offline tests: the test bed
 * for Vista's port) and {@code IrohGpuDevice} (the game's renderer). {@link GpuCore} owns validation, owners, budgets
 * and hazards; a device only records. Objects are device-private ({@code Object}); {@link GpuCore} never looks inside.
 * No Minecraft classes here (the offline exerciser links this package alone).
 */
public interface GpuDevice {
    String name();

    /** vkCmdDrawIndexedIndirectCount usable (Vulkan 1.2 drawIndirectCount enabled on the device). */
    boolean supportsDrawIndirectCount();

    /** The memory cap owners' shares are taken from (MemoryGuard's cap in game; the device cap offline). */
    long capBytes();

    /** True where compute and off-screen passes may be recorded now (outside the main render pass). */
    boolean canRecordOutsideMainPass();

    /**
     * V-M31: true while a frame command buffer is recording (a FrameStage callback). Creating a render target needs it (the
     * layout transition is recorded); from a client tick it is false and createTarget refuses with {@code OUTSIDE_FRAME}.
     */
    default boolean frameRecording() { return true; }

    Object createBuffer(long bytes, int usage);

    long bufferSize(Object buffer);

    /** Deferred under the device's frame rule (in game: the rc12 epoch rule). */
    void destroyBuffer(Object buffer);

    /**
     * PRE-FRAME upload: copies {@code src} (position..limit, copied at the call) to {@code buffer} at {@code offset} in a
     * batch that runs BEFORE all GPU work of the next frame submit (game: VulkanMod's UploadManager, submitted at endFrame
     * on the transfer family, the frame waits on its semaphore; offline: a separate command buffer submitted first). NOT
     * ordered against work already recorded in the frame, nor against frames still in flight: {@link GpuCore#upload} picks
     * this path only where neither can see it (UPLOAD-SYNC).
     */
    void upload(Object buffer, long offset, ByteBuffer src);

    /**
     * UPLOAD-SYNC: true when a copy can be recorded into the frame command buffer NOW: a frame is recording and no render
     * pass (main, mod, api-4 or the shader pack's world pass) is bound. No side effects (unlike
     * {@link #canRecordOutsideMainPass}, which closes the pack world pass). Default false: the pre-frame path only.
     */
    default boolean inFrameCopyPossible() {
        return false;
    }

    /**
     * UPLOAD-SYNC IN-STREAM upload: records the copy into the frame command buffer at this point (only where
     * {@link #inFrameCopyPossible}); ordered with recorded work by the caller's barriers ({@link GpuCore}).
     */
    default void uploadInFrame(Object buffer, long offset, ByteBuffer src) {
        throw new UnsupportedOperationException("in-frame upload");
    }

    /** UPLOAD-SYNC: records other queued in-frame copies (game: VulkanImage's in-frame image queue) while a pass is broken. */
    default void flushQueuedInFrame() {
    }

    /**
     * VL-6: a persistently mapped, host-visible + coherent buffer (TRANSFER_SRC) that the CPU writes and the frame copies
     * from with {@link #copyInFrame} (Distant Terrain's upload slices: the native store writes packed sections straight
     * into it). Freed with {@link #destroyBuffer} (deferred like every buffer).
     */
    default Object createHostBuffer(long bytes) {
        throw new UnsupportedOperationException("host buffers");
    }

    /** The mapped memory of a {@link #createHostBuffer} buffer: a direct buffer valid until the buffer is destroyed. */
    default ByteBuffer hostMemory(Object hostBuffer) {
        throw new UnsupportedOperationException("host buffers");
    }

    /** VL-6: records a buffer-to-buffer copy into the frame command buffer now (only where {@link #inFrameCopyPossible}). */
    default void copyInFrame(Object src, long srcOffset, Object dst, long dstOffset, long bytes) {
        throw new UnsupportedOperationException("in-frame buffer copy");
    }


    /** set 0: {@code storageBuffers} storage buffers, then {@code sampledTextures} combined image samplers (api 4.1). */
    Object createComputePipeline(String name, ByteBuffer spirv, int storageBuffers, int sampledTextures, int pushBytes);

    /** {@code blend}: {@link #BLEND_NONE}, {@link #BLEND_ALPHA} or {@link #BLEND_UNDER} (ONE, SRC_ALPHA). */
    Object createDrawPipeline(String name, ByteBuffer vertexSpirv, ByteBuffer fragmentSpirv, int storageBuffers, int sampledTextures,
                              int pushBytes, int colorFormat, int depthFormat, int depthCompare, boolean depthWrite, int blend);

    int BLEND_NONE = 0, BLEND_ALPHA = 1, BLEND_UNDER = 2, BLEND_SUBTRACT = 3, BLEND_MULTIPLY = 4;

    void destroyPipeline(Object pipeline);

    Object createImage(String name, int width, int height, int format, boolean depth);

    void destroyImage(Object image);

    /** A global memory/execution barrier (stage and access masks are Vulkan's). */
    void barrier(int srcStages, int srcAccess, int dstStages, int dstAccess);

    /** {@code textures}: device textures (images, or an {@link External} resolved at bind time). */
    void dispatch(Object pipeline, Object[] buffers, Object[] textures, ByteBuffer push, int x, int y, int z);

    void dispatchIndirect(Object pipeline, Object[] buffers, Object[] textures, ByteBuffer push, Object indirect, long offset);

    /** Non-indexed draw inside a pass (full-screen passes: 3 vertices). */
    void draw(Object pipeline, Object[] buffers, Object[] textures, ByteBuffer push, int vertexCount, int instanceCount);

    void beginRendering(Object color, Object depth, float[] clearRgba, float clearDepth, boolean clear);

    void endRendering();

    void drawIndexedIndirectCount(Object pipeline, Object[] buffers, Object[] textures, ByteBuffer push, Object index, int indexType,
                                  Object commands, long commandOffset, Object count, long countOffset, int maxDraws, int stride);

    void drawIndexedIndirect(Object pipeline, Object[] buffers, Object[] textures, ByteBuffer push, Object index, int indexType,
                             Object commands, long commandOffset, int drawCount, int stride);

    // ---------------------------------------------------------------- api 4.1 (card V-M3)

    /** A texture Iroh owns (block atlas, lightmap), resolved when bound: in game Iroh's live image; offline a stand-in. */
    record External(String key) {}

    /** RGBA8 image with {@code levels} mips, filled from {@code texels} (level 0 first, tightly packed). */
    Object createTexture(String name, int width, int height, int levels, ByteBuffer texels, boolean linear);

    /** Offline stand-in for an {@link External} key (tests); in game unsupported. */
    void setStandIn(String key, Object texture);

    /** Copies texels between two images of equal size and format (barriers around it). */
    void copyImage(Object src, Object dst);

    /** Fills an image from host texels (RGBA8 / R32F / D32F, tightly packed). Offline only in 4.1. */
    void uploadImage(Object image, ByteBuffer texels);

    /**
     * Copies the main depth into {@code dst} (DEPTH32F, window size). Game: Iroh's scene depth; offline: the stand-in. VL-6a:
     * any main depth format (equal formats: an image copy; else a full-screen pass sampling a depth-only view).
     */
    void copyMainDepth(Object dst);

    /** NR-1: copies the main colour into {@code dst} (same format and size as the main colour now). Default: unsupported. */
    default void copyMainColor(Object dst) {
        throw new UnsupportedOperationException("main colour copy");
    }

    /** VL-6a: {@code vkFormat} works as a depth target here (attachment + sampled + transfer). DEPTH32F always does. */
    default boolean supportsDepthTarget(int vkFormat) {
        return vkFormat == org.lwjgl.vulkan.VK10.VK_FORMAT_D32_SFLOAT;
    }

    /** Offline: images standing in for the main colour / depth (tests); in game unsupported. */
    void setMainStandIn(Object color, Object depth);

    /** Starts / ends drawing into the main target: game joins the bound main pass; offline a pass on the stand-ins. */
    void beginMainRendering();

    void endMainRendering();

    /** VkFormats of the main colour and depth targets (0 when unknown offline without stand-ins). */
    int mainColorFormat();

    int mainDepthFormat();

    /** Runs {@code work} where compute and mod passes may be recorded (game: the main pass ends and resumes after). */
    void runOutsideMainPass(Runnable work);

    /** Frames the device keeps in flight (data an earlier frame reads must not be overwritten: rotate per slot). */
    int framesInFlight();

    int frameSlot();

    /** Timestamp queries: records a reset of this slot's pool; false where not possible now (no support / in a pass). */
    boolean resetTimestamps();

    void writeTimestamp(int index);

    /** Nanoseconds of {@code count} queries of {@code slot}'s pool, or null while not available. */
    long[] readTimestamps(int slot, int count);

    int timestampCapacity();

    /** Offline only (tests / replay): RGBA8 or D32F texels of an image, after waiting for all recorded work. */
    ByteBuffer readback(Object image);

    /** Offline only: submit everything recorded so far and wait. */
    void flush();
}
