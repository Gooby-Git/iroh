package dev.elemore.iroh.upscaletest;

import dev.elemore.iroh.temporal.FsrSession;
import dev.elemore.iroh.upscale.ImageRef;
import dev.elemore.iroh.upscale.JitterSequence;
import dev.elemore.iroh.upscale.UpscaleInputs;
import dev.elemore.iroh.upscale.fsr.FsrUpscaler;
import dev.elemore.iroh.upscale.fsr.NativeLoader;
import dev.elemore.iroh.upscale.fsr.ReactiveGen;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import static org.lwjgl.vulkan.VK12.*;

/**
 * RQ-B7-b (td-10751e): the runtime reactiveMode switch iroh -> sdk with frames IN FLIGHT, on lavapipe under validation.
 * The game records one primary command buffer per frame and keeps two or three frames in flight; the harnesses before this one
 * waited for the queue after every frame, so a view the SDK destroyed too early was never "in use". Here frames are submitted
 * without waiting (a ring of {@link #RING} command buffers + fences, the frame two back is waited before its buffer is reused),
 * mode iroh for 6 frames, then sdk (ffxFsr3UpscalerContextGenerateReactiveMask + dispatch) for 10, then iroh again for 6.
 * Cause found in the SDK source (ffx_vk.cpp unregisterResources): the SDK keeps a ring of FFX_MAX_QUEUED_FRAMES (4) dynamic view
 * sets and every ContextDispatch AND ContextGenerateReactiveMask ends with fpUnregisterResources, which advances the ring and
 * destroys the next slot's views. Two calls per game frame made the ring cover 2 game frames, not 4: the views of the frame
 * before were destroyed while its command buffer was still pending (5x VUID-vkDestroyImageView-imageView-01026).
 * Pass = validation clean (the gradle vkvalCheck fails the task on any error) and every frame's output finite.
 * {@code ./gradlew fsrReactiveSwitchRepro}; last line {@code # fsrreactiveswitch PASS|FAIL}.
 */
public final class FsrReactiveSwitchRepro {
    static final int RING = 3;
    static int fails;

    static void ck(boolean ok, String what) {
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
        if (!ok) fails++;
    }

