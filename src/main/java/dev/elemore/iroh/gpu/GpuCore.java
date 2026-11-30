package dev.elemore.iroh.gpu;

import dev.elemore.iroh.api.*;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.*;

import static org.lwjgl.vulkan.VK12.*;

/**
 * Iroh api 4 core (card V-M1): validation, owners, budgets, hazards and the indirect-count fallback, on top of a
 * {@link GpuDevice}. Everything a mod creates is a resource of its owner: accounted against the owner's share of the
 * device cap ({@code iroh.gpu.ownerShare}, default 0.40, a provisional call), refused gracefully (null + reason) when
 * over, and freed by {@link #freeOwner} / {@link #freeAll} (world unload, a failing hook, shutdown).
 * <p>
 * Hazards: each buffer remembers its last writes and the reads since; before a recorded use, one global barrier from
 * those stages to the use's stage is emitted when needed. Barriers cannot go inside a render pass, so draws read only
 * buffers declared at {@link #beginRendering} (barriered there). Render thread only; not thread-safe by design.
 */
public final class GpuCore {
    public static final int STORAGE = 1, INDIRECT = 2, INDEX = 4, VERTEX = 8;
    public static final int MAX_BUFFER_BYTES = 1 << 30; // 1 GiB per buffer (v1 chunked heaps use 256 MiB)
    public static final int MAX_GROUPS = 65535;
    public static final double OWNER_SHARE = dev.elemore.iroh.memory.MemoryShares.Owner.API4_EACH.fraction; // INT-4: one share table (MemoryShares)
    /** {@link GpuDevice.External} keys of Iroh's own textures (api 4.1). */
    public static final String BLOCK_ATLAS = "iroh:block_atlas", LIGHTMAP = "iroh:lightmap";

    private static volatile GpuCore instance;
    /**
     * INT-2 (RQ-INT1-a): the game side registers how to create the device here instead of creating it at renderer init;
     * the first {@link #get} (a mod's first api-4 call) runs it once. Nobody calls api 4 = no device objects, no
     * per-frame work. Cleared after its one run (success or failure).
     */
    private static volatile Runnable lazyInstaller;
    private static volatile String unavailableReason = "no device yet, or capability off";

    public static void setLazyInstaller(Runnable r) {
        lazyInstaller = r;
    }

    /** why {@link #get} throws (the lazy install failed, or no device) */
    public static void setUnavailableReason(String why) {
        unavailableReason = why;
    }

    public static GpuCore get() {
        GpuCore c = instance;
        if (c == null && lazyInstaller != null) {
            synchronized (GpuCore.class) {
                Runnable r = lazyInstaller;
                lazyInstaller = null;
                if (instance == null && r != null) r.run();
            }
            c = instance;
        }
        if (c == null) throw new UnsupportedOperationException("Iroh GPU api 4 is not available (" + unavailableReason + ")");
        return c;
    }

    public static GpuCore orNull() {
        return instance;
    }

    /**
     * INT-3: api 4.1 (card V-M3) can be withdrawn on its own (test seam {@code -Diroh.test.failInit=api41}, or a 4.1
     * failure at install): IrohApi.apiMinor() then answers 0 and every 4.1 addition throws UnsupportedOperationException
     * with the reason, so a mod that needs 4.1 (Vista's Vulkan renderer) keeps its fallback; api 4.0 stays.
     */
    private static volatile String api41Withdrawn;

    public static void withdraw41(String why) {
        api41Withdrawn = why;
    }

    public static boolean api41() {
        return api41Withdrawn == null;
    }

    public static void require41(String what) {
        String w = api41Withdrawn;
        if (w != null) throw new UnsupportedOperationException("Iroh api 4.1 is withdrawn (" + w + "): " + what);
    }

    public static synchronized GpuCore install(GpuDevice device) {
        instance = new GpuCore(device);
        return instance;
    }

    public static synchronized void uninstall() {
        GpuCore c = instance;
        if (c != null) {
            c.freeAll();
            // V-0: Iroh's own lazily built zero-tail pipeline (no-drawIndirectCount path) belongs to no owner; it must go
            // before the device does (VUID-vkDestroyDevice-device-05137 caught by apiReplay under validation).
            if (c.zeroTailPipe != null) {
                c.device.destroyPipeline(c.zeroTailPipe);
                c.zeroTailPipe = null;
            }
        }
        instance = null;
    }

    public final GpuDevice device;
    private final double share;
    private final Map<String, Owner> owners = new LinkedHashMap<>();
    private String lastRefusal;
    private int screenW = 1, screenH = 1;
    /**
     * INT-2 phase-size rule (combination of api 4 with render scale, knowledge/api.md "api 4 and render scale"): a SCALED
     * target follows the size of the frame phase it is drawn in. While Iroh's world phase renders at render size
     * ({@link #setWorldPhase}), beginRendering / mainDepthCopy on a scaled target fit it to scale x render size; outside
     * the world phase to scale x window size. A refit recreates the image (contents lost, as on a window resize).
     * Fixed-size targets never change. Use one scaled target per phase: a target used in both phases is refit twice per
     * frame (counted in {@link #refits()}).
     */
    private boolean worldPhase;
    private int worldW = 1, worldH = 1;
    private long refits;

    public GpuCore(GpuDevice device) {
        this(device, OWNER_SHARE);
    }

    public GpuCore(GpuDevice device, double share) {
        this.device = device;
        this.share = share;
    }

    // ================================================================================================ owners

    static final class Owner {
        final String id;
        long bytes;
        final LinkedHashSet<Res> live = new LinkedHashSet<>();

        Owner(String id) {
            this.id = id;
        }
    }

