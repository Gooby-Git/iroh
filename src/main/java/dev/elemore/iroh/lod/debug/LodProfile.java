// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.debug;

import dev.elemore.iroh.api.IrohProfile;
import dev.elemore.iroh.gpu.GpuCore;

import java.util.Locale;
import java.util.function.ToDoubleFunction;

/**
 * Card VL-10: Distant Terrain's GPU pass timings through api 4.1's {@link IrohProfile} (owner {@value #OWNER}). The renderer
 * brackets its work with {@link #begin}/{@link #end}; the times then appear in Iroh's {@code -Diroh.profile} line inside
 * the "api4 ..." tail as {@code lod:cull=0.050 lod:draw=1.200}. Both calls are no-ops while Iroh's GPU core is not up
 * (offline tests, the GL fallback), and IrohProfile itself measures nothing where the device has no timestamps.
 */
public final class LodProfile {
    public static final String OWNER = "lod";
    public static final String CULL = "cull", DRAW = "draw", COMPOSITE = "composite", UPLOAD = "upload";
    public static final String[] PASSES = {CULL, DRAW, COMPOSITE, UPLOAD};

    private LodProfile() {}

    public static void begin(String pass) {
        if (GpuCore.orNull() != null) IrohProfile.begin(OWNER, pass);
    }

    public static void end() {
        if (GpuCore.orNull() != null) IrohProfile.end(OWNER);
    }

    /** "lod:cull=0.050 lod:draw=1.200" for the passes with a non-zero time, in {@link #PASSES} order, same number format as {@code GpuCore.profileLine}. */
    public static String line(ToDoubleFunction<String> msOf) {
        StringBuilder b = new StringBuilder();
        for (String p : PASSES) {
            double ms = msOf.applyAsDouble(p);
            if (ms <= 0) continue;
            if (b.length() > 0) b.append(' ');
            b.append(OWNER).append(':').append(p).append('=').append(String.format(Locale.ROOT, "%.3f", ms));
        }
        return b.toString();
    }

    /** The live line (empty without a GPU core). */
    public static String line() {
        return GpuCore.orNull() == null ? "" : line(p -> IrohProfile.ms(OWNER, p));
    }

    /** ms of {@code pass} in a full profile line ("... | api4 vista:mesh=0.2 lod:draw=1.2"), or -1 when absent. */
    public static double parse(String profileLine, String pass) {
        String key = OWNER + ":" + pass + "=";
        int i = 0;
        while ((i = profileLine.indexOf(key, i)) >= 0) {
            if (i == 0 || profileLine.charAt(i - 1) == ' ') {
                int e = profileLine.indexOf(' ', i);
                try {
                    return Double.parseDouble(profileLine.substring(i + key.length(), e < 0 ? profileLine.length() : e));
                } catch (NumberFormatException ex) {
                    return -1;
                }
            }
            i += key.length();
        }
        return -1;
    }
}
