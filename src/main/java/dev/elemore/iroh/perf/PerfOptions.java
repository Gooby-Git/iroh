package dev.elemore.iroh.perf;

import dev.elemore.iroh.config.IrohOptions;
import dev.elemore.iroh.config.IrohOptions.Category;
import dev.elemore.iroh.config.IrohOptions.Opt;
import dev.elemore.iroh.config.IrohOptions.Reload;
import dev.elemore.iroh.debug.DebugSwitches;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * PERF-OPTS: player options for the performance and latency switches that already existed as hidden {@code -D} / DebugSwitches keys
 * (HITCH-1 defaults) plus the present mode and the two on-disk shader caches. Each is one {@link Opt} in the normal registry, so it
 * is saved in config/iroh.json, shown with a tooltip, and applied on Apply. Values live here (no Config field needed).
 * <p>Rules: the default equals today's behaviour; a launch {@code -D<key>=...} wins over the saved value at boot (the screen still
 * changes it for the session); nothing here touches Vulkan or GLFW during class initialisation.
 */
public final class PerfOptions {
    private PerfOptions() {}

    /** Present mode choices. AUTO = the old rule (vsync on: FIFO; off: Immediate, else Mailbox). The others override the vsync switch. */
    public enum PresentChoice {
        AUTO(-1), FIFO(2), FIFO_RELAXED(3), MAILBOX(1), IMMEDIATE(0);
        /** VkPresentModeKHR value, -1 for AUTO */
        public final int vk;
        PresentChoice(int vk) { this.vk = vk; }
    }

    /** Saved choice, read by the swapchain when it is (re)created. */
    public static volatile PresentChoice presentMode = PresentChoice.AUTO;
    /** Bit n set = VkPresentModeKHR n is supported by the surface; 0 = not known yet. Set by SwapChain.recreate. */
    public static volatile int supportedPresentModes;
    /** Persistent Vulkan pipeline cache and SPIR-V cache on disk; read once when Vulkan starts (restart to change). */
    public static volatile boolean pipelineDiskCache = true, spirvDiskCache = true;

    /** a switch-backed boolean option: id, DebugSwitches key, saved value */
    public record SwitchOpt(String id, String key, Opt<Boolean> opt) {}

    private static final List<SwitchOpt> SWITCHES = new ArrayList<>();
    private static final boolean[] SAVED = new boolean[8];

    public static Opt<PresentChoice> PRESENT_MODE;
    public static Opt<Boolean> BLOCK_GEOMETRY_CACHE, BULK_CHUNK_UPDATES, INTAKE_BUDGET, MEMORY_POOL, PIPELINE_PREWARM,
            PIPELINE_DISK_CACHE, SPIRV_DISK_CACHE;

    /** Called once at the end of {@code IrohOptions}'s static initialiser. */
    public static void register() {
        PRESENT_MODE = new Opt<>("presentMode", PresentChoice.class, PresentChoice.AUTO, Category.PERFORMANCE);
        PRESENT_MODE.getter = () -> presentMode;
        PRESENT_MODE.store = v -> presentMode = v;
        PRESENT_MODE.choices(PresentChoice.values()).label(v -> Component.translatable("iroh.options.presentMode." + v.name().toLowerCase()));
        PRESENT_MODE.choiceUnavailable = v -> presentReason(v, supportedPresentModes);
        PRESENT_MODE.applier = v -> {
            presentMode = v;
            try {
                net.vulkanmod.vulkan.Renderer.scheduleSwapChainUpdate();
            } catch (Throwable t) {
                // no renderer yet (tests, early boot): the swapchain reads the value when it is created
            }
        };
        IrohOptions.register(PRESENT_MODE);

        BLOCK_GEOMETRY_CACHE = sw("blockGeometryCache", PerfSwitches.CLONE_CACHE, 0, Category.PERFORMANCE);
        BULK_CHUNK_UPDATES = sw("bulkChunkUpdates", PerfSwitches.BULK_DIRTY, 1, Category.PERFORMANCE);
        INTAKE_BUDGET = sw("smoothChunkUploads", PerfSwitches.INTAKE_BUDGET, 2, Category.PERFORMANCE);
        MEMORY_POOL = sw("memoryPool", PerfSwitches.AREA_ARENA, 3, Category.PERFORMANCE);
        PIPELINE_PREWARM = sw("pipelinePrewarm", PerfSwitches.PIPELINE_PREWARM, 4, Category.PERFORMANCE);

        PIPELINE_DISK_CACHE = flag("pipelineDiskCache", () -> pipelineDiskCache, v -> pipelineDiskCache = v);
        SPIRV_DISK_CACHE = flag("spirvDiskCache", () -> spirvDiskCache, v -> spirvDiskCache = v);
    }

