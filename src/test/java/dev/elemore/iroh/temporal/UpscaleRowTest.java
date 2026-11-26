package dev.elemore.iroh.temporal;

import dev.elemore.iroh.debug.DebugSwitches;
import dev.elemore.iroh.temporal.UpscaleSettings.Quality;
import dev.elemore.iroh.temporal.UpscaleSettings.Upscaler;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.vulkanmod.config.Config;
import net.vulkanmod.config.option.CyclingOption;

/**
 * RC-FIX1 (RC-NONRT Proctor shot nonrt-glsl/upscaler-row.png: GLSL tier + pack, the Upscaler row read "Off" with a live arrow).
 * Under a shader pack the Upscaler row states what applies, "Basic upscaling (shader packs)", whatever is saved (Off included), with
 * every other choice greyed (FSR 4 / DLSS / FSR 3.1 / Off: no arrow), and the quality row is the pack's render scale (live, default
 * Native = no upscale), which drives the bicubic pass; FSR's own saved choice and quality are kept for Iroh's rendering.
 * {@code ./gradlew upscaleRowTest}; last line "# upscalerow PASS|FAIL n/n".
 */
public final class UpscaleRowTest {
    static int pass, total;

    static void check(String what, boolean ok) {
        total++;
        if (ok) pass++;
        System.out.println((ok ? "ok   " : "FAIL ") + what);
    }

    static String key(Component c) {
        return c != null && c.getContents() instanceof TranslatableContents t ? t.getKey() : String.valueOf(c);
    }

    static boolean arrows(Config c) {
        CyclingOption<Upscaler> o = new CyclingOption<>(Component.literal("Upscaler"), Upscaler.values(), v -> {}, () -> UpscaleSettings.parse(c.upscaler));
        o.setValueReason(u -> UpscaleSettings.upscalerReason(u, c));
        return o.hasPrev() || o.hasNext();
    }

    static void setPackActive(boolean on) throws Exception {
        var f = dev.elemore.iroh.shaderpack.runtime.PackRuntime.class.getDeclaredField("active");
        f.setAccessible(true);
        f.setBoolean(null, on);
    }

