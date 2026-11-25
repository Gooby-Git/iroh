package dev.elemore.iroh.shaderpack.ui;

import dev.elemore.iroh.shaderpack.FrontEnd;
import dev.elemore.iroh.shaderpack.PackCapability;
import dev.elemore.iroh.shaderpack.PackCapability.Entry;
import dev.elemore.iroh.shaderpack.PackCapability.Status;
import dev.elemore.iroh.shaderpack.PackCapability.Verdict;
import dev.elemore.iroh.shaderpack.PackSource;
import dev.elemore.iroh.shaderpack.StandardMacros;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * UI-PACKS: the pack list's scan with a cache. {@link PackCapability#scan} runs the whole front end (and compiles every
 * program) per pack, seconds for a big pack, so reopening the screen must not repeat it: a verdict is reused while the
 * pack's signature (file names, sizes and modification times; the saved-options file does not count, the verdict does
 * not depend on it) is unchanged. Off the render thread only.
 */
public final class PackScanner {
    private PackScanner() {}

    private record Cached(String signature, StandardMacros.Env env, Verdict verdict) {}

    private static final Map<Path, Cached> CACHE = new ConcurrentHashMap<>();

    /** scans {@code dir}; {@code progress} gets every finished entry (in folder order) as it completes, may be null */
    public static List<Entry> scan(Path dir, StandardMacros.Env env, Consumer<Entry> progress) {
        List<Entry> out = new ArrayList<>();
        for (Path p : PackSelection.packFiles(dir)) {
            Entry e = scanOne(p, env);
            out.add(e);
            if (progress != null)
                progress.accept(e);
        }
        return out;
    }

    public static Entry scanOne(Path p, StandardMacros.Env env) {
        String fn = p.getFileName().toString();
        String sig = signature(p);
        Cached c = CACHE.get(p);
        if (c != null && c.signature().equals(sig) && c.env().equals(env))
            return new Entry(fn, c.verdict());
        Verdict v;
        try {
            PackSource src = PackSource.open(p);
            v = PackCapability.assess(src, FrontEnd.run(src, new FrontEnd.Config(env, null, true, null)));
        } catch (Exception | LinkageError e) {
            v = new Verdict(Status.REFUSED, List.of("cannot read the pack: " + e.getMessage()), List.of());
        }
        CACHE.put(p, new Cached(sig, env, v));
        return new Entry(fn, v);
    }

    public static void clearCache() {
        CACHE.clear();
    }

    /** cheap change detector: every file under the pack with its size and modification time */
    static String signature(Path p) {
        StringBuilder sb = new StringBuilder();
        try {
            if (Files.isDirectory(p)) {
                try (Stream<Path> s = Files.walk(p)) {
                    for (Path f : (Iterable<Path>) s.filter(Files::isRegularFile).sorted()::iterator) {
                        if (f.getFileName().toString().endsWith(".txt") && f.getParent().equals(p))
                            continue;
                        sb.append(p.relativize(f)).append(':').append(Files.size(f)).append(':')
                                .append(Files.getLastModifiedTime(f).toMillis()).append(';');
                    }
                }
            } else {
                sb.append(Files.size(p)).append(':').append(Files.getLastModifiedTime(p).toMillis());
            }
        } catch (IOException e) {
            sb.append("io:").append(e.getMessage());
        }
        return sb.toString();
    }
}
