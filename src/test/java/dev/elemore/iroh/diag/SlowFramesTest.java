package dev.elemore.iroh.diag;

import dev.elemore.iroh.diag.SlowFrames.Counter;
import dev.elemore.iroh.diag.SlowFrames.Phase;

import java.util.ArrayList;
import java.util.List;

/**
 * perf/frame-attrib: ring, record, self-time and summary logic of {@link SlowFrames} on a fake clock.
 * {@code ./gradlew slowFramesTest}; last line "# slowframes PASS n/n".
 */
public final class SlowFramesTest {
    private static int pass, fail;
    private static long t, cpu, alloc, gcMs;
    private static final List<String> out = new ArrayList<>();

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        if (ok) pass++; else fail++;
    }

    static void ms(double d) {
        t += (long) (d * 1_000_000L);
    }

    /** A packet handler task: the lambda captures the packet. */
    static final class ChunkDataPacket {}

    static final class FakePacketTask implements Runnable {
        final Object packet = new ChunkDataPacket();
        @Override public void run() {}
    }

    static String last() {
        return out.isEmpty() ? "" : out.get(out.size() - 1);
    }

    public static void main(String[] args) throws Exception {
        SlowFrames.CLOCK = () -> t;
        SlowFrames.CPU = () -> cpu;
        SlowFrames.ALLOC = () -> alloc;
        SlowFrames.SINK = out::add;
        SlowFrames.GC_MS = () -> gcMs;
        SlowFrames.workEveryNs = 0; // HITCH-1 work lines are tested on their own in 6c
        SlowFrames.reset();
        SlowFrames.testThresholdNs = 12_000_000L;
        t = 1_000_000_000L;

        check("parseMs: 12 -> 12 ms, junk/negative/empty -> off", SlowFrames.parseMs("12") == 12_000_000L
                && SlowFrames.parseMs("x") == 0 && SlowFrames.parseMs("-3") == 0 && SlowFrames.parseMs(null) == 0 && SlowFrames.parseMs("0.5") == 500_000L);

        // 1. a fast frame logs nothing
        SlowFrames.frameStart();
        SlowFrames.enter(Phase.RENDER); ms(4); SlowFrames.exit(Phase.RENDER);
        ms(1);
        SlowFrames.frameEnd();
        check("5 ms frame under a 12 ms threshold: no line", out.isEmpty());

        // 2. a slow frame: tasks 25 (one 20 ms chunk packet), render 10 with terrain 6 nested, 5 ms unaccounted
        SlowFrames.frameStart();
        cpu += 0; alloc += 0;
        SlowFrames.set(Counter.BUILDERS_BUSY, 2);
        SlowFrames.enter(Phase.TASKS);
        ms(5);
        SlowFrames.task(new FakePacketTask(), 20_000_000L);
        SlowFrames.task(new Object(), 1_000_000L);
        ms(20);
        SlowFrames.exit(Phase.TASKS);
        SlowFrames.enter(Phase.RENDER);
        ms(2);
        SlowFrames.enter(Phase.TERRAIN_DRAW); ms(6); SlowFrames.exit(Phase.TERRAIN_DRAW);
        SlowFrames.count(Counter.LAYERS, 3);
        ms(2);
        SlowFrames.exit(Phase.RENDER);
        ms(5);
        cpu += 30_000_000L;
        alloc += 4096L * 1024;
        SlowFrames.frameEnd();
        String l = last();
        System.out.println("     " + l);
        check("slow frame logged once", out.size() == 1 && l.startsWith("[iroh-slow] frame 2 40.0 ms:"));
        check("three largest phases with self ms (tasks 25, terrain 6, render self 4)", l.contains("tasks 25.0 terrain draw 6.0 render other 4.0"));
        check("unaccounted rest = wall - sum of self times (5.0)", l.contains("unaccounted 5.0"));
        check("cpu vs wall and allocation", l.contains("cpu 30.0 of wall 40.0") && l.contains("alloc 4096 KB"));
        check("counters (tasks=2, layers=3, buildersBusy=2)", l.contains("tasks=2") && l.contains("layers=3") && l.contains("buildersBusy=2"));
        check("slowest task named by its packet", l.contains("slowest task ChunkDataPacket (packet) 20.0"));

        // 3. self times add up exactly
        int r = SlowFrames.head;
        long sum = 0;
        for (long v : SlowFrames.selfNs[r]) sum += v;
        check("record: self times 35 ms of 40 ms wall", sum == 35_000_000L && SlowFrames.wallNs[r] == 40_000_000L);

        // 4. phase left open by an exception: closed at frame end; exit of a phase never entered is ignored;
        //    nested runTick belongs to the outer frame; other threads are ignored
        SlowFrames.frameStart();
        SlowFrames.exit(Phase.GUI); // never entered
        SlowFrames.enter(Phase.RENDER);
        SlowFrames.enter(Phase.ENTITIES);
        ms(3);
        SlowFrames.frameStart(); // nested runTick
        ms(2);
        SlowFrames.frameEnd();
        Thread other = new Thread(() -> SlowFrames.enter(Phase.TICK));
        other.start();
        other.join();
        ms(15);
        // RENDER and ENTITIES never exited (exception)
        SlowFrames.frameEnd();
        r = SlowFrames.head;
        check("open phases closed at frame end (entities 20 ms self)", SlowFrames.selfNs[r][Phase.ENTITIES.ordinal()] == 20_000_000L
                && SlowFrames.selfNs[r][Phase.RENDER.ordinal()] == 0 && SlowFrames.selfNs[r][Phase.TICK.ordinal()] == 0);
        check("nested runTick did not end the frame (one record, 20 ms)", SlowFrames.wallNs[r] == 20_000_000L && SlowFrames.frames == 3);
        check("exit of a phase never entered: ignored (gui 0)", SlowFrames.selfNs[r][Phase.GUI.ordinal()] == 0);

        // 5. ring wraps without allocating per frame
        com.sun.management.ThreadMXBean tmx = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        for (int i = 0; i < 2000; i++) { SlowFrames.frameStart(); SlowFrames.enter(Phase.RENDER); ms(1); SlowFrames.exit(Phase.RENDER); SlowFrames.frameEnd(); }
        long a0 = tmx.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < 20_000; i++) {
            SlowFrames.frameStart();
            SlowFrames.enter(Phase.RENDER);
            SlowFrames.enter(Phase.TERRAIN_DRAW);
            ms(1);
            SlowFrames.count(Counter.SECTIONS, 3);
            SlowFrames.exit(Phase.TERRAIN_DRAW);
            SlowFrames.exit(Phase.RENDER);
            SlowFrames.frameEnd();
        }
        long allocated = tmx.getCurrentThreadAllocatedBytes() - a0;
        check("20,000 fast frames allocate nothing measurable (" + allocated + " B)", allocated < 16 * 1024);
        check("ring index stays in range after wrapping (" + SlowFrames.head + ")", SlowFrames.head >= 0 && SlowFrames.head < SlowFrames.RING);

        // 6. summary: largest-phase ranking across slow frames, every 60 s and at quit
        for (int i = 0; i < 2; i++) {
            SlowFrames.frameStart();
            SlowFrames.enter(Phase.TASKS); ms(30); SlowFrames.exit(Phase.TASKS);
            SlowFrames.frameEnd();
        }
        SlowFrames.frameStart();
        SlowFrames.enter(Phase.SECTION_INTAKE); ms(16); SlowFrames.exit(Phase.SECTION_INTAKE);
        SlowFrames.frameEnd();
        String s = SlowFrames.summary("test");
        System.out.println("     " + s);
        check("summary ranks tasks (x3: two now + frame 2) before section intake (x1)",
                s.indexOf("tasks x3 mean 28.3") > 0 && s.indexOf("section intake x1 mean 16.0") > s.indexOf("tasks x3"));
        check("summary counts slow frames (5)", s.contains(" 5 over 12.0 ms"));
        int before = out.size();
        t += 61_000_000_000L;
        SlowFrames.frameStart(); ms(1); SlowFrames.frameEnd();
        check("a summary line every 60 s", out.size() == before + 1 && last().startsWith("[iroh-slow] summary (60 s)"));
        SlowFrames.quit();
        check("summary at quit", last().startsWith("[iroh-slow] summary (quit)"));

        // 6b. P2-11: a normal pipeline creation on the render thread inside a frame shows on that frame's line; a pre-warmed one (or one from
        //     another thread) does not
        dev.elemore.iroh.perf.PipelineStats.reset();
        SlowFrames.frameStart();
        dev.elemore.iroh.perf.PipelineStats.created(dev.elemore.iroh.perf.PipelineStats.Kind.GRAPHICS, 14_000_000L);
        dev.elemore.iroh.perf.PipelineStats.createdPrewarm(30_000_000L);
        Thread pipeThread = new Thread(() -> dev.elemore.iroh.perf.PipelineStats.created(dev.elemore.iroh.perf.PipelineStats.Kind.GRAPHICS, 5_000_000L));
        pipeThread.start();
        pipeThread.join();
        SlowFrames.enter(Phase.RENDER); ms(20); SlowFrames.exit(Phase.RENDER);
        SlowFrames.frameEnd();
        System.out.println("     " + last());
        check("slow frame names the in-frame pipeline creation (pipelines=1 pipelineUs=14000), not the pre-warmed or other-thread one",
                last().contains(" pipelines=1 ") && last().contains("pipelineUs=14000"));
        SlowFrames.frameStart();
        dev.elemore.iroh.perf.PipelineStats.createdPrewarm(30_000_000L);
        SlowFrames.enter(Phase.RENDER); ms(20); SlowFrames.exit(Phase.RENDER);
        SlowFrames.frameEnd();
        check("a frame with only a pre-warmed creation has no pipelines counter", !last().contains("pipelines="));
        dev.elemore.iroh.perf.PipelineStats.reset();

        // 6c. HITCH-1: work window. 100 light frames (1 ms cpu), 2 cpu-heavy frames (6 ms cpu, 6 ms wall), one slow frame
        //     that is a 15 ms GC pause (wall 20 ms, cpu 1 ms), then the 10 s window closes.
        SlowFrames.workEveryNs = 10_000_000_000L;
        SlowFrames.resetWork(t);
        int lines0 = out.size();
        for (int i = 0; i < 100; i++) {
            SlowFrames.frameStart();
            SlowFrames.enter(Phase.SCHEDULE_REBUILDS); ms(1); cpu += 1_000_000L; SlowFrames.exit(Phase.SCHEDULE_REBUILDS);
            SlowFrames.enter(Phase.LIMITER); ms(3); SlowFrames.exit(Phase.LIMITER);
            alloc += 10_000;
            SlowFrames.frameEnd();
        }
        for (int i = 0; i < 2; i++) {
            SlowFrames.frameStart();
            SlowFrames.enter(Phase.GRAPH_UPDATE); ms(6); cpu += 6_000_000L; SlowFrames.exit(Phase.GRAPH_UPDATE);
            SlowFrames.frameEnd();
        }
        SlowFrames.frameStart();
        SlowFrames.enter(Phase.RENDER); ms(20); cpu += 1_000_000L; gcMs += 15; SlowFrames.exit(Phase.RENDER);
        SlowFrames.frameEnd();
        String gcLine = last();
        System.out.println("     " + gcLine);
        check("slow frame that held a GC pause says gcPause=15ms", gcLine.startsWith("[iroh-slow] frame") && gcLine.contains("gcPause=15ms"));
        check("no work line before the window closes", out.size() == lines0 + 1);
        t += 10_000_000_000L;
        SlowFrames.frameStart(); ms(1); SlowFrames.frameEnd();
        String w = last();
        System.out.println("     " + w);
        check("work line: 104 frames, 2 over the 4 ms cpu line, cpu max 6.0", w.startsWith("[iroh-work] ") && w.contains(" 104 frames;")
                && w.contains("over 4.0 ms 2;") && w.contains(" max 6.0 ms"));
        check("work line: cpu p99 from the histogram (6.1 = the 6 ms bucket), p99.9 the same", w.contains(" p99 6.1 p99.9 6.1 "));
        check("work line: 1 slow frame, held a GC pause; gc 15 ms in the window", w.contains("slow 1 (with gc 1); gc 15 ms"));
        check("work line: phases in ms/s over the 10.4 s window, waits (limiter) left out, largest first (schedule 100 ms > render 20 > graph 12)",
                !w.contains("fps limiter") && w.contains("work ms/s: schedule rebuilds 9.6 render other 1.9 visibility graph 1.2"));
        SlowFrames.frameStart(); ms(1); SlowFrames.frameEnd();
        check("window restarts after the line (no second line 1 ms later)", last().equals(w));
        SlowFrames.workEveryNs = 0;

        // 7. hitches3: the stack sampler. A "render" thread is blocked 60 ms on a monitor owned by another thread; the
        //    sampler is stepped by hand with a fake clock.
        Object lock = new Object();
        java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1), blocked = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread owner = new Thread(() -> {
            synchronized (lock) {
                held.countDown();
                try { release.await(); } catch (InterruptedException ignored) {}
            }
        }, "light-engine-owner");
        owner.start();
        held.await();
        Thread renderT = new Thread(() -> { synchronized (lock) { } }, "fake-render");
        renderT.start();
        while (renderT.getState() != Thread.State.BLOCKED) Thread.sleep(1);
        long[] fake = {1_000_000_000L};
        SlowStacks.CLOCK = () -> fake[0];
        SlowStacks.resetForTest(renderT);
        var mx = java.lang.management.ManagementFactory.getThreadMXBean();
        // before the world-active signal: frames never arm the sampler
        for (int f = 0; f < 50; f++) {
            SlowStacks.setWorldActive(f % 2 == 0); // screens / reloads interleaved: never armed
            SlowStacks.frameStart(fake[0]);
            fake[0] += 100_000_000L; // a 100 ms frame
            for (int k = 0; k < 20; k++) SlowStacks.sampleOnce(mx);
            SlowStacks.frameEnd();
        }
        check("sampler takes nothing before a world is active for the warm-up frames (" + SlowStacks.samplesTaken + ")", SlowStacks.samplesTaken == 0);
        for (int f = 0; f <= SlowStacks.WARMUP; f++) SlowStacks.setWorldActive(true);
        SlowStacks.frameStart(fake[0]);
        fake[0] += 9_000_000L; // past the 8 ms start
        for (int k = 0; k < 200; k++) SlowStacks.sampleOnce(mx);
        String rep = SlowStacks.report();
        SlowStacks.frameEnd();
        release.countDown();
        renderT.join();
        owner.join();
        System.out.println("    " + rep);
        check("sampler: at most 64 samples per frame (" + SlowStacks.samplesTaken + " taken, " + SlowStacks.samplesSkippedCap + " capped)",
                SlowStacks.samplesTaken == 64 && SlowStacks.samplesSkippedCap == 136);
        check("sampler: BLOCKED samples name the lock and its owner thread (no monitor/synchronizer search)",
                rep.contains("BLOCKED") && rep.contains("owned by light-engine-owner"));
        check("sampler: overhead is counted for the summary", SlowStacks.overhead().contains("64 samples") && SlowStacks.sampleNs > 0);
        SlowStacks.frameStart(fake[0]);
        for (int k = 0; k < 10; k++) SlowStacks.sampleOnce(mx); // frame younger than 8 ms: nothing
        check("sampler: nothing while the frame is younger than 8 ms", SlowStacks.samplesTaken == 64);
        SlowStacks.frameEnd();

        System.out.println("# slowframes " + (fail == 0 ? "PASS " : "FAIL ") + pass + "/" + (pass + fail));
        System.exit(fail == 0 ? 0 : 1);
    }
}
