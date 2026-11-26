package dev.elemore.iroh.temporal;

import dev.elemore.iroh.debug.DebugSwitches;
import net.minecraft.network.chat.Component;
import net.vulkanmod.config.Config;

import java.util.Locale;

/**
 * Card P4-1b: the upscaler rows of the Iroh section in the video settings (owner decision "Settings UI": no shader
 * selection screen; one section holding upscaler, quality, sharpening, frame generation and the RT / Navidson look
 * switch). The rows are stored in iroh.json and turned into the runtime switches here, so the settings, the -D
 * properties and IrohDebug all drive ONE code path. A launch property {@code -Diroh.upscale.mode} wins over the
 * settings (Proctor and A/B runs), and the settings never touch the switches while it is set.
 */
public final class UpscaleSettings {
    private UpscaleSettings() {}

    public enum Upscaler { OFF, FSR3, FSR4, DLSS }

    public enum Quality {
        NATIVE_AA(ScaleMode.NATIVE_AA), QUALITY(ScaleMode.QUALITY), BALANCED(ScaleMode.BALANCED),
        PERFORMANCE(ScaleMode.PERFORMANCE), ULTRA_PERFORMANCE(ScaleMode.ULTRA_PERFORMANCE);
        public final ScaleMode mode;
        Quality(ScaleMode m) { this.mode = m; }
    }

    /** FSR-Q5 Mip LOD bias rule row */
    public enum MipMode {
        PIXEL_ART("pixelart"), FORMULA("formula"), MANUAL("pixelart"), OFF("off");
        public final String key;
        MipMode(String key) { this.key = key; }
    }

    /** FSR-Q6/Q7 reactive mask row: BASIC = Iroh's colour difference, AUTO = FSR's Auto-Generated mask, VOXEL = Voxel-Aware Custom Mask */
    public enum ReactiveMask {
        BASIC("iroh"), AUTO("sdk"), VOXEL("voxel");
        public final String key;
        ReactiveMask(String key) { this.key = key; }
    }

    static ReactiveMask parseReactive(String s) {
        try {
            return ReactiveMask.valueOf(s);
        } catch (RuntimeException e) {
            return ReactiveMask.BASIC;
        }
    }

    static MipMode parseMip(String s) {
        try {
            return MipMode.valueOf(s);
        } catch (RuntimeException e) {
            return MipMode.PIXEL_ART;
        }
    }

    /** the settings would start the upscaler: enable the device features at device creation */
    public static boolean wantsDeviceFeatures(Config c) {
        return parse(c.upscaler) == Upscaler.FSR3;
    }

    /**
     * iroh.json -> switches. A shader pack running: its render scale ({@link #packScale}; native = mode off, no pass), never FSR.
     * Else Off: mode off. FSR 3.1: the quality mode + upscaler fsr + sharpness.
     */
    public static void apply(Config c) {
        if (System.getProperty(UpscaleSwitches.MODE) != null)
            return; // a launch property owns the switches
        UpscaleSwitches.registerAll();
        appliedPack = dev.elemore.iroh.shaderpack.runtime.PackRuntime.active();
        packWatch = appliedPack || packScale(c) != Quality.NATIVE_AA;
        if (appliedPack) { // RC-FIX1: render scale drives the pack's bicubic pass; the FSR rows are Iroh's rendering only
            Quality q = packScale(c);
            DebugSwitches.set(UpscaleSwitches.MODE, q == Quality.NATIVE_AA ? "off" : q.mode.key);
            return;
        }
        Upscaler u = parse(c.upscaler);
        if (u != Upscaler.FSR3) {
            DebugSwitches.set(UpscaleSwitches.MODE, "off");
            return;
        }
        Quality q;
        try {
            q = Quality.valueOf(c.upscaleQuality);
        } catch (RuntimeException e) {
            q = Quality.QUALITY;
        }
        DebugSwitches.set(UpscaleSwitches.UPSCALER, "fsr");
        // FSR-Q4: below 0 = Auto (the runtime reads Rcas.forRatio for the current mode), 0 = off
        int s = Math.min(100, c.upscaleSharpness);
        DebugSwitches.set(UpscaleSwitches.SHARPNESS, s < 0 ? "auto" : s == 0 ? "off" : String.format(Locale.ROOT, "%.2f", s / 100f));
        // FSR-Q5: mip bias rule; MANUAL pins the float, the others let the runtime follow the current render size
        MipMode mm = parseMip(c.upscaleMipMode);
        DebugSwitches.set(UpscaleSwitches.MIP_MODE, mm.key);
        DebugSwitches.set(UpscaleSwitches.MIP_BIAS, mm == MipMode.MANUAL
                ? String.format(Locale.ROOT, "%.2f", Math.max(-50, Math.min(0, c.upscaleMipBias)) / 10f) : "auto");
        DebugSwitches.set(UpscaleSwitches.REACTIVE_MODE, parseReactive(c.upscaleReactiveMask).key);
        DebugSwitches.set(UpscaleSwitches.MODE, q.mode.key);
    }

