package dev.elemore.iroh.inttest;

import dev.elemore.iroh.perf.PerfSwitches;
import dev.elemore.iroh.rt.game.RtSwitch;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * td-185e8d (B7-FIX): RT plus terrain.mdi left the RT residency at 0 with 798 pending (the RT section bridge reads the per-area
 * chunk buffers; the arena path is wired by LOW-1). Until then RT active forces terrain MDI off for the session and says why in
 * exactly one INFO line (WorldRenderer.decideWorldArena's existing decision line, logged only when the decision changes).
 * Checks: the pure veto (PerfSwitches.terrainMdiVeto); that decideWorldArena consults it with RtSwitch.ON, after the "switch off"
 * branch (so Off / raster defaults take the old path untouched) and before the "on" decision, and logs through the single
 * decision line; the defaults (switch off, RT off) give no veto. ./gradlew terrainMdiRtVetoTest ; last line "# terrainmdirtveto PASS n/n".
 */
public final class TerrainMdiRtVetoTest {
    static int pass, total;

    static void check(String what, boolean ok) {
        total++;
        if (ok) pass++;
        else System.out.println("FAIL " + what);
    }

    public static void main(String[] args) throws Exception {
        String why = PerfSwitches.terrainMdiVeto(true);
        check("RT active: a veto reason is given", why != null && why.contains("ray tracing"));
        check("RT off: no veto (raster, Off defaults unchanged)", PerfSwitches.terrainMdiVeto(false) == null);
        check("defaults: RtSwitch.ON false, terrain.mdi off", !RtSwitch.ON && !PerfSwitches.terrainMdiOn);
        check("defaults: the veto of the default state is null", PerfSwitches.terrainMdiVeto(RtSwitch.ON) == null);

        String src = Files.readString(Path.of("src/main/java/net/vulkanmod/render/chunk/WorldRenderer.java"));
        int m = src.indexOf("private net.vulkanmod.render.chunk.buffer.WorldArena decideWorldArena()");
        int end = m < 0 ? -1 : src.indexOf("P2-7a: memStats / F3 line of the world arena", m);
        check("decideWorldArena found", m >= 0 && end > m);
        String body = m >= 0 && end > m ? src.substring(m, end) : "";
        int off = body.indexOf("if (!dev.elemore.iroh.perf.PerfSwitches.terrainMdiOn) why = null;");
        int veto = body.indexOf("PerfSwitches.terrainMdiVeto(dev.elemore.iroh.rt.game.RtSwitch.ON)");
        int tier = body.indexOf("IndirectDrawCaps.tier()");
        int on = body.indexOf("else why = \"\";");
        check("the switch-off branch comes first (Off default path unchanged)", off >= 0 && off < veto);
        check("the RT veto is consulted with RtSwitch.ON before the arena is chosen", veto > 0 && veto < on && on > 0);
        check("the veto sits before the device-tier test (forced off whatever the tier)", veto > 0 && tier > veto);
        int logs = 0;
        for (int i = body.indexOf("LOGGER.info"); i >= 0; i = body.indexOf("LOGGER.info", i + 1)) logs++;
        check("one INFO line site in the decision (logged on change only)", logs == 1 && body.contains("if (!line.equals(this.worldArenaDecision))"));
        check("the reason reaches that line (off (switch on, but <why>): per-area draws)", body.contains("\"off (switch on, but \" + why + \"): per-area draws\""));

        String hooks = Files.readString(Path.of("src/main/java/dev/elemore/iroh/rt/game/RtFrameHooks.java"));
        int al = hooks.indexOf("public static String applyLook(boolean rt)");
        String look = al < 0 ? "" : hooks.substring(al, hooks.indexOf("static void fallBack", al));
        check("Look switched to RT at runtime reloads the terrain out of the arena", look.contains("PerfSwitches.reloadChunksForRt()") && look.indexOf("RtSwitch.ON = true;") < look.indexOf("reloadChunksForRt"));
        System.out.println("# terrainmdirtveto " + (pass == total ? "PASS" : "FAIL") + " " + pass + "/" + total);
        System.exit(pass == total ? 0 : 1);
    }
}