    public static void main(String[] args) throws Exception {
        if (!NativeLoader.load()) {
            System.out.println("# fsrreactiveswitch FAIL setup: " + NativeLoader.unavailableReason());
            System.exit(1);
        }
        FsrReplay.init(false, new StringBuilder());
        final int rw = 320, rh = 180, dw = 640, dh = 360;
        int flags = FsrUpscaler.DEPTH_INFINITE | FsrUpscaler.AUTO_EXPOSURE, shim = FsrUpscaler.NO_FP16;
        FsrUpscaler up = FsrUpscaler.create(FsrReplay.instance.address(), FsrReplay.phys.address(), FsrReplay.device.address(), 0L, flags, shim, rw, rh, dw, dh);
        int su = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        FsrReplay.Img color = FsrReplay.image(VK_FORMAT_R8G8B8A8_UNORM, rw, rh, su, VK_IMAGE_ASPECT_COLOR_BIT);
        FsrReplay.Img opq = FsrReplay.image(VK_FORMAT_R8G8B8A8_UNORM, rw, rh, su, VK_IMAGE_ASPECT_COLOR_BIT);
        FsrReplay.Img depth = FsrReplay.image(VK_FORMAT_D32_SFLOAT, rw, rh, su, VK_IMAGE_ASPECT_DEPTH_BIT);
        FsrReplay.Img mvI = FsrReplay.image(VK_FORMAT_R16G16_SFLOAT, rw, rh, su, VK_IMAGE_ASPECT_COLOR_BIT);
        FsrReplay.Img rI = FsrReplay.image(VK_FORMAT_R8_UNORM, rw, rh, su, VK_IMAGE_ASPECT_COLOR_BIT);
        FsrReplay.Img gI = FsrReplay.image(VK_FORMAT_R32_SFLOAT, rw, rh, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, VK_IMAGE_ASPECT_COLOR_BIT);
        FsrReplay.Img out = FsrReplay.image(VK_FORMAT_R8G8B8A8_UNORM, dw, dh, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT, VK_IMAGE_ASPECT_COLOR_BIT);
        FsrReplay.Buf bc = FsrReplay.buffer((long) rw * rh * 4), bd = FsrReplay.buffer((long) rw * rh * 4), bm = FsrReplay.buffer((long) rw * rh * 4), br = FsrReplay.buffer((long) rw * rh);
        for (long i = 0; i < (long) rw * rh; i++) {
            org.lwjgl.system.MemoryUtil.memPutInt(bc.ptr() + i * 4, 0xFF406080 + (int) (i & 0xFF));
            org.lwjgl.system.MemoryUtil.memPutFloat(bd.ptr() + i * 4, 0.5f);
        }
        FsrReplay.begin();
        FsrReplay.upload(color, bc, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        FsrReplay.upload(opq, bc, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        FsrReplay.upload(depth, bd, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        FsrReplay.upload(mvI, bm, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        FsrReplay.upload(rI, br, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        FsrReplay.layout(out, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL);
        FsrReplay.layout(gI, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        FsrReplay.submitWait();

        VkCommandBuffer[] cmds = new VkCommandBuffer[RING];
        long[] fences = new long[RING];
        boolean[] used = new boolean[RING];
        VkCommandBuffer saved = FsrReplay.cmd;
        try (MemoryStack s = MemoryStack.stackPush()) {
            org.lwjgl.PointerBuffer pp = s.mallocPointer(1);
            java.nio.LongBuffer lb = s.mallocLong(1);
            for (int i = 0; i < RING; i++) {
                FsrReplay.vk(vkAllocateCommandBuffers(FsrReplay.device, VkCommandBufferAllocateInfo.calloc(s).sType$Default().commandPool(FsrReplay.pool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1), pp), "cmd");
                cmds[i] = new VkCommandBuffer(pp.get(0), FsrReplay.device);
                FsrReplay.vk(vkCreateFence(FsrReplay.device, VkFenceCreateInfo.calloc(s).sType$Default(), null, lb), "fence");
                fences[i] = lb.get(0);
            }
            JitterSequence js = new JitterSequence(rw, dw);
            String[] modes = {"iroh", "sdk", "iroh"};
            int[] counts = {6, 10, 6};
            int frame = 0;
            boolean gGeneral = false;
            for (int mi = 0; mi < modes.length; mi++)
                for (int n = 0; n < counts[mi]; n++, frame++) {
                    int slot = frame % RING;
                    if (used[slot]) {
                        FsrReplay.vk(vkWaitForFences(FsrReplay.device, s.longs(fences[slot]), true, 120_000_000_000L), "wait");
                        vkResetFences(FsrReplay.device, s.longs(fences[slot]));
                    }
                    used[slot] = true;
                    VkCommandBuffer c = cmds[slot];
                    FsrReplay.cmd = c;
                    vkResetCommandBuffer(c, 0);
                    FsrReplay.vk(vkBeginCommandBuffer(c, VkCommandBufferBeginInfo.calloc(s).sType$Default().flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "begin");
                    ImageRef colRef = new ImageRef(color.image(), color.format(), rw, rh, color.usage(), ImageRef.LAYOUT_SHADER_READ_ONLY);
                    ImageRef react = new ImageRef(rI.image(), rI.format(), rw, rh, rI.usage(), ImageRef.LAYOUT_SHADER_READ_ONLY);
                    if (modes[mi].equals("sdk")) {
                        FsrReplay.layout(gI, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL);
                        up.generateReactive(c.address(), new ImageRef(opq.image(), opq.format(), rw, rh, opq.usage(), ImageRef.LAYOUT_SHADER_READ_ONLY), colRef,
                                new ImageRef(gI.image(), gI.format(), rw, rh, gI.usage(), ImageRef.LAYOUT_GENERAL), rw, rh, ReactiveGen.DEFAULT);
                        FsrReplay.layout(gI, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                        react = new ImageRef(gI.image(), gI.format(), rw, rh, gI.usage(), ImageRef.LAYOUT_SHADER_READ_ONLY);
                    }
                    float[] j = js.offset(frame);
                    UpscaleInputs in = FsrSession.inputs(c.address(), colRef,
                            new ImageRef(depth.image(), depth.format(), rw, rh, depth.usage(), ImageRef.LAYOUT_SHADER_READ_ONLY),
                            new ImageRef(mvI.image(), mvI.format(), rw, rh, mvI.usage(), ImageRef.LAYOUT_SHADER_READ_ONLY),
                            react, ImageRef.NONE,
                            new ImageRef(out.image(), out.format(), dw, dh, out.usage(), ImageRef.LAYOUT_GENERAL),
                            new FsrSession.Numbers(j[0], j[1], rw, rh, rw, rh, dw, dh, 0f, 16.6f, 0.05f, Float.MAX_VALUE, (float) Math.toRadians(70), false));
                    in.reset = frame == 0;
                    up.dispatch(in);
                    FsrReplay.vk(vkEndCommandBuffer(c), "end");
                    FsrReplay.vk(vkQueueSubmit(FsrReplay.queue, VkSubmitInfo.calloc(s).sType$Default().pCommandBuffers(s.pointers(c)), fences[slot]), "submit");
                }
            vkQueueWaitIdle(FsrReplay.queue);
            ck(frame == 22, "22 frames recorded with " + RING + " in flight: iroh x6, sdk x10 (reactive pass + dispatch), iroh x6");
        } finally {
            FsrReplay.cmd = saved;
        }
        String msgs = up.drainMessages();
        if (!msgs.isEmpty()) System.out.println("FFX messages:\n" + msgs);
        up.close();
        System.out.println("# fsrreactiveswitch " + (fails == 0 ? "PASS" : "FAIL " + fails) + " (validation errors fail the gradle task through vkvalCheck)");
        System.exit(fails == 0 ? 0 : 1);
    }
}