    private Owner owner(String id) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("owner (mod id) required");
        return owners.computeIfAbsent(id, Owner::new);
    }

    public long ownerShareBytes() {
        return (long) (device.capBytes() * share);
    }

    public long ownerBytes(String id) {
        Owner o = owners.get(id);
        return o == null ? 0 : o.bytes;
    }

    public int ownerResources(String id) {
        Owner o = owners.get(id);
        return o == null ? 0 : o.live.size();
    }

    public String lastRefusal() {
        return lastRefusal;
    }

    /** Frees everything {@code id} still holds. Returns how many resources. */
    public int freeOwner(String id) {
        Owner o = owners.get(id);
        if (o == null) return 0;
        int n = 0;
        for (Res r : new ArrayList<>(o.live)) {
            r.close();
            n++;
        }
        return n;
    }

    /** World unload / shutdown: every owner. */
    public int freeAll() {
        int n = 0;
        for (String id : new ArrayList<>(owners.keySet())) n += freeOwner(id);
        return n;
    }

    /** One line for the memStats report. */
    public String summary() {
        StringBuilder b = new StringBuilder("api4 gpu (" + device.name() + ", share " + (ownerShareBytes() >> 20) + " MiB/owner):");
        for (Owner o : owners.values())
            if (!o.live.isEmpty()) b.append(' ').append(o.id).append(' ').append(o.live.size()).append(" objects ").append(o.bytes >> 20).append(" MiB");
        long[] r = routeCounts; // UPLOAD-SYNC: how uploads were placed (breaks and hazards should stay ~0 in play)
        b.append(" | uploads in-stream ").append(r[0]).append(" pre-frame ").append(r[1]).append(" queued ").append(r[2])
                .append(" deferred ").append(r[3]).append(" in-pass ").append(r[4]).append(" breaks ").append(uploadBreaks)
                .append(" coalesced ").append(coalesced).append(" hazards ").append(uploadHazards);
        return b.toString();
    }

    // ================================================================================================ resources

    abstract class Res implements GpuResource {
        final Owner owner;
        final String name;
        long bytes; // a resized target changes it
        boolean alive = true;

        Res(Owner owner, String name, long bytes) {
            this.owner = owner;
            this.name = name;
            this.bytes = bytes;
            owner.bytes += bytes;
            owner.live.add(this);
        }

        GpuCore core() { return GpuCore.this; }

        @Override public String owner() { return owner.id; }
        @Override public String name() { return name; }
        @Override public boolean alive() { return alive; }

        @Override
        public void close() {
            if (!alive) return;
            alive = false;
            owner.bytes -= bytes;
            owner.live.remove(this);
            release();
        }

        abstract void release();

        void checkAlive() {
            if (!alive) throw new IllegalStateException(name + " (" + owner.id + ") is closed");
        }
    }

    final class Buf extends Res implements GpuBuffer {
        final Object dev;
        final int usage;
        int writeStages, writeAccess, readStages;
        /** UPLOAD-SYNC: the last write is an in-stream upload not yet settled (a main-pass read needs a barrier first) */
        boolean inStreamWrite;
        /** UPLOAD-SYNC: serial of the last frame whose GPU work touches this buffer (uses, and pre-frame uploads) */
        long lastUseSerial = Long.MIN_VALUE;
        /** UPLOAD-SYNC: deferred uploads not yet recorded */
        int deferred;
        /** US-REV: the drain run that already noted this buffer's transfer write */
        long drainEpoch;
        /** UPLOAD-SYNC check: recent pre-frame upload ranges {serial, offset, end} (only on the in-api-pass path) */
        long[][] recent;

        Buf(Owner o, String name, long bytes, int usage, Object dev) {
            super(o, name, bytes);
            this.usage = usage;
            this.dev = dev;
        }

        @Override public long bytes() { return bytes; }
        @Override public int usage() { return usage; }
        @Override void release() {
            if (deferred > 0) dropDeferred(this);
            device.destroyBuffer(dev);
        }
    }

    /**
     * VL-6: a persistently mapped host-visible buffer of the gpu layer (not part of the public api): the CPU writes
     * {@link #memory()}, {@link GpuCore#copyFromHost} records a copy out of it into a device buffer. Counted in its owner's
     * bytes like any buffer. The writer keeps a range untouched until the frames that copy it are done (Distant Terrain
     * releases a slice {@code framesInFlight} frames after its copy).
     */
    public final class HostBuffer extends Res {
        final Object dev;
        private final ByteBuffer mem;

        HostBuffer(Owner o, String name, long bytes, Object dev) {
            super(o, name, bytes);
            this.dev = dev;
            this.mem = device.hostMemory(dev);
        }

        public long bytes() { return bytes; }

        /** The mapped memory (a direct buffer, position 0, limit = size). Invalid after {@link #close}. */
        public ByteBuffer memory() {
            checkAlive();
            return mem.duplicate().clear().order(java.nio.ByteOrder.nativeOrder());
        }

        @Override void release() { device.destroyBuffer(dev); }
    }

    final class Compute extends Res implements ComputePipelineHandle {
        final Object dev;
        final int storage, push, textures;

        Compute(Owner o, String name, Object dev, int storage, int textures, int push) {
            super(o, name, 0);
            this.dev = dev;
            this.storage = storage;
            this.textures = textures;
            this.push = push;
        }

        @Override public int storageBuffers() { return storage; }
        @Override public int pushBytes() { return push; }
        @Override void release() { device.destroyPipeline(dev); }
    }

    final class Indirect extends Res implements IndirectPipelineHandle {
        final Object dev;
        final int storage, textures, push;
        final IrohTargets.Format color, depth;

        Indirect(Owner o, String name, Object dev, int storage, int textures, int push, IrohTargets.Format color, IrohTargets.Format depth) {
            super(o, name, 0);
            this.dev = dev;
            this.storage = storage;
            this.textures = textures;
            this.push = push;
            this.color = color;
            this.depth = depth;
        }

        @Override public int storageBuffers() { return storage; }
        @Override public int sampledTextures() { return textures; }
        @Override public int pushBytes() { return push; }
        @Override public IrohTargets.Format colorFormat() { return color; }
        @Override public IrohTargets.Format depthFormat() { return depth; }
        @Override void release() { device.destroyPipeline(dev); }
    }

    final class Target extends Res implements RenderTargetHandle {
        Object dev;
        final IrohTargets.Format format;
        int width, height;
        final float scale;
        /** INT-2: last fitted to the world phase (render size); window resizes then leave it to the next fit */
        boolean worldSized;
        /** Written as an attachment / copy since the last barrier that covers sampling. */
        boolean written;

        Target(Owner o, String name, IrohTargets.Format format, int w, int h, float scale, Object dev) {
            super(o, name, (long) w * h * format.bytesPerTexel);
            this.format = format;
            this.width = w;
            this.height = h;
            this.scale = scale;
            this.dev = dev;
            this.worldSized = scale > 0 && worldPhase;
        }

        @Override public IrohTargets.Format format() { return format; }
        @Override public int width() { return width; }
        @Override public int height() { return height; }
        @Override public float scale() { return scale; }
        @Override void release() { device.destroyImage(dev); }
    }

    /** A static texture (api 4.1, offline stand-ins). */
    final class Tex extends Res implements GpuTexture {
        final Object dev;
        final int width, height;

        Tex(Owner o, String name, long bytes, int w, int h, Object dev) {
            super(o, name, bytes);
            this.width = w;
            this.height = h;
            this.dev = dev;
        }

        @Override public int width() { return width; }
        @Override public int height() { return height; }
        @Override void release() { device.destroyImage(dev); }
    }

    /** One of Iroh's own textures, resolved by the device when bound (never freed by mods). */
    final class Ext implements GpuTexture {
        final GpuDevice.External key;

        Ext(String key) {
            this.key = new GpuDevice.External(key);
        }

        GpuCore core() { return GpuCore.this; }

        @Override public String owner() { return "iroh"; }
        @Override public String name() { return key.key(); }
        @Override public boolean alive() { return true; }
        @Override public void close() {}
        @Override public int width() { return 0; }
        @Override public int height() { return 0; }
    }

    /** The game's main colour / depth target (api 4.1 tokens; offline: stand-ins). */
    final class MainToken implements RenderTargetHandle {
        final boolean depth;

        MainToken(boolean depth) {
            this.depth = depth;
        }

        /**
         * VL-6a (api 4.2): the device's REAL main format (D24S8 on NVIDIA / Intel, D32F on AMD); before a device knows it
         * (offline without stand-ins) the 4.1 answer RGBA8 / DEPTH32F. A format the api cannot name: refused.
         */
        @Override public IrohTargets.Format format() {
            int vk = depth ? device.mainDepthFormat() : device.mainColorFormat();
            if (vk == 0) return depth ? IrohTargets.Format.DEPTH32F : IrohTargets.Format.RGBA8;
            IrohTargets.Format f = IrohTargets.Format.of(vk);
            if (f == null || f.depth != depth)
                throw new UnsupportedOperationException("the main " + (depth ? "depth" : "colour") + " format " + vk + " has no IrohTargets.Format");
            return f;
        }
        // INT-3: the main target's size in the CURRENT phase (render size inside the render-scale world phase)
        @Override public int width() { return worldPhase ? worldW : screenW; }
        @Override public int height() { return worldPhase ? worldH : screenH; }
        @Override public float scale() { return 1; }
        @Override public String owner() { return "iroh"; }
        @Override public String name() { return depth ? "main depth" : "main colour"; }
        @Override public boolean alive() { return true; }
        @Override public void close() {}
    }

    private final Map<String, Ext> externals = new HashMap<>();
    private final MainToken mainColor = new MainToken(false), mainDepth = new MainToken(true);

    private Buf buf(GpuBuffer b) {
        if (!(b instanceof Buf x) || x.core() != this) throw new IllegalArgumentException("not an Iroh api 4 buffer of this device");
        x.checkAlive();
        return x;
    }

    // ================================================================================================ buffers

    /** Null (with {@link #lastRefusal}) when the owner's share would be exceeded. */
    public GpuBuffer createBuffer(String ownerId, String name, long bytes, int usage) {
        Owner o = owner(ownerId);
        if (bytes <= 0 || bytes > MAX_BUFFER_BYTES || (bytes & 3) != 0)
            throw new IllegalArgumentException("buffer size " + bytes + ": must be > 0, a multiple of 4, at most " + MAX_BUFFER_BYTES);
        if (usage == 0 || (usage & ~(STORAGE | INDIRECT | INDEX | VERTEX)) != 0)
            throw new IllegalArgumentException("buffer usage " + usage + ": STORAGE | INDIRECT | INDEX | VERTEX");
        if (o.bytes + bytes > ownerShareBytes()) {
            lastRefusal = ownerId + ": " + name + " (" + (bytes >> 20) + " MiB) would exceed its share " + (ownerShareBytes() >> 20) + " MiB (holds "
                    + (o.bytes >> 20) + " MiB)";
            return null;
        }
        Object dev = device.createBuffer(bytes, usage);
        return new Buf(o, name, bytes, usage, dev);
    }

    /**
     * UPLOAD-SYNC: an upload is in PROGRAM ORDER: visible to GPU work recorded after the call (this frame and later),
     * never to work recorded before it, and never to frames still in flight. Iroh picks the cheapest path that keeps it:
     * <ol>
     *   <li>IN-STREAM: a frame records and no pass is bound (BEFORE_MAIN_PASS, runOutsideMainPass, between IrohTargets
     *       passes): the copy goes into the frame command buffer; this core's hazard tracking places the barriers.</li>
     *   <li>PRE-FRAME: no in-stream copy possible, and no GPU work of this frame or of a frame in flight touched the
     *       buffer: the transfer batch that runs before the frame (game: UploadManager at endFrame, waited by the frame
     *       submit; between frames: before the next frame). No barrier in the frame buffer.</li>
     *   <li>QUEUED (US-REV; was one pass break per upload): a frame records inside the game's main pass (no api-4 pass
     *       open) and the buffer is in use: the data is copied now and recorded in-stream at the next point that can
     *       record outside a pass, before any api-4 GPU work that could read it: the next api-4 recording
     *       (runOutsideMainPass, BEFORE_MAIN_PASS, a dispatch), or ONE pass break when a main join declares the buffer
     *       (counted: {@code breaks}). Every queued upload of a stage shares that one break.</li>
     *   <li>DEFERRED: no frame records (client tick, AFTER_PRESENT) and a frame in flight uses the buffer: the same queue,
     *       recorded in-stream at the start of the next frame, before FrameStage.BEFORE_MAIN_PASS.</li>
     *   <li>A buffer with a queued upload keeps queueing (an upload never overtakes an earlier one into the same buffer);
     *       an older queued upload whose bytes a newer one fully covers is dropped (counted: {@code coalesced}).</li>
     *   <li>Inside an open IrohTargets pass (beginRendering, the main join): PRE-FRAME as in api 4.1 (lands before this
     *       frame's work): write only bytes nothing earlier in this frame or in flight reads (per-slot elements). The
     *       check (-Diroh.api4.uploadCheck) reports a second upload to overlapping bytes in that window.</li>
     * </ol>
     * {@code -Diroh.api4.upload=preframe} restores the pre-UPLOAD-SYNC path (always pre-frame) for repros and A/B; the
     * check then reports every same-frame-after-use and in-flight overwrite.
     */
    public void upload(GpuBuffer target, long offset, ByteBuffer src) {
        Buf b = buf(target);
        Thread rt = renderThread; // US-REV (review m5): render thread only; the queue and the frame buffer are not thread-safe
        if (rt != null && Thread.currentThread() != rt && CHECK > 0)
            hazard(b, "uploaded from thread " + Thread.currentThread().getName() + ", not the render thread (api 4 is render-thread only)");
        int len = src == null ? -1 : src.remaining();
        if (len <= 0 || (len & 3) != 0 || offset < 0 || (offset & 3) != 0 || offset + len > b.bytes)
            throw new IllegalArgumentException("upload " + len + " bytes at " + offset + " into " + b.name + " (" + b.bytes + " bytes): sizes and offsets in 4-byte units, inside the buffer");
        ByteBuffer d = src;
        if (!src.isDirect()) {
            d = MemoryUtil.memAlloc(len);
            d.put(src.duplicate()).flip();
        }
        try {
            uploadRouted(b, offset, d);
        } finally {
            if (d != src) MemoryUtil.memFree(d);
        }
    }

    /** VL-6: a host buffer of {@code bytes} for {@code ownerId}; null (with {@link #lastRefusal}) when its share would be exceeded. */
    public HostBuffer createHostBuffer(String ownerId, String name, long bytes) {
        Owner o = owner(ownerId);
        if (bytes <= 0 || bytes > MAX_BUFFER_BYTES || (bytes & 3) != 0)
            throw new IllegalArgumentException("host buffer size " + bytes + ": must be > 0, a multiple of 4, at most " + MAX_BUFFER_BYTES);
        if (o.bytes + bytes > ownerShareBytes()) {
            lastRefusal = ownerId + ": " + name + " (" + (bytes >> 20) + " MiB) would exceed its share " + (ownerShareBytes() >> 20) + " MiB (holds "
                    + (o.bytes >> 20) + " MiB)";
            return null;
        }
        Object dev = device.createHostBuffer(bytes);
        try {
            return new HostBuffer(o, name, bytes, dev);
        } catch (RuntimeException e) { // the mapping failed: undo the owner's count, free the buffer
            o.bytes -= bytes;
            o.live.removeIf(r -> r instanceof HostBuffer h && h.dev == dev);
            device.destroyBuffer(dev);
            throw e;
        }
    }

    /**
     * VL-6: copies {@code [srcOffset, srcOffset + bytes)} of a host buffer into {@code dst} at {@code dstOffset}, in program
     * order like {@link #upload}. Where a frame records and no pass is bound (FrameStage.BEFORE_MAIN_PASS) the copy is
     * recorded in-stream straight from the mapped memory (no CPU copy; hazards tracked on {@code dst}) and the method returns
     * true: the source range must stay untouched until this frame's GPU work is done. Anywhere else the bytes are copied now
     * through {@link #upload} (its routes) and it returns false: the source range is free at once.
     */
    public boolean copyFromHost(HostBuffer src, long srcOffset, GpuBuffer dst, long dstOffset, long bytes) {
        if (src == null || src.core() != this) throw new IllegalArgumentException("not a host buffer of this device");
        src.checkAlive();
        Buf b = buf(dst);
        if (bytes <= 0 || (bytes & 3) != 0 || srcOffset < 0 || (srcOffset & 3) != 0 || srcOffset + bytes > src.bytes
                || dstOffset < 0 || (dstOffset & 3) != 0 || dstOffset + bytes > b.bytes)
            throw new IllegalArgumentException("copy " + bytes + " bytes from " + src.name + "@" + srcOffset + " into " + b.name + "@" + dstOffset
                    + ": sizes and offsets in 4-byte units, inside both buffers");
        drainDeferred();
        if (!LEGACY_PREFRAME && device.frameRecording() && !apiPassOpen() && device.inFrameCopyPossible() && b.deferred == 0) {
            routeCounts[ROUTE_IN_STREAM]++;
            use(b, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, true);
            flushBarrier();
            device.copyInFrame(src.dev, srcOffset, b.dev, dstOffset, bytes);
            b.inStreamWrite = true;
            return true;
        }
        upload(dst, dstOffset, src.mem.slice((int) srcOffset, (int) bytes));
        return false;
    }

    /** -Diroh.api4.upload=preframe: every upload pre-frame (the behaviour before UPLOAD-SYNC). Repro / A-B only. */
    public static final boolean LEGACY_PREFRAME = "preframe".equals(System.getProperty("iroh.api4.upload"));
    /** -Diroh.api4.uploadCheck=off|log|strict (default log): upload-order hazard reports; strict throws (tests) */
    public static final int CHECK = switch (System.getProperty("iroh.api4.uploadCheck", "log")) {
        case "off" -> 0;
        case "strict" -> 2;
        default -> 1;
    };
    public static final int ROUTE_IN_STREAM = 0, ROUTE_PRE_FRAME = 1, ROUTE_PASS_BREAK = 2, ROUTE_DEFERRED = 3, ROUTE_IN_PASS = 4;
    private final long[] routeCounts = new long[5];
    private long uploadHazards;
    private final java.util.Set<String> hazardLogged = new java.util.HashSet<>();
    private long frameSerial, completedSerial = -1;
    /** US-REV: ONE queue for uploads that wait for an in-stream point (queued in a frame, deferred between frames), FIFO */
    private final List<Object[]> deferredUploads = new ArrayList<>(); // {Buf, Long offset, ByteBuffer copy}
    private boolean draining, pendingWarned;
    private long pendingBytes, uploadBreaks, coalesced;
    /** US-REV: the thread that runs frames (set at the first frameStart; null offline until then) */
    private Thread renderThread;
    /** US-REV (review M1): queued bytes above this log once; they stay queued (no data is dropped) */
    static final long PENDING_WARN_BYTES = 64L << 20;

    /** uploads per route since start: in-stream, pre-frame, queued in a frame, deferred, in-api-pass (UPLOAD-SYNC stats / tests) */
    public long[] uploadRoutes() {
        return routeCounts.clone();
    }

    /** upload-order hazards the check found (0 unless the legacy path or an in-pass overlap) */
    public long uploadHazards() {
        return uploadHazards;
    }

    /** US-REV: pass breaks uploads caused (a main join declaring a buffer with a queued / unsettled upload) */
    public long uploadBreaks() {
        return uploadBreaks;
    }

    /** US-REV: bytes waiting in the upload queue */
    public long pendingUploadBytes() {
        return pendingBytes;
    }

    /** test seam: the route {@link #upload} would take for {@code target} now */
    public int uploadRoute(GpuBuffer target) {
        return route(buf(target));
    }

    private boolean apiPassOpen() {
        return inMain || passColor != null || passDepth != null;
    }

    private int route(Buf b) {
        if (LEGACY_PREFRAME) return ROUTE_PRE_FRAME;
        boolean recording = device.frameRecording();
        if (recording && !apiPassOpen() && device.inFrameCopyPossible()) return ROUTE_IN_STREAM; // the queue was drained first
        // US-REV (review m1): an earlier upload into it still waits in the queue: queue behind it (a pre-frame copy would
        // land BEFORE it and the older bytes would win)
        if (b.deferred > 0) return recording ? ROUTE_PASS_BREAK : ROUTE_DEFERRED;
        if (apiPassOpen()) return ROUTE_IN_PASS;
        if (b.lastUseSerial <= completedSerial) return ROUTE_PRE_FRAME; // nothing recorded or in flight touches it
        return recording ? ROUTE_PASS_BREAK : ROUTE_DEFERRED;
    }

    private void uploadRouted(Buf b, long offset, ByteBuffer d) {
        drainDeferred(); // earlier queued uploads keep their place before this one
        int r = route(b);
        routeCounts[r]++;
        switch (r) {
            case ROUTE_IN_STREAM -> inStream(b, offset, d);
            // US-REV (review M2): no pass break per upload: queued, recorded at the next out-of-pass point (one break per
            // main join that reads it at most, see beginMain)
            case ROUTE_PASS_BREAK, ROUTE_DEFERRED -> queue(b, offset, d);
            default -> preFrame(b, offset, d, r == ROUTE_IN_PASS);
        }
    }

    private void queue(Buf b, long offset, ByteBuffer d) {
        int len = d.remaining();
        // US-REV (review M1): an older queued upload whose bytes this one fully covers is dead: every reader drains the queue
        // before it records (use(), beginMain), so no GPU work lies between the two
        if (b.deferred > 0)
            for (java.util.Iterator<Object[]> it = deferredUploads.iterator(); it.hasNext(); ) {
                Object[] e = it.next();
                long from = (Long) e[1];
                ByteBuffer c = (ByteBuffer) e[2];
                if (e[0] == b && from >= offset && from + c.remaining() <= offset + len) {
                    it.remove();
                    b.deferred--;
                    pendingBytes -= c.remaining();
                    MemoryUtil.memFree(c);
                    coalesced++;
                }
            }
        ByteBuffer copy = MemoryUtil.memAlloc(len);
        copy.put(d.duplicate()).flip();
        deferredUploads.add(new Object[]{b, offset, copy});
        b.deferred++;
        pendingBytes += len;
        if (pendingBytes > PENDING_WARN_BYTES && !pendingWarned) {
            pendingWarned = true;
            System.err.println("Iroh api4 UPLOAD-SYNC: " + (pendingBytes >> 20) + " MiB of uploads wait for the next frame (" + b.owner.id + "/"
                    + b.name + "): a frame in flight still uses the buffers and no frame records (minimised?); upload into per-slot"
                    + " buffers (IrohBuffers.frameSlot) or from FrameStage.BEFORE_MAIN_PASS (logged once)");
        }
    }

    private void inStream(Buf b, long offset, ByteBuffer d) {
        use(b, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, true);
        flushBarrier();
        device.uploadInFrame(b.dev, offset, d);
        b.inStreamWrite = true;
    }

    private void preFrame(Buf b, long offset, ByteBuffer d, boolean inPass) {
        boolean recording = device.frameRecording();
        if (CHECK > 0) {
            if (LEGACY_PREFRAME && recording && b.lastUseSerial == frameSerial)
                hazard(b, "uploaded after this frame's GPU work already used it: that earlier work reads the NEW bytes (pre-frame upload lands before the frame)");
            else if (LEGACY_PREFRAME && b.lastUseSerial > completedSerial)
                hazard(b, "uploaded while a frame in flight still uses it: the transfer queue overwrites it under that frame (WAR)");
            else if (inPass) checkOverlap(b, offset, offset + d.remaining());
        }
        if (LEGACY_PREFRAME) { // exactly the old path: tracking + a barrier in the frame buffer that orders nothing
            use(b, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, true);
            flushBarrier();
        }
        device.upload(b.dev, offset, d);
        // the batch runs before the frame being recorded, or (between frames) before the next one
        b.lastUseSerial = Math.max(b.lastUseSerial, recording ? frameSerial : frameSerial + 1);
    }

    /** in-api-pass pre-frame uploads: a second upload to overlapping bytes while the first may still be read */
    private void checkOverlap(Buf b, long from, long to) {
        long[][] rec = b.recent;
        int free = -1;
        if (rec == null) rec = b.recent = new long[16][];
        for (int i = 0; i < rec.length; i++) {
            long[] e = rec[i];
            if (e == null || e[0] <= completedSerial) {
                if (free < 0) free = i;
                continue;
            }
            if (e[1] < to && from < e[2]) {
                hazard(b, "bytes " + from + ".." + to + " uploaded inside a pass again while frame " + e[0]
                        + (e[0] == frameSerial ? " (this frame: the earlier draws read the new bytes)" : " (in flight: overwritten under it)")
                        + "; use per-slot elements (IrohBuffers.frameSlot)");
                break;
            }
        }
        if (free < 0) free = (int) (frameSerial & 15);
        long[] e = rec[free]; // US-REV (review m4): slots are reused, no allocation per upload
        if (e == null) e = rec[free] = new long[3];
        e[0] = frameSerial;
        e[1] = from;
        e[2] = to;
    }

    private void hazard(Buf b, String what) {
        uploadHazards++;
        String msg = "Iroh api4 UPLOAD-SYNC: " + b.owner.id + "/" + b.name + " " + what;
        if (CHECK >= 2) throw new IllegalStateException(msg);
        if (hazardLogged.add(b.owner.id + "/" + b.name))
            System.err.println(msg + " (logged once per buffer)");
    }

    /** Renderer: the frame command buffer records, no pass bound, before FrameStage.BEFORE_MAIN_PASS hooks. */
    public void frameRecordingStarted() {
        drainDeferred();
    }

    private void drainDeferred() {
        if (deferredUploads.isEmpty() || draining || apiPassOpen() || !device.frameRecording() || !device.inFrameCopyPossible()) return;
        draining = true;
        try {
            // US-REV (review M2): one barrier for a run of copies, not one per copy: a run ends only where a copy overlaps
            // bytes an earlier copy of the run writes (that WAW needs its own barrier); FIFO order is kept
            int n = deferredUploads.size();
            for (int from = 0; from < n; ) {
                int to = from + 1;
                while (to < n && to - from < 64 && !overlapsRun(from, to)) to++; // runs of at most 64: the overlap test stays O(64 n)
                drainEpoch++;
                for (int i = from; i < to; i++) {
                    Buf b = (Buf) deferredUploads.get(i)[0];
                    if (b.alive && b.drainEpoch != drainEpoch) {
                        b.drainEpoch = drainEpoch;
                        use(b, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, true);
                    }
                }
                flushBarrier();
                for (int i = from; i < to; i++) {
                    Object[] e = deferredUploads.get(i);
                    Buf b = (Buf) e[0];
                    if (!b.alive) continue;
                    device.uploadInFrame(b.dev, (Long) e[1], (ByteBuffer) e[2]);
                    b.inStreamWrite = true;
                }
                from = to;
            }
        } finally {
            for (Object[] e : deferredUploads) {
                ((Buf) e[0]).deferred--;
                MemoryUtil.memFree((ByteBuffer) e[2]);
            }
            deferredUploads.clear();
            pendingBytes = 0;
            draining = false;
        }
    }

    private long drainEpoch;

    /** entry {@code j} writes bytes of the same buffer an entry in [from, j) writes */
    private boolean overlapsRun(int from, int j) {
        Object[] e = deferredUploads.get(j);
        long a = (Long) e[1], z = a + ((ByteBuffer) e[2]).remaining();
        for (int i = from; i < j; i++) {
            Object[] f = deferredUploads.get(i);
            if (f[0] != e[0]) continue;
            long fa = (Long) f[1];
            if (fa < z && a < fa + ((ByteBuffer) f[2]).remaining()) return true;
        }
        return false;
    }

    private void dropDeferred(Buf b) {
        deferredUploads.removeIf(e -> {
            if (e[0] != b) return false;
            pendingBytes -= ((ByteBuffer) e[2]).remaining();
            MemoryUtil.memFree((ByteBuffer) e[2]);
            return true;
        });
        b.deferred = 0;
    }

    // ================================================================================================ hazards

    private int pendSrcStages, pendSrcAccess, pendDstStages, pendDstAccess;

    /** Notes one use of {@code b}; the barrier it needs is collected until {@link #flushBarrier}. */
    private void use(Buf b, int stage, int access, boolean write) {
        if (!draining && !deferredUploads.isEmpty()) { // US-REV: queued uploads are recorded before any later GPU work
            drainDeferred();
            if (b.deferred > 0 && CHECK > 0)
                hazard(b, "used while an upload into it is still deferred (recorded at the next frame start): this use reads the OLD bytes");
        }
        b.lastUseSerial = frameSerial;
        if (b.writeStages != 0) { // RAW / WAW
            pendSrcStages |= b.writeStages;
            pendSrcAccess |= b.writeAccess;
            pendDstStages |= stage;
            pendDstAccess |= access;
        }
        if (write && b.readStages != 0) { // WAR: execution dependency only
            pendSrcStages |= b.readStages;
            pendDstStages |= stage;
        }
        if (write) {
            b.inStreamWrite = false;
            b.writeStages = stage;
            b.writeAccess = access & (VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
            b.readStages = 0;
        } else {
            b.readStages |= stage;
        }
    }

    private void flushBarrier() {
        if (pendSrcStages != 0) device.barrier(pendSrcStages, pendSrcAccess, pendDstStages, pendDstAccess);
        pendSrcStages = pendSrcAccess = pendDstStages = pendDstAccess = 0;
    }

    /** After a barrier the write is visible: clear the pending write for the buffers just used as readers. */
    private void settleReads(Buf[] bufs) {
        for (Buf b : bufs)
            if (b != null && b.writeStages != 0 && b.readStages != 0) {
                b.writeStages = 0;
                b.inStreamWrite = false;
            }
    }

    // ================================================================================================ compute

    public ComputePipelineHandle computePipeline(String ownerId, String name, String glsl450, int storageBuffers, int pushBytes) {
        return computePipeline(ownerId, name, glsl450, storageBuffers, 0, pushBytes);
    }

    /** api 4.1: storage buffers 0..n-1, then {@code sampledTextures} combined image samplers at n.. */
    public ComputePipelineHandle computePipeline(String ownerId, String name, String glsl450, int storageBuffers, int sampledTextures, int pushBytes) {
        Owner o = owner(ownerId);
        if (storageBuffers < 0 || storageBuffers > 16) throw new IllegalArgumentException("storage buffers 0..16");
        if (sampledTextures < 0 || sampledTextures > 8) throw new IllegalArgumentException("sampled textures 0..8");
        if (pushBytes < 0 || pushBytes > 128 || (pushBytes & 3) != 0) throw new IllegalArgumentException("push constants 0..128 bytes, multiple of 4");
        ByteBuffer spv = Glsl.compile(ownerId + ":" + name, glsl450, Glsl.COMPUTE);
        try {
            return new Compute(o, name, device.createComputePipeline(name, spv, storageBuffers, sampledTextures, pushBytes), storageBuffers,
                    sampledTextures, pushBytes);
        } finally {
            MemoryUtil.memFree(spv);
        }
    }

    private Buf[] bindings(int expected, IrohCompute.Binding[] b, String what) {
        int n = b == null ? 0 : b.length;
        if (n != expected) throw new IllegalArgumentException(what + ": " + n + " bindings for " + expected + " storage buffers");
        Buf[] out = new Buf[n];
        for (int i = 0; i < n; i++) {
            if (b[i] == null) throw new IllegalArgumentException(what + ": binding " + i + " is null");
            out[i] = buf(b[i].buffer());
        }
        return out;
    }

    private void checkPush(int expected, ByteBuffer push) {
        int n = push == null ? 0 : push.remaining();
        if (n != expected) throw new IllegalArgumentException("push constants: " + n + " bytes for a pipeline declaring " + expected);
    }

    private void checkOutside(String what) {
        if (!device.canRecordOutsideMainPass())
            throw new IllegalStateException(what + " records outside a render pass: call it from FrameStage.BEFORE_MAIN_PASS (or outside beginRendering)");
    }

    public void dispatch(ComputePipelineHandle pipeline, IrohCompute.Binding[] b, ByteBuffer push, int x, int y, int z) {
        dispatch(pipeline, b, null, push, x, y, z);
    }

    public void dispatch(ComputePipelineHandle pipeline, IrohCompute.Binding[] b, GpuTexture[] textures, ByteBuffer push, int x, int y, int z) {
        Compute p = compute(pipeline);
        Object[] tex = textures(p.name, p.textures, textures, null, null);
        Buf[] bufs = bindings(p.storage, b, p.name);
        checkPush(p.push, push);
        if (x < 1 || y < 1 || z < 1 || x > MAX_GROUPS || y > MAX_GROUPS || z > MAX_GROUPS)
            throw new IllegalArgumentException("dispatch " + x + "x" + y + "x" + z + ": each 1.." + MAX_GROUPS);
        checkOutside("dispatch");
        declare(b, bufs, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
        sampleTargets(textures, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
        flushBarrier();
        device.dispatch(p.dev, devs(bufs), tex, push, x, y, z);
    }

    public void dispatchIndirect(ComputePipelineHandle pipeline, IrohCompute.Binding[] b, ByteBuffer push, GpuBuffer args, long offset) {
        dispatchIndirect(pipeline, b, null, push, args, offset);
    }

    public void dispatchIndirect(ComputePipelineHandle pipeline, IrohCompute.Binding[] b, GpuTexture[] textures, ByteBuffer push, GpuBuffer args, long offset) {
        Compute p = compute(pipeline);
        Object[] tex = textures(p.name, p.textures, textures, null, null);
        Buf[] bufs = bindings(p.storage, b, p.name);
        checkPush(p.push, push);
        Buf a = buf(args);
        if ((a.usage & INDIRECT) == 0) throw new IllegalArgumentException(a.name + " lacks INDIRECT usage");
        if (offset < 0 || (offset & 3) != 0 || offset + 12 > a.bytes) throw new IllegalArgumentException("indirect offset " + offset + " outside " + a.name);
        checkOutside("dispatchIndirect");
        use(a, VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT, VK_ACCESS_INDIRECT_COMMAND_READ_BIT, false);
        declare(b, bufs, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
        sampleTargets(textures, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
        flushBarrier();
        device.dispatchIndirect(p.dev, devs(bufs), tex, push, a.dev, offset);
    }

    /** Device objects of sampled textures, checked: count, liveness, this device, not an attachment of the pass. */
    private Object[] textures(String what, int expected, GpuTexture[] t, Target color, Target depth) {
        int n = t == null ? 0 : t.length;
        if (n != expected) throw new IllegalArgumentException(what + ": " + n + " textures for " + expected);
        Object[] out = new Object[n];
        for (int i = 0; i < n; i++) {
            GpuTexture x = t[i];
            if (x == null) throw new IllegalArgumentException(what + ": texture " + i + " is null");
            if (x instanceof Target tg && tg.core() == this) {
                tg.checkAlive();
                if (tg == color || tg == depth) throw new IllegalArgumentException(what + ": texture " + i + " is the pass's own attachment");
                out[i] = tg.dev;
            } else if (x instanceof Tex tx && tx.core() == this) {
                tx.checkAlive();
                out[i] = tx.dev;
            } else if (x instanceof Ext e && e.core() == this) {
                out[i] = e.key;
            } else throw new IllegalArgumentException(what + ": texture " + i + " is not an api 4 texture of this device"
                    + (x instanceof MainToken ? " (the main target cannot be sampled: copy it with mainDepthCopy)" : ""));
        }
        return out;
    }

    private boolean targetsWritten;

    /** A target written as an attachment / by a copy and now sampled: one barrier from those writes to {@code stage}. */
    private void sampleTargets(GpuTexture[] t, int stage) {
        if (t == null || !targetsWritten) return;
        for (GpuTexture x : t)
            if (x instanceof Target tg && tg.written) {
                device.barrier(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_WRITE_BIT, stage, VK_ACCESS_SHADER_READ_BIT);
                clearWritten();
                return;
            }
    }

    private void clearWritten() {
        for (Owner o : owners.values()) for (Res r : o.live) if (r instanceof Target tg) tg.written = false;
        targetsWritten = false;
    }

    /**
     * Makes every write recorded so far visible to everything after (one global barrier, only when something is pending).
     * Iroh calls it after FrameStage.BEFORE_MAIN_PASS and at the end of {@link #runOutsideMainPass}, so main-pass draws
     * (which cannot place barriers) see what mods wrote before.
     */
    public void settleAll() {
        drainDeferred(); // US-REV: queued uploads first (free here: no pass is bound), so main-pass reads see them settled
        boolean pending = targetsWritten;
        for (Owner o : owners.values())
            for (Res r : o.live)
                if (r instanceof Buf b && b.writeStages != 0) {
                    pending = true;
                    b.writeStages = 0;
                    b.writeAccess = 0;
                    b.inStreamWrite = false;
                }
        if (pending && device.canRecordOutsideMainPass())
            device.barrier(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
        clearWritten();
    }

    private int outside;

    public void runOutsideMainPass(Runnable work) {
        require41("runOutsideMainPass");
        // INT-3 interaction matrix (MainPassArbiter): never inside an open beginRendering (the main join included)
        if (inMain || passColor != null || passDepth != null)
            throw new IllegalStateException("runOutsideMainPass inside an open beginRendering: endRendering first");
        if (outside > 0) { // nested: already outside every pass
            work.run();
            return;
        }
        device.runOutsideMainPass(() -> {
            outside++;
            try {
                drainDeferred(); // US-REV: uploads queued in this stage ride on this break (and are settled at its end)
                work.run();
            } finally {
                outside--;
                settleAll();
            }
        });
    }

    private void declare(IrohCompute.Binding[] b, Buf[] bufs, int stage) {
        for (int i = 0; i < bufs.length; i++) {
            IrohCompute.Access acc = b[i].access();
            boolean write = acc != IrohCompute.Access.READ;
            int access = (acc != IrohCompute.Access.WRITE ? VK_ACCESS_SHADER_READ_BIT : 0) | (write ? VK_ACCESS_SHADER_WRITE_BIT : 0);
            use(bufs[i], stage, access, write);
        }
    }

    private Compute compute(ComputePipelineHandle h) {
        if (!(h instanceof Compute c) || c.core() != this) throw new IllegalArgumentException("not an api 4 compute pipeline of this device");
        c.checkAlive();
        return c;
    }

    private static Object[] devs(Buf[] bufs) {
        Object[] o = new Object[bufs.length];
        for (int i = 0; i < bufs.length; i++) o[i] = bufs[i].dev;
        return o;
    }

    // ================================================================================================ targets

    public RenderTargetHandle createTarget(String ownerId, String name, IrohTargets.Format format, int width, int height, float scale) {
        Owner o = owner(ownerId);
        if (format == null) throw new IllegalArgumentException("format required");
        if (scale > 0) {
            if (scale > 2) throw new IllegalArgumentException("scale 0..2");
            width = Math.max(1, Math.round((worldPhase ? worldW : screenW) * scale)); // INT-2: size of the phase it is made in
            height = Math.max(1, Math.round((worldPhase ? worldH : screenH) * scale));
        }
        if (width < 1 || height < 1 || width > 16384 || height > 16384) throw new IllegalArgumentException("target size " + width + "x" + height);
        if (format.depth && format != IrohTargets.Format.DEPTH32F && !device.supportsDepthTarget(format.vkFormat))
            throw new UnsupportedOperationException(format + " targets are not supported on this device (DEPTH32F is everywhere; the other depth "
                    + "formats exist for pipelines that join the main target: build those with mainDepth().format())");
        if (!device.frameRecording()) { // V-M31: a clear code, no image created (was: IllegalStateException after the image existed)
            lastRefusal = "OUTSIDE_FRAME: " + ownerId + ": target " + name + " needs a recording frame; create targets from a "
                    + "FrameStage hook (FrameStage.BEFORE_MAIN_PASS), not from a client tick or init";
            return null;
        }
        long bytes = (long) width * height * format.bytesPerTexel;
        if (o.bytes + bytes > ownerShareBytes()) {
            lastRefusal = ownerId + ": target " + name + " (" + (bytes >> 20) + " MiB) would exceed its share " + (ownerShareBytes() >> 20)
                    + " MiB (holds " + (o.bytes >> 20) + " MiB)";
            return null;
        }
        return new Target(o, name, format, width, height, scale, device.createImage(name, width, height, format.vkFormat, format.depth));
    }

    /** Window resize: screen-scaled targets are recreated (old images freed after the GPU is done). Contents are lost. */
    public void resize(int w, int h) {
        screenW = Math.max(1, w);
        screenH = Math.max(1, h);
        for (Owner o : owners.values())
            for (Res r : o.live)
                if (r instanceof Target t && t.scale > 0 && !t.worldSized)
                    refit(t, Math.max(1, Math.round(screenW * t.scale)), Math.max(1, Math.round(screenH * t.scale)));
    }

    /** INT-2: Iroh's world phase opens (render size w x h) or closes. Render thread. */
    public void setWorldPhase(boolean active, int w, int h) {
        worldPhase = active;
        if (active) {
            worldW = Math.max(1, w);
            worldH = Math.max(1, h);
        }
    }

    public boolean worldPhase() {
        return worldPhase;
    }

    /** how many times a scaled target was recreated to follow its phase (diagnostics, tests) */
    public long refits() {
        return refits;
    }

    /** INT-2 phase-size rule: a scaled target takes scale x the CURRENT phase size before it is drawn into. */
    public void fitPhase(RenderTargetHandle h) {
        Target t = target(h);
        if (t.scale <= 0) return;
        int pw = worldPhase ? worldW : screenW, ph = worldPhase ? worldH : screenH;
        t.worldSized = worldPhase;
        refit(t, Math.max(1, Math.round(pw * t.scale)), Math.max(1, Math.round(ph * t.scale)));
    }

    private void refit(Target t, int nw, int nh) {
        if (nw == t.width && nh == t.height) return;
        device.destroyImage(t.dev);
        t.owner.bytes -= t.bytes;
        t.dev = device.createImage(t.name, nw, nh, t.format.vkFormat, t.format.depth);
        t.width = nw;
        t.height = nh;
        t.bytes = (long) nw * nh * t.format.bytesPerTexel;
        t.owner.bytes += t.bytes;
        refits++;
    }

    Target target(RenderTargetHandle h) {
        if (h instanceof MainToken) throw new IllegalArgumentException("the main target only works as a beginRendering attachment");
        if (!(h instanceof Target t) || t.core() != this) throw new IllegalArgumentException("not an api 4 render target of this device");
        t.checkAlive();
        return t;
    }

    /**
     * VL-9: the VkBuffer behind a buffer of this layer (a shader pack's LOD programs draw Iroh's LOD lists out of it), 0
     * when the device is not Vulkan. The owner keeps it alive; Iroh's own draws of the same buffers order its writes.
     */
    public long vkBuffer(GpuBuffer b) {
        return buf(b).dev instanceof VkGpuDevice.VkBuf v ? v.buffer() : 0L;
    }

    /** VL-9: whether indirect lists are drawn with a GPU count (tier T-A); false = zero-tailed lists drawn whole (T-B) */
    public boolean supportsDrawIndirectCount() {
        return device.supportsDrawIndirectCount();
    }

    /**
     * P2-12 (RQ-APP1-a): every stage an api 4 render target is touched in: attachment output / depth tests, shader sampling (vertex and
     * fragment of the pass's draws; compute kept for mods that sample targets there), and the copies of MainDepth / readback. A branch
     * with ray tracing adds its stages at its own call sites.
     */
    public static final int TARGET_STAGES = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
            | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT
            | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT;
    public static final int TARGET_WRITE_ACCESS = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
            | VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_SHADER_WRITE_BIT;
    public static final int TARGET_ACCESS = TARGET_WRITE_ACCESS | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT
            | VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_TRANSFER_READ_BIT;
    private static final boolean LEGACY_TARGET_BARRIER = Boolean.getBoolean("iroh.api4.legacyTargetBarrier");

    /** The device's object behind a buffer (offline readback in tests: HeadlessGpuDevice.readBuffer). */
    public Object nativeBuffer(GpuBuffer b) {
        return buf(b).dev;
    }

    /** The device's object behind a target (in-game helpers such as MainDepth). */
    public Object nativeImage(RenderTargetHandle t) {
        return target(t).dev;
    }

    public ByteBuffer readback(RenderTargetHandle t) {
        return device.readback(target(t).dev);
    }

    // ================================================================================================ api 4.1 textures / main

    public GpuTexture externalTexture(String key) {
        require41("Iroh textures");
        return externals.computeIfAbsent(key, Ext::new);
    }

    /** Offline: the image a key resolves to (the test bed's block atlas / lightmap). */
    public void standIn(String key, GpuTexture texture) {
        Object[] d = textures("standIn", 1, new GpuTexture[]{texture}, null, null);
        if (d[0] instanceof GpuDevice.External) throw new IllegalArgumentException("a stand-in must be a real texture");
        device.setStandIn(key, d[0]);
    }

    public GpuTexture createTexture(String ownerId, String name, int w, int h, int levels, ByteBuffer texels, boolean linear) {
        require41("IrohTextures.create");
        Owner o = owner(ownerId);
        if (w < 1 || h < 1 || w > 16384 || h > 16384 || levels < 1 || levels > 32 - Integer.numberOfLeadingZeros(Math.max(w, h)))
            throw new IllegalArgumentException("texture " + w + "x" + h + " with " + levels + " levels");
        long bytes = 0;
        for (int l = 0; l < levels; l++) bytes += (long) Math.max(1, w >> l) * Math.max(1, h >> l) * 4;
        if (texels == null || texels.remaining() < bytes || !texels.isDirect())
            throw new IllegalArgumentException("texture " + name + ": a direct buffer of " + bytes + " bytes (all levels)");
        if (o.bytes + bytes > ownerShareBytes()) {
            lastRefusal = ownerId + ": texture " + name + " would exceed its share";
            return null;
        }
        return new Tex(o, name, bytes, w, h, device.createTexture(name, w, h, levels, texels, linear));
    }

    /** Offline: targets standing in for the game's main colour and depth (VL-6a: any colour + any depth format, as on devices). */
    public void standInMain(RenderTargetHandle color, RenderTargetHandle depth) {
        Target c = target(color), d = target(depth);
        if (c.format.depth || !d.format.depth) throw new IllegalArgumentException("a colour target + a depth target");
        device.setMainStandIn(c.dev, d.dev);
    }

    public RenderTargetHandle mainColor() {
        require41("mainColor");
        return mainColor;
    }

    public RenderTargetHandle mainDepth() {
        require41("mainDepth");
        return mainDepth;
    }

    public void mainDepthCopy(RenderTargetHandle target) {
        Target t = target(target);
        if (t.format != IrohTargets.Format.DEPTH32F) throw new IllegalArgumentException("mainDepthCopy into a DEPTH32F target");
        checkOutside("mainDepthCopy");
        fitPhase(t); // INT-2 phase-size rule (INT-3: kept through the api 4.1 merge): render size inside the world phase
        device.copyMainDepth(t.dev);
    }

    /** NR-1: the main colour (active set, its format) into {@code target} (RGBA8 = the main colour format); outside a pass. */
    public void mainColorCopy(RenderTargetHandle target) {
        Target t = target(target);
        if (t.format.vkFormat != device.mainColorFormat()) throw new IllegalArgumentException("mainColorCopy into a target of the main colour format");
        checkOutside("mainColorCopy");
        fitPhase(t);
        device.copyMainColor(t.dev);
    }

    public void copyTarget(RenderTargetHandle src, RenderTargetHandle dst) {
        require41("IrohTargets.copy");
        Target a = target(src), b = target(dst);
        if (a != b) fitPhase(b); // INT-3: the written side follows the phase (the source keeps its contents and size)
        if (a == b || a.format != b.format || a.width != b.width || a.height != b.height)
            throw new IllegalArgumentException("copy needs two different targets of equal size and format");
        checkOutside("copy");
        device.copyImage(a.dev, b.dev);
    }

    public void uploadTarget(RenderTargetHandle target, ByteBuffer texels) {
        Target t = target(target);
        if (t.format.depth && t.format != IrohTargets.Format.DEPTH32F) throw new IllegalArgumentException("upload into " + t.name + ": depth uploads are DEPTH32F only");
        long need = (long) t.width * t.height * t.format.bytesPerTexel; // NR-2: was * 4 (RGBA32UI stand-ins are 16 B per texel)
        if (texels == null || !texels.isDirect() || texels.remaining() < need)
            throw new IllegalArgumentException("upload into " + t.name + ": a direct buffer of " + need + " bytes");
        checkOutside("upload");
        device.uploadImage(t.dev, texels);
    }

    public int framesInFlight() {
        return device.framesInFlight();
    }

    public int frameSlot() {
        return device.frameSlot();
    }

    // ================================================================================================ api 4.1 profiling

    private record Marker(String key, int begin, int end) {}

    private final List<List<Marker>> markers = new ArrayList<>();
    private final Map<String, Integer> openMarks = new HashMap<>();
    private final Map<String, double[]> passMs = new LinkedHashMap<>(); // key -> {ema, last, frames, sum}
    private int queries;
    private boolean queriesReset, queriesFailed;

    /** Start of a frame: the slot's previous queries are finished (fence waited); fold them into the per-pass times. */
    public void frameStart() {
        // UPLOAD-SYNC: game: beginFrame after this slot's fence wait, so frames up to serial - framesInFlight have finished
        if (renderThread == null) renderThread = Thread.currentThread();
        frameSerial++;
        completedSerial = frameSerial - Math.max(1, device.framesInFlight());
        drainDeferred(); // offline (a frame can record now); in game the frame buffer is not begun yet: frameRecordingStarted
        int slot = device.frameSlot();
        while (markers.size() <= slot) markers.add(new ArrayList<>());
        List<Marker> m = markers.get(slot);
        if (!m.isEmpty()) {
            int max = 0;
            for (Marker k : m) max = Math.max(max, Math.max(k.begin, k.end) + 1);
            long[] t = device.readTimestamps(slot, max);
            if (t != null)
                for (Marker k : m) {
                    if (k.end < 0) continue;
                    double ms = (t[k.end] - t[k.begin]) / 1e6;
                    double[] v = passMs.computeIfAbsent(k.key, x -> new double[4]);
                    v[0] = v[2] == 0 ? ms : v[0] * 0.9 + ms * 0.1;
                    v[1] = ms;
                    v[2]++;
                    v[3] += ms;
                }
            m.clear();
        }
        queries = 0;
        queriesReset = queriesFailed = false;
        openMarks.clear();
    }

    /** GPU time of {@code pass} of {@code owner} from here to {@link #profileEnd}; nothing where timestamps are unsupported. */
    public void profileBegin(String ownerId, String pass) {
        require41("IrohProfile");
        if (queriesFailed || device.timestampCapacity() == 0) return;
        if (!queriesReset) {
            if (!device.resetTimestamps()) {
                queriesFailed = true;
                return;
            }
            queriesReset = true;
        }
        if (queries + 2 > device.timestampCapacity()) return;
        String key = owner(ownerId).id + " " + pass;
        int i = queries++;
        device.writeTimestamp(i);
        openMarks.put(ownerId, i);
        int slot = device.frameSlot();
        while (markers.size() <= slot) markers.add(new ArrayList<>());
        markers.get(slot).add(new Marker(key, i, -1));
    }

    public void profileEnd(String ownerId) {
        Integer b = openMarks.remove(ownerId);
        if (b == null) return;
        int i = queries++;
        device.writeTimestamp(i);
        List<Marker> m = markers.get(device.frameSlot());
        for (int k = m.size() - 1; k >= 0; k--)
            if (m.get(k).begin == b) {
                m.set(k, new Marker(m.get(k).key, b, i));
                break;
            }
    }

    /** Smoothed ms of a pass (0 when never measured). */
    public double profileMs(String ownerId, String pass) {
        double[] v = passMs.get(ownerId + " " + pass);
        return v == null ? 0 : v[0];
    }

    /** Mean ms of a pass over every frame measured so far, and how many frames. */
    public double[] profileMean(String ownerId, String pass) {
        double[] v = passMs.get(ownerId + " " + pass);
        return v == null ? new double[]{0, 0} : new double[]{v[3] / Math.max(1, v[2]), v[2]};
    }

    /** "vista mesh=0.210 vista cull=0.050 ..." (smoothed ms). */
    public String profileLine() {
        StringBuilder b = new StringBuilder();
        for (var e : passMs.entrySet()) {
            if (b.length() > 0) b.append(' ');
            b.append(e.getKey().replace(' ', ':')).append('=').append(String.format(Locale.ROOT, "%.3f", e.getValue()[0]));
        }
        return b.toString();
    }

    // ================================================================================================ indirect draws

    public IndirectPipelineHandle indirectPipeline(String ownerId, String name, String vertexGlsl, String fragmentGlsl, int storageBuffers,
                                                   int sampledTextures, int pushBytes, IrohTargets.Format color, IrohTargets.Format depth,
                                                   int depthCompare, boolean depthWrite, boolean blend) {
        return indirectPipeline(ownerId, name, vertexGlsl, fragmentGlsl, storageBuffers, sampledTextures, pushBytes, color, depth, depthCompare,
                depthWrite, blend ? IrohTargets.Blend.ALPHA : IrohTargets.Blend.NONE);
    }

    public IndirectPipelineHandle indirectPipeline(String ownerId, String name, String vertexGlsl, String fragmentGlsl, int storageBuffers,
                                                   int sampledTextures, int pushBytes, IrohTargets.Format color, IrohTargets.Format depth,
                                                   int depthCompare, boolean depthWrite, IrohTargets.Blend blend) {
        Owner o = owner(ownerId);
        if (blend == null) throw new IllegalArgumentException("blend required");
        if (color == null && depth == null) throw new IllegalArgumentException("a colour or a depth format");
        if (color != null && color.depth) throw new IllegalArgumentException("colour format " + color + " is a depth format");
        if (depth != null && !depth.depth) throw new IllegalArgumentException("depth format " + depth + " is not a depth format");
        if (storageBuffers < 0 || storageBuffers > 16 || sampledTextures < 0 || sampledTextures > 8) throw new IllegalArgumentException("bindings");
        if (pushBytes < 0 || pushBytes > 128 || (pushBytes & 3) != 0) throw new IllegalArgumentException("push constants 0..128, multiple of 4");
        ByteBuffer vs = Glsl.compile(ownerId + ":" + name + ".vert", vertexGlsl, Glsl.VERTEX);
        ByteBuffer fs = Glsl.compile(ownerId + ":" + name + ".frag", fragmentGlsl, Glsl.FRAGMENT);
        try {
            Object dev = device.createDrawPipeline(name, vs, fs, storageBuffers, sampledTextures, pushBytes,
                    color == null ? 0 : color.vkFormat, depth == null ? 0 : depth.vkFormat, depthCompare, depthWrite, blend.ordinal());
            return new Indirect(o, name, dev, storageBuffers, sampledTextures, pushBytes, color, depth);
        } finally {
            MemoryUtil.memFree(vs);
            MemoryUtil.memFree(fs);
        }
    }

    private Target passColor, passDepth;
    private final Set<Buf> passReads = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<String> passPrepared = new HashSet<>();

    /** What the next pass's indirect draws need prepared (a fallback without drawIndirectCount, and the barriers). */
    public void prepareIndirectCount(GpuBuffer commands, long commandOffset, GpuBuffer count, long countOffset, int maxDraws, int stride) {
        Buf c = buf(commands), n = buf(count);
        checkIndirectRange(c, commandOffset, n, countOffset, maxDraws, stride);
        checkOutside("prepareIndirectCount");
        if (!device.supportsDrawIndirectCount()) {
            // fallback: Iroh's own compute sets instanceCount = 0 for commands at or after the count, then the pass draws
            // maxDraws commands with vkCmdDrawIndexedIndirect (same image, no CPU readback)
            use(c, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT, true);
            use(n, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT, false);
            flushBarrier();
            zeroTail(c, commandOffset, n, countOffset, maxDraws, stride);
        }
        passPrepared.add(key(c, commandOffset, n, countOffset, maxDraws, stride));
    }

    private Object zeroTailPipe;

    private void zeroTail(Buf c, long off, Buf n, long countOff, int maxDraws, int stride) {
        if (zeroTailPipe == null) {
            String src = """
                    #version 450
                    layout(local_size_x = 64) in;
                    layout(std430, set = 0, binding = 0) buffer Cmds { uint cmds[]; };
                    layout(std430, set = 0, binding = 1) readonly buffer Count { uint counts[]; };
                    layout(push_constant) uniform P { uint first; uint countWord; uint maxDraws; uint strideWords; } p;
                    void main() {
                        uint i = gl_GlobalInvocationID.x;
                        if (i >= p.maxDraws) return;
                        if (i >= counts[p.countWord]) cmds[p.first + i * p.strideWords + 1u] = 0u; // instanceCount
                    }
                    """;
            ByteBuffer spv = Glsl.compile("iroh:zeroTail", src, Glsl.COMPUTE);
            try {
                zeroTailPipe = device.createComputePipeline("iroh zero tail", spv, 2, 0, 16);
            } finally {
                MemoryUtil.memFree(spv);
            }
        }
        ByteBuffer push = MemoryUtil.memAlloc(16);
        try {
            push.putInt((int) (off >> 2)).putInt((int) (countOff >> 2)).putInt(maxDraws).putInt(stride >> 2).flip();
            device.dispatch(zeroTailPipe, new Object[]{c.dev, n.dev}, null, push, (maxDraws + 63) / 64, 1, 1);
        } finally {
            MemoryUtil.memFree(push);
        }
        c.writeStages = VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
        c.writeAccess = VK_ACCESS_SHADER_WRITE_BIT;
        c.readStages = 0;
    }

    private static String key(Buf c, long off, Buf n, long countOff, int max, int stride) {
        return System.identityHashCode(c) + ":" + off + ":" + System.identityHashCode(n) + ":" + countOff + ":" + max + ":" + stride;
    }

    private static void checkIndirectRange(Buf c, long off, Buf n, long countOff, int maxDraws, int stride) {
        if ((c.usage & INDIRECT) == 0 || (n.usage & INDIRECT) == 0) throw new IllegalArgumentException("command and count buffers need INDIRECT usage");
        if (maxDraws < 1) throw new IllegalArgumentException("maxDraws >= 1");
        if (stride < 20 || (stride & 3) != 0) throw new IllegalArgumentException("stride " + stride + ": at least 20 (VkDrawIndexedIndirectCommand), multiple of 4");
        if (off < 0 || (off & 3) != 0 || off + (long) (maxDraws - 1) * stride + 20 > c.bytes)
            throw new IllegalArgumentException("commands [" + off + ", +" + maxDraws + " x " + stride + "] outside " + c.name + " (" + c.bytes + " bytes)");
        if (countOff < 0 || (countOff & 3) != 0 || countOff + 4 > n.bytes) throw new IllegalArgumentException("count offset " + countOff + " outside " + n.name);
    }

    /**
     * Starts drawing into {@code color} / {@code depth} (either may be null). {@code reads}: every buffer the pass's draws
     * read (storage, index, commands, counts): their barriers go here, before the pass.
     */
    public void beginRendering(RenderTargetHandle color, RenderTargetHandle depth, boolean clear, float[] clearRgba, float clearDepth, GpuBuffer... reads) {
        if (color instanceof MainToken || depth instanceof MainToken) {
            beginMain(color, depth, clear, reads);
            return;
        }
        Target c = color == null ? null : target(color), d = depth == null ? null : target(depth);
        if (c == null && d == null) throw new IllegalArgumentException("a colour or a depth target");
        if (c != null) fitPhase(c); // INT-2 phase-size rule
        if (d != null) fitPhase(d);
        if (c != null && c.format.depth) throw new IllegalArgumentException(c.name + " is a depth target");
        if (d != null && !d.format.depth) throw new IllegalArgumentException(d.name + " is not a depth target");
        if (c != null && d != null && (c.width != d.width || c.height != d.height)) throw new IllegalArgumentException("colour and depth sizes differ");
        checkOutside("beginRendering");
        passReads.clear();
        for (GpuBuffer r : reads) {
            Buf b = buf(r);
            int stage = VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT
                    | VK_PIPELINE_STAGE_VERTEX_INPUT_BIT;
            use(b, stage, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_INDIRECT_COMMAND_READ_BIT | VK_ACCESS_INDEX_READ_BIT, false);
            passReads.add(b);
        }
        // the targets themselves: earlier writes (a previous pass / a MainDepth copy) become visible, and earlier reads of them
        // (sampled by a previous pass) finish before this pass writes. P2-12 (RQ-APP1-a): the target stage/access sets, not ALL_COMMANDS
        // -> ALL_COMMANDS (targets are only ever attachments, sampled textures and copy targets; buffers have their own tracking in use()).
        if (LEGACY_TARGET_BARRIER) // -Diroh.api4.legacyTargetBarrier=true: the pre-P2-12 global barrier (A/B counts in apiReplay)
            device.barrier(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
        else device.barrier(TARGET_STAGES, TARGET_WRITE_ACCESS, TARGET_STAGES, TARGET_ACCESS);
        flushBarrier();
        settleReads(passReads.toArray(new Buf[0]));
        device.beginRendering(c == null ? null : c.dev, d == null ? null : d.dev, clearRgba == null ? new float[4] : clearRgba, clearDepth, clear);
        passColor = c;
        passDepth = d;
        if (c != null) c.written = true;
        if (d != null) d.written = true;
        targetsWritten = true;
    }

    private boolean inMain;

    /** US-REV: the in-stream uploads into these buffers become visible to everything after (one targeted barrier). */
    private void settleUploads(GpuBuffer[] reads) {
        boolean any = false;
        for (GpuBuffer r : reads) any |= buf(r).inStreamWrite;
        if (!any) return;
        device.barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
        for (GpuBuffer r : reads) {
            Buf b = buf(r);
            if (!b.inStreamWrite) continue;
            b.writeStages = 0;
            b.writeAccess = 0;
            b.inStreamWrite = false;
        }
    }

    /** Joins the main pass: no barriers possible, so every declared read must already be settled. */
    private void beginMain(RenderTargetHandle color, RenderTargetHandle depth, boolean clear, GpuBuffer[] reads) {
        if (color != mainColor || depth != mainDepth) throw new IllegalArgumentException("the main target: mainColor() with mainDepth()");
        if (clear) throw new IllegalArgumentException("the main target is never cleared by a mod");
        if (inMain || passColor != null || passDepth != null) throw new IllegalStateException("a pass is already open");
        mainColor.format(); // VL-6a: any main formats the api can name (pipelines are checked against them at each draw)
        mainDepth.format();
        passReads.clear();
        // UPLOAD-SYNC: an IN-STREAM upload still needs its barrier; the main pass cannot hold one, so place it before the
        // join (outside the pass when possible, else one pass break). US-REV: a declared read with a QUEUED upload is
        // recorded in that same break (with every other queued upload: FIFO), and the barrier is a targeted one
        // (transfer writes of these buffers -> everything after), not settleAll's ALL_COMMANDS drain and owner scan.
        boolean need = false;
        for (GpuBuffer r : reads) {
            Buf b = buf(r);
            need |= b.inStreamWrite || b.deferred > 0;
        }
        if (need) {
            Runnable settle = () -> {
                drainDeferred();
                if (targetsWritten) settleAll(); // as before US-REV: a pending target write is settled in the same place
                else settleUploads(reads);
            };
            if (device.canRecordOutsideMainPass()) settle.run();
            else {
                uploadBreaks++;
                device.runOutsideMainPass(() -> {
                    device.flushQueuedInFrame(); // the break also records the queued image copies (VulkanImage.flushInFrame)
                    settle.run();
                });
            }
        }
        for (GpuBuffer r : reads) {
            Buf b = buf(r);
            // a PRE-FRAME upload is fine: it lands before the frame's GPU work (game: UploadManager at endFrame, waited by
            // the frame submit; offline: emulated)
            boolean uploadOnly = b.writeStages == VK_PIPELINE_STAGE_TRANSFER_BIT && b.writeAccess == VK_ACCESS_TRANSFER_WRITE_BIT && !b.inStreamWrite;
            if (b.writeStages != 0 && !uploadOnly)
                throw new IllegalStateException(b.name + " was written after the last settle: write it in BEFORE_MAIN_PASS or runOutsideMainPass");
            b.readStages |= VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT;
            b.lastUseSerial = frameSerial; // US-REV (review B1): this frame reads it: a later upload must not take the pre-frame path
            passReads.add(b);
        }
        if (targetsWritten) throw new IllegalStateException("a target was written after the last settle: render it inside runOutsideMainPass");
        device.beginMainRendering();
        inMain = true;
    }

    public void endRendering() {
        if (inMain) {
            device.endMainRendering();
            inMain = false;
        } else {
            if (passColor == null && passDepth == null) throw new IllegalStateException("endRendering without beginRendering");
            device.endRendering();
        }
        passColor = passDepth = null;
        passReads.clear();
        passPrepared.clear();
    }

    private IrohTargets.Format passColorFormat() {
        return inMain ? mainColor.format() : passColor == null ? null : passColor.format;
    }

    private IrohTargets.Format passDepthFormat() {
        return inMain ? mainDepth.format() : passDepth == null ? null : passDepth.format;
    }

    private Indirect drawPipe(IndirectPipelineHandle pipeline, String what) {
        if (!(pipeline instanceof Indirect p) || p.core() != this) throw new IllegalArgumentException("not an api 4 indirect pipeline of this device");
        p.checkAlive();
        if (!inMain && passColor == null && passDepth == null) throw new IllegalStateException(what + " outside beginRendering/endRendering");
        if (passColorFormat() != p.color || passDepthFormat() != p.depth)
            throw new IllegalArgumentException(p.name + " was made for " + p.color + "/" + p.depth + ", the pass has " + passColorFormat() + "/" + passDepthFormat());
        return p;
    }

    /** api 4.1: a non-indexed draw (full-screen pass: 3 vertices, 1 instance) inside a pass. */
    public void draw(IndirectPipelineHandle pipeline, IrohCompute.Binding[] storage, GpuTexture[] textures, ByteBuffer push, int vertexCount, int instanceCount) {
        Indirect p = drawPipe(pipeline, "draw");
        Buf[] bufs = bindings(p.storage, storage, p.name);
        Object[] tex = textures(p.name, p.textures, textures, passColor, passDepth);
        if (inMain) for (GpuTexture t : textures == null ? new GpuTexture[0] : textures)
            if (t instanceof Target tg && tg.written) throw new IllegalStateException(tg.name + " written after the last settle");
        checkPush(p.push, push);
        if (vertexCount < 1 || instanceCount < 1) throw new IllegalArgumentException("vertexCount and instanceCount >= 1");
        for (int i = 0; i < bufs.length; i++) {
            requireDeclared(bufs[i]);
            if (storage[i].access() != IrohCompute.Access.READ) throw new IllegalArgumentException("draws read storage buffers only (binding " + i + ")");
        }
        device.draw(p.dev, devs(bufs), tex, push, vertexCount, instanceCount);
    }

    public void multiDrawIndirectCount(IndirectPipelineHandle pipeline, IrohCompute.Binding[] storage, GpuTexture[] textures, ByteBuffer push,
                                       GpuBuffer index, boolean index32, GpuBuffer commands, long commandOffset, GpuBuffer count, long countOffset,
                                       int maxDraws, int stride) {
        Indirect p = drawPipe(pipeline, "multiDrawIndirectCount");
        Buf[] bufs = bindings(p.storage, storage, p.name);
        Object[] tex = textures(p.name, p.textures, textures, passColor, passDepth);
        checkPush(p.push, push);
        Buf idx = buf(index), c = buf(commands), n = buf(count);
        if ((idx.usage & INDEX) == 0) throw new IllegalArgumentException(idx.name + " lacks INDEX usage");
        checkIndirectRange(c, commandOffset, n, countOffset, maxDraws, stride);
        for (Buf b : bufs) requireDeclared(b);
        requireDeclared(idx);
        requireDeclared(c);
        requireDeclared(n);
        for (int i = 0; i < bufs.length; i++)
            if (storage[i].access() != IrohCompute.Access.READ) throw new IllegalArgumentException("draws read storage buffers only (binding " + i + ")");
        String k = key(c, commandOffset, n, countOffset, maxDraws, stride);
        if (!passPrepared.contains(k)) throw new IllegalStateException("call prepareIndirectCount(...) with the same arguments before beginRendering");
        int indexType = index32 ? VK_INDEX_TYPE_UINT32 : VK_INDEX_TYPE_UINT16;
        if (device.supportsDrawIndirectCount())
            device.drawIndexedIndirectCount(p.dev, devs(bufs), tex, push, idx.dev, indexType, c.dev, commandOffset, n.dev, countOffset, maxDraws, stride);
        else
            device.drawIndexedIndirect(p.dev, devs(bufs), tex, push, idx.dev, indexType, c.dev, commandOffset, maxDraws, stride);
    }

    private void requireDeclared(Buf b) {
        if (!passReads.contains(b)) throw new IllegalStateException(b.name + " is read by a draw but was not declared at beginRendering");
    }

    /** Offline / tests: total live resources over all owners. */
    public int liveResources() {
        int n = 0;
        for (Owner o : owners.values()) n += o.live.size();
        return n;
    }
}
