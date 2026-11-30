package dev.elemore.iroh.gpu;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK12.*;

/**
 * A standalone headless Vulkan device for the offline api exerciser (./gradlew apiReplay) and Vista's GPU tests: no
 * window, no game, not Iroh's renderer. Approach copied from the pack replay harness (iroh-wt-p3 HeadlessVkBackend),
 * not its code: SAFETY: every physical device that is not a CPU implementation (lavapipe / llvmpipe) is refused, and
 * device memory is capped ({@link #cap}, 1 GiB by default), so a test can never touch the owner's GPU; the Gradle task
 * also restricts the loader to the lavapipe ICD (VK_DRIVER_FILES). One primary command buffer; {@link #flush} and
 * {@link #readback} submit and wait.
 */
public final class HeadlessGpuDevice extends VkGpuDevice implements AutoCloseable {
    private final VkInstance instance;
    private final VkPhysicalDevice phys;
    private final VkDevice device;
    private final VkQueue queue;
    private final long cmdPool, fence, descPool, sampler, samplerLinear;
    private VkCommandBuffer cmd;
    private final VkCommandBuffer uploadCmd;
    private final double timestampNs;
    private final VkPhysicalDeviceMemoryProperties memProps;
    private final boolean drawIndirectCount;
    /** P5-0: acceleration structures + ray query + buffer device address enabled (rtReplay). */
    public final boolean rayTracing;
    public final String deviceName;
    public final long cap;
    private long allocated;
    private boolean recording, uploadRecording;
    private final java.util.Map<String, VkImg> standIns = new java.util.HashMap<>();
    private VkImg mainColor, mainDepth;
    private final List<Runnable> later = new ArrayList<>();
    private final java.util.Set<Long> uploadDsts = new java.util.HashSet<>(); // V-0: buffers written by the open upload batch
    private final List<VkBuf> staging = new ArrayList<>();
    private final List<VkBuf> uploadStaging = new ArrayList<>(); // US-REV: the pre-frame batch's own staging

    /**
     * US-REV: frames in flight (default 1: every {@link #flush} waits, the behaviour every other harness relies on). With
     * {@link #setFramesInFlight} 2 or 3 the harness calls {@link #beginFrame} / {@link #endFrame} around each frame:
     * a frame's command buffer is HELD and submitted only when its slot comes round again (the beginFrame of the frame
     * framesInFlight later, as the game's fence wait), while the frame's pre-frame upload batch is submitted at endFrame
     * at once. That is the worst legal schedule of the game's async transfer queue (UploadManager's batch is ordered
     * before its own frame, never against frames already in flight), so an upload that overwrites bytes a frame in
     * flight still reads shows up as a wrong VALUE, deterministically.
     */
    private int inFlight = 1, slot;
    private final java.util.ArrayDeque<Object[]> held = new java.util.ArrayDeque<>(); // {VkCommandBuffer or null, List<VkBuf>}
    private final java.util.ArrayDeque<VkCommandBuffer> freeCmds = new java.util.ArrayDeque<>();
    /** US-REV counters (tests): every {@link #barrier}, and those of them ALL_COMMANDS -> ALL_COMMANDS */
    public int barriers, globalBarriers;

    private record Mem(long memory, long size) {}

    /** VL-6a: {@code -Diroh.headless.validation=true} enables the validation layer on every headless device of the JVM. */
    public static final boolean VALIDATION = Boolean.getBoolean("iroh.headless.validation");
    /** Validation errors reported on this device (only with {@link #VALIDATION}); also printed as "  ! vk ..." lines. */
    public final List<String> validationErrors = java.util.Collections.synchronizedList(new ArrayList<>());
    private final VkDebugUtilsMessengerCallbackEXT messengerCb;
    private final long messenger;

    /**
     * R1-HANG test switch: submit the upload batch AFTER the frame's command buffer. NOT the game's order (UPLOAD-SYNC,
     * corrected 2026-11-24: VulkanMod's UploadManager batch of a frame is submitted at endFrame BEFORE the frame submit,
     * which waits on it; Renderer.endFrame -> StagingBuffer.flushConsumers -> submitFrame). Kept as a strict negative
     * control: under it any same-frame read of a pre-frame upload reads stale memory.
     */
    public boolean uploadsAfterFrame;

    /**
     * UPLOAD-SYNC test switches. {@code betweenFrames}: no frame is recording (game: a client tick, AFTER_PRESENT; GpuCore
     * then uses the pre-frame path or defers). {@code mainPassBound}: emulates the game's main pass being bound (no
     * in-frame copy possible; {@link #runOutsideMainPass} lifts it for the work and counts {@link #passBreaks}).
     */
    public boolean betweenFrames, mainPassBound;
    public int passBreaks;

    /** {@code forceNoIndirectCount}: test the fallback path even where the feature exists. */
    public HeadlessGpuDevice(long capBytes, boolean forceNoIndirectCount) {
        this(capBytes, forceNoIndirectCount, false);
    }

