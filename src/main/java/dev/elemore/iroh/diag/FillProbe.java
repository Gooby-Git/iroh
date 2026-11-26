package dev.elemore.iroh.diag;

import net.minecraft.client.Minecraft;
import net.vulkanmod.Initializer;

/**
 * HITCH-2: post-teleport fill-in timing. Off unless {@code -Diroh.diag.fill=true}. A camera jump of more than 6 sections
 * starts a probe; every 250 ms it logs the loaded chunk count, builds queued/running, compile results waiting for upload
 * and sections the graph reached that can be built but have no compiled result ("unbuilt", counted even while builders
 * are busy, without the re-dirty the normal count does). "[iroh-fill] done" is logged when all four have been zero for
 * 1 s; its {@code fill} value is the time of the LAST sample that still had work (the fill-in time).
 */
public final class FillProbe {
    public static final boolean ON = Boolean.getBoolean("iroh.diag.fill");
    private static final long STEP_NS = 250_000_000L, QUIET_NS = 1_000_000_000L, MAX_NS = 60_000_000_000L;

    private static boolean active;
    private static long t0, lastLog, lastWork;
    private static int seq, peakUnbuilt;
    private static int lastX = Integer.MIN_VALUE, lastZ = Integer.MIN_VALUE;

    private FillProbe() {}

    /** from the camera section change in WorldRenderer.setupRenderer */
    public static void cameraSection(int x, int z) {
        if (lastX != Integer.MIN_VALUE && (Math.abs(x - lastX) > 6 || Math.abs(z - lastZ) > 6)) start("tp");
        lastX = x;
        lastZ = z;
    }

    public static void start(String why) {
        long now = System.nanoTime();
        active = true;
        t0 = lastLog = lastWork = now;
        peakUnbuilt = 0;
        seq++;
        Initializer.LOGGER.info("[iroh-fill] #{} start ({})", seq, why);
    }

    /** the walk's current unbuilt count must be probe-counted while this is true */
    public static boolean counting() {
        return ON && active;
    }

    public static void sample(int unbuilt, int tasks, int results, int busy) {
        if (!active) return;
        long now = System.nanoTime();
        peakUnbuilt = Math.max(peakUnbuilt, unbuilt);
        boolean work = unbuilt > 0 || tasks > 0 || results > 0 || busy > 0;
        if (work) lastWork = now;
        if (now - lastLog >= STEP_NS) {
            lastLog = now;
            var lvl = Minecraft.getInstance().level;
            int chunks = lvl == null ? -1 : lvl.getChunkSource().getLoadedChunksCount();
            Initializer.LOGGER.info("[iroh-fill] #{} t={}ms chunks={} unbuilt={} tasks={} results={} busy={}", seq,
                    (now - t0) / 1_000_000, chunks, unbuilt, tasks, results, busy);
        }
        if (now - lastWork >= QUIET_NS || now - t0 > MAX_NS) {
            active = false;
            Initializer.LOGGER.info("[iroh-fill] #{} done fill={}ms peakUnbuilt={}{}", seq, (lastWork - t0) / 1_000_000,
                    peakUnbuilt, now - t0 > MAX_NS ? " (timeout)" : "");
        }
    }
}
