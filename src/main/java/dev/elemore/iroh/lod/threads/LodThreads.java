// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code, Sched), relicensed into Iroh.

package dev.elemore.iroh.lod.threads;

import dev.elemore.iroh.lod.config.LodConfig;
import dev.elemore.iroh.lod.nat.LodNative;
import dev.elemore.iroh.lod.nat.LodNativeLoader;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Every Distant Terrain background thread, named {@code iroh-lod-*} (the pack's thread classifier matches that prefix).
 * {@link #IDLE} threads run under SCHED_IDLE on Linux (only on otherwise idle CPU time) and at the lowest priority on
 * Windows, {@link #LOW} ones at nice 10 / below normal. The priority call is one native call on the thread itself
 * (libiroh_lod {@code threadPriority}); without the library only the Java priority is set and no process is spawned.
 * Server-safe: touches no Minecraft, client or GPU class.
 */
public final class LodThreads {
    public static final int NORMAL = 0, LOW = 1, IDLE = 2;
    public static final String PREFIX = "iroh-lod-";

    private static final Semaphore BUDGET = new Semaphore(cpuThreads());

    private LodThreads() {}

    /**
     * How many catch-up jobs (all {@link #budgeted} pools together) may run at once: {@code lod.workerThreads}, else
     * {@code -Diroh.lod.cpuThreads}, else a sixth of the hardware threads, at least 2. SCHED_IDLE only decides who loses
     * a fight for a core, not how many threads run, so the count is capped as well.
     */
    public static int cpuThreads() {
        int configured = LodConfig.INSTANCE.workerThreads;
        if (configured > 0) return Math.min(configured, LodConfig.THREADS_MAX);
        return Math.max(1, Integer.getInteger("iroh.lod.cpuThreads", Math.max(2, Runtime.getRuntime().availableProcessors() / 6)));
    }

    /** A fixed pool whose running tasks, across every pool made here, never exceed {@link #cpuThreads()}. */
    public static ThreadPoolExecutor budgeted(int threads, String name, int kind) {
        return new ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), factory(name, kind)) {
            @Override protected void beforeExecute(Thread t, Runnable r) {
                BUDGET.acquireUninterruptibly();
            }
            @Override protected void afterExecute(Runnable r, Throwable t) {
                BUDGET.release();
            }
        };
    }

    /** Daemon threads named {@code iroh-lod-<name>-N}, lowered to {@code kind} as they start. */
    public static ThreadFactory factory(String name, int kind) {
        AtomicInteger n = new AtomicInteger();
        return r -> thread(r, name + "-" + n.incrementAndGet(), kind);
    }

    /** A daemon thread (not started) named {@code iroh-lod-<name>} that lowers itself to {@code kind} first thing. */
    public static Thread thread(Runnable r, String name, int kind) {
        Thread t = new Thread(() -> {
            lowerSelf(kind);
            r.run();
        }, PREFIX + name);
        t.setDaemon(true);
        t.setPriority(kind == IDLE ? Thread.MIN_PRIORITY : kind == LOW ? Thread.NORM_PRIORITY - 2 : Thread.NORM_PRIORITY);
        return t;
    }

    /** Lowers the calling thread. Never throws; safe to call more than once. */
    public static void lowerSelf(int kind) {
        if (kind == NORMAL) return;
        try {
            if (LodNativeLoader.load()) LodNative.threadPriority(kind);
        } catch (Throwable ignored) {
            // priorities are a courtesy: the Java priority set at creation stays
        }
    }
}
