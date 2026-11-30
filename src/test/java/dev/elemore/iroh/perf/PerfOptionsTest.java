package dev.elemore.iroh.perf;

import dev.elemore.iroh.config.IrohOptions;
import dev.elemore.iroh.config.IrohOptions.Opt;
import dev.elemore.iroh.debug.DebugSwitches;
import dev.elemore.iroh.perf.PerfOptions.PresentChoice;
import net.vulkanmod.config.Config;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * PERF-OPTS: every new performance option exists, has a default equal to today's behaviour, tooltip and name keys in the lang file,
 * persists and round-trips through config/iroh.json, and drives its runtime switch; the present-mode rule keeps the old behaviour on Auto.
 * {@code ./gradlew perfOptionsTest}; last line "# perfoptions PASS|FAIL n/n".
 */
public final class PerfOptionsTest {
    static int pass, total;

    static void check(String what, boolean ok) {
        total++;
        if (ok) pass++;
        System.out.println((ok ? "ok   " : "FAIL ") + what);
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("iroh-perfopts");
        IrohOptions.load(new Config(), dir);
        String lang = Files.readString(Path.of("src/main/resources/assets/vulkanmod/lang/en_us.json"));

        String[] ids = {"presentMode", "blockGeometryCache", "bulkChunkUpdates", "smoothChunkUploads", "memoryPool", "pipelinePrewarm",
                "pipelineDiskCache", "spirvDiskCache"};
        for (String id : ids) {
            Opt<?> o = IrohOptions.byId(id);
            check(id + ": registered", o != null);
            if (o == null) continue;
            check(id + ": name and tooltip in the lang file", lang.contains("\"" + o.nameKey + "\"") && lang.contains("\"" + o.tooltipKey + "\""));
            check(id + ": default = current value on a fresh config", String.valueOf(o.defaultValue).equals(String.valueOf(o.get())));
            check(id + ": saved in iroh.json (JSON storage)", o.storage == IrohOptions.Storage.JSON);
        }
        check("presentMode default is Auto (old behaviour)", PerfOptions.PRESENT_MODE.get() == PresentChoice.AUTO);
        check("disk caches default on", PerfOptions.pipelineDiskCache && PerfOptions.spirvDiskCache);
        check("disk caches say restart", PerfOptions.PIPELINE_DISK_CACHE.reload == IrohOptions.Reload.RESTART && PerfOptions.SPIRV_DISK_CACHE.reload == IrohOptions.Reload.RESTART);
        for (var lines : new String[]{"iroh.performance.precompile", "iroh.performance.memoryPool", "iroh.advanced.gpu", "iroh.advanced.vram"})
            check(lines + ": info row name and tooltip", lang.contains("\"" + lines + "\"") && lang.contains("\"" + lines + ".tooltip\""));
        for (PresentChoice c : PresentChoice.values())
            check("present label " + c, lang.contains("\"iroh.options.presentMode." + c.name().toLowerCase() + "\""));

        // switch-backed options: default equals the switch default; Apply drives the switch
        PerfSwitches.registerAll();
        for (var s : PerfOptions.switches()) {
            String def = PerfSwitches.DEFAULT_ON.contains(s.key()) ? "on" : "off";
            check(s.id() + ": default matches the switch default (" + def + ")", def.equals("on") == s.opt().defaultValue);
        }
        PerfOptions.switches().forEach(s -> s.opt().apply(false));
        boolean allOff = PerfOptions.switches().stream().allMatch(s -> !DebugSwitches.on(s.key()) && !s.opt().get());
        check("Apply(false) turns every switch off", allOff);
        check("runtime flags follow (cloneCache, arena, intake, bulkDirty, prewarm)",
                !PerfSwitches.cloneCacheOn && !PerfSwitches.pipelinePrewarmOn);

        // persistence round trip
        PerfOptions.PRESENT_MODE.store.accept(PresentChoice.MAILBOX);
        PerfOptions.pipelineDiskCache = false;
        PerfOptions.spirvDiskCache = false;
        IrohOptions.save();
        String json = Files.readString(dir.resolve(IrohOptions.FILE));
        check("iroh.json holds the new keys", json.contains("\"presentMode\": \"MAILBOX\"") && json.contains("\"blockGeometryCache\": false")
                && json.contains("\"pipelineDiskCache\": false") && json.contains("\"memoryPool\": false"));
        PerfOptions.PRESENT_MODE.store.accept(PresentChoice.AUTO);
        PerfOptions.pipelineDiskCache = true;
        PerfOptions.spirvDiskCache = true;
        PerfOptions.switches().forEach(s -> s.opt().store.accept(true));
        IrohOptions.load(new Config(), dir);
        check("round trip: present mode", PerfOptions.PRESENT_MODE.get() == PresentChoice.MAILBOX);
        check("round trip: disk caches", !PerfOptions.pipelineDiskCache && !PerfOptions.spirvDiskCache);
        check("round trip: switch options", PerfOptions.switches().stream().noneMatch(s -> s.opt().get()));

        // boot apply: saved off reaches the switch, a launch property wins
        DebugSwitches.set(PerfSwitches.AREA_ARENA, "on");
        System.setProperty(PerfSwitches.AREA_ARENA, "true");
        PerfOptions.applyAtStart();
        check("boot: saved off applied to the switch", !DebugSwitches.on(PerfSwitches.BULK_DIRTY));
        check("boot: a -D launch property wins over the saved value", DebugSwitches.on(PerfSwitches.AREA_ARENA));
        System.clearProperty(PerfSwitches.AREA_ARENA);

        // bad value in the file keeps the default
        Files.writeString(dir.resolve(IrohOptions.FILE), "{\"presentMode\": \"WARP\"}");
        PerfOptions.PRESENT_MODE.store.accept(PresentChoice.AUTO);
        IrohOptions.load(new Config(), dir);
        check("unknown present mode in the file is rejected", PerfOptions.PRESENT_MODE.get() == PresentChoice.AUTO);

        // present mode rule (VkPresentModeKHR: 0 immediate, 1 mailbox, 2 fifo, 3 fifo relaxed)
        int all = 0b1111, noMailbox = 0b1101;
        check("auto, vsync on = FIFO", PerfOptions.resolvePresent(PresentChoice.AUTO, true, 0, all) == 2);
        check("auto, vsync off = the uncapped mode", PerfOptions.resolvePresent(PresentChoice.AUTO, false, 1, all) == 1);
        check("mailbox with vsync on overrides vsync", PerfOptions.resolvePresent(PresentChoice.MAILBOX, true, 0, all) == 1);
        check("mailbox missing falls back to the old rule", PerfOptions.resolvePresent(PresentChoice.MAILBOX, true, 0, noMailbox) == 2);
        check("immediate with vsync off", PerfOptions.resolvePresent(PresentChoice.IMMEDIATE, false, 1, all) == 0);
        check("fifo is always possible", PerfOptions.resolvePresent(PresentChoice.FIFO, false, 0, 0b0100) == 2);
        check("unsupported choice is greyed with a reason", PerfOptions.presentReason(PresentChoice.MAILBOX, noMailbox) != null
                && PerfOptions.presentReason(PresentChoice.MAILBOX, all) == null && PerfOptions.presentReason(PresentChoice.MAILBOX, 0) == null
                && PerfOptions.presentReason(PresentChoice.AUTO, 0b0100) == null);

        // read-only lines
        check("vram line before a reading", PerfOptions.vramLine(0, 0, 0).equals("n/a"));
        check("vram line", PerfOptions.vramLine(4L << 30, 12L << 30, 2L << 30).contains("4.0 of 12.0 GiB") && PerfOptions.vramLine(4L << 30, 12L << 30, 2L << 30).contains("Iroh 2.0 GiB"));
        check("pre-compile line states", PerfOptions.prewarmLine(0, 0, 0, false).equals("idle")
                && PerfOptions.prewarmLine(3, 10, 0, true).equals("compiling 3 of 10")
                && PerfOptions.prewarmLine(10, 10, 2, false).equals("done 10 of 10 (2 failed)"));

        System.out.println("# perfoptions " + (pass == total ? "PASS" : "FAIL") + " " + pass + "/" + total);
        System.exit(pass == total ? 0 : 1);
    }
}
