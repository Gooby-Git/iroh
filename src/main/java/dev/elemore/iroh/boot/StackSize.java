package dev.elemore.iroh.boot;

import org.lwjgl.system.Configuration;

import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * LWJGL's per-thread MemoryStack defaults to 64 KiB; a long Vulkan device feature chain plus layer lists overflowed it
 * (documented in knowledge/proctor.md, rc5-rc11 history). Iroh needs at least 256 KiB. Set only when the user has not
 * set it (-Dorg.lwjgl.system.stackSize=KiB or LWJGL's own config), one log line either way.
 */
public final class StackSize {
    private StackSize() {}

    public static final int MIN_KIB = 256;

    /** Real configuration; returns the log line. */
    public static String ensure() {
        String line = ensure(() -> Configuration.STACK_SIZE.get(), v -> Configuration.STACK_SIZE.set(v));
        System.out.println(line);
        return line;
    }

    public static String ensure(Supplier<Integer> current, Consumer<Integer> set) {
        Integer cur = current.get();
        if (cur != null) return "Iroh: LWJGL stack size " + cur + " KiB (set by the user, left as is)";
        set.accept(MIN_KIB);
        return "Iroh: LWJGL stack size set to " + MIN_KIB + " KiB (default 64; the user has not set one)";
    }
}