    /** RC-FIX1: the pack state {@link #apply} last used; TemporalRuntime re-applies when the pack goes on or off. */
    static volatile boolean appliedPack;

    /**
     * RC-FIX1: TemporalRuntime must look at the pack state on the off path: a pack render scale is chosen (a pack starting turns
     * the mode on) or a pack's scale is applied (the pack stopping hands the switch back to FSR's rows). False = nothing to do
     * when a pack starts or stops (both sides off), and the off path stays one read.
     */
    public static volatile boolean packWatch;

    /** RC-FIX1: reads the pack state, re-applies when it changed since the last apply; returns it. */
    public static boolean packCheck() {
        boolean packNow = dev.elemore.iroh.shaderpack.runtime.PackRuntime.active();
        if (packNow != appliedPack)
            packStateChanged(packNow, dev.elemore.iroh.config.IrohOptions.config());
        return packNow;
    }

    /** RC-FIX1: a shader pack started or stopped since the last apply: the mode switch follows. */
    public static void packStateChanged(boolean packNow, Config c) {
        if (packNow != appliedPack && c != null)
            apply(c);
        appliedPack = packNow;
        if (c != null) packWatch = packNow || packScale(c) != Quality.NATIVE_AA;
    }

    /** RC-FIX1: the shader-pack render scale (Native = no upscale). */
    public static Quality packScale(Config c) {
        try {
            return Quality.valueOf(c.packRenderScale);
        } catch (RuntimeException e) {
            return Quality.NATIVE_AA;
        }
    }

    static Upscaler parse(String s) {
        try {
            return Upscaler.valueOf(s);
        } catch (RuntimeException e) {
            return Upscaler.OFF;
        }
    }

    /** Why a choice of the Upscaler row cannot be picked, or null. */
    public static Component upscalerReason(Upscaler u) {
        if (packWins()) // P4-8: under a shader pack only Off and the basic (bicubic) upscale are offered; never FSR
            return u == Upscaler.OFF || u == Upscaler.FSR3 ? null : Component.translatable("iroh.reason.packBasic");
        return ownReason(u);
    }

    /**
     * RC-FIX1: the row's choice rule. Under a shader pack the row is a statement, not a switch: it reads "Basic upscaling
     * (shader packs)" whatever is saved, every other choice is greyed with the reason (no arrow), and the render scale row
     * below drives the bicubic pass. The saved choice is kept for Iroh's own rendering when the pack is switched off.
     */
    public static Component upscalerReason(Upscaler u, Config c) {
        if (packWins())
            return u == parse(c.upscaler) ? null : Component.translatable("iroh.reason.packBasic");
        return ownReason(u);
    }