    /**
     * {@code rayTracing}: also enable VK_KHR_acceleration_structure + VK_KHR_ray_query (+ deferred host operations) and
     * bufferDeviceAddress (P5-0 offline RT harness). Throws when the CPU device lacks them.
     */
    public HeadlessGpuDevice(long capBytes, boolean forceNoIndirectCount, boolean rayTracing) {
        this.cap = capBytes;
        this.rayTracing = rayTracing;
        try (MemoryStack s = stackPush()) {
            VkApplicationInfo app = VkApplicationInfo.calloc(s).sType$Default().pApplicationName(s.UTF8("iroh-api-replay")).apiVersion(VK_API_VERSION_1_2);
            VkInstanceCreateInfo ici = VkInstanceCreateInfo.calloc(s).sType$Default().pApplicationInfo(app);
            if (VALIDATION) // VL-6a: opt-in (-Diroh.headless.validation=true): the layer + a messenger counting errors (validationErrors)
                ici.ppEnabledLayerNames(s.pointers(s.UTF8("VK_LAYER_KHRONOS_validation")))
                        .ppEnabledExtensionNames(s.pointers(s.UTF8(EXTDebugUtils.VK_EXT_DEBUG_UTILS_EXTENSION_NAME)));
            PointerBuffer pp = s.mallocPointer(1);
            check(vkCreateInstance(ici, null, pp), VALIDATION ? "vkCreateInstance (validation layer missing?)" : "vkCreateInstance");
            instance = new VkInstance(pp.get(0), ici);
            if (VALIDATION) {
                messengerCb = VkDebugUtilsMessengerCallbackEXT.create((sev, type, data, user) -> {
                    String msg = VkDebugUtilsMessengerCallbackDataEXT.create(data).pMessageString();
                    validationErrors.add(msg);
                    System.out.println("  ! vk " + msg.substring(0, Math.min(400, msg.length())).replace('\n', ' '));
                    return VK_FALSE;
                });
                LongBuffer ml = s.mallocLong(1);
                check(EXTDebugUtils.vkCreateDebugUtilsMessengerEXT(instance, VkDebugUtilsMessengerCreateInfoEXT.calloc(s).sType$Default()
                        .messageSeverity(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT)
                        .messageType(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT | EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT)
                        .pfnUserCallback(messengerCb), null, ml), "messenger");
                messenger = ml.get(0);
            } else {
                messengerCb = null;
                messenger = VK_NULL_HANDLE;
            }
            IntBuffer n = s.mallocInt(1);
            vkEnumeratePhysicalDevices(instance, n, null);
            PointerBuffer devs = s.mallocPointer(Math.max(1, n.get(0)));
            vkEnumeratePhysicalDevices(instance, n, devs);
            VkPhysicalDevice chosen = null;
            String name = null;
            for (int i = 0; i < n.get(0); i++) {
                VkPhysicalDevice pd = new VkPhysicalDevice(devs.get(i), instance);
                VkPhysicalDeviceProperties pr = VkPhysicalDeviceProperties.calloc(s);
                vkGetPhysicalDeviceProperties(pd, pr);
                if (pr.deviceType() == VK_PHYSICAL_DEVICE_TYPE_CPU) {
                    chosen = pd;
                    name = pr.deviceNameString();
                    break;
                }
            }
            if (chosen == null) {
                if (messenger != VK_NULL_HANDLE) EXTDebugUtils.vkDestroyDebugUtilsMessengerEXT(instance, messenger, null);
                if (messengerCb != null) messengerCb.free();
                vkDestroyInstance(instance, null);
                throw new IllegalStateException("no CPU Vulkan device (lavapipe) found; the api exerciser never uses a GPU");
            }
            phys = chosen;
            deviceName = name;
            memProps = VkPhysicalDeviceMemoryProperties.malloc();
            vkGetPhysicalDeviceMemoryProperties(phys, memProps);
            vkGetPhysicalDeviceQueueFamilyProperties(phys, n, null);
            VkQueueFamilyProperties.Buffer qf = VkQueueFamilyProperties.calloc(n.get(0), s);
            vkGetPhysicalDeviceQueueFamilyProperties(phys, n, qf);
            int family = -1;
            for (int i = 0; i < qf.capacity(); i++)
                if ((qf.get(i).queueFlags() & (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT)) == (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT)) {
                    family = i;
                    break;
                }
            VkPhysicalDeviceVulkan12Features have12 = VkPhysicalDeviceVulkan12Features.calloc(s).sType$Default();
            VkPhysicalDeviceVulkan11Features have11 = VkPhysicalDeviceVulkan11Features.calloc(s).sType$Default().pNext(have12.address());
            VkPhysicalDeviceFeatures2 have = VkPhysicalDeviceFeatures2.calloc(s).sType$Default().pNext(have11.address());
            vkGetPhysicalDeviceFeatures2(phys, have);
            drawIndirectCount = have12.drawIndirectCount() && !forceNoIndirectCount;
            VkPhysicalDeviceVulkan12Features want12 = VkPhysicalDeviceVulkan12Features.calloc(s).sType$Default().drawIndirectCount(drawIndirectCount);
            // P2-3 review (b97ae0e #1.3): the game device's multiDrawIndirect + shaderDrawParameters rule (IndirectDrawCaps), not its static tier
            boolean mdi = net.vulkanmod.vulkan.device.IndirectDrawCaps.multiDrawSupported(have.features(), have11);
            VkPhysicalDeviceVulkan11Features want11 = VkPhysicalDeviceVulkan11Features.calloc(s).sType$Default().pNext(want12.address()).shaderDrawParameters(mdi);
            VkPhysicalDeviceFeatures2 want = VkPhysicalDeviceFeatures2.calloc(s).sType$Default().pNext(want11.address());
            want.features().multiDrawIndirect(mdi);
            want.features().drawIndirectFirstInstance(have.features().drawIndirectFirstInstance()); // as the game device (P2-3 / int-4c H1C, gpuav VUID firstInstance-00554)
            PointerBuffer exts = null;
            if (rayTracing) {
                VkPhysicalDeviceAccelerationStructureFeaturesKHR haveAs = VkPhysicalDeviceAccelerationStructureFeaturesKHR.calloc(s).sType$Default();
                VkPhysicalDeviceRayQueryFeaturesKHR haveRq = VkPhysicalDeviceRayQueryFeaturesKHR.calloc(s).sType$Default().pNext(haveAs.address());
                VkPhysicalDeviceFeatures2 have2 = VkPhysicalDeviceFeatures2.calloc(s).sType$Default().pNext(haveRq.address());
                vkGetPhysicalDeviceFeatures2(phys, have2);
                if (!haveAs.accelerationStructure() || !haveRq.rayQuery() || !have12.bufferDeviceAddress()) {
                    vkDestroyInstance(instance, null);
                    throw new IllegalStateException("CPU Vulkan device lacks accelerationStructure/rayQuery/bufferDeviceAddress");
                }
                want12.bufferDeviceAddress(true).shaderInt8(have12.shaderInt8()).storageBuffer8BitAccess(have12.storageBuffer8BitAccess());
                want.features().shaderInt64(have.features().shaderInt64()).fragmentStoresAndAtomics(have.features().fragmentStoresAndAtomics())
                        .drawIndirectFirstInstance(have.features().drawIndirectFirstInstance());
                VkPhysicalDeviceAccelerationStructureFeaturesKHR wantAs = VkPhysicalDeviceAccelerationStructureFeaturesKHR.calloc(s).sType$Default()
                        .accelerationStructure(true);
                VkPhysicalDeviceRayQueryFeaturesKHR wantRq = VkPhysicalDeviceRayQueryFeaturesKHR.calloc(s).sType$Default().rayQuery(true)
                        .pNext(wantAs.address());
                want12.pNext(wantRq.address());
                exts = s.pointers(s.UTF8(KHRAccelerationStructure.VK_KHR_ACCELERATION_STRUCTURE_EXTENSION_NAME),
                        s.UTF8(KHRRayQuery.VK_KHR_RAY_QUERY_EXTENSION_NAME),
                        s.UTF8(KHRDeferredHostOperations.VK_KHR_DEFERRED_HOST_OPERATIONS_EXTENSION_NAME));
            }
            VkDeviceQueueCreateInfo.Buffer qci = VkDeviceQueueCreateInfo.calloc(1, s).sType$Default().queueFamilyIndex(family)
                    .pQueuePriorities(s.floats(1f));
            VkDeviceCreateInfo dci = VkDeviceCreateInfo.calloc(s).sType$Default().pNext(want.address()).pQueueCreateInfos(qci)
                    .ppEnabledExtensionNames(exts);
            check(vkCreateDevice(phys, dci, null, pp), "vkCreateDevice");
            device = new VkDevice(pp.get(0), phys, dci);
            vkGetDeviceQueue(device, family, 0, pp);
            queue = new VkQueue(pp.get(0), device);
            LongBuffer lb = s.mallocLong(1);
            check(vkCreateCommandPool(device, VkCommandPoolCreateInfo.calloc(s).sType$Default()
                    .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT).queueFamilyIndex(family), null, lb), "pool");
            cmdPool = lb.get(0);
            check(vkAllocateCommandBuffers(device, VkCommandBufferAllocateInfo.calloc(s).sType$Default().commandPool(cmdPool)
                    .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1), pp), "cmd");
            cmd = new VkCommandBuffer(pp.get(0), device);
            check(vkAllocateCommandBuffers(device, VkCommandBufferAllocateInfo.calloc(s).sType$Default().commandPool(cmdPool)
                    .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1), pp), "upload cmd");
            uploadCmd = new VkCommandBuffer(pp.get(0), device);
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(s);
            vkGetPhysicalDeviceProperties(phys, props);
            timestampNs = qf.get(family).timestampValidBits() > 0 ? props.limits().timestampPeriod() : 0;
            check(vkCreateFence(device, VkFenceCreateInfo.calloc(s).sType$Default(), null, lb), "fence");
            fence = lb.get(0);
            VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(2, s);
            sizes.get(0).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(8192);
            sizes.get(1).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(2048);
            check(vkCreateDescriptorPool(device, VkDescriptorPoolCreateInfo.calloc(s).sType$Default().maxSets(2048).pPoolSizes(sizes), null, lb), "descriptor pool");
            descPool = lb.get(0);
            check(vkCreateSampler(device, VkSamplerCreateInfo.calloc(s).sType$Default().magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST)
                    .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).mipmapMode(VK_SAMPLER_MIPMAP_MODE_LINEAR).maxLod(VK_LOD_CLAMP_NONE), null, lb), "sampler");
            sampler = lb.get(0);
            check(vkCreateSampler(device, VkSamplerCreateInfo.calloc(s).sType$Default().magFilter(VK_FILTER_LINEAR).minFilter(VK_FILTER_LINEAR)
                    .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).mipmapMode(VK_SAMPLER_MIPMAP_MODE_LINEAR).maxLod(VK_LOD_CLAMP_NONE), null, lb), "sampler");
            samplerLinear = lb.get(0);
        }
    }

    @Override public String name() { return "headless:" + deviceName; }

    /** VL-6a: the main depth format the GAME would pick on this (possibly profile-simulated) device (DeviceManager rule). */
    public int gameDepthFormat(boolean use24) {
        return DepthFormats.pick(phys, use24);
    }
    @Override public boolean supportsDeviceAddress() { return rayTracing; }
    @Override public boolean supportsDrawIndirectCount() { return drawIndirectCount; }
    @Override public long capBytes() { return cap; }
    @Override public boolean canRecordOutsideMainPass() { return !inRendering && !mainPassBound; }
    @Override public boolean inFrameCopyPossible() { return !inRendering && !mainPassBound && frameRecording(); }
    @Override protected VkDevice device() { return device; }
    @Override protected long pipelineCache() { return VK_NULL_HANDLE; }
    @Override protected long sampler(boolean linear) { return linear ? samplerLinear : sampler; }
    @Override protected double timestampPeriodNs() { return timestampNs; }
    @Override public int framesInFlight() { return inFlight; }
    @Override public int frameSlot() { return slot; }

    /** US-REV: 1 (default) .. 3; before the first frame. */
    public void setFramesInFlight(int n) {
        if (n < 1 || n > 3) throw new IllegalArgumentException("frames in flight 1..3");
        if (recording || uploadRecording || !held.isEmpty()) throw new IllegalStateException("set frames in flight before recording");
        inFlight = n;
        slot = 0;
    }

    /** US-REV: the game's beginFrame fence wait: the frame that last used this slot has finished (frames in flight > 1). */
    public void beginFrame() {
        while (held.size() > inFlight - 1) retire(held.pollFirst());
    }

    /**
     * US-REV: the game's endFrame + submit. Frames in flight 1: {@link #flush} (submit and wait). Otherwise the pre-frame
     * upload batch is submitted now (it runs ahead of every held frame) and the frame's command buffer is held.
     */
    public void endFrame() {
        if (inFlight == 1) {
            flush();
            return;
        }
        submitUploadsNow();
        VkCommandBuffer c = null;
        if (recording) {
            vkEndCommandBuffer(cmd);
            recording = false;
            c = cmd;
            cmd = freeCmds.isEmpty() ? newCmd() : freeCmds.pollFirst();
        }
        held.addLast(new Object[]{c, new ArrayList<>(staging)});
        staging.clear();
        slot = (slot + 1) % inFlight;
    }

    /** US-REV: frames recorded but not submitted yet (in flight in the emulated schedule) */
    public int heldFrames() {
        return held.size();
    }

    private VkCommandBuffer newCmd() {
        try (MemoryStack s = stackPush()) {
            PointerBuffer pp = s.mallocPointer(1);
            check(vkAllocateCommandBuffers(device, VkCommandBufferAllocateInfo.calloc(s).sType$Default().commandPool(cmdPool)
                    .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1), pp), "cmd");
            return new VkCommandBuffer(pp.get(0), device);
        }
    }

    private void submitWait(VkCommandBuffer c) {
        try (MemoryStack s = stackPush()) {
            vkResetFences(device, fence);
            check(vkQueueSubmit(queue, VkSubmitInfo.calloc(s).sType$Default().pCommandBuffers(s.pointers(c)), fence), "vkQueueSubmit");
            int r = vkWaitForFences(device, fence, true, 120_000_000_000L);
            if (r != VK_SUCCESS) throw new IllegalStateException("headless work did not finish in 120 s (VkResult " + r + ")");
        }
    }

    private void submitUploadsNow() {
        if (!uploadRecording) return;
        vkEndCommandBuffer(uploadCmd);
        uploadRecording = false;
        uploadDsts.clear();
        submitWait(uploadCmd);
        for (VkBuf b : uploadStaging) freeBuf(b);
        uploadStaging.clear();
    }

    @SuppressWarnings("unchecked")
    private void retire(Object[] h) {
        VkCommandBuffer c = (VkCommandBuffer) h[0];
        if (c != null) {
            submitWait(c);
            freeCmds.addLast(c);
        }
        for (VkBuf b : (List<VkBuf>) h[1]) freeBuf(b);
    }

    @Override
    public void barrier(int srcStages, int srcAccess, int dstStages, int dstAccess) {
        barriers++;
        if (srcStages == VK_PIPELINE_STAGE_ALL_COMMANDS_BIT && dstStages == VK_PIPELINE_STAGE_ALL_COMMANDS_BIT) globalBarriers++;
        super.barrier(srcStages, srcAccess, dstStages, dstAccess);
    }

    @Override
    protected VkImg resolveExternal(String key) {
        return standIns.get(key);
    }

    @Override
    public void setStandIn(String key, Object texture) {
        standIns.put(key, (VkImg) texture);
    }

    @Override
    public void setMainStandIn(Object color, Object depth) {
        mainColor = (VkImg) color;
        mainDepth = (VkImg) depth;
    }

    @Override public int mainColorFormat() { return mainColor == null ? 0 : mainColor.format; }
    @Override public int mainDepthFormat() { return mainDepth == null ? 0 : mainDepth.format; }

    @Override
    public void copyMainDepth(Object dst) {
        if (mainDepth == null) throw new UnsupportedOperationException("no main depth stand-in (GpuCore.standInMain)");
        VkImg d = (VkImg) dst;
        if (d.format == mainDepth.format) copyImage(mainDepth, dst);
        else resolveDepth(mainDepth, d); // VL-6a: D24S8 / D24 / D32F_S8 main depth, as on NVIDIA / Intel
    }

    @Override
    public void copyMainColor(Object dst) {
        if (mainColor == null) throw new UnsupportedOperationException("no main colour stand-in (GpuCore.standInMain)");
        copyImage(mainColor, dst);
    }

    @Override
    public void beginMainRendering() {
        if (mainColor == null) throw new UnsupportedOperationException("no main stand-in (GpuCore.standInMain)");
        beginRendering(mainColor, mainDepth, new float[4], 1f, false);
    }

    @Override
    public void endMainRendering() {
        endRendering();
    }

    @Override
    public void runOutsideMainPass(Runnable work) {
        if (!mainPassBound) {
            work.run(); // offline there is no main pass to suspend
            return;
        }
        passBreaks++;
        mainPassBound = false;
        try {
            work.run();
        } finally {
            mainPassBound = true;
        }
    }

    /**
     * Pre-frame uploads go into a separate command buffer submitted BEFORE the frame's (see {@link #flush}): the game's
     * order (UploadManager's batch is submitted at endFrame ahead of the frame, which waits on it), so a replay catches
     * code that relies on in-stream order of the PRE-FRAME path. In-stream uploads: {@link #uploadInFrame}.
     */
    private VkCommandBuffer uploadCmd() {
        if (!uploadRecording) {
            try (MemoryStack s = stackPush()) {
                vkResetCommandBuffer(uploadCmd, 0);
                vkBeginCommandBuffer(uploadCmd, VkCommandBufferBeginInfo.calloc(s).sType$Default().flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT));
            }
            uploadRecording = true;
        }
        return uploadCmd;
    }

    private int failCmds;
    private boolean outsideFrame;

    /** V-M31 test seam: the next n cmd() calls throw (a recording that fails after the image exists). */
    public void failNextCmds(int n) { failCmds = n; }

    /** V-M31 test seam: frameRecording() answers false (a client tick). */
    public void setOutsideFrame(boolean v) { outsideFrame = v; }

    @Override public boolean frameRecording() { return !outsideFrame && !betweenFrames; } // UPLOAD-SYNC: betweenFrames too

    @Override
    protected VkCommandBuffer cmd() {
        if (failCmds > 0) {
            failCmds--;
            throw new IllegalStateException("injected: no frame is recording");
        }
        if (!recording) {
            try (MemoryStack s = stackPush()) {
                vkResetCommandBuffer(cmd, 0);
                vkBeginCommandBuffer(cmd, VkCommandBufferBeginInfo.calloc(s).sType$Default().flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT));
            }
            recording = true;
        }
        return cmd;
    }

    @Override
    protected long allocateSet(long layout) {
        try (MemoryStack s = stackPush()) {
            LongBuffer lb = s.mallocLong(1);
            check(vkAllocateDescriptorSets(device, VkDescriptorSetAllocateInfo.calloc(s).sType$Default().descriptorPool(descPool)
                    .pSetLayouts(s.longs(layout)), lb), "descriptor set");
            return lb.get(0);
        }
    }

    private int memoryType(int bits, int flags) {
        for (int i = 0; i < memProps.memoryTypeCount(); i++)
            if ((bits & (1 << i)) != 0 && (memProps.memoryTypes(i).propertyFlags() & flags) == flags) return i;
        throw new IllegalStateException("no memory type for bits " + bits + " flags " + flags);
    }

    private long allocate(VkMemoryRequirements req, int flags, String what) {
        return allocate(req, flags, what, false);
    }

    /**
     * R1-REV test switch: when > 0, counts down per device allocation and the allocation that reaches 0 fails as if the
     * memory cap were hit (fault injection for exception-safety repros; rtHangRepro C/D).
     */
    public int failAllocationIn;

    private long allocate(VkMemoryRequirements req, int flags, String what, boolean deviceAddress) {
        if (failAllocationIn > 0 && --failAllocationIn == 0)
            throw new IllegalStateException("headless device: injected allocation failure (" + what + ")");
        if (allocated + req.size() > cap)
            throw new IllegalStateException("headless device memory cap " + (cap >> 20) + " MiB reached allocating " + what);
        try (MemoryStack s = stackPush()) {
            LongBuffer lb = s.mallocLong(1);
            VkMemoryAllocateInfo ai = VkMemoryAllocateInfo.calloc(s).sType$Default().allocationSize(req.size())
                    .memoryTypeIndex(memoryType(req.memoryTypeBits(), flags));
            if (deviceAddress)
                ai.pNext(VkMemoryAllocateFlagsInfo.calloc(s).sType$Default().flags(VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT).address());
            check(vkAllocateMemory(device, ai, null, lb), "vkAllocateMemory " + what);
            allocated += req.size();
            return lb.get(0);
        }
    }

    private VkBuf buffer(long bytes, int usage, int memFlags) {
        boolean bda = rayTracing && (usage & VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT) != 0;
        try (MemoryStack s = stackPush()) {
            LongBuffer lb = s.mallocLong(1);
            check(vkCreateBuffer(device, VkBufferCreateInfo.calloc(s).sType$Default().size(bytes).usage(usage)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE), null, lb), "vkCreateBuffer");
            long b = lb.get(0);
            VkMemoryRequirements req = VkMemoryRequirements.calloc(s);
            vkGetBufferMemoryRequirements(device, b, req);
            long mem;
            try {
                mem = allocate(req, memFlags, "buffer", bda);
            } catch (RuntimeException e) {   // R1-REV: a refused allocation (cap, injected) does not leak the VkBuffer
                vkDestroyBuffer(device, b, null);
                throw e;
            }
            vkBindBufferMemory(device, b, mem, 0);
            return new VkBuf(b, bytes, new Mem(mem, req.size()));
        }
    }

    @Override
    protected VkBuf allocBuffer(long bytes, int usage) {
        return buffer(bytes, usage, 0); // lavapipe: every type is host memory; device-local is not required here
    }

    private void freeBuf(VkBuf b) {
        Mem m = (Mem) b.alloc();
        vkDestroyBuffer(device, b.buffer(), null);
        vkFreeMemory(device, m.memory(), null);
        allocated -= m.size();
    }

    @Override
    public void destroyBuffer(Object buffer) {
        VkBuf b = (VkBuf) buffer;
        later.add(() -> {
            mapped.remove(b);
            freeBuf(b); // vkFreeMemory unmaps a host buffer implicitly
        });
    }

    /** VL-6: host buffers' persistent mappings (vkMapMemory once, never unmapped before the free) */
    private final java.util.Map<Object, ByteBuffer> mapped = new java.util.IdentityHashMap<>();

    @Override
    public Object createHostBuffer(long bytes) {
        VkBuf b = buffer(bytes, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        try (MemoryStack s = stackPush()) {
            PointerBuffer pp = s.mallocPointer(1);
            check(vkMapMemory(device, ((Mem) b.alloc()).memory(), 0, bytes, 0, pp), "vkMapMemory host buffer");
            mapped.put(b, MemoryUtil.memByteBuffer(pp.get(0), (int) bytes));
        } catch (RuntimeException e) {
            freeBuf(b);
            throw e;
        }
        return b;
    }

    @Override
    public ByteBuffer hostMemory(Object hostBuffer) {
        ByteBuffer m = mapped.get(hostBuffer);
        if (m == null) throw new IllegalArgumentException("not a live host buffer");
        return m;
    }

    @Override
    public void upload(Object buffer, long offset, ByteBuffer src) {
        int len = src.remaining();
        VkBuf st = buffer(len, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        try (MemoryStack s = stackPush()) {
            PointerBuffer pp = s.mallocPointer(1);
            vkMapMemory(device, ((Mem) st.alloc()).memory(), 0, len, 0, pp);
            MemoryUtil.memCopy(MemoryUtil.memAddress(src), pp.get(0), len);
            vkUnmapMemory(device, ((Mem) st.alloc()).memory());
            VkCommandBuffer uc = uploadCmd();
            long dst = ((VkBuf) buffer).buffer();
            if (!uploadDsts.add(dst)) { // UPLOAD-SYNC (from 4c V-0): a second write to one buffer in a batch, as UploadManager.dstBuffers
                vkCmdPipelineBarrier(uc, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                        VkMemoryBarrier.calloc(1, s).sType$Default().srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT), null, null);
                uploadDsts.clear();
                uploadDsts.add(dst);
            }
            vkCmdCopyBuffer(uc, st.buffer(), dst, VkBufferCopy.calloc(1, s).srcOffset(0).dstOffset(offset).size(len));
        }
        uploadStaging.add(st);
    }

    /** UPLOAD-SYNC: host staging (freed at {@link #flush} after the wait) copied in the frame command buffer */
    @Override
    public void uploadInFrame(Object buffer, long offset, ByteBuffer src) {
        int len = src.remaining();
        VkBuf st = buffer(len, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        try (MemoryStack s = stackPush()) {
            PointerBuffer pp = s.mallocPointer(1);
            vkMapMemory(device, ((Mem) st.alloc()).memory(), 0, len, 0, pp);
            MemoryUtil.memCopy(MemoryUtil.memAddress(src), pp.get(0), len);
            vkUnmapMemory(device, ((Mem) st.alloc()).memory());
            vkCmdCopyBuffer(cmd(), st.buffer(), ((VkBuf) buffer).buffer(), VkBufferCopy.calloc(1, s).srcOffset(0).dstOffset(offset).size(len));
        }
        staging.add(st);
    }

    @Override
    protected VkImg allocImage(String name, int width, int height, int format, int usage, int aspect) {
        try (MemoryStack s = stackPush()) {
            LongBuffer lb = s.mallocLong(1);
            VkImageCreateInfo ci = VkImageCreateInfo.calloc(s).sType$Default().imageType(VK_IMAGE_TYPE_2D).format(format).mipLevels(1)
                    .arrayLayers(1).samples(VK_SAMPLE_COUNT_1_BIT).tiling(VK_IMAGE_TILING_OPTIMAL).usage(usage)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE).initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
            ci.extent().width(width).height(height).depth(1);
            check(vkCreateImage(device, ci, null, lb), "vkCreateImage " + name);
            long image = lb.get(0);
            VkMemoryRequirements req = VkMemoryRequirements.calloc(s);
            vkGetImageMemoryRequirements(device, image, req);
            long mem = allocate(req, 0, name);
            vkBindImageMemory(device, image, mem, 0);
            VkImageViewCreateInfo vi = VkImageViewCreateInfo.calloc(s).sType$Default().image(image).viewType(VK_IMAGE_VIEW_TYPE_2D).format(format);
            vi.subresourceRange().aspectMask(aspect).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            check(vkCreateImageView(device, vi, null, lb), "view " + name);
            return new VkImg(image, lb.get(0), format, width, height, aspect, new Mem(mem, req.size()));
        }
    }

    @Override
    protected VkImg allocTexture(String name, int width, int height, int levels, boolean linear) {
        try (MemoryStack s = stackPush()) {
            LongBuffer lb = s.mallocLong(1);
            VkImageCreateInfo ci = VkImageCreateInfo.calloc(s).sType$Default().imageType(VK_IMAGE_TYPE_2D).format(VK_FORMAT_R8G8B8A8_UNORM)
                    .mipLevels(levels).arrayLayers(1).samples(VK_SAMPLE_COUNT_1_BIT).tiling(VK_IMAGE_TILING_OPTIMAL)
                    .usage(VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE).initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
            ci.extent().width(width).height(height).depth(1);
            check(vkCreateImage(device, ci, null, lb), "vkCreateImage " + name);
            long image = lb.get(0);
            VkMemoryRequirements req = VkMemoryRequirements.calloc(s);
            vkGetImageMemoryRequirements(device, image, req);
            long mem = allocate(req, 0, name);
            vkBindImageMemory(device, image, mem, 0);
            VkImageViewCreateInfo vi = VkImageViewCreateInfo.calloc(s).sType$Default().image(image).viewType(VK_IMAGE_VIEW_TYPE_2D)
                    .format(VK_FORMAT_R8G8B8A8_UNORM);
            vi.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(levels).baseArrayLayer(0).layerCount(1);
            check(vkCreateImageView(device, vi, null, lb), "view " + name);
            return new VkImg(image, lb.get(0), VK_FORMAT_R8G8B8A8_UNORM, width, height, VK_IMAGE_ASPECT_COLOR_BIT, levels, linear,
                    VK_IMAGE_LAYOUT_GENERAL, new Mem(mem, req.size()));
        }
    }

    @Override
    public void uploadImage(Object image, ByteBuffer texels) {
        VkImg im = (VkImg) image;
        int bpp = im.format == VK_FORMAT_R32G32B32A32_UINT ? 16 : im.format == VK_FORMAT_D16_UNORM ? 2 : 4; // NR-2: RGBA32UI stand-ins
        long need = 0;
        for (int l = 0; l < im.levels; l++) need += (long) Math.max(1, im.width >> l) * Math.max(1, im.height >> l) * bpp;
        if (texels.remaining() < need) throw new IllegalArgumentException("image " + im.width + "x" + im.height + " x" + im.levels + " needs " + need + " bytes");
        VkBuf st = buffer(need, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        try (MemoryStack s = stackPush()) {
            PointerBuffer pp = s.mallocPointer(1);
            vkMapMemory(device, ((Mem) st.alloc()).memory(), 0, need, 0, pp);
            MemoryUtil.memCopy(MemoryUtil.memAddress(texels), pp.get(0), need);
            vkUnmapMemory(device, ((Mem) st.alloc()).memory());
            barrier(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_ACCESS_TRANSFER_WRITE_BIT);
            VkBufferImageCopy.Buffer r = VkBufferImageCopy.calloc(im.levels, s);
            long off = 0;
            for (int l = 0; l < im.levels; l++) {
                int w = Math.max(1, im.width >> l), h = Math.max(1, im.height >> l);
                r.get(l).bufferOffset(off);
                r.get(l).imageSubresource().aspectMask(copyAspect(im.aspect)).mipLevel(l).baseArrayLayer(0).layerCount(1);
                r.get(l).imageExtent().width(w).height(h).depth(1);
                off += (long) w * h * bpp;
            }
            vkCmdCopyBufferToImage(cmd(), st.buffer(), im.image, VK_IMAGE_LAYOUT_GENERAL, r);
            barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
        }
        staging.add(st);
    }

    @Override
    public void destroyImage(Object image) {
        VkImg img = (VkImg) image;
        forgetImage(img);
        releaseSampleView(img);
        later.add(() -> {
            vkDestroyImageView(device, img.view, null);
            vkDestroyImage(device, img.image, null);
            Mem m = (Mem) img.alloc;
            vkFreeMemory(device, m.memory(), null);
            allocated -= m.size();
        });
    }

    /** Buffer <-> image copies name ONE aspect: the depth of a depth/stencil image (4 bytes per texel; D24 in the low 24 bits). */
    private static int copyAspect(int aspect) {
        return (aspect & VK_IMAGE_ASPECT_DEPTH_BIT) != 0 ? VK_IMAGE_ASPECT_DEPTH_BIT : aspect;
    }

    @Override
    protected void deferFree(Runnable r) {
        later.add(r);
    }

    @Override
    public void flush() {
        if (inFlight > 1) { // US-REV: the pre-frame batch first (it may run ahead), then every held frame in order, then this one
            submitUploadsNow();
            while (!held.isEmpty()) retire(held.pollFirst());
        }
        if (recording || uploadRecording) {
            try (MemoryStack s = stackPush()) {
                cmd(); // a frame with uploads only still submits an (empty) frame buffer after them
                vkEndCommandBuffer(cmd);
                recording = false;
                PointerBuffer bufs;
                if (uploadRecording) {
                    vkEndCommandBuffer(uploadCmd);
                    uploadRecording = false;
                    uploadDsts.clear();
                    // the frame's pre-frame uploads first (the game's order); uploadsAfterFrame = a stricter negative control
                    bufs = uploadsAfterFrame ? s.pointers(cmd, uploadCmd) : s.pointers(uploadCmd, cmd);
                } else bufs = s.pointers(cmd);
                vkResetFences(device, fence);
                check(vkQueueSubmit(queue, VkSubmitInfo.calloc(s).sType$Default().pCommandBuffers(bufs), fence), "vkQueueSubmit");
                int r = vkWaitForFences(device, fence, true, 120_000_000_000L);
                if (r != VK_SUCCESS) throw new IllegalStateException("headless work did not finish in 120 s (VkResult " + r + ")");
            }
            vkResetDescriptorPool(device, descPool, 0);
        }
        for (VkBuf b : staging) freeBuf(b);
        staging.clear();
        for (VkBuf b : uploadStaging) freeBuf(b);
        uploadStaging.clear();
        for (Runnable r : later) r.run();
        later.clear();
    }

    @Override
    public ByteBuffer readback(Object image) {
        VkImg im = (VkImg) image;
        long bytes = (long) im.width * im.height * texelBytes(im.format);
        VkBuf st = buffer(bytes, VK_BUFFER_USAGE_TRANSFER_DST_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        try (MemoryStack s = stackPush()) {
            barrier(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT);
            VkBufferImageCopy.Buffer r = VkBufferImageCopy.calloc(1, s);
            r.imageSubresource().aspectMask(copyAspect(im.aspect)).mipLevel(0).baseArrayLayer(0).layerCount(1);
            r.imageExtent().width(im.width).height(im.height).depth(1);
            vkCmdCopyImageToBuffer(cmd(), im.image, VK_IMAGE_LAYOUT_GENERAL, st.buffer(), r);
        }
        flush();
        ByteBuffer out = ByteBuffer.allocateDirect((int) bytes);
        try (MemoryStack s = stackPush()) {
            PointerBuffer pp = s.mallocPointer(1);
            vkMapMemory(device, ((Mem) st.alloc()).memory(), 0, bytes, 0, pp);
            MemoryUtil.memCopy(pp.get(0), MemoryUtil.memAddress(out), bytes);
            vkUnmapMemory(device, ((Mem) st.alloc()).memory());
        }
        freeBuf(st);
        return out;
    }

    private static int texelBytes(int format) {
        return switch (format) {
            case VK_FORMAT_R32G32B32A32_UINT, VK_FORMAT_R32G32B32A32_SFLOAT, VK_FORMAT_R32G32B32A32_SINT -> 16;
            case VK_FORMAT_R16G16B16A16_SFLOAT, VK_FORMAT_R32G32_SFLOAT, VK_FORMAT_R32G32_UINT -> 8;
            default -> 4;
        };
    }

    /** Offline (P5-0): records a copy of a colour/depth image (GENERAL layout) into a buffer, tightly packed. */
    public void copyImageToBuffer(Object image, Object buffer) {
        VkImg im = (VkImg) image;
        try (MemoryStack s = stackPush()) {
            VkBufferImageCopy.Buffer r = VkBufferImageCopy.calloc(1, s);
            r.imageSubresource().aspectMask(im.aspect).mipLevel(0).baseArrayLayer(0).layerCount(1);
            r.imageExtent().width(im.width).height(im.height).depth(1);
            vkCmdCopyImageToBuffer(cmd(), im.image, VK_IMAGE_LAYOUT_GENERAL, ((VkBuf) buffer).buffer(), r);
        }
    }

    /** Offline: reads a buffer back (tests). */
    public ByteBuffer readBuffer(Object buffer, long offset, int bytes) {
        VkBuf st = buffer(bytes, VK_BUFFER_USAGE_TRANSFER_DST_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        try (MemoryStack s = stackPush()) {
            barrier(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT);
            vkCmdCopyBuffer(cmd(), ((VkBuf) buffer).buffer(), st.buffer(), VkBufferCopy.calloc(1, s).srcOffset(offset).dstOffset(0).size(bytes));
        }
        flush();
        ByteBuffer out = ByteBuffer.allocateDirect(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        try (MemoryStack s = stackPush()) {
            PointerBuffer pp = s.mallocPointer(1);
            vkMapMemory(device, ((Mem) st.alloc()).memory(), 0, bytes, 0, pp);
            MemoryUtil.memCopy(pp.get(0), MemoryUtil.memAddress(out), bytes);
            vkUnmapMemory(device, ((Mem) st.alloc()).memory());
        }
        freeBuf(st);
        return out;
    }

    public long allocatedBytes() {
        return allocated;
    }

    @Override
    public void close() {
        flush();
        vkDeviceWaitIdle(device);
        destroyShared();
        vkDestroySampler(device, sampler, null);
        vkDestroySampler(device, samplerLinear, null);
        vkDestroyDescriptorPool(device, descPool, null);
        vkDestroyFence(device, fence, null);
        vkDestroyCommandPool(device, cmdPool, null);
        vkDestroyDevice(device, null);
        if (messenger != VK_NULL_HANDLE) EXTDebugUtils.vkDestroyDebugUtilsMessengerEXT(instance, messenger, null);
        vkDestroyInstance(instance, null);
        if (messengerCb != null) messengerCb.free();
        memProps.free();
    }
}
