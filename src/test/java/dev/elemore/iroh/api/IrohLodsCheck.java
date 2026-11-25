// SPDX-License-Identifier: LGPL-3.0-only

package dev.elemore.iroh.api;

import dev.elemore.iroh.lod.server.Landmarks;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongFunction;

/** VL-11: the public landmark-provider API reaches the server's landmark list, clamps, ignores bad entries, unregisters, and links by
 *  MethodHandles the way an owner mod (Citadels) does. Last line "# lodapi PASS n/n". */
public class IrohLodsCheck {
    static int pass, total;

    static void check(boolean ok, String what) {
        total++;
        if (ok) pass++;
        System.out.println((ok ? "ok   " : "FAIL ") + what);
    }

    public static void main(String[] args) throws Throwable {
        int before = Landmarks.overworld(7L).size();
        LongFunction<List<IrohLods.Landmark>> p = IrohLods.addLandmarkProvider(seed -> List.of(
                new IrohLods.Landmark("citadel/water", -400, 800, 256 + (int) seed),
                new IrohLods.Landmark("zero", 0, 0, 0), new IrohLods.Landmark("huge", 1, 1, 9999)));
        var got = Landmarks.overworld(7L);
        check(got.size() == before + 2, "provider adds its squares, radius 0 dropped (" + got.size() + ")");
        check(got.stream().anyMatch(l -> l.name().equals("citadel/water") && l.radius() == 263), "seed reaches the provider");
        check(got.stream().anyMatch(l -> l.name().equals("huge") && l.radius() == 1024), "radius clamped to 1024");
        IrohLods.removeLandmarkProvider(p);
        check(Landmarks.overworld(7L).size() == before, "removed provider gives nothing");

        int b1 = Landmarks.overworld(1L).size();
        var bad = IrohLods.addLandmarkProvider(seed -> { throw new IllegalStateException("x"); });
        var nul = IrohLods.addLandmarkProvider(seed -> null);
        check(Landmarks.overworld(1L).size() == b1, "throwing and null providers do not break streaming");
        IrohLods.removeLandmarkProvider(bad);
        IrohLods.removeLandmarkProvider(nul);

        // The call shape an owner mod uses (no compile-time link).
        MethodHandles.Lookup l = MethodHandles.publicLookup();
        Class<?> api = Class.forName("dev.elemore.iroh.api.IrohLods");
        Class<?> lm = Class.forName("dev.elemore.iroh.api.IrohLods$Landmark");
        MethodHandle make = l.findConstructor(lm, MethodType.methodType(void.class, String.class, int.class, int.class, int.class));
        MethodHandle add = l.findStatic(api, "addLandmarkProvider", MethodType.methodType(LongFunction.class, LongFunction.class));
        MethodHandle rem = l.findStatic(api, "removeLandmarkProvider", MethodType.methodType(void.class, LongFunction.class));
        LongFunction<List<Object>> viaHandles = seed -> {
            List<Object> out = new ArrayList<>();
            try { out.add(make.invoke("citadel/fire", 1200, -300, 256)); } catch (Throwable t) { throw new RuntimeException(t); }
            return out;
        };
        Object handle = add.invoke(viaHandles);
        check(Landmarks.overworld(3L).stream().anyMatch(x -> x.name().equals("citadel/fire") && x.x() == 1200 && x.z() == -300), "MethodHandle registration works");
        rem.invoke((LongFunction) handle);
        check(Landmarks.overworld(3L).stream().noneMatch(x -> x.name().equals("citadel/fire")), "MethodHandle removal works");

        System.out.println("# lodapi " + (pass == total ? "PASS" : "FAIL") + " " + pass + "/" + total);
        if (pass != total) System.exit(1);
    }
}