    private static Component ownReason(Upscaler u) {
        return switch (u) {
            case OFF -> null;
            case FSR3 -> {
                if (!dev.elemore.iroh.upscale.fsr.NativeLoader.load())
                    yield Component.translatable("iroh.reason.needsNativeLibrary");
                yield null;
            }
            case FSR4 -> Component.translatable(isWindows() ? "iroh.reason.notYet" : "iroh.reason.fsr4Windows");
            case DLSS -> Component.translatable(nvidia() ? "iroh.reason.notYet" : "iroh.reason.needsNvidia");
        };
    }

    /**
     * P4-8: the Upscaler row's label. While a shader pack runs (or is asked for at launch) the FSR 3.1 choice is shown as
     * "Basic upscaling (shader packs)": the pack gets the bicubic pass at the chosen render scale, never FSR. The saved
     * value stays FSR3, so FSR 3.1 is back on Iroh's own rendering when the pack is switched off.
     */
    public static Component upscalerLabel(Upscaler u) {
        if (packWins()) // RC-FIX1: what applies under a pack, whatever the saved choice (Off included): render scale + bicubic
            return Component.translatable("iroh.options.upscaler.packBasic");
        return Component.translatable("iroh.options.upscaler." + u.name().toLowerCase(Locale.ROOT));
    }

    /**
     * INT-2 / P4-8: a shader pack path is on (or asked for at launch by -D or iroh.json): the upscaler rows describe the basic
     * pack upscale (render scale only) instead of FSR.
     */
    public static boolean packWins() {
        if (dev.elemore.iroh.shaderpack.runtime.PackRuntime.active())
            return true;
        String v = System.getProperty(dev.elemore.iroh.shaderpack.runtime.PackSwitches.ENABLED);
        return "true".equals(v) || "on".equals(v)
                || dev.elemore.iroh.shaderpack.ui.PackSelection.startupWantedFromGame(); // UI-PACKS: asked by iroh.json
    }

    public static Component qualityReason(Config c) {
        if (packWins())
            return null; // RC-FIX1: the pack's render scale, live whatever the FSR choice
        return parse(c.upscaler) == Upscaler.OFF ? Component.translatable("iroh.reason.upscalerOff") : null;
    }

    /** RC-FIX1: the quality row shows and stores the pack's render scale while a pack is on, FSR's quality otherwise. */
    public static Quality qualityRow(Config c) {
        if (packWins())
            return packScale(c);
        try {
            return Quality.valueOf(c.upscaleQuality);
        } catch (RuntimeException e) {
            return Quality.QUALITY;
        }
    }

    public static void setQualityRow(Config c, Quality q) {
        if (packWins()) c.packRenderScale = q.name();
        else c.upscaleQuality = q.name();
    }

    public static Component qualityLabel(Quality q) {
        if (q == Quality.NATIVE_AA && packWins())
            return Component.translatable("iroh.options.upscaleQuality.packNative");
        return Component.translatable("iroh.options.upscaleQuality." + q.name().toLowerCase(Locale.ROOT));
    }

    public static Component sharpnessReason(Config c) {
        if (packWins())
            return Component.translatable("iroh.reason.packBasic"); // P4-8 / RC-FIX1: FSR-only rows (sharpening, mip bias, masks), any saved choice
        return parse(c.upscaler) != Upscaler.FSR3 ? Component.translatable("iroh.reason.fsrOnly") : null;
    }

    /** FSR-Q5: the slider only drives the bias in Manual mode. */
    public static Component mipBiasReason(Config c) {
        Component r = sharpnessReason(c);
        return r != null ? r : parseMip(c.upscaleMipMode) != MipMode.MANUAL ? Component.translatable("iroh.reason.mipManualOnly") : null;
    }

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    static boolean nvidia() {
        try {
            var d = net.vulkanmod.vulkan.device.DeviceManager.device;
            return d != null && d.deviceName != null && d.deviceName.toUpperCase(Locale.ROOT).contains("NVIDIA");
        } catch (Throwable t) {
            return false;
        }
    }
}