    private static Opt<Boolean> flag(String id, java.util.function.Supplier<Boolean> get, java.util.function.Consumer<Boolean> set) {
        Opt<Boolean> o = new Opt<>(id, Boolean.class, true, Category.PERFORMANCE);
        o.getter = get;
        o.store = set;
        o.applier = set;
        o.reload = Reload.RESTART;
        return IrohOptions.register(o);
    }

    /** an option that mirrors a DebugSwitches boolean; the saved value is applied to the switch at boot unless a -D property is set */
    private static Opt<Boolean> sw(String id, String key, int slot, Category cat) {
        Opt<Boolean> o = new Opt<>(id, Boolean.class, true, cat);
        SAVED[slot] = true;
        o.getter = () -> SAVED[slot];
        o.store = v -> SAVED[slot] = v;
        o.applier = v -> {
            SAVED[slot] = v;
            applySwitch(key, v);
        };
        IrohOptions.register(o);
        SWITCHES.add(new SwitchOpt(id, key, o));
        return o;
    }

    private static void applySwitch(String key, boolean v) {
        PerfSwitches.registerAll();
        DebugSwitches.set(key, v ? "on" : "off");
    }

    /** Boot: push each saved value into its switch, except where the launch line set the property. Call after the config is loaded. */
    public static void applyAtStart() {
        PerfSwitches.registerAll();
        for (SwitchOpt s : SWITCHES) {
            if (System.getProperty(s.key()) != null) continue;
            try {
                applySwitch(s.key(), s.opt().get());
            } catch (RuntimeException e) {
                dev.elemore.iroh.config.IrohOptions.LOGGER.warn("Iroh: could not apply {}: {}", s.id(), e.toString());
            }
        }
    }

    public static List<SwitchOpt> switches() { return List.copyOf(SWITCHES); }

    // ---- present mode ----

    /** Reason a present mode cannot be picked on this surface, or null. Unknown support (0) never greys anything. */
    public static Component presentReason(PresentChoice c, int supportedMask) {
        if (c == PresentChoice.AUTO || c == PresentChoice.FIFO || supportedMask == 0 || (supportedMask & (1 << c.vk)) != 0) return null;
        return Component.translatable("iroh.options.presentMode.unsupported");
    }

    /**
     * The VkPresentModeKHR the swapchain should use. {@code vsync} and {@code autoUncapped} describe the old rule; an explicit choice that
     * the surface lacks falls back to that rule (FIFO is always there).
     */
    public static int resolvePresent(PresentChoice c, boolean vsync, int autoUncapped, int supportedMask) {
        int auto = vsync ? 2 : autoUncapped;
        if (c == null || c == PresentChoice.AUTO) return auto;
        if (c == PresentChoice.FIFO || supportedMask == 0 || (supportedMask & (1 << c.vk)) != 0) return c.vk;
        return auto;
    }

    // ---- read-only lines (Performance and Advanced pages) ----

    /** "4.1 of 12.0 GiB in use (Iroh 2.3 GiB)"; budget 0 = the driver gave no figure yet */
    public static String vramLine(long driverUsage, long driverBudget, long irohUsage) {
        if (driverBudget <= 0) return "n/a";
        return String.format("%.1f of %.1f GiB in use (Iroh %.1f GiB)", driverUsage / 1073741824.0, driverBudget / 1073741824.0, irohUsage / 1073741824.0);
    }

    /** "ready 31 of 40" while the worker runs, "done 40 (2 failed)" after, "idle" when nothing was queued */
    public static String prewarmLine(long done, long total, long failed, boolean running) {
        if (total <= 0) return "idle";
        return running ? "compiling " + done + " of " + total : "done " + done + " of " + total + (failed > 0 ? " (" + failed + " failed)" : "");
    }
}