    public static void main(String[] args) throws Exception {
        Config c = new Config();
        // ---- no pack: the FSR row as before
        check("no pack: Off reads Off", key(UpscaleSettings.upscalerLabel(Upscaler.OFF)).equals("iroh.options.upscaler.off"));
        check("no pack: FSR 3.1 reads FSR 3.1", key(UpscaleSettings.upscalerLabel(Upscaler.FSR3)).equals("iroh.options.upscaler.fsr3"));
        check("no pack: Off pickable, quality greyed while Off", UpscaleSettings.upscalerReason(Upscaler.OFF, c) == null && UpscaleSettings.qualityReason(c) != null);
        check("no pack: quality row = FSR quality (Quality)", UpscaleSettings.qualityRow(c) == Quality.QUALITY);
        check("no pack: Native AA label", key(UpscaleSettings.qualityLabel(Quality.NATIVE_AA)).equals("iroh.options.upscaleQuality.native_aa"));

        // ---- GLSL tier + pack (asked at launch), saved upscaler Off: the RC-NONRT state
        System.setProperty(dev.elemore.iroh.shaderpack.runtime.PackSwitches.ENABLED, "true");
        check("pack, saved Off: the row reads Basic upscaling (shader packs) (was: Off)", key(UpscaleSettings.upscalerLabel(Upscaler.OFF)).equals("iroh.options.upscaler.packBasic"));
        check("pack: FSR 3.1 also reads Basic upscaling", key(UpscaleSettings.upscalerLabel(Upscaler.FSR3)).equals("iroh.options.upscaler.packBasic"));
        check("pack: FSR 4 and DLSS greyed with the shader-pack reason", key(UpscaleSettings.upscalerReason(Upscaler.FSR4, c)).equals("iroh.reason.packBasic")
                && key(UpscaleSettings.upscalerReason(Upscaler.DLSS, c)).equals("iroh.reason.packBasic"));
        check("pack: the saved choice stays, the other FSR/Off choice greyed: no arrow (was: live arrow)",
                UpscaleSettings.upscalerReason(Upscaler.OFF, c) == null && UpscaleSettings.upscalerReason(Upscaler.FSR3, c) != null && !arrows(c));
        check("pack: render scale row live although the upscaler is Off", UpscaleSettings.qualityReason(c) == null);
        check("pack: render scale defaults to Native = no upscale", UpscaleSettings.qualityRow(c) == Quality.NATIVE_AA);
        check("pack: Native reads Native (no upscaling)", key(UpscaleSettings.qualityLabel(Quality.NATIVE_AA)).equals("iroh.options.upscaleQuality.packNative"));
        UpscaleSettings.setQualityRow(c, Quality.PERFORMANCE);
        check("pack: the row stores the pack render scale, FSR's quality untouched", c.packRenderScale.equals("PERFORMANCE") && c.upscaleQuality.equals("QUALITY"));
        check("pack: sharpening / mip / masks greyed with the shader-pack reason", key(UpscaleSettings.sharpnessReason(c)).equals("iroh.reason.packBasic"));
        c.upscaler = "FSR3";
        check("pack, saved FSR 3.1: reads Basic upscaling, no arrow", key(UpscaleSettings.upscalerLabel(Upscaler.FSR3)).equals("iroh.options.upscaler.packBasic") && !arrows(c));

        // ---- the runtime switch: render scale drives the pack's bicubic pass; FSR's mode returns with the pack off
        c.upscaler = "OFF";
        setPackActive(true);
        UpscaleSettings.apply(c);
        check("pack running, upscaler Off, scale Performance: mode performance (bicubic at 1/2)", UpscaleSwitches.mode() == ScaleMode.PERFORMANCE);
        c.packRenderScale = "NATIVE_AA";
        UpscaleSettings.apply(c);
        check("pack running, scale Native: mode off (no pass, nothing runs)", UpscaleSwitches.mode() == ScaleMode.OFF && !UpscaleSwitches.modeSet);
        c.packRenderScale = "BALANCED";
        c.upscaler = "FSR3";
        c.upscaleQuality = "ULTRA_PERFORMANCE";
        UpscaleSettings.apply(c);
        check("pack running, saved FSR 3.1: the pack scale (balanced), not FSR's quality", UpscaleSwitches.mode() == ScaleMode.BALANCED);
        setPackActive(false);
        UpscaleSettings.packStateChanged(false, c);
        check("pack stopped: FSR 3.1 mode back from FSR's own quality", UpscaleSwitches.mode() == ScaleMode.ULTRA_PERFORMANCE
                && DebugSwitches.getOr(UpscaleSwitches.UPSCALER, "").equals("fsr"));
        setPackActive(true);
        UpscaleSettings.packStateChanged(true, c);
        check("pack started again: re-applied to the pack scale", UpscaleSwitches.mode() == ScaleMode.BALANCED && UpscaleSettings.appliedPack);
        UpscaleSettings.packStateChanged(true, null);
        check("no change: no re-apply", UpscaleSwitches.mode() == ScaleMode.BALANCED);
        c.packRenderScale = "WARP";
        check("bad saved scale reads Native", UpscaleSettings.packScale(c) == Quality.NATIVE_AA);
        // off path stays one read: the pack state is only watched when a pack scale is chosen or applied
        setPackActive(false);
        c.upscaler = "OFF";
        c.packRenderScale = "NATIVE_AA";
        UpscaleSettings.apply(c);
        check("Off + pack scale Native, no pack: nothing to watch (off path one read)", !UpscaleSettings.packWatch && !UpscaleSwitches.modeSet);
        c.packRenderScale = "QUALITY";
        UpscaleSettings.apply(c);
        check("pack scale chosen: the off path watches for a pack start", UpscaleSettings.packWatch && !UpscaleSwitches.modeSet);
        Config g = dev.elemore.iroh.config.IrohOptions.config(); // packCheck (TemporalRuntime) applies the game's config
        g.upscaler = "OFF";
        g.packRenderScale = "QUALITY";
        UpscaleSettings.apply(g);
        setPackActive(true);
        check("pack starts: packCheck turns the mode on", UpscaleSettings.packCheck() && UpscaleSwitches.mode() == ScaleMode.QUALITY);
        setPackActive(false);
        check("pack stops: packCheck hands the switch back (Off: mode off)", !UpscaleSettings.packCheck() && UpscaleSwitches.mode() == ScaleMode.OFF
                && UpscaleSettings.packWatch);
        setPackActive(false);
        System.clearProperty(dev.elemore.iroh.shaderpack.runtime.PackSwitches.ENABLED);

        System.out.println("# upscalerow " + (pass == total ? "PASS" : "FAIL") + " " + pass + "/" + total);
        System.exit(pass == total ? 0 : 1);
    }
}
